package com.custom.astrion.cast

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.util.Log
import java.net.Inet4Address
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** A Cast device found on the network: its name, model, id (its TXT `id`) and address. */
data class FoundCast(val id: String, val name: String, val model: String, val host: String, val port: Int)

/**
 * Finds the Google Cast devices on the network (1.6.5): mDNS `_googlecast._tcp`, as a phone does.
 * Each one's TXT record says its name (`fn`), model (`md`) and id (`id`). Blocking: off the main
 * thread. A speaker group (a Cast audio group) is left out: it isn't a device.
 */
// resolveService(NsdServiceInfo, ResolveListener) is deprecated on API 34, the only one on API 26+.
@Suppress("DEPRECATION")
class CastDiscovery(context: Context) {
    private val nsd: NsdManager? =
        runCatching { context.applicationContext.getSystemService(Context.NSD_SERVICE) as? NsdManager }.getOrNull()

    private val lock: WifiManager.MulticastLock? =
        runCatching {
            (context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager)
                ?.createMulticastLock("astrion-cast-mdns")
                ?.apply { setReferenceCounted(true) }
        }.getOrNull()

    fun scan(): List<FoundCast> {
        val service =
            nsd ?: run {
                Log.i(TAG, "no mDNS (NSD) on this device")
                return emptyList()
            }
        runCatching { lock?.acquire() }
        try {
            val names = LinkedHashSet<String>()
            repeat(BURSTS) { burst ->
                names.addAll(browse(service))
                if (burst < BURSTS - 1) Thread.sleep(BURST_GAP_MS)
            }
            // 1.6.5: in the log, what the search saw (a tester's Nest wasn't found).
            Log.i(TAG, "found ${names.size} on the network: ${names.joinToString()}")
            if (names.isEmpty()) {
                val asked = CastMdns.scan()
                Log.i(TAG, "asked by mDNS: " + asked.joinToString { "${it.name} [${it.model}] ${it.host}:${it.port}" })
                return asked.filter { it.model != GROUP_MODEL }
            }
            var found = names.mapNotNull { resolveAgain(service, it) }
            // Android 8 lists Cast devices but can't always resolve them: our own mDNS question then.
            if (found.size < names.size) {
                val asked = CastMdns.scan()
                Log.i(TAG, "asked by mDNS: " + asked.joinToString { "${it.name} [${it.model}] ${it.host}:${it.port}" })
                found = (found + asked).distinctBy { it.id }
            }
            Log.i(TAG, "resolved: " + found.joinToString { "${it.name} [${it.model}] ${it.host}:${it.port}" })
            return found.filter { it.model != GROUP_MODEL }.distinctBy { it.id }
        } finally {
            runCatching { lock?.release() }
        }
    }

    private fun browse(service: NsdManager): Set<String> {
        val names = LinkedHashSet<String>()
        val listener =
            object : NsdManager.DiscoveryListener {
                override fun onDiscoveryStarted(serviceType: String) = Unit

                override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                    synchronized(names) { names.add(serviceInfo.serviceName) }
                }

                override fun onServiceLost(serviceInfo: NsdServiceInfo) = Unit

                override fun onDiscoveryStopped(serviceType: String) = Unit

                override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                    Log.w(TAG, "discovery failed: $errorCode")
                }

                override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) = Unit
            }
        try {
            service.discoverServices(TYPE, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "discoverServices failed", e)
            return emptySet()
        }
        Thread.sleep(BURST_MS)
        runCatching { service.stopServiceDiscovery(listener) }
        return synchronized(names) { names.toSet() }
    }

    /** A resolve fails at once while another one runs (Android before 14, the Apple TV's): tried again. */
    private fun resolveAgain(service: NsdManager, name: String): FoundCast? {
        repeat(RESOLVE_TRIES) { attempt ->
            resolve(service, name)?.let { return it }
            if (attempt < RESOLVE_TRIES - 1) Thread.sleep(RESOLVE_RETRY_MS)
        }
        Log.i(TAG, "couldn't resolve \"$name\"")
        return null
    }

    private fun resolve(service: NsdManager, name: String): FoundCast? {
        var result: NsdServiceInfo? = null
        val latch = CountDownLatch(1)
        val request =
            NsdServiceInfo().apply {
                serviceName = name
                serviceType = TYPE
            }
        try {
            service.resolveService(
                request,
                object : NsdManager.ResolveListener {
                    override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                        Log.d(TAG, "resolve \"$name\" failed: $errorCode")
                        latch.countDown()
                    }

                    override fun onServiceResolved(serviceInfo: NsdServiceInfo) {
                        result = serviceInfo
                        latch.countDown()
                    }
                }
            )
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "resolveService failed", e)
            return null
        }
        latch.await(RESOLVE_MS, TimeUnit.MILLISECONDS)
        val info = result ?: return null
        val address =
            if (Build.VERSION.SDK_INT >= API_HOST_ADDRESSES) {
                info.hostAddresses.let { list -> list.firstOrNull { it is Inet4Address } ?: list.firstOrNull() }
            } else {
                info.host
            }
        val host = address?.hostAddress ?: return null
        fun txt(k: String) = info.attributes[k]?.toString(Charsets.UTF_8)?.trim().orEmpty()
        return FoundCast(
            id = txt("id").ifBlank { name },
            name = txt("fn").ifBlank { name },
            model = txt("md"),
            host = host,
            port = info.port.takeIf { it > 0 } ?: CastProtocol.PORT
        )
    }

    private companion object {
        const val TAG = "CastDiscovery"
        const val TYPE = "_googlecast._tcp."
        const val BURSTS = 3
        const val BURST_MS = 2500L
        const val BURST_GAP_MS = 300L
        const val RESOLVE_MS = 3000L
        const val RESOLVE_TRIES = 3
        const val RESOLVE_RETRY_MS = 400L
        const val API_HOST_ADDRESSES = 34

        /** A Cast audio group's model: several speakers, not a device. */
        const val GROUP_MODEL = "Google Cast Group"
    }
}

/**
 * A Cast device at a typed address (1.6.5), for a network where the search finds nothing: its
 * Cast port must answer; its name, model and id come from its setup page (port 8008) when it
 * still has one. Null when nothing Cast answers there. Blocking.
 */
object CastProbe {
    private const val SETUP_PORT = 8008
    private const val TIMEOUT_MS = 3000

    fun at(host: String, port: Int = CastProtocol.PORT): FoundCast? {
        val answers =
            runCatching {
                CastClient(host, port, {}, {}).apply { connect(TIMEOUT_MS) }.close()
            }.isSuccess
        if (!answers) return null
        val info = runCatching { setupInfo(host) }.getOrNull()
        val udn = info?.optString("ssdp_udn").orEmpty().replace("-", "")
        val device = info?.optJSONObject("device_info")
        return FoundCast(
            id = udn.ifBlank { "ip_" + host.replace(Regex("[^0-9A-Za-z]"), "_") },
            name = info?.optString("name").orEmpty().ifBlank { "Chromecast" },
            model = device?.optString("model_name").orEmpty(),
            host = host,
            port = port
        )
    }

    private fun setupInfo(host: String): org.json.JSONObject {
        val c =
            (
                java.net.URL(
                    "http://$host:$SETUP_PORT/setup/eureka_info?params=name,device_info"
                ).openConnection() as java.net.HttpURLConnection
                )
        c.connectTimeout = TIMEOUT_MS
        c.readTimeout = TIMEOUT_MS
        try {
            return org.json.JSONObject(c.inputStream.bufferedReader().use { it.readText() })
        } finally {
            c.disconnect()
        }
    }
}
