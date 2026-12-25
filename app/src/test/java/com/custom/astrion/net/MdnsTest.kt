package com.custom.astrion.net

import java.io.ByteArrayOutputStream
import org.junit.Assert.assertEquals
import org.junit.Test

class MdnsTest {
    private fun ByteArrayOutputStream.name(n: String) {
        n.split('.').forEach {
            val b = it.toByteArray()
            write(b.size)
            write(b)
        }
        write(0)
    }

    private fun ByteArrayOutputStream.u16(v: Int) {
        write(v shr 8)
        write(v and 0xFF)
    }

    private fun ByteArrayOutputStream.record(owner: String, type: Int, data: ByteArray) {
        name(owner)
        u16(type)
        u16(1)
        u16(0)
        u16(120)
        u16(data.size)
        write(data)
    }

    /** An Apple TV's answer to `_companion-link._tcp.local`, as one answering at its own address. */
    private fun answer(): ByteArray {
        val instance = "Salon._companion-link._tcp.local"
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0, 0, 0x84.toByte(), 0, 0, 0, 0, 4, 0, 0, 0, 0))
        out.record("_companion-link._tcp.local", 12, ByteArrayOutputStream().apply { name(instance) }.toByteArray())
        out.record(
            instance,
            33,
            ByteArrayOutputStream().apply {
                u16(0)
                u16(0)
                u16(49153)
                name("Salon.local")
            }.toByteArray()
        )
        out.record(
            instance,
            16,
            ByteArrayOutputStream().apply {
                listOf("rpMd=AppleTV14,1", "rpVr=715.2").forEach {
                    write(it.length)
                    write(it.toByteArray())
                }
            }.toByteArray()
        )
        out.record("Salon.local", 1, byteArrayOf(192.toByte(), 168.toByte(), 1, 50))
        return out.toByteArray()
    }

    @Test
    fun `an Apple TV's own answer`() {
        val found = Mdns.parse(listOf(answer() to "192.168.1.50"), "_companion-link._tcp.local")
        assertEquals(1, found.size)
        assertEquals("Salon", found[0].name)
        assertEquals("192.168.1.50", found[0].host)
        assertEquals(49153, found[0].port)
        assertEquals("AppleTV14,1", found[0].txt["rpmd"])
        assertEquals(emptyList<MdnsService>(), Mdns.parse(listOf(answer() to "x"), "_airplay._tcp.local"))
    }
}
