package com.custom.astrion.cast

import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress

/**
 * The Cast devices on the network by our own mDNS question (1.6.5): Android 8's NsdManager lists
 * them but can't resolve them (a tester's Nest Hub, Google Home, Google Home Mini: every resolve
 * failed). The question goes from an ordinary port, so every device answers it directly (RFC 6762
 * "legacy unicast"), its answer carrying its name, model and id (TXT), its port (SRV) and its
 * address (A). The packet reading is pure, so it is unit-tested.
 */
object CastMdns {
    private const val GROUP = "224.0.0.251"
    private const val MDNS_PORT = 5353
    private const val SERVICE = "_googlecast._tcp.local"
    private const val TYPE_A = 1
    private const val TYPE_PTR = 12
    private const val TYPE_TXT = 16
    private const val TYPE_SRV = 33
    private const val CLASS_IN = 1
    private const val WAIT_MS = 2500
    private const val BUFFER = 9000
    private const val ASKS = 2

    /** The question: PTR for the Cast service. */
    fun query(): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0, 0, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0)) // id, flags, 1 question
        SERVICE.split('.').forEach { label ->
            val b = label.toByteArray(Charsets.UTF_8)
            out.write(b.size)
            out.write(b)
        }
        out.write(0)
        out.write(0)
        out.write(TYPE_PTR)
        out.write(0)
        out.write(CLASS_IN)
        return out.toByteArray()
    }

    private class Reader(val b: ByteArray) {
        var i = 0

        fun u8() = b[i++].toInt() and 0xFF

        fun u16() = (u8() shl 8) or u8()

        fun u32(): Long = (u16().toLong() shl 16) or u16().toLong()

        /** A domain name at [i], following compression pointers. */
        fun name(): String = nameAt(i).let { (n, end) ->
            i = end
            n
        }

        private fun nameAt(start: Int): Pair<String, Int> {
            val labels = ArrayList<String>()
            var p = start
            var end = -1
            var hops = 0
            while (true) {
                val len = b[p].toInt() and 0xFF
                when {
                    len == 0 -> {
                        if (end < 0) end = p + 1
                        break
                    }
                    len and 0xC0 == 0xC0 -> {
                        if (end < 0) end = p + 2
                        p = ((len and 0x3F) shl 8) or (b[p + 1].toInt() and 0xFF)
                        require(++hops < MAX_HOPS)
                    }
                    else -> {
                        labels += String(b, p + 1, len, Charsets.UTF_8)
                        p += len + 1
                    }
                }
            }
            return labels.joinToString(".") to end
        }
    }

    /** What one answer packet says: SRV, TXT and A records by owner name. */
    private class Records {
        val srv = HashMap<String, Pair<String, Int>>() // instance → (target host name, port)
        val txt = HashMap<String, Map<String, String>>() // instance → key/values
        val a = HashMap<String, String>() // host name → address
        val instances = LinkedHashSet<String>()
    }

    private fun records(packet: ByteArray, into: Records) {
        val r = Reader(packet)
        r.i = 4
        val questions = r.u16()
        val total = r.u16() + r.u16() + r.u16()
        repeat(questions) {
            r.name()
            r.i += 4
        }
        repeat(total) {
            val owner = r.name()
            val type = r.u16()
            r.u16() // class
            r.u32() // ttl
            val len = r.u16()
            val start = r.i
            when (type) {
                TYPE_PTR -> into.instances += r.name()
                TYPE_SRV -> {
                    r.i = start + 4 // priority, weight
                    val port = r.u16()
                    into.srv[owner] = r.name() to port
                }
                TYPE_TXT -> into.txt[owner] = txt(packet, start, len)
                TYPE_A -> if (len ==
                    IPV4
                ) {
                    into.a[owner] = (0 until IPV4).joinToString(".") { (packet[start + it].toInt() and 0xFF).toString() }
                }
            }
            r.i = start + len
        }
    }

    private fun txt(b: ByteArray, start: Int, len: Int): Map<String, String> {
        val out = HashMap<String, String>()
        var p = start
        while (p < start + len) {
            val n = b[p].toInt() and 0xFF
            val s = String(b, p + 1, n, Charsets.UTF_8)
            out[s.substringBefore('=').lowercase()] = s.substringAfter('=', "")
            p += n + 1
        }
        return out
    }

    /** The Cast devices in [packets] (the answers, with the address each came from). */
    fun parse(packets: List<Pair<ByteArray, String>>): List<FoundCast> {
        val found = LinkedHashMap<String, FoundCast>()
        for ((packet, from) in packets) {
            val recs = Records()
            runCatching { records(packet, recs) }
            for (instance in recs.instances + recs.srv.keys) {
                if (!instance.endsWith(SERVICE)) continue
                val t = recs.txt[instance].orEmpty()
                val (target, port) = recs.srv[instance] ?: (null to CastProtocol.PORT)
                val host = target?.let { recs.a[it] } ?: from
                val id = t["id"]?.takeIf { it.isNotBlank() } ?: instance.substringBefore('.')
                found.getOrPut(id) {
                    FoundCast(id, t["fn"]?.takeIf { it.isNotBlank() } ?: instance.substringBefore('.'), t["md"].orEmpty(), host, port)
                }
            }
        }
        return found.values.toList()
    }

    /** Asks the network, waits a moment for the answers. Blocking; never throws. */
    fun scan(): List<FoundCast> = runCatching {
        DatagramSocket().use { socket ->
            socket.soTimeout = WAIT_MS
            val q = query()
            val group = InetAddress.getByName(GROUP)
            repeat(ASKS) { socket.send(DatagramPacket(q, q.size, group, MDNS_PORT)) }
            val packets = ArrayList<Pair<ByteArray, String>>()
            val until = System.currentTimeMillis() + WAIT_MS
            val buffer = ByteArray(BUFFER)
            while (System.currentTimeMillis() < until) {
                val p = DatagramPacket(buffer, buffer.size)
                runCatching { socket.receive(p) }.getOrNull() ?: break
                packets += p.data.copyOf(p.length) to p.address.hostAddress.orEmpty()
            }
            parse(packets)
        }
    }.getOrDefault(emptyList())

    private const val IPV4 = 4
    private const val MAX_HOPS = 20
}
