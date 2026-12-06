package com.custom.astrion.cast

import java.io.ByteArrayOutputStream
import org.junit.Assert.assertEquals
import org.junit.Test

class CastMdnsTest {
    private fun ByteArrayOutputStream.u16(v: Int) {
        write(v shr 8 and 0xFF)
        write(v and 0xFF)
    }

    private fun ByteArrayOutputStream.name(n: String) {
        n.split('.').forEach {
            val b = it.toByteArray()
            write(b.size)
            write(b)
        }
        write(0)
    }

    private fun ByteArrayOutputStream.record(owner: ByteArrayOutputStream.() -> Unit, type: Int, data: ByteArray) {
        owner()
        u16(type)
        u16(0x8001)
        u16(0)
        u16(120)
        u16(data.size)
        write(data)
    }

    /** A Nest Hub's answer: PTR, then TXT, SRV (its target by a compression pointer) and A. */
    private fun answer(): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0, 0, 0x84.toByte(), 0, 0, 0, 0, 1, 0, 0, 0, 3))
        val ptrOwner = out.size()
        val instance = "Google-Nest-Hub-Max-c43d._googlecast._tcp.local"
        val ptrData = ByteArrayOutputStream().apply { name(instance) }.toByteArray()
        out.record({ name("_googlecast._tcp.local") }, 12, ptrData)
        val instanceAt = out.size() - ptrData.size
        val txt =
            ByteArrayOutputStream().apply {
                listOf("id=c43d3ab9468c0bef9108aa994c5c5815", "md=Google Nest Hub Max", "fn=Nest Hub Max Salon").forEach {
                    write(it.length)
                    write(it.toByteArray())
                }
            }.toByteArray()
        out.record({ u16(0xC000 or instanceAt) }, 16, txt)
        val hostName = "c43d3ab9-0000.local"
        val srv =
            ByteArrayOutputStream().apply {
                u16(0)
                u16(0)
                u16(8009)
                name(hostName)
            }.toByteArray()
        out.record({ u16(0xC000 or instanceAt) }, 33, srv)
        out.record({ name(hostName) }, 1, byteArrayOf(192.toByte(), 168.toByte(), 2, 37))
        assertEquals(12, ptrOwner)
        return out.toByteArray()
    }

    @Test
    fun `a Nest Hub's answer`() {
        val found = CastMdns.parse(listOf(answer() to "192.168.2.99"))
        assertEquals(
            listOf(FoundCast("c43d3ab9468c0bef9108aa994c5c5815", "Nest Hub Max Salon", "Google Nest Hub Max", "192.168.2.37", 8009)),
            found
        )
    }

    @Test
    fun `a broken packet is left out`() {
        assertEquals(emptyList<FoundCast>(), CastMdns.parse(listOf(byteArrayOf(0, 0, 0, 0, 0, 0, 0, 5) to "1.2.3.4")))
    }

    @Test
    fun `the question`() {
        val q = CastMdns.query()
        assertEquals(12 + "_googlecast._tcp.local".length + 2 + 4, q.size)
    }
}
