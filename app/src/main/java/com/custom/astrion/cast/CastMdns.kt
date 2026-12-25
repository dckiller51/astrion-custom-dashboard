package com.custom.astrion.cast

import com.custom.astrion.net.Mdns
import com.custom.astrion.net.MdnsService

/**
 * The Cast devices on the network by our own mDNS question (1.6.5): Android 8's NsdManager lists
 * them but can't resolve them (a tester's Nest Hub, Google Home, Google Home Mini: every resolve
 * failed). The question and its answers are [Mdns]'s (1.6.7: shared with the Apple TV); here,
 * each answer's TXT says the device's name (`fn`), model (`md`) and id (`id`).
 */
object CastMdns {
    private const val SERVICE = "_googlecast._tcp.local"

    /** The question: PTR for the Cast service. */
    fun query(): ByteArray = Mdns.query(SERVICE)

    private fun found(s: MdnsService): FoundCast {
        val id = s.txt["id"]?.takeIf { it.isNotBlank() } ?: s.name
        val name = s.txt["fn"]?.takeIf { it.isNotBlank() } ?: s.name
        return FoundCast(id, name, s.txt["md"].orEmpty(), s.host, s.port.takeIf { it > 0 } ?: CastProtocol.PORT)
    }

    /** The Cast devices in [packets] (the answers, with the address each came from). */
    fun parse(packets: List<Pair<ByteArray, String>>): List<FoundCast> = Mdns.parse(packets, SERVICE).map(::found).distinctBy { it.id }

    /** Asks the network, waits a moment for the answers. Blocking; never throws. */
    fun scan(): List<FoundCast> = Mdns.ask(SERVICE).map(::found).distinctBy { it.id }
}
