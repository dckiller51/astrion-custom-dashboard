package com.custom.astrion.net

import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress

/** A service instance an mDNS answer described: its instance name, address, port and TXT keys. */
data class MdnsService(
    /** The full instance name, e.g. `Salon._companion-link._tcp.local`. */
    val instance: String,
    val host: String,
    val port: Int,
    /** Its TXT record, keys lower-cased. */
    val txt: Map<String, String>
) {
    /** The instance's own label: `Salon`. */
    val name: String get() = instance.substringBefore("._")
}

/**
 * Our own mDNS question (1.6.5 for Google Cast, made common in 1.6.7 for the Apple TV): Android
 * 8's NsdManager lists the devices but often can't resolve them. The question goes from an
 * ordinary port, so every device answers it directly (RFC 6762 "legacy unicast"), its answer
 * carrying its TXT (name, model, id), its SRV (port) and its A (address) records. Asked to the
 * multicast group, every device answers; asked to one address, only that one does: that's how a
 * device is found by its IP when the search finds nothing. The packet reading is pure, so it is
 * unit-tested.
 */
object Mdns {
    private const val GROUP = "224.0.0.251"
    private const val MDNS_PORT = 5353
    private const val TYPE_A = 1
    private const val TYPE_PTR = 12
    private const val TYPE_TXT = 16
    private const val TYPE_SRV = 33
    private const val CLASS_IN = 1
    private const val WAIT_MS = 2500
    private const val BUFFER = 9000
    private const val ASKS = 2
    private const val IPV4 = 4
    private const val MAX_HOPS = 20

    /** The PTR question for [service] (`_googlecast._tcp.local`). */
    fun query(service: String): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0, 0, 0, 0, 0, 1, 0, 0, 0, 0, 0, 0)) // id, flags, 1 question
        service.trimEnd('.').split('.').forEach { label ->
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
            if (n > 0) {
                val s = String(b, p + 1, n, Charsets.UTF_8)
                out[s.substringBefore('=').lowercase()] = s.substringAfter('=', "")
            }
            p += n + 1
        }
        return out
    }

    /** The instances of [service] in [packets] (the answers, with the address each came from). */
    fun parse(packets: List<Pair<ByteArray, String>>, service: String): List<MdnsService> {
        val suffix = service.trimEnd('.')
        val found = LinkedHashMap<String, MdnsService>()
        for ((packet, from) in packets) {
            val recs = Records()
            runCatching { records(packet, recs) }
            for (instance in recs.instances + recs.srv.keys) {
                if (!instance.endsWith(suffix) || instance == suffix) continue
                // No SRV in this answer: its port unknown (0), its address the answer's.
                val (target, port) = recs.srv[instance] ?: (null to 0)
                val host = target?.let { recs.a[it] } ?: from
                found.getOrPut(instance) { MdnsService(instance, host, port, recs.txt[instance].orEmpty()) }
            }
        }
        return found.values.toList()
    }

    /**
     * Asks [service] and waits a moment for the answers: of every device ([target] null), or of
     * the one at [target]. Blocking; never throws.
     */
    fun ask(service: String, target: String? = null, waitMs: Int = WAIT_MS): List<MdnsService> = runCatching {
        DatagramSocket().use { socket ->
            socket.soTimeout = waitMs
            val q = query(service)
            val to = InetAddress.getByName(target ?: GROUP)
            repeat(ASKS) { socket.send(DatagramPacket(q, q.size, to, MDNS_PORT)) }
            val packets = ArrayList<Pair<ByteArray, String>>()
            val until = System.currentTimeMillis() + waitMs
            val buffer = ByteArray(BUFFER)
            while (System.currentTimeMillis() < until) {
                val p = DatagramPacket(buffer, buffer.size)
                runCatching { socket.receive(p) }.getOrNull() ?: break
                packets += p.data.copyOf(p.length) to p.address.hostAddress.orEmpty()
            }
            parse(packets, service)
        }
    }.getOrDefault(emptyList())
}
