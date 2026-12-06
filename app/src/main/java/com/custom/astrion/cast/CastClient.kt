package com.custom.astrion.cast

import java.io.DataInputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.security.SecureRandom
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * One connection to a Cast device (1.6.5): TLS on port 8009, CASTV2 frames ([CastProtocol]). Its
 * reading thread hands every message to [onMessage] and answers the device's PING; [onClosed] when
 * it ends. Cast devices use their own certificate, signed by Google's device CA, not a web one: it
 * isn't checked, as every Cast sender on a local network does.
 */
class CastClient(
    private val host: String,
    private val port: Int,
    private val onMessage: (CastMessage) -> Unit,
    private val onClosed: (Throwable?) -> Unit
) {
    @Volatile private var socket: SSLSocket? = null
    private var out: OutputStream? = null
    private val writeLock = Any()

    @Volatile private var closed = false

    @Volatile var lastHeard = 0L
        private set

    /** Connects, then opens the receiver's channel. Throws when the device doesn't answer. */
    fun connect(timeoutMs: Int) {
        val ctx = SSLContext.getInstance("TLS")
        ctx.init(null, arrayOf<TrustManager>(TrustAll), SecureRandom())
        val raw = java.net.Socket()
        raw.connect(InetSocketAddress(host, port), timeoutMs)
        val s = ctx.socketFactory.createSocket(raw, host, port, true) as SSLSocket
        s.soTimeout = READ_TIMEOUT_MS
        s.startHandshake()
        socket = s
        out = s.outputStream
        lastHeard = System.currentTimeMillis()
        Thread({ readLoop(s) }, "Cast-$host").apply {
            isDaemon = true
            start()
        }
        send(CastProtocol.connect(CastProtocol.RECEIVER))
    }

    fun send(m: CastMessage) {
        val bytes = CastProtocol.encode(m)
        synchronized(writeLock) {
            val o = out ?: throw IOException("not connected")
            o.write(bytes)
            o.flush()
        }
    }

    private fun readLoop(s: SSLSocket) {
        var error: Throwable? = null
        try {
            val input = DataInputStream(s.inputStream)
            val header = ByteArray(HEADER)
            while (!closed) {
                input.readFully(header)
                val length = CastProtocol.frameLength(header) ?: throw IOException("not a Cast frame")
                val body = ByteArray(length)
                input.readFully(body)
                lastHeard = System.currentTimeMillis()
                CastProtocol.decode(body)?.let { received(it) }
            }
        } catch (e: Exception) {
            error = e
        }
        if (!closed) {
            close()
            onClosed(error)
        }
    }

    /** The device's PING answered here; anything else handed on. */
    private fun received(m: CastMessage) {
        if (m.namespace == CastProtocol.NS_HEARTBEAT && CastProtocol.typeOf(m.payload) == "PING") {
            runCatching { send(CastProtocol.pong()) }
        } else {
            onMessage(m)
        }
    }

    fun close() {
        closed = true
        runCatching { socket?.close() }
        socket = null
        out = null
    }

    private object TrustAll : X509TrustManager {
        // A Cast device's certificate is its own (Google's device CA), not a web one: not checked.
        @Suppress("TrustAllX509TrustManager", "CustomX509TrustManager")
        override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit

        @Suppress("TrustAllX509TrustManager", "CustomX509TrustManager")
        override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit

        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    private companion object {
        const val HEADER = 4

        /** The device pings every 5 s: a read that waits much longer means the link is gone. */
        const val READ_TIMEOUT_MS = 30_000
    }
}
