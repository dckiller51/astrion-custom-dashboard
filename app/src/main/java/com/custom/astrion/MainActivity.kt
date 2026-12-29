package com.custom.astrion

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.ConsumerIrManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.AudioManager
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.KeyEvent
import android.view.View
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.core.content.edit
import androidx.lifecycle.lifecycleScope
import com.custom.astrion.androidtv.AndroidTvRegistry
import com.custom.astrion.androidtv.installAndroidTv
import com.custom.astrion.appletv.AppleTvRegistry
import com.custom.astrion.appletv.installAppleTv
import com.custom.astrion.cards.DeviceSettingsState
import com.custom.astrion.cast.CastRegistry
import com.custom.astrion.cast.installCast
import com.custom.astrion.config.ActivityRuntime
import com.custom.astrion.config.DashboardConfig
import com.custom.astrion.config.DashboardLoader
import com.custom.astrion.config.DockConfig
import com.custom.astrion.config.HotkeyConfig
import com.custom.astrion.config.IrDatabaseRuntime
import com.custom.astrion.config.IrStepConfig
import com.custom.astrion.config.IrTarget
import com.custom.astrion.config.JsonPlain
import com.custom.astrion.config.RemoteSettings
import com.custom.astrion.denon.DenonRegistry
import com.custom.astrion.denon.installDenon
import com.custom.astrion.epg.EpgRegistry
import com.custom.astrion.epg.installEpg
import com.custom.astrion.epson.EpsonRegistry
import com.custom.astrion.epson.installEpson
import com.custom.astrion.extender.ExtenderRegistry
import com.custom.astrion.ha.EntityMap
import com.custom.astrion.ha.HaClient
import com.custom.astrion.ha.ServiceCall
import com.custom.astrion.harmony.HarmonyHubRegistry
import com.custom.astrion.hue.HueRegistry
import com.custom.astrion.hue.installHue
import com.custom.astrion.input.DialogKeys
import com.custom.astrion.input.HardwareKey
import com.custom.astrion.input.HardwareKeyRouter
import com.custom.astrion.jellyfin.JellyfinRegistry
import com.custom.astrion.jellyfin.installJellyfin
import com.custom.astrion.lgtv.LgTvRegistry
import com.custom.astrion.lgtv.installLgTv
import com.custom.astrion.musiccast.MusicCastRegistry
import com.custom.astrion.musiccast.installMusicCast
import com.custom.astrion.playnite.PlayniteRegistry
import com.custom.astrion.playnite.installPlaynite
import com.custom.astrion.plex.PlexPlayerWatch
import com.custom.astrion.plex.installPlexPlayerWatch
import com.custom.astrion.samsung.SamsungRegistry
import com.custom.astrion.samsung.installSamsung
import com.custom.astrion.sky.SkyRegistry
import com.custom.astrion.sky.installSky
import com.custom.astrion.sonos.SonosRegistry
import com.custom.astrion.sonos.installSonos
import com.custom.astrion.spotify.SpotifyRegistry
import com.custom.astrion.spotify.installSpotify
import com.custom.astrion.tmdb.TmdbRegistry
import com.custom.astrion.tmdb.installTmdb
import com.custom.astrion.ui.ChargingScreen
import com.custom.astrion.ui.Dashboard
import com.custom.astrion.ui.DashboardActivityCallbacks
import com.custom.astrion.ui.DashboardConnection
import com.custom.astrion.ui.DashboardNavigation
import com.custom.astrion.ui.DashboardRegistries
import com.custom.astrion.ui.DashboardUiState
import com.custom.astrion.ui.DockClockScreen
import com.custom.astrion.ui.FocusHighlight
import com.custom.astrion.ui.IrTransmit
import com.custom.astrion.ui.ProvideTheme
import com.custom.astrion.ui.RingFoundOverlay
import com.custom.astrion.ui.ScreenBack
import com.custom.astrion.ui.VolumeHotkeyTrigger
import com.custom.astrion.ui.collectAsLiveEntityMap
import com.custom.astrion.ui.pageStepOf
import com.custom.astrion.ui.pageStepTarget
import com.custom.astrion.ui.toColors
import com.custom.astrion.weather.LocalWeather
import com.custom.astrion.web.ConfigServer
import com.custom.astrion.zidoo.ZidooRegistry
import com.custom.astrion.zidoo.installZidoo
import java.util.concurrent.TimeUnit
import kotlin.math.acos
import kotlin.math.sqrt
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Single-activity host. Owns the HA client, the direct Harmony hub client,
 * wires physical buttons to the config's hotkeys, and renders the swipeable
 * dashboard.
 *
 * IMPORTANT — configure your connection in `secrets.properties` (see
 * secrets.properties.example) before building — HA_URL / HA_TOKEN /
 * HARMONY_HUB_IP / HARMONY_HUB_ID are injected as BuildConfig fields so
 * nothing sensitive lands in source.
 */
@Suppress("SpellCheckingInspection")
class MainActivity : ComponentActivity() {
    private companion object {
        const val DEBUG_KEYS = false
        const val KEY_TAG = "AstrionKeys"
        const val MOTION_TAG = "MotionWake"
        const val SCREEN_TAG = "ScreenTimeout"
        const val LONG_PRESS_MS = 1500L
        const val BATTERY_ASKED = "battery_exemption_asked"

        /** Delay before restarting on a restored backup, so the web page gets its answer first (1.3.9). */
        const val RESTORE_RESTART_MS = 1500L

        /** Screen off at least this long: check the Apple TV link on wake (1.3.9). */
        const val LONG_SLEEP_MS = 5 * 60_000L

        /** Held-key repeat pace: IR/Harmony are sent at once, Home Assistant goes through the
         * network and the integration (a networked amp can take a few hundred ms per step). */
        const val IR_REPEAT_MS = 150L
        const val HA_REPEAT_MS = 350L

        const val TILT_WAKE_DEG = 30f
        const val LIN_ACC_WAKE = 2.5f

        // Picking the remote up wakes it sooner, so a key pressed right after lands on a lit screen
        // (Android drops the key that wakes the screen). Sampled ~15/s (SENSOR_DELAY_UI, 1.4.0);
        // baseline after a sensor pause settled in 0.25 s. 1.4.1: 3 moving samples within 0.45 s,
        // a calm one in between allowed — 1.4.0's "4 in a row" missed real pick-ups (a hand moves
        // in jolts: move 1, 1, 2, 3/4 then nothing), and a knock on the table is only 1–2 samples.
        const val MOTION_SENSOR_DELAY = SensorManager.SENSOR_DELAY_UI
        const val MOTION_SAMPLES_N = 3
        const val MOTION_WINDOW_MS = 450L
        const val SCREEN_OFF_WARMUP_MS = 1500L
        const val MAGNITUDE_SANITY_FLOOR = 5f
        const val BUTTON_EVENT = "astrion_button"
        const val MOTION_GAP_MS = 1000L
        const val MOTION_SETTLE_MS = 250L
        const val MOTION_SETTLE_MIN_SAMPLES = 3
        const val HOLD_SCREEN_INTERVAL_MS = 1000L
        const val KEEP_SCREEN_HOLD_MS = 10000L
        const val AMBIENT_WINDOW_MS = 5000L
        const val AMBIENT_LOG_EVERY = 12
        const val WAKE_COOLDOWN_MS = 2000L
        const val RING_WAKE_MS = 10_000L

        // Keys that pop up a temporary volume readout when their hotkey
        // fires an HA service call — see runHotkey()'s bottom branch.
        val VOLUME_POPUP_KEYS = setOf("VOLUME_UP", "VOLUME_DOWN", "MUTE")

        // remote.* entities the remote answers itself (see serviceRepeatMs()).
        val DIRECT_REMOTE_PREFIXES =
            listOf(
                "remote.androidtv_",
                "remote.zidoo_",
                "remote.appletv_",
                "remote.lgtv_",
                "remote.samsung_",
                "remote.denon_",
                "remote.epson_"
            )

        // The four D-pad keys that move Compose focus when unmapped — see
        // maybeClearFocusForDirectionalHotkey, dispatchKeyEvent().
        val DIRECTIONAL_KEYS = setOf(HardwareKey.UP, HardwareKey.DOWN, HardwareKey.LEFT, HardwareKey.RIGHT)

        // Activation keys Compose's clickable reacts to — see
        // shouldSwallowHiddenFocusActivation().
        val ACTIVATION_KEYCODES = setOf(KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER)

        // The keys Android's ViewRootImpl treats as navigation keys: in touch mode, the first press
        // of one can be swallowed (see noteKey()).
        val TOUCH_MODE_NAV_KEYCODES =
            setOf(
                KeyEvent.KEYCODE_DPAD_UP,
                KeyEvent.KEYCODE_DPAD_DOWN,
                KeyEvent.KEYCODE_DPAD_LEFT,
                KeyEvent.KEYCODE_DPAD_RIGHT,
                KeyEvent.KEYCODE_DPAD_CENTER,
                KeyEvent.KEYCODE_PAGE_UP,
                KeyEvent.KEYCODE_PAGE_DOWN,
                KeyEvent.KEYCODE_MOVE_HOME,
                KeyEvent.KEYCODE_MOVE_END,
                KeyEvent.KEYCODE_TAB,
                KeyEvent.KEYCODE_SPACE,
                KeyEvent.KEYCODE_ENTER
            )
    }

    private val keyHandler = Handler(Looper.getMainLooper())
    private var pendingLong: Runnable? = null
    private var activeLongKey = -1
    private var longFired = false

    /** When the held short-press key last ran its action (see [repeatDue]). */
    private var lastRepeatAt = 0L

    /** Keys whose press (ACTION_DOWN) reached [dispatchKeyEvent] and that aren't released yet. */
    private val keysDown = HashSet<Int>()

    /**
     * Set when a key takes the window out of touch mode, cleared when a press reaches
     * [dispatchKeyEvent]. Android swallows that first press when it moves focus while leaving
     * touch mode (ViewRootImpl, before any key handler): see [noteKey].
     */
    private var leftTouchModeByKey = false

    private var sensorManager: SensorManager? = null
    private var motionSensor: Sensor? = null
    private var lastWakeMs = 0L
    private var ambientSamples = 0
    private var ambientMin = Float.MAX_VALUE
    private var ambientMax = 0f
    private var ambientSum = 0f
    private var ambientMaxLin = 0f
    private var ambientOverThreshold = 0
    private var ambientQuietWindows = 0
    private var ambientWindowStart = 0L
    private var lastScreenOffMs = 0L
    private var warmupDrops = 0
    private var subfloorDrops = 0
    private var lastHoldScreenMs = 0L
    private var gravX = 0f
    private var gravY = 0f
    private var gravZ = 0f
    private var lastSampleMs = 0L
    private val moveTimes = ArrayDeque<Long>() // moving samples within MOTION_WINDOW_MS (screen off)
    private val motionListener =
        object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                val (x, y, z) = event.values
                val mag = sqrt(x * x + y * y + z * z)
                val now = System.currentTimeMillis()
                if (lastScreenOffMs != 0L && now - lastScreenOffMs < SCREEN_OFF_WARMUP_MS) {
                    warmupDrops++
                    return
                }
                if (warmupDrops > 0) {
                    Log.i(MOTION_TAG, "warmup: dropped $warmupDrops samples in ${SCREEN_OFF_WARMUP_MS}ms after screen-off")
                    warmupDrops = 0
                }
                if (mag < MAGNITUDE_SANITY_FLOOR) {
                    subfloorDrops++
                    Log.i(
                        MOTION_TAG,
                        "subfloor drop: x=${f2(x)} y=${f2(y)} z=${f2(z)} mag=${f2(mag)} " +
                            "(glitch sample, |a|<${MAGNITUDE_SANITY_FLOOR}, total=$subfloorDrops)"
                    )
                    return
                }
                trackAmbientWindow(mag, now)
                if (settleBaseline(x, y, z, now)) return
                val gmag = sqrt(gravX * gravX + gravY * gravY + gravZ * gravZ)
                val ax = x - gravX
                val ay = y - gravY
                val az = z - gravZ
                val lin = sqrt(ax * ax + ay * ay + az * az)
                if (lin > ambientMaxLin) ambientMaxLin = lin
                val cosT = (x * gravX + y * gravY + z * gravZ) / (mag * gmag)
                val tilt = Math.toDegrees(acos(cosT.coerceIn(-1f, 1f)).toDouble()).toFloat()
                val moving = tilt > TILT_WAKE_DEG || lin > LIN_ACC_WAKE
                if (moving && screenOn) {
                    // Already lit: only keep it on while in hand (no wake to detect, no log per sample).
                    moveTimes.clear()
                    gravX = x
                    gravY = y
                    gravZ = z
                    holdScreenWhileInHand()
                } else if (moving) {
                    ambientOverThreshold++
                    moveTimes.addLast(now)
                    while (moveTimes.isNotEmpty() && now - moveTimes.first() > MOTION_WINDOW_MS) moveTimes.removeFirst()
                    if (moveTimes.size >= MOTION_SAMPLES_N) {
                        moveTimes.clear()
                        gravX = x
                        gravY = y
                        gravZ = z
                        Log.i(
                            MOTION_TAG,
                            "MOTION x=${f2(x)} y=${f2(y)} z=${f2(z)} tilt=${f1(tilt)} lin=${f2(lin)} " +
                                "mag=${f2(mag)} -> wakeScreen()"
                        )
                        wakeScreen(tilt, lin, mag)
                    } else {
                        Log.i(
                            MOTION_TAG,
                            "move ${moveTimes.size}/$MOTION_SAMPLES_N x=${f2(x)} y=${f2(y)} z=${f2(z)} " +
                                "tilt=${f1(tilt)} lin=${f2(lin)}"
                        )
                    }
                } else {
                    gravX = 0.9f * gravX + 0.1f * x
                    gravY = 0.9f * gravY + 0.1f * y
                    gravZ = 0.9f * gravZ + 0.1f * z
                    if (tilt > TILT_WAKE_DEG / 2f || lin > LIN_ACC_WAKE / 2f) holdScreenWhileInHand()
                }
            }

            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
        }

    private var settleUntilMs = 0L
    private var settleN = 0
    private var settleX = 0f
    private var settleY = 0f
    private var settleZ = 0f

    /**
     * After a gap in the sensor stream (listener just registered, or the CPU slept and the
     * accelerometer stalled), the first samples back are often off — and earlier versions took
     * the very first one as the "at rest" baseline, so the next normal sample looked like a 30°+
     * tilt and the screen woke up on its own, remote lying still on the table. Now the samples of
     * the first [MOTION_SETTLE_MS] (at least [MOTION_SETTLE_MIN_SAMPLES]) are averaged into the baseline and never judged as motion.
     * Returns true while the sample was used for settling (caller ignores it).
     */
    private fun settleBaseline(x: Float, y: Float, z: Float, now: Long): Boolean {
        val gap = lastSampleMs == 0L || now - lastSampleMs > MOTION_GAP_MS
        lastSampleMs = now
        if (gap) {
            settleUntilMs = now + MOTION_SETTLE_MS
            settleN = 0
            settleX = 0f
            settleY = 0f
            settleZ = 0f
            moveTimes.clear()
        }
        if (settleUntilMs == 0L) return false
        settleN++
        settleX += x
        settleY += y
        settleZ += z
        if (now < settleUntilMs || settleN < MOTION_SETTLE_MIN_SAMPLES) return true
        gravX = settleX / settleN
        gravY = settleY / settleN
        gravZ = settleZ / settleN
        settleUntilMs = 0L
        Log.i(MOTION_TAG, "baseline settled over $settleN samples: x=${f2(gravX)} y=${f2(gravY)} z=${f2(gravZ)}")
        return true
    }

    private fun f2(v: Float): String = "%.2f".format(v)
    private fun f1(v: Float): String = "%.1f".format(v)

    private val keepScreenOnClear = Runnable {
        runCatching { window.decorView.keepScreenOn = false }
            .onFailure { Log.i(MOTION_TAG, "clear keepScreenOn failed", it) }
    }

    /** The 15s system screen timeout does not reset on accelerometer
     * activity, so the screen goes dark while the device is still in hand
     * (observed: screen turned off mid-shake 15.5s after the motion wake).
     * While the device is actually being moved (delta past the near threshold),
     * hold FLAG_KEEP_SCREEN_ON and re-arm the clear timer on every sample. */
    private fun holdScreenWhileInHand() {
        if (!screenOn) return
        val now = System.currentTimeMillis()
        if (now - lastHoldScreenMs < HOLD_SCREEN_INTERVAL_MS) return
        lastHoldScreenMs = now
        runCatching {
            val dv = window.decorView
            dv.keepScreenOn = true
            keyHandler.removeCallbacks(keepScreenOnClear)
            keyHandler.postDelayed(keepScreenOnClear, KEEP_SCREEN_HOLD_MS)
        }.onFailure { Log.i(MOTION_TAG, "set keepScreenOn failed", it) }
    }

    private fun trackAmbientWindow(mag: Float, now: Long) {
        if (ambientWindowStart == 0L) ambientWindowStart = now
        ambientSamples++
        if (mag < ambientMin) ambientMin = mag
        if (mag > ambientMax) ambientMax = mag
        ambientSum += mag
        if (now - ambientWindowStart >= AMBIENT_WINDOW_MS) {
            val rate = "%.1f".format(ambientSamples * 1000f / (now - ambientWindowStart))
            val summary =
                "ambient ${AMBIENT_WINDOW_MS}ms: n=$ambientSamples rate=$rate/s " +
                    "min=${f2(ambientMin)} max=${f2(ambientMax)} " +
                    "mean=${f2(ambientSum / ambientSamples)} " +
                    "maxLin=${f2(ambientMaxLin)} over=$ambientOverThreshold"
            // 1.6.8: once a minute while nothing moves (it was every 5 s, a third of a log).
            ambientQuietWindows++
            if (ambientOverThreshold > 0 || ambientQuietWindows >= AMBIENT_LOG_EVERY) {
                Log.i(MOTION_TAG, summary)
                ambientQuietWindows = 0
            }
            ambientSamples = 0
            ambientMin = Float.MAX_VALUE
            ambientMax = 0f
            ambientSum = 0f
            ambientMaxLin = 0f
            ambientOverThreshold = 0
            ambientWindowStart = now
        }
    }

    /** Live screen-on/off state, fed to Compose (see [composeContent]) so
     * cards that do continuous background work while composed — e.g.
     * CameraCard's live MJPEG stream / snapshot polling — can pause it while
     * the screen is off instead of quietly burning CPU + radio all night on
     * whatever page was showing when the screen last timed out. This is a
     * HOME launcher activity, so the Activity itself is never stopped just
     * because the screen turns off (that's the whole point of motion-wake),
     * meaning Compose keeps recomposing/running LaunchedEffects unless
     * something explicit like this tells cards to stand down. */
    private var screenOn by mutableStateOf(true)
    private var screenOnSinceMs = 0L
    private var screenOffSinceMs = 0L
    private val screenStateReceiver =
        object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                val now = System.currentTimeMillis()
                when (intent?.action) {
                    Intent.ACTION_SCREEN_OFF -> {
                        screenOn = false
                        screenOffSinceMs = now
                        lastScreenOffMs = now
                        warmupDrops = 0
                        val onFor = if (screenOnSinceMs > 0) now - screenOnSinceMs else -1L
                        val timeoutMs =
                            runCatching {
                                Settings.System.getString(
                                    contentResolver,
                                    Settings.System.SCREEN_OFF_TIMEOUT
                                )?.toLongOrNull()
                            }.getOrNull()
                        Log.i(SCREEN_TAG, "SCREEN_OFF — was on for ${onFor}ms, system timeout=${timeoutMs}ms")
                        standby.onScreenOff()
                    }
                    Intent.ACTION_SCREEN_ON -> markScreenOn("SCREEN_ON")
                }
            }
        }

    /** See ChargeDockMonitor.kt for what this actually does — kept as a
     * single delegate here rather than inline so this class doesn't
     * accumulate yet another self-contained feature's receiver/state/timer
     * on top of everything else already here. */
    private val chargeDockMonitor = ChargeDockMonitor(this)

    /** Any touch/key event anywhere in the Activity, regardless of which
     * view (or Compose node) actually consumed it. */
    override fun onUserInteraction() {
        super.onUserInteraction()
        chargeDockMonitor.onUserInteraction()
    }

    private lateinit var client: HaClient

    /** Owns one HarmonyHubClient per configured Harmony hub. */
    private lateinit var harmonyRegistry: HarmonyHubRegistry
    private lateinit var extenderRegistry: ExtenderRegistry

    private lateinit var appleTvRegistry: AppleTvRegistry // Apple TV, direct — no Home Assistant
    private lateinit var androidTvRegistry: AndroidTvRegistry // Android TV, direct (1.3.6)
    private lateinit var zidooRegistry: ZidooRegistry // Zidoo players, direct (1.4.6)
    private lateinit var lgTvRegistry: LgTvRegistry // LG TVs, direct (1.5.2)
    private lateinit var skyRegistry: SkyRegistry // Sky boxes, direct (1.5.3)
    private var tmdbRegistry: TmdbRegistry? = null // TMDB, when a token is set (1.6.0)
    private var epgRegistry: EpgRegistry? = null // the TV guide, when a source is set (1.6.0)
    private lateinit var samsungRegistry: SamsungRegistry // Samsung TVs, direct (1.5.3)
    private lateinit var denonRegistry: DenonRegistry // Denon / Marantz receivers, direct (1.5.4)
    private lateinit var hueRegistry: HueRegistry // Philips Hue bridges, direct (1.6.1)
    private lateinit var spotifyRegistry: SpotifyRegistry // Spotify accounts, direct (1.6.2)
    private lateinit var playniteRegistry: PlayniteRegistry // PCs running Playnite, direct (1.6.3)
    private lateinit var sonosRegistry: SonosRegistry // Sonos speakers, direct (1.6.3)
    private lateinit var castRegistry: CastRegistry // Google Cast devices, direct (1.6.5)
    private lateinit var jellyfinRegistry: JellyfinRegistry // Jellyfin client apps, direct (1.6.7)
    private lateinit var epsonRegistry: EpsonRegistry // Epson projectors, direct
    private lateinit var musicCastRegistry: MusicCastRegistry // Yamaha MusicCast devices, direct (1.6.6)
    private lateinit var plexPlayerWatch: PlexPlayerWatch // Plex players played on without HA, followed (1.6.5)

    /** Local IR blaster — used by hotkeys with irDevice+irCommand (see
     * runHotkey()) and shared with the composed-Activity switch executor in
     * Dashboard.kt's own Compose-scoped instance; this one is MainActivity's
     * own since hotkey dispatch happens outside Compose. Null on hardware
     * with no IR blaster. */
    private val irManager: ConsumerIrManager? by lazy {
        getSystemService(Context.CONSUMER_IR_SERVICE) as? ConsumerIrManager
    }

    private lateinit var configServer: ConfigServer
    private lateinit var configServerSupervisor: ConfigServerSupervisor

    /**
     * Off by default: this is a battery-powered handheld remote that spends
     * most of its time idle/screen-off, and WIFI_MODE_FULL_HIGH_PERF disables
     * the Wi-Fi radio's own power-save the whole time it's held — a real,
     * continuous battery cost, not a one-off. When on, it fixes Home
     * Assistant intermittently failing to reach this device while the
     * screen's off (ConfigServer's listener itself never stops — see
     * screenOn above — the radio going into power-save was the actual
     * culprit). Worth it if you rely on the astrion.set_page/start_activity
     * services or the push-webhook feature; not worth it if you don't call
     * either from Home Assistant while the screen would otherwise be off.
     * Persisted, toggled live via setWifiKeepAwake() — see
     * WifiKeepAwakeRow in SettingsMenu.kt.
     */
    private var wifiKeepAwakeEnabled by mutableStateOf(false)
    private var wifiLock: WifiManager.WifiLock? = null

    /** Latest [ActivityRuntime] handed up from Dashboard.kt's own
     * `remember(config) { ActivityRuntime(config) }` (see its
     * onActivityRuntimeReady doc) — ConfigServer reads this lazily via a
     * lambda so it always sees the current instance, including across a
     * dashboard.json reload. Null only for the brief window before the
     * first composition runs. */
    // State, so the dock clock (ScreenOverlays) recomposes once the dashboard hands it over.
    private var activityRuntime by mutableStateOf<ActivityRuntime?>(null)

    /** Live start/stop-activity functions handed up from Dashboard.kt the
     * same way — they close over Compose-scoped state (activitiesById,
     * harmonyRegistry, client) that MainActivity itself doesn't have direct
     * access to. */
    private var startActivityFn: ((String) -> Unit)? = null
    private var stopActivityFn: ((String) -> Unit)? = null
    private val keyRouter = HardwareKeyRouter()
    private var dashboard by mutableStateOf(DashboardLoader.Result(DashboardConfig.default, null))
    private var navTarget by mutableStateOf<Int?>(null)

    /** What asked for the next page change, for the log (1.6.0). */
    private var pendingNavWhy: String? = null

    /** Jumps to page [idx] (see [navTarget]), [why] logged with the change. */
    private fun navTo(idx: Int, why: String) {
        pendingNavWhy = why
        navTarget = idx
    }
    private var popupTarget by mutableStateOf<String?>(null)
    private var overlayTarget by mutableStateOf<String?>(null)

    /** See DashboardNavigation.volumeHotkeyTrigger — set fresh (never
     * cleared back to null) every time a VOLUME_UP/VOLUME_DOWN/MUTE hotkey
     * fires against a real HA entity, in runHotkey() below. */
    private var volumeHotkeyTrigger by mutableStateOf<VolumeHotkeyTrigger?>(null)

    /** See DashboardNavigation.volumeEntityId: set by [bindHotkeys]. */
    private var volumeEntityId by mutableStateOf<String?>(null)

    /** Set when a CENTER/Enter press was swallowed because the focus
     * outline was hidden (see [shouldSwallowHiddenFocusActivation]), so the
     * matching key-up is swallowed too. */
    private var swallowActivationUp = false

    /** Which page is currently visible — used to know which page-scoped
     * hotkeys should currently be layered on top of the global ones. */
    private var currentPageIndex = 0

    private val prefs by lazy { getSharedPreferences("astrion_settings", MODE_PRIVATE) }

    /**
     * Android 12 and later (the HA100 Pro, 1.6.4): asked once to leave the remote out of battery
     * optimisation, so Doze doesn't cut its connections while the screen is off (Sanytron's
     * advice). The HA100 (Android 8.1) is left as it is.
     */
    @android.annotation.SuppressLint("BatteryLife")
    private fun askBatteryExemption() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || prefs.getBoolean(BATTERY_ASKED, false)) return
        val pm = getSystemService(POWER_SERVICE) as? PowerManager ?: return
        if (pm.isIgnoringBatteryOptimizations(packageName)) return
        prefs.edit().putBoolean(BATTERY_ASKED, true).apply()
        runCatching {
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
        }.onFailure { Log.w("MainActivity", "battery optimisation exemption not asked", it) }
    }

    /** Backing state for the settings page's "Wake on movement" switch —
     * persisted, and toggled live via setWakeOnMotion() without a restart. */
    private var wakeOnMotionEnabled by mutableStateOf(true)

    /** Backing state for the settings page's "Local config server" switch —
     * persisted, and toggled live via setConfigServerEnabled() without a
     * restart. Defaults to true so a fresh install can still be configured;
     * meant to be turned off once setup is done, closing the unauthenticated
     * :8080 admin surface. */
    private var configServerEnabled by mutableStateOf(true)

    /** Backing state for the settings page's "Tap feedback" switch —
     * persisted, and toggled live via setTapFeedbackEnabled() without a
     * restart. Defaults to true so the remote gives the same little "tap"
     * notice its own Android UI menus do when you touch a scene, button,
     * dot, etc. Plays the system touch sound (AudioManager.FX_KEY_CLICK). */
    private var tapFeedbackEnabled by mutableStateOf(true)

    /** Standby policy (quiet HA, motion-wake window, screen timeout, network-aware reconnect) —
     * see StandbyController.kt; driven by dashboard.json's `power` block. */
    private val standby: StandbyController by lazy {
        StandbyController(
            activity = this,
            client = { if (::client.isInitialized) client else null },
            isDocked = { chargeDockMonitor.state.isDocked },
            motion =
            StandbyController.MotionHooks(
                enabled = { wakeOnMotionEnabled },
                register = ::registerMotionListener,
                unregister = ::unregisterMotionListener
            ),
            onQuiet = { quiet ->
                if (::androidTvRegistry.isInitialized) androidTvRegistry.setQuiet(quiet)
                if (::appleTvRegistry.isInitialized) appleTvRegistry.setQuiet(quiet)
                if (::zidooRegistry.isInitialized) zidooRegistry.setQuiet(quiet)
                if (::lgTvRegistry.isInitialized) lgTvRegistry.setQuiet(quiet)
                if (::skyRegistry.isInitialized) skyRegistry.setQuiet(quiet)
                if (::samsungRegistry.isInitialized) samsungRegistry.setQuiet(quiet)
                if (::denonRegistry.isInitialized) denonRegistry.setQuiet(quiet)
                if (::hueRegistry.isInitialized) hueRegistry.setQuiet(quiet)
                if (::spotifyRegistry.isInitialized) spotifyRegistry.setQuiet(quiet)
                if (::playniteRegistry.isInitialized) playniteRegistry.setQuiet(quiet)
                if (::sonosRegistry.isInitialized) sonosRegistry.setQuiet(quiet)
                if (::castRegistry.isInitialized) castRegistry.setQuiet(quiet)
                if (::plexPlayerWatch.isInitialized) plexPlayerWatch.setQuiet(quiet)
                if (::musicCastRegistry.isInitialized) musicCastRegistry.setQuiet(quiet)
                if (::jellyfinRegistry.isInitialized) jellyfinRegistry.setQuiet(quiet)
                if (::epsonRegistry.isInitialized) epsonRegistry.setQuiet(quiet)
            }
        )
    }

    /** This remote's friendly name (RemoteIdentity), shown in Settings › About. */
    private var remoteName by mutableStateOf("")

    /** Pushes the battery level to Home Assistant through the webhook — see BatteryReporter.kt. */
    private val batteryReporter by lazy { BatteryReporter(this) { if (::client.isInitialized) client else null } }

    /** Built-in weather (1.3.2): `weather.astrion`, fetched only while the screen is on. */
    private val localWeather by lazy { LocalWeather(client = { if (::client.isInitialized) client else null }, screenOn = { screenOn }) }

    private val storagePermission =
        registerForActivityResult(
            ActivityResultContracts.RequestMultiplePermissions()
        ) { reloadDashboard() }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(AppLanguage.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Log.i("MainActivity", "onCreate — activity instance ${this.hashCode()}")
        DialogKeys.forward = ::dispatchHotkeyFromDialog
        // Only a key takes the window out of touch mode (a touch puts it back in): see noteKey().
        window.decorView.viewTreeObserver.addOnTouchModeChangeListener { inTouchMode ->
            if (!inTouchMode) {
                leftTouchModeByKey = true
                // That key may hand focus to a button before any handler sees it (1.4.8): on a
                // page with arrow-key movement turned off, no outline for it, not even until release.
                if (dashboard.config.pages.getOrNull(currentPageIndex)?.focusNavigation == false) FocusHighlight.visible = false
            }
        }

        // Enable full-screen immersive sticky mode for dedicated wall/remote tablet mode
        @Suppress("DEPRECATION")
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            )

        // Only for the shared /sdcard/astrion (Android 10 and earlier): later, the app's own folder needs none.
        if (AstrionStorage.isShared() &&
            checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        ) {
            storagePermission.launch(
                arrayOf(
                    Manifest.permission.READ_EXTERNAL_STORAGE,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE
                )
            )
        }

        askBatteryExemption()

        wakeOnMotionEnabled = prefs.getBoolean("wake_on_motion_enabled", true)
        setupMotionWake()
        registerReceiver(
            screenStateReceiver,
            IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
            }
        )
        val pmInteractive = (getSystemService(POWER_SERVICE) as? PowerManager)?.isInteractive
        if (pmInteractive == true) {
            screenOnSinceMs = System.currentTimeMillis()
        } else {
            val nowMs = System.currentTimeMillis()
            screenOffSinceMs = nowMs
            lastScreenOffMs = nowMs
        }
        Log.i(SCREEN_TAG, "onCreate — initial screenOn=$screenOn pm.isInteractive=$pmInteractive")

        chargeDockMonitor.start()
        lifecycleScope.launch {
            FindMyRemote.ringing.collect { ringing -> if (ringing) wakeForRing() }
        }

        initClientsAndServer()
        configServerSupervisor =
            ConfigServerSupervisor(
                scope = lifecycleScope,
                serverProvider = { configServer },
                isEnabled = { configServerEnabled && !isDestroyed }
            )
        configServerEnabled = prefs.getBoolean("config_server_enabled", true)
        tapFeedbackEnabled = prefs.getBoolean("tap_feedback_enabled", true)
        migrateDockModePref()
        remoteName = RemoteIdentity.name(this)
        batteryReporter.start()
        standby.start()
        applyPowerConfig()
        localWeather.start(lifecycleScope)
        chargeDockMonitor.sunIsDown = { client.entities.value["sun.sun"]?.state?.let { it == "below_horizon" } }
        wifiKeepAwakeEnabled = prefs.getBoolean("wifi_keep_awake_enabled", false)
        if (wifiKeepAwakeEnabled) acquireWifiLock()
        if (configServerEnabled) configServerSupervisor.start()
        lifecycleScope.launch { harmonyRegistry.connectAll() }

        currentPageIndex = dashboard.config.startPage
        rebindHotkeysForCurrentPage()
        client.connect()

        composeContent()
    }

    /** Creates (or re-creates) the HA client, Harmony registry, and ConfigServer
     *  from current RemoteSettings. Called once from onCreate and again whenever
     *  connection settings are saved — avoids Activity.recreate(), which is
     *  unreliable on Android 8.1 HOME launcher activities. */
    private fun initClientsAndServer() {
        client = HaClient(baseUrl = RemoteSettings.haUrl(this), token = RemoteSettings.haToken(this))
        client.remoteIdentity = { RemoteIdentity.json(this) }
        client.setEntityFilter(dashboard.config.haEntities)
        harmonyRegistry =
            HarmonyHubRegistry(
                hubs = RemoteSettings.harmonyHubs(this),
                onError = { hubName, msg -> Log.e("HarmonyHubClient", "[$hubName] $msg") },
                onHubIdDiscovered = { updatedHubs -> RemoteSettings.saveHarmonyHubs(this, updatedHubs) }
            )
        extenderRegistry =
            ExtenderRegistry(
                extenders = RemoteSettings.extenders(this),
                onError = { extName, msg -> Log.e("ExtenderClient", "[$extName] $msg") }
            )
        configServer =
            ConfigServer(
                context = this,
                harmonyRegistry = harmonyRegistry,
                haClient = client,
                onConnectionSaved = { runOnUiThread { reconnectWithNewSettings() } },
                onDashboardUpdated = { runOnUiThread { reloadDashboard() } },
                getPageNames = { dashboard.config.pages.map { it.name } },
                getCurrentPageIndex = { currentPageIndex },
                // Reuses the exact mechanism hardware shortcut buttons already use
                // (see runHotkey's `hk.page` branch): set navTarget, Dashboard's
                // LaunchedEffect(navTarget) does the scrollToPage + clears it.
                onSetPage = { index -> runOnUiThread { navTo(index, "web page / API") } },
                getActivityRuntime = { activityRuntime },
                onStartActivity = { id -> runOnUiThread { startActivityFn?.invoke(id) } },
                onStopActivity = { room -> runOnUiThread { stopActivityFn?.invoke(room) } }
            )
        // Info level (1.3.9), like Android TV: the HA100 keeps no debug lines, so its Apple TV
        // connection events (connected, lost, command refused) never reached a saved log.
        appleTvRegistry = installAppleTv(this, client, configServer, log = { Log.i("AppleTv", it) })
        // After the Apple TV one: it chains to its service handler.
        androidTvRegistry = installAndroidTv(this, client, configServer, log = { Log.i("AndroidTv", it) })
        // After the Android TV one, chained the same way.
        zidooRegistry = installZidoo(this, client, log = { Log.i("Zidoo", it) })
        // After the Zidoo one, chained the same way (1.5.2).
        lgTvRegistry = installLgTv(this, client, log = { Log.i("LgTv", it) })
        configServer.lgTvRegistry = lgTvRegistry
        // After the LG one, chained the same way (1.5.3).
        skyRegistry = installSky(this, client, log = { Log.i("Sky", it) })
        configServer.skyRegistry = skyRegistry
        // After the Sky one, chained the same way (1.5.3).
        samsungRegistry = installSamsung(this, client, log = { Log.i("Samsung", it) })
        configServer.samsungRegistry = samsungRegistry
        // After the Samsung one, chained the same way (1.5.4).
        denonRegistry = installDenon(this, client, log = { Log.i("Denon", it) })
        configServer.denonRegistry = denonRegistry
        // After the Denon one, chained the same way (1.6.1).
        hueRegistry = installHue(this, client, log = { Log.i("Hue", it) })
        configServer.hueRegistry = hueRegistry
        // After Hue, chained the same way (1.6.2).
        spotifyRegistry = installSpotify(this, client, log = { Log.i("Spotify", it) })
        configServer.spotifyRegistry = spotifyRegistry
        // After the Spotify one, chained the same way (1.6.3).
        playniteRegistry = installPlaynite(this, client, log = { Log.i("Playnite", it) })
        configServer.playniteRegistry = playniteRegistry
        // After the Playnite one, chained the same way (1.6.3).
        sonosRegistry = installSonos(this, client, log = { Log.i("Sonos", it) })
        // Google Cast devices (1.6.5), chained after Sonos.
        castRegistry = installCast(this, client, log = { Log.i("Cast", it) })
        // The Plex players played on without Home Assistant (1.6.5), chained after Cast.
        plexPlayerWatch = installPlexPlayerWatch(this, client, log = { Log.i("PlexPlayer", it) })
        // Yamaha MusicCast devices (1.6.6), chained after the Plex player follow.
        musicCastRegistry = installMusicCast(this, client, log = { Log.i("MusicCast", it) })
        // Jellyfin client apps (1.6.7), chained after MusicCast.
        jellyfinRegistry = installJellyfin(this, client, log = { Log.i("Jellyfin", it) })
        // Epson is installed last so its service handler chains through every other registry.
        epsonRegistry = installEpson(this, client, log = { Log.i("EpsonRegistry", it) })
        localWeather.attach(client)
        // What media players play (1.6.0), from the Plex server and/or TMDB, for every card;
        // started again when their settings change.
        // The TV guide (1.6.0) first: what's playing live gets its synopsis from it.
        epgRegistry = installEpg(this, client, log = { Log.i("Epg", it) })
        configServer.epgRegistry = epgRegistry
        tmdbRegistry = installMediaInfo()
        configServer.onTmdbChanged = {
            runOnUiThread {
                tmdbRegistry?.stop()
                tmdbRegistry = installMediaInfo()
            }
        }
        configServer.onEpgChanged = {
            runOnUiThread {
                epgRegistry?.stop()
                epgRegistry = installEpg(this, client, log = { Log.i("Epg", it) })
                configServer.epgRegistry = epgRegistry
                tmdbRegistry?.stop()
                tmdbRegistry = installMediaInfo()
            }
        }
        configServer.onRemoteRenamed = { runOnUiThread { remoteName = RemoteIdentity.name(this) } }
        // A full backup was just restored (1.3.9): restart on it, once the web page got its answer.
        configServer.onBackupRestored = { Handler(Looper.getMainLooper()).postDelayed({ AppLanguage.restart(this) }, RESTORE_RESTART_MS) }
        // The web page's screenshots (1.5.4): this activity's window, on the server's thread.
        configServer.onScreenshot = { ScreenCapture.png(this) }
    }

    /** What's playing (1.6.0): Plex, the TV guide, TMDB, as set on the web page. */
    private fun installMediaInfo(): TmdbRegistry? {
        val guide = epgRegistry?.let { g -> { title: String, also: String? -> g.infoFor(title, also) } }
        return installTmdb(this, client, log = { Log.i("Tmdb", it) }, epg = guide)
    }

    /** Called when the user saves new HA/Harmony connection settings via the
     *  web configurator. Disconnects the old clients, re-creates them with the
     *  updated settings, restarts the ConfigServer, and re-composes the UI —
     *  all within the same Activity instance, no recreate() needed. */
    private fun reconnectWithNewSettings() {
        Log.i("MainActivity", "reconnectWithNewSettings")
        configServerSupervisor.stop()
        client.disconnect()
        harmonyRegistry.disconnectAll()
        tmdbRegistry?.stop()
        epgRegistry?.stop()
        epsonRegistry.stop()
        jellyfinRegistry.stop()
        musicCastRegistry.stop()
        plexPlayerWatch.stop()
        castRegistry.stop()
        sonosRegistry.stop()
        playniteRegistry.stop()
        spotifyRegistry.stop()
        hueRegistry.stop()
        denonRegistry.stop()
        samsungRegistry.stop()
        skyRegistry.stop()
        lgTvRegistry.stop()
        zidooRegistry.stop()
        androidTvRegistry.stop()
        appleTvRegistry.stop()

        initClientsAndServer()
        standby.onClientReplaced()
        batteryReporter.resend() // the webhook id may have changed
        if (configServerEnabled) configServerSupervisor.start()
        client.connect()
        lifecycleScope.launch { harmonyRegistry.connectAll() }

        composeContent()
    }

    /**
     * Docked or not, [Dashboard] stays composed — earlier versions replaced
     * it outright with [ChargingScreen] via `return@setContent`, which also
     * tore down everything that only exists *inside* Dashboard's own
     * composition: the `LaunchedEffect(navTarget)` that actually acts on
     * page-navigation requests (from hardware hotkeys as well as
     * ConfigServer's `/set-page`), and the Activity start/stop callbacks
     * `onActivityRuntimeReady`/`onStartActivityReady`/`onStopActivityReady`
     * wire up. So while docked, HA's page `select` and Activity control
     * would flip back after ~5s: MainActivity updated `navTarget`/called the
     * runnable, but nothing was composed to consume either one. Overlaying
     * [ChargingScreen] in a [Box] instead keeps the exact same visual result
     * (it fills the screen) while leaving page nav, Activities, and webhooks
     * live in the background. Heavy cards (camera/vacuum/...) still pause
     * while docked via `screenOn = screenOn && !isDocked` below, same as
     * they already do whenever the physical screen is off.
     */
    private fun composeContent() {
        setContent {
            val entities = client.entities.collectAsLiveEntityMap()
            val connection = client.connection.collectAsState()
            val isDocked = chargeDockMonitor.state.isDocked
            val ringing by FindMyRemote.ringing.collectAsState()
            val dock = dashboard.config.dock
            SideEffect { chargeDockMonitor.dockConfig = dock }
            val dockOverlay = dockOverlayFor(isDocked, dock)
            Box {
                // 1.6.0: a directional hotkey no longer clears Compose's focus. Android handed it
                // straight back and Compose gave it to the first focusable tile it found, on the
                // page next door when that one was still composed: the pager followed it and the
                // remote jumped to its first page on an arrow sent to the Apple TV. The outline is
                // hidden instead (FocusHighlight, maybeClearFocusForDirectionalHotkey), which is
                // what kept it from showing anyway.
                Dashboard(
                    connection = DashboardConnection(client = client, entities = entities, connectionState = connection),
                    registries = DashboardRegistries(harmonyRegistry = harmonyRegistry, extenderRegistry = extenderRegistry),
                    config = dashboard.config,
                    navigation =
                    DashboardNavigation(
                        navTarget = navTarget,
                        onNavHandled = { navTarget = null },
                        overlayTarget = overlayTarget,
                        onOverlayHandled = { overlayTarget = null },
                        popupTarget = popupTarget,
                        onPopupHandled = { popupTarget = null },
                        onPageChanged = { pageIndex ->
                            // 1.6.0: every page change in the log, with what asked for it when known
                            // (else a swipe, a dot or a card's tile).
                            val name = dashboard.config.pages.getOrNull(pageIndex)?.name
                            Log.i("MainActivity", "page → $name (#$pageIndex) — ${pendingNavWhy ?: "swipe, dot or card"}")
                            pendingNavWhy = null
                            currentPageIndex = pageIndex
                            rebindHotkeysForCurrentPage()
                        },
                        volumeHotkeyTrigger = volumeHotkeyTrigger,
                        volumeEntityId = volumeEntityId
                    ),
                    uiState =
                    DashboardUiState(
                        configNotice = dashboard.notice,
                        deviceSettings =
                        DeviceSettingsState(
                            wakeOnMotionEnabled = wakeOnMotionEnabled,
                            setWakeOnMotionEnabled = { enabled -> setWakeOnMotion(enabled) },
                            wifiKeepAwakeEnabled = wifiKeepAwakeEnabled,
                            setWifiKeepAwakeEnabled = { enabled -> setWifiKeepAwake(enabled) },
                            configServerEnabled = configServerEnabled,
                            setConfigServerEnabled = { enabled -> updateConfigServerEnabled(enabled) },
                            tapFeedbackEnabled = tapFeedbackEnabled,
                            setTapFeedbackEnabled = { enabled -> setTapFeedback(enabled) },
                            dockMode = dashboard.config.dock.mode,
                            setDockMode = { mode -> setDockMode(mode) },
                            screenTimeoutSeconds = dashboard.config.power.screenTimeoutSeconds,
                            setScreenTimeout = { seconds -> setScreenTimeout(seconds) },
                            appLanguage = AppLanguage.get(this@MainActivity),
                            setAppLanguage = { tag -> setAppLanguage(tag) },
                            reloadDashboard = { reloadFromSettings() },
                            restartApp = { restartKeepingLog() },
                            testRing = { testRing() },
                            remoteId = RemoteIdentity.id(this@MainActivity),
                            remoteName = remoteName,
                            setRemoteName = { name ->
                                RemoteIdentity.setName(this@MainActivity, name)
                                remoteName = RemoteIdentity.name(this@MainActivity)
                            }
                        ),
                        // Heavy cards (camera/vacuum/...) pause while a dock screen covers them.
                        screenOn = screenOn && dockOverlay == null
                    ),
                    activityCallbacks =
                    DashboardActivityCallbacks(
                        onActivityRuntimeReady = { activityRuntime = it },
                        onStartActivityReady = { fn -> startActivityFn = fn },
                        onStopActivityReady = { fn -> stopActivityFn = fn }
                    )
                )
                ScreenOverlays(dockOverlay, dock, entities, ringing)
            }
        }
    }

    /** Which dock screen covers the dashboard right now, or null for none — see [DockConfig]. */
    private fun dockOverlayFor(isDocked: Boolean, dock: DockConfig): String? = when {
        !isDocked -> null
        dock.mode == DockConfig.MODE_CHARGING -> DockConfig.MODE_CHARGING
        dock.mode == DockConfig.MODE_CLOCK && chargeDockMonitor.dimmed -> DockConfig.MODE_CLOCK
        else -> null
    }

    /** The active Activity's `nowPlayingEntity` for the dock clock — live, follows Activity changes. */
    @Composable
    private fun rememberActivityPlayer(room: String?): String? {
        val runtime = activityRuntime
        val activeByRoom by (runtime?.activeByRoom ?: noActiveActivities).collectAsState()
        return runtime?.nowPlayingEntity(room, activeByRoom)
    }

    /** The full-screen layers drawn over the dashboard: the dock screen, then "Find my remote". */
    @Composable
    private fun ScreenOverlays(dockOverlay: String?, dock: DockConfig, entities: EntityMap, ringing: Boolean) {
        val theme = remember(dashboard.config.theme) { dashboard.config.theme.toColors() }
        when (dockOverlay) {
            DockConfig.MODE_CHARGING -> ProvideTheme(theme) { ChargingScreen(dimmed = chargeDockMonitor.dimmed) }
            DockConfig.MODE_CLOCK ->
                DockClockScreen(
                    config = dock,
                    entities = entities,
                    client = client,
                    isNight = chargeDockMonitor::isNight,
                    onTouch = { chargeDockMonitor.onUserInteraction() },
                    activityPlayer = rememberActivityPlayer(dock.room)
                )
        }
        if (ringing) ProvideTheme(theme) { RingFoundOverlay(onStop = { FindMyRemote.stop() }) }
    }

    /**
     * Jump to the current page's [PageConfig.parent], if any — the same
     * navTarget mechanism `runHotkey`'s own page-navigation branch uses.
     * Returns false (no-op) on a root page, or if the parent name doesn't
     * resolve to an actual page.
     */
    private fun goToParent(): Boolean {
        val parentName =
            dashboard.config.pages
                .getOrNull(currentPageIndex)
                ?.parent ?: return false
        val idx = dashboard.config.pages.indexOfFirst { it.name.equals(parentName, ignoreCase = true) }
        if (idx < 0) return false
        navTo(idx, "parent of the page")
        return true
    }

    /**
     * Safety net for the default case only. The configurable parent-jump
     * itself is bound as a regular fallback handler in `keyRouter` by
     * `rebindHotkeysForCurrentPage()`, for whichever key [PageConfig.parentKey]
     * names — that's what fires for a custom (non-BACK) key, via
     * `dispatchKeyEvent`. This override exists only to preserve the exact
     * original behavior when `parentKey` is left at its default ("BACK"):
     * if it were set to something else, the hardware BACK button goes back
     * to doing nothing here, same as a page with no parent at all — it's
     * simply no longer this page's configured "leave" button. Either way,
     * BACK is never allowed to dismiss the launcher itself (kiosk mode).
     */
    @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
    @SuppressLint("MissingSuperCall") // intentional: BACK is fully intercepted on root pages
    // to keep this a kiosk-mode launcher — see class doc above.
    override fun onBackPressed() {
        val page = dashboard.config.pages.getOrNull(currentPageIndex) ?: return
        if (page.parent != null && page.parentKey.equals("BACK", ignoreCase = true)) {
            goToParent()
        }
    }

    /**
     * The screen came on: Home Assistant live again, motion sensor, Apple TV check… Android's
     * SCREEN_ON broadcast can come seconds late after a long sleep (3.8 s seen on an HA100), so
     * [onResume] calls this too when the screen is already on (1.4.0); the later one does nothing.
     */
    private fun markScreenOn(source: String) {
        val now = System.currentTimeMillis()
        if (screenOn) {
            if (screenOnSinceMs > 0) Log.i(SCREEN_TAG, "$source — already handled ${now - screenOnSinceMs}ms ago")
            return
        }
        screenOn = true
        screenOnSinceMs = now
        val offFor = if (screenOffSinceMs > 0) now - screenOffSinceMs else -1L
        Log.i(SCREEN_TAG, "$source — screen on, was off for ${offFor}ms")
        standby.onScreenOn()
        // A long sleep can leave the Apple TV link dead while it looks open (1.3.9).
        if (offFor >= LONG_SLEEP_MS && ::appleTvRegistry.isInitialized) appleTvRegistry.onWake()
    }

    override fun onResume() {
        super.onResume()
        Log.i("MainActivity", "onResume — instance ${this.hashCode()} screenOn=$screenOn")
        if (!screenOn && (getSystemService(POWER_SERVICE) as? PowerManager)?.isInteractive == true) markScreenOn("onResume")
        reloadDashboard()
    }

    override fun onPause() {
        super.onPause()
        Log.i("MainActivity", "onPause — instance ${this.hashCode()} screenOn=$screenOn")
    }

    override fun onStop() {
        super.onStop()
        Log.i("MainActivity", "onStop — instance ${this.hashCode()} screenOn=$screenOn")
    }

    private fun reloadDashboard() {
        Log.i("MainActivity", "dashboard reloaded")
        val result = DashboardLoader.load()
        dashboard = result
        currentPageIndex = currentPageIndex.coerceIn(0, result.config.pages.size - 1)
        rebindHotkeysForCurrentPage()
        applyPowerConfig()
    }

    /** Hands dashboard.json's `power` block to the standby policy and the dock detector,
     * its `weather` block to the built-in weather, and the entities it uses to Home Assistant. */
    private fun applyPowerConfig() {
        localWeather.config = dashboard.config.weather
        client.setEntityFilter(dashboard.config.haEntities)
        val power = dashboard.config.power
        standby.config = power
        chargeDockMonitor.dockDebounceMs = TimeUnit.SECONDS.toMillis(power.dockDebounceSeconds.toLong())
    }

    /** Merge the global hotkeys with the current page's own hotkeys — a
     * page-scoped binding for a given key wins over the global one for that
     * same key while that page is visible; keys the page doesn't touch keep
     * their global behavior (e.g. volume always targets the soundbar). Then,
     * if the page has a [PageConfig.parent], layer in the parent-navigation
     * fallback on [PageConfig.parentKey] — but only if that key isn't
     * already claimed by one of the hotkeys just bound above, so an AV page
     * that binds its own hotkey on the same key (e.g. a custom HOME action)
     * is never overridden by the fallback. */
    private fun rebindHotkeysForCurrentPage() {
        val page = dashboard.config.pages.getOrNull(currentPageIndex)
        val mergedShort = mergeHotkeys(dashboard.config.hotkeys, page?.hotkeys.orEmpty())
        val mergedLong = mergeHotkeys(dashboard.config.longHotkeys, page?.longHotkeys.orEmpty())
        bindHotkeys(mergedShort, mergedLong)
        bindSettingsFallback()

        if (page?.parent != null) {
            val key = HardwareKey.fromName(page.parentKey)
            if (key != null && !keyRouter.isShortBound(key)) {
                keyRouter.on(key) { goToParent() }
            }
        }
    }

    /** Settings must always be reachable from the remote itself (1.2.9): when
     * no hotkey anywhere in the dashboard opens it — global or page, short or
     * long — a long press on MAIN does, unless MAIN's long press is already
     * taken. Swiping down from the top opens Activities, not Settings, so a
     * dashboard without such a hotkey used to lock the user out of Settings. */
    private fun bindSettingsFallback() {
        val cfg = dashboard.config
        val all =
            cfg.hotkeys + cfg.longHotkeys +
                cfg.pages.flatMap { it.hotkeys + it.longHotkeys }
        if (all.any { it.openOverlay.equals("settings", ignoreCase = true) }) return
        if (keyRouter.isLongBound(HardwareKey.MAIN)) return
        keyRouter.onLong(HardwareKey.MAIN) { openOverlayHotkey("settings") }
    }

    private fun mergeHotkeys(global: List<HotkeyConfig>, pageSpecific: List<HotkeyConfig>): List<HotkeyConfig> {
        val byKey = LinkedHashMap<String, HotkeyConfig>()
        global.forEach { byKey[it.key.uppercase()] = it }
        pageSpecific.forEach { byKey[it.key.uppercase()] = it } // Page overrides global for the same key
        return byKey.values.toList()
    }

    // ---- Hotkeys ------------------------------------------------------------

    private fun bindHotkeys(short: List<HotkeyConfig>, long: List<HotkeyConfig>) {
        keyRouter.clear()
        // The entity MUTE (else VOLUME_UP / DOWN) drives through Home Assistant or a direct device:
        // the volume popup stays up while it's muted (1.5.7).
        val volume = short.filter { it.service != null && it.entityId != null && it.key.uppercase() in VOLUME_POPUP_KEYS }
        volumeEntityId = (volume.firstOrNull { it.key.equals("MUTE", ignoreCase = true) } ?: volume.firstOrNull())?.entityId
        short.forEach { hk ->
            val key = buttonOf(hk) ?: return@forEach
            keyRouter.on(key, repeatIntervalFor(hk)) { runHotkey(hk) }
        }
        long.forEach { hk ->
            val key = buttonOf(hk) ?: return@forEach
            keyRouter.onLong(key) { runHotkey(hk, long = true) }
        }
    }

    /** The button [hk] is on; null (and said in the log, 1.4.9) when this remote has no such button. */
    private fun buttonOf(hk: HotkeyConfig): HardwareKey? = HardwareKey.fromName(hk.key).also {
        if (it == null) Log.w(KEY_TAG, "hotkey on \"${hk.key}\" ignored: this remote has no such button")
    }

    /**
     * Held key: only a command (volume, channel, arrows…) repeats, and at a pace the target keeps
     * up with. Android repeats a held key about 20 times a second; each repeat used to send a
     * command, so a Home Assistant amp kept turning the volume down for seconds after release.
     */
    private fun repeatIntervalFor(hk: HotkeyConfig): Long? = when {
        hk.page != null || hk.openOverlay != null || hk.event != null || hk.harmonyActivity != null -> null
        hk.openCurrentActivityRoom != null || hk.stopActivity != null || hk.activity != null || hk.track -> null
        hk.irDevice != null || hk.harmonyCommand != null -> IR_REPEAT_MS
        hk.service != null -> serviceRepeatMs(hk.service, hk.entityId)
        else -> null
    }

    private fun serviceRepeatMs(service: String, entityId: String?): Long? = when {
        // Opening an app (1.3.6 Android TV hotkeys): once, not again and again while held.
        service == "media_player.select_source" || service == "media_player.play_media" -> null
        // A device paired with Astrion (Android TV, Zidoo 1.4.6, Apple TV 1.4.9) answers directly,
        // as fast as IR: smooth D-pad scrolling.
        service == "remote.send_command" && entityId != null && DIRECT_REMOTE_PREFIXES.any { entityId.startsWith(it) } -> IR_REPEAT_MS
        else -> HA_REPEAT_MS
    }

    /** `hk.openOverlay`'s handling, split out of [runHotkey] purely to keep
     * that function's cyclomatic complexity down — behavior unchanged. */
    private fun openOverlayHotkey(target: String): Boolean {
        if (!target.equals("settings", ignoreCase = true) && !target.equals("activities", ignoreCase = true)) return false
        overlayTarget = target.lowercase()
        return true
    }

    /** `hk.openCurrentActivityRoom`'s handling, split out of [runHotkey]
     * purely to keep that function's cyclomatic complexity down — behavior
     * unchanged. Deliberately does NOT fall through to the rest of a
     * binding's action chain when the room has nothing active: a hotkey
     * configured for this is meant to be a dedicated "back to what's
     * playing" button, not a page-nav/service call in disguise for the
     * idle case. */
    /** The overlay / Activity-room / Off actions of a hotkey, or null when it has none of them —
     * split out of [runHotkey] to keep that function under detekt's complexity threshold. */
    private fun runActivityHotkey(hk: HotkeyConfig, long: Boolean): Boolean? = when {
        hk.event != null -> fireEventHotkey(hk, hk.event, long)
        hk.openOverlay != null -> openOverlayHotkey(hk.openOverlay)
        hk.openCurrentActivityRoom != null -> openCurrentActivityHotkey(hk.openCurrentActivityRoom)
        hk.stopActivity != null -> stopActivityHotkey(hk.stopActivity)
        hk.activity != null -> startActivityHotkey(hk.activity)
        else -> null
    }

    /** `"activity"`: starts that composed Activity, as its scene tile would (devices, then its page). */
    private fun startActivityHotkey(id: String): Boolean {
        val start = startActivityFn ?: return false
        start(id)
        return true
    }

    /**
     * `"event"`: fires `astrion_button` on Home Assistant's bus (needs an admin token) and, when a
     * webhook is configured, pushes `{"type": "button", …}` too — both carry this remote's identity,
     * so automations can tell which remote and which button.
     */
    private fun fireEventHotkey(hk: HotkeyConfig, name: String, long: Boolean): Boolean {
        val page = dashboard.config.pages.getOrNull(currentPageIndex)?.name.orEmpty()
        val data =
            buildJsonObject {
                put("event", name)
                put("key", hk.key.uppercase())
                put("long", long)
                put("page", page)
            }
        client.fireEvent(BUTTON_EVENT, data)
        val webhookId = RemoteSettings.haWebhookId(this)
        if (webhookId.isNotBlank()) client.pushWebhook(webhookId, JsonObject(data + ("type" to JsonPrimitive("button"))))
        return true
    }

    /** `"stopActivity"`: that room's Activity off, or every running one for `"*"`. */
    private fun stopActivityHotkey(room: String): Boolean {
        val stop = stopActivityFn ?: return false
        val rooms =
            if (room.trim() == "*") {
                activityRuntime?.activeByRoom?.value?.filterValues { it != null }?.keys.orEmpty()
            } else {
                setOf(room.trim())
            }
        rooms.forEach(stop)
        return true
    }

    /** `"page"`: jumps to that page, or with `"pageMode": "popup"` opens it as a popup (closing it
     * again if it's already the open one — see Dashboard's HotkeyPopupEffect). */
    private fun openPageHotkey(pageName: String, popup: Boolean): Boolean {
        // 1.6.4: "__next__" / "__prev__", the page beside this one, as a swipe.
        pageStepOf(pageName)?.let { forward ->
            val active = activityRuntime?.activeByRoom?.value?.values?.filterNotNull()?.toSet().orEmpty()
            pageStepTarget(dashboard.config.pages, currentPageIndex, forward, active)?.let { navTo(it, "hotkey page step") }
            return true
        }
        val idx = dashboard.config.pages.indexOfFirst { it.name.equals(pageName, ignoreCase = true) }
        if (idx < 0) return false
        if (popup) popupTarget = dashboard.config.pages[idx].name else navTo(idx, "hotkey page")
        return true
    }

    private fun openCurrentActivityHotkey(room: String): Boolean {
        val pageName = activityRuntime?.activeActivity(room)?.page ?: return false
        val idx = dashboard.config.pages.indexOfFirst { it.name.equals(pageName, ignoreCase = true) }
        if (idx < 0) return false
        navTo(idx, "hotkey: current activity of $room")
        return true
    }

    /**
     * Execute one hotkey, in priority order:
     *  1. Open overlay (settings / active activities)
     *  2. Open current Activity's page for a room
     *  3. Page navigation
     *  4. Harmony Activity by id
     *  5. Direct Harmony hub command (harmonyDevice + harmonyCommand) — no HA involved
     *  6. Local IR command (irDevice + irCommand) — no hub, no HA, fully offline
     *  7. Home Assistant service call
     */
    /** Resolves and routes a hotkey's IR command to wherever `device.target`
     * points — extracted out of [runHotkey] itself, which was pushed over
     * detekt's cyclomatic-complexity/nesting-depth thresholds by this
     * branch when it lived inline. */
    private fun sendHotkeyIrCommand(irDevice: String, irCommand: String) {
        val device = dashboard.config.irDevices.firstOrNull { it.id == irDevice }
        if (device == null) {
            Log.w("MainActivity", "hotkey irDevice=$irDevice not found in AppConfig.irDevices")
            return
        }
        val irStep = IrDatabaseRuntime.resolve(device, irCommand)
        if (irStep == null) {
            Log.w("MainActivity", "hotkey irDevice=$irDevice irCommand=$irCommand not found")
            return
        }
        when (val target = device.target) {
            // Unchanged from before this device gained a `target` field —
            // every dashboard.json without one defaults here.
            IrTarget.Local -> IrTransmit.local(irManager, irDevice, irCommand, irStep)
            is IrTarget.Extender -> sendHotkeyIrViaExtender(irDevice, irCommand, irStep, target)
        }
    }

    private fun sendHotkeyIrViaExtender(irDevice: String, irCommand: String, irStep: IrStepConfig, target: IrTarget.Extender) {
        val prontoCode = irStep.pronto
        if (prontoCode == null) {
            // Inline-sourced devices don't carry the original Pronto string in
            // dashboard.json today (only the already-decoded freq/pattern) --
            // only ir-database (SdCardRef) devices can target an extender for
            // now. See IrStepConfig's kdoc.
            Log.w(
                "MainActivity",
                "hotkey irDevice=$irDevice irCommand=$irCommand targets an extender but has no raw Pronto " +
                    "string (Inline-sourced IR devices can't target an extender yet)"
            )
            return
        }
        val client = extenderRegistry.client(target.extenderId)
        if (client == null) {
            Log.w(IrTransmit.TAG, "NOT SENT $irDevice/$irCommand: extender ${target.extenderId} isn't registered")
        } else {
            IrTransmit.extender(irDevice, irCommand, target, prontoCode)
            lifecycleScope.launch { client.send(prontoCode, target.output) }
        }
    }

    private fun runHotkey(hk: HotkeyConfig, long: Boolean = false): Boolean {
        runActivityHotkey(hk, long)?.let { return it }

        hk.page?.let { pageName -> return openPageHotkey(pageName, popup = hk.opensPopup) }

        hk.harmonyActivity?.let { activityId ->
            harmonyRegistry.client(hk.hub)?.startActivity(activityId)
                ?: Log.w("MainActivity", "hotkey harmonyActivity=$activityId (hub=${hk.hub}) but that hub isn't configured")
            return true
        }

        val device = hk.harmonyDevice
        val command = hk.harmonyCommand
        if (device != null && command != null) {
            harmonyRegistry.client(hk.hub)?.sendCommand(device, command)
                ?: Log.w("MainActivity", "hotkey harmonyCommand (hub=${hk.hub}) but that hub isn't configured")
            return true
        }

        val irDevice = hk.irDevice
        val irCommand = hk.irCommand
        if (irDevice != null && irCommand != null) {
            sendHotkeyIrCommand(irDevice, irCommand)
            return true
        }

        val service = hk.service ?: return false
        val domain = service.substringBefore('.')
        val svc = service.substringAfter('.')
        var data = hk.data.mapValues { JsonPlain.toJson(it.value) }
        // 1.6.7: mute without a value (the web page's "Mute" of a media player) toggles it, from
        // what the player says now: Home Assistant's volume_mute needs one.
        if (service == "media_player.volume_mute" && "is_volume_muted" !in data) {
            val muted = hk.entityId?.let { client.entities.value[it] }?.attrBoolean("is_volume_muted") == true
            data = data + ("is_volume_muted" to JsonPrimitive(!muted))
        }
        client.callService(ServiceCall(domain, svc, hk.entityId, data))
        maybeTriggerVolumePopup(hk)
        return true
    }

    /**
     * Pops up a temporary volume readout for a VOLUME_UP/VOLUME_DOWN/MUTE
     * hotkey that just fired an HA service call — split out of [runHotkey]
     * purely to keep that function's cyclomatic complexity under detekt's
     * threshold, no behavior difference from having it inline. No
     * queryable numeric level exists for the harmonyCommand/irCommand
     * branches earlier in [runHotkey] (no HA entity there at all), so this
     * is only ever called from the HA-service-call path.
     */
    private fun maybeTriggerVolumePopup(hk: HotkeyConfig) {
        val entityId = hk.entityId ?: return
        if (hk.key.uppercase() in VOLUME_POPUP_KEYS) {
            volumeHotkeyTrigger = VolumeHotkeyTrigger(entityId, System.nanoTime())
        }
    }

    /**
     * Hides the focus outline the moment a directional key (UP/DOWN/LEFT/RIGHT) is about to be
     * consumed as a hotkey below: otherwise an outline already shown would sit there looking like a
     * cursor that can't move on this key any more (the key never reaches Compose). CENTER is left
     * out, an activation key. Compose's focus itself is left alone (1.6.0): clearing it made Android
     * hand it straight back to the first focusable tile, on the page next door when that one was
     * still composed, and the pager followed — an arrow sent to the Apple TV jumped to the first
     * page. Split out of [dispatchKeyEvent] for detekt's complexity threshold.
     */
    private fun maybeClearFocusForDirectionalHotkey(event: KeyEvent, code: Int) {
        if (event.action == KeyEvent.ACTION_DOWN &&
            event.repeatCount == 0 &&
            HardwareKey.fromKeyCode(code) in DIRECTIONAL_KEYS
        ) {
            // The outline is hidden until a directional key is left to Compose's focus navigation
            // again (dispatchUnmappedKey).
            FocusHighlight.visible = false
        }
    }

    /**
     * Unmapped-key path of [dispatchKeyEvent] (no hotkey on this key) —
     * split out to keep that function under detekt's complexity threshold.
     * Logs the key, then lets Compose handle it, except for a CENTER/Enter
     * press swallowed by [shouldSwallowHiddenFocusActivation].
     */
    @SuppressLint("RestrictedApi")
    private fun dispatchUnmappedKey(event: KeyEvent, code: Int): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            Log.i(KEY_TAG, "keyCode=$code (${KeyEvent.keyCodeToString(code)})")
            if (DEBUG_KEYS) Toast.makeText(this, "Unmapped key: $code", Toast.LENGTH_SHORT).show()
        }
        return focusNavigationOff(code) || shouldSwallowHiddenFocusActivation(event, code) || super.dispatchKeyEvent(event)
    }

    /**
     * A page with `"focusNavigation": false` (1.4.7): its arrow and OK keys without a hotkey are
     * swallowed, so no highlight moves from button to button and OK presses nothing unseen.
     */
    private fun focusNavigationOff(code: Int): Boolean {
        val page = dashboard.config.pages.getOrNull(currentPageIndex) ?: return false
        if (page.focusNavigation) return false
        val nav = HardwareKey.fromKeyCode(code) in DIRECTIONAL_KEYS || code in ACTIVATION_KEYCODES
        if (nav) FocusHighlight.visible = false
        return nav
    }

    /**
     * Counterpart of [maybeClearFocusForDirectionalHotkey] for keys that DO
     * reach Compose: a directional key brings the focus outline back
     * ([FocusHighlight]). And while the outline is hidden, a CENTER/Enter
     * press is swallowed (it only reveals the outline again) instead of
     * activating whichever tile silently holds focus — otherwise "OK" could
     * fire a tile the person can't see. Returns true when consumed here.
     */
    private fun shouldSwallowHiddenFocusActivation(event: KeyEvent, code: Int): Boolean = when {
        event.action == KeyEvent.ACTION_DOWN && HardwareKey.fromKeyCode(code) in DIRECTIONAL_KEYS -> {
            FocusHighlight.visible = true
            false
        }
        code !in ACTIVATION_KEYCODES -> false
        event.action == KeyEvent.ACTION_DOWN -> {
            if (!FocusHighlight.visible && event.repeatCount == 0) {
                FocusHighlight.visible = true
                swallowActivationUp = true
            }
            swallowActivationUp
        }
        event.action == KeyEvent.ACTION_UP -> swallowActivationUp.also { swallowActivationUp = false }
        else -> false
    }

    /**
     * A part of the screen that takes Back itself (the media remote's player view, 1.5.7) gets it
     * before any hotkey: otherwise Back also went to the TV, stopping what was playing.
     */
    private fun backTakenByScreen(event: KeyEvent, code: Int): Boolean {
        if (code != KeyEvent.KEYCODE_BACK) return false
        if (!ScreenBack.active && !onBackPressedDispatcher.hasEnabledCallbacks()) return false
        if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) {
            Log.i("MainActivity", "Back taken by the screen")
            if (!ScreenBack.take()) onBackPressedDispatcher.onBackPressed()
        }
        return true
    }

    @SuppressLint("RestrictedApi")
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // While "Find my remote" rings, any button just stops it (and does nothing else).
        if (FindMyRemote.ringing.value) {
            if (event.action == KeyEvent.ACTION_UP) FindMyRemote.stop()
            return true
        }
        val code = event.keyCode
        if (backTakenByScreen(event, code)) return true
        logKeyEventDown(event)
        val lostPress = noteKey(event)
        val shortH = keyRouter.shortHandler(code)
        val longH = keyRouter.longHandler(code)

        if (shortH == null && longH == null) return dispatchUnmappedKey(event, code)
        if (lostPress) return replayLostPress(code, shortH)

        // This key is about to be fully consumed as a hotkey below (never
        // reaching Compose's own focus-navigation via super.dispatchKeyEvent).
        maybeClearFocusForDirectionalHotkey(event, code)

        when (event.action) {
            KeyEvent.ACTION_DOWN -> {
                if (longH != null) {
                    if (event.repeatCount == 0) {
                        cancelPendingLong()
                        longFired = false
                        activeLongKey = code
                        val r =
                            Runnable {
                                longFired = true
                                fireButtonTap()
                                longH.invoke()
                            }
                        pendingLong = r
                        keyHandler.postDelayed(r, LONG_PRESS_MS)
                    }
                } else if (event.repeatCount == 0) {
                    lastRepeatAt = SystemClock.uptimeMillis()
                    fireButtonTap()
                    shortH?.invoke()
                } else if (repeatDue(code)) {
                    shortH?.invoke()
                }
                return true
            }
            KeyEvent.ACTION_UP -> {
                onMappedKeyUp(code, shortH, longH)
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    /**
     * A key pressed while a pop-up is open (1.4.9, see [DialogKeys]): run as a hotkey when it is
     * one, else false and the pop-up keeps it.
     */
    private fun dispatchHotkeyFromDialog(event: KeyEvent): Boolean {
        val code = event.keyCode
        if (keyRouter.shortHandler(code) == null && keyRouter.longHandler(code) == null) return false
        return dispatchKeyEvent(event)
    }

    /** Release of a mapped key: a key with a long action runs its short one here, if the long one didn't fire. */
    private fun onMappedKeyUp(code: Int, shortH: (() -> Boolean)?, longH: (() -> Boolean)?) {
        if (longH != null && code == activeLongKey) {
            cancelPendingLong()
            activeLongKey = -1
            if (!longFired) {
                fireButtonTap()
                shortH?.invoke()
            }
        }
    }

    /** A held key's next repeat, once its interval has passed (see [repeatIntervalFor]). */
    private fun repeatDue(code: Int): Boolean {
        val every = keyRouter.repeatInterval(code) ?: return false
        val now = SystemClock.uptimeMillis()
        if (now - lastRepeatAt < every) return false
        lastRepeatAt = now
        return true
    }

    private fun cancelPendingLong() {
        pendingLong?.let { keyHandler.removeCallbacks(it) }
        pendingLong = null
    }

    /**
     * Tracks presses, and returns true for the release of a press Android swallowed (1.4.7).
     *
     * After a touch (tapping a tile, an Activity, a page) the window is in touch mode. The next
     * D-pad / OK / page key takes it out of touch mode, and when that moves the focus, ViewRootImpl
     * consumes that press before any key handler sees it — so the first arrow after a tap did
     * nothing, without the haptic tick, while BACK (not a navigation key) worked. Its release
     * still arrives: a release with no press seen, right after a key left touch mode, is that key.
     */
    private fun noteKey(event: KeyEvent): Boolean {
        val code = event.keyCode
        return when (event.action) {
            KeyEvent.ACTION_DOWN -> {
                keysDown.add(code)
                leftTouchModeByKey = false
                false
            }
            KeyEvent.ACTION_UP -> {
                val lost = keysDown.remove(code).not() && leftTouchModeByKey && code in TOUCH_MODE_NAV_KEYCODES
                if (lost) leftTouchModeByKey = false
                lost
            }
            else -> false
        }
    }

    /** Runs the short action of a key whose press Android swallowed (see [noteKey]), on its release. */
    private fun replayLostPress(code: Int, shortH: (() -> Boolean)?): Boolean {
        Log.i(KEY_TAG, "keyCode=$code (${KeyEvent.keyCodeToString(code)}): press swallowed leaving touch mode, run on release")
        if (shortH != null) {
            fireButtonTap()
            shortH.invoke()
        }
        return true
    }

    private fun logKeyEventDown(event: KeyEvent) {
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            val code = event.keyCode
            Log.i(
                KEY_TAG,
                "DOWN keyCode=$code (${KeyEvent.keyCodeToString(code)}) key=${HardwareKey.fromKeyCode(code)}"
            )
        }
    }

    // ---- Motion Wake --------------------------------------------------------

    private fun setupMotionWake() {
        val sm = getSystemService(SENSOR_SERVICE) as? SensorManager ?: return
        sensorManager = sm

        motionSensor = sm
            .getSensorList(Sensor.TYPE_ACCELEROMETER)
            .firstOrNull { it.isWakeUpSensor }
            ?: sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

        val s = motionSensor
        if (s == null) {
            Log.e(MOTION_TAG, "setup: no accelerometer found, motion wake disabled")
        } else {
            Log.i(
                MOTION_TAG,
                "setup: sensor='${s.name}' vendor='${s.vendor}' " +
                    "wakeUp=${s.isWakeUpSensor} minDelay=${s.minDelay}us wakeOnMotion=$wakeOnMotionEnabled " +
                    "tiltWake=${TILT_WAKE_DEG}deg linWake=${LIN_ACC_WAKE} samples=$MOTION_SAMPLES_N/${MOTION_WINDOW_MS}ms " +
                    "warmup=${SCREEN_OFF_WARMUP_MS}ms floor=$MAGNITUDE_SANITY_FLOOR"
            )
        }

        if (wakeOnMotionEnabled) registerMotionListener()
    }

    private fun unregisterMotionListener() {
        sensorManager?.unregisterListener(motionListener)
        Log.i(MOTION_TAG, "listener unregistered")
    }

    private fun registerMotionListener() {
        val sm = sensorManager ?: return
        motionSensor?.let { sensor ->
            sm.registerListener(motionListener, sensor, MOTION_SENSOR_DELAY)
            Log.i(MOTION_TAG, "listener registered on '${sensor.name}' (SENSOR_DELAY_UI)")
        }
    }

    /** Called from the settings page switch — persists the choice and
     * registers/unregisters the sensor listener immediately, no restart needed. */
    private fun setWakeOnMotion(enabled: Boolean) {
        Log.i(MOTION_TAG, "setWakeOnMotion($enabled)")
        wakeOnMotionEnabled = enabled
        prefs.edit { putBoolean("wake_on_motion_enabled", enabled) }
        if (enabled) {
            registerMotionListener()
        } else {
            keyHandler.removeCallbacks(keepScreenOnClear)
            runCatching { window.decorView.keepScreenOn = false }
            sensorManager?.unregisterListener(motionListener)
        }
    }

    /** Called from the settings page switch — see [wifiKeepAwakeEnabled]'s doc
     * for the battery-vs-reachability trade-off this toggles. */
    private fun setWifiKeepAwake(enabled: Boolean) {
        wifiKeepAwakeEnabled = enabled
        prefs.edit { putBoolean("wifi_keep_awake_enabled", enabled) }
        if (enabled) acquireWifiLock() else releaseWifiLock()
    }

    /**
     * Grabs a high-perf Wi-Fi lock so the radio doesn't get suspended while
     * the screen is off — see [wifiKeepAwakeEnabled]'s doc for the trade-off.
     * Best-effort: a failure here (e.g. a device without the standard Wi-Fi
     * stack) just means Home Assistant may see occasional connection drops
     * while the screen's off, not a crash.
     */
    private fun acquireWifiLock() {
        if (wifiLock?.isHeld == true) return
        runCatching {
            val wifiManager = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            @Suppress("DEPRECATION")
            wifiLock =
                wifiManager
                    .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "astrion:configserver")
                    .apply {
                        setReferenceCounted(false)
                        acquire()
                    }
        }.onFailure { Log.w("MainActivity", "Failed to acquire Wi-Fi lock", it) }
    }

    private fun releaseWifiLock() {
        runCatching { wifiLock?.takeIf { it.isHeld }?.release() }
        wifiLock = null
    }

    /** Called from the settings page switch — persists the choice and
     * starts/stops the :8080 server immediately, no restart needed. Turning
     * it off also closes /builder/, icon uploads, and dashboard.json
     * upload/download until it's switched back on from here. */
    private fun updateConfigServerEnabled(enabled: Boolean) {
        configServerEnabled = enabled
        prefs.edit { putBoolean("config_server_enabled", enabled) }
        if (enabled) configServerSupervisor.start() else configServerSupervisor.stop()
    }

    /** The Settings page's "Dock screen" choice: written straight into this remote's dashboard.json
     * (`dock.mode`, every other key kept) — the same value the builder's Dock screen section edits. */
    private fun setDockMode(mode: String) {
        if (mode !in DockConfig.MODES) return
        if (DashboardLoader.updateDockMode(mode)) reloadDashboard()
    }

    /** The Settings page's "Screen timeout" choice, written into dashboard.json's `power` block
     * (null = leave the system setting alone); StandbyController applies it on reload. */
    private fun setScreenTimeout(seconds: Int?) {
        if (DashboardLoader.updateScreenTimeout(seconds)) reloadDashboard()
    }

    /** Settings › Language: saved, then the app restarts so every screen picks it up. */
    private fun setAppLanguage(tag: String) {
        if (tag == AppLanguage.get(this)) return
        AppLanguage.set(this, tag)
        AppLanguage.restart(this)
    }

    /** Settings › About › Reload dashboard: re-reads dashboard.json (e.g. after copying one over by hand). */
    private fun reloadFromSettings() {
        reloadDashboard()
        Toast.makeText(this, dashboard.notice ?: getString(R.string.dashboard_reloaded), Toast.LENGTH_SHORT).show()
    }

    /** Settings › Sound & touch › Test "Find my remote": rings exactly like `/ring` would. */
    private fun testRing() {
        val error = configServer.startRing()
        if (error != null) Toast.makeText(this, error, Toast.LENGTH_LONG).show()
    }

    /** 1.2.4 kept the Settings choice in a local pref that overrode dashboard.json; 1.2.5 moves it
     * into the file once, so the two can't disagree any more. */
    /**
     * Settings › Restart app (1.3.9): saves the log first (astrion/logs/), since the log only holds
     * the running process — whatever went wrong before a restart would otherwise be gone.
     */
    private fun restartKeepingLog() {
        Thread {
            AppLogs.save(this)?.let { Log.i("MainActivity", "log saved before restart: ${it.path}") }
            runOnUiThread { AppLanguage.restart(this) }
        }.start()
    }

    private fun migrateDockModePref() {
        val old = prefs.getString("dock_mode", null) ?: return
        val moved =
            when {
                old !in DockConfig.MODES -> true // "" = followed the file: nothing to move
                old == DashboardLoader.load().config.dock.mode -> true
                else -> DashboardLoader.updateDockMode(old)
            }
        // Not writable yet (storage permission pending): keep the pref and try again next launch.
        if (!moved) return
        Log.i("MainActivity", "dock_mode pref '$old' moved into dashboard.json")
        prefs.edit { remove("dock_mode") }
    }

    /** Called from the settings page switch — persists the choice, no
     * restart needed. Dashboard reads [tapFeedbackEnabled] and rebuilds the
     * feedback lambda it provides via LocalTapFeedback, so taps go silent
     * (or come back) on the next recomposition. */
    private fun setTapFeedback(enabled: Boolean) {
        tapFeedbackEnabled = enabled
        prefs.edit { putBoolean("tap_feedback_enabled", enabled) }
    }

    /** Fires the tap sound for a hardware-button press — the button-press
     * counterpart of the screen-tap sound Dashboard provides via
     * LocalTapFeedback. Plays the system touch sound (AudioManager.FX_KEY_CLICK,
     * the same one native Android UI menus play on touch). Gated by
     * [tapFeedbackEnabled]. */
    private fun fireButtonTap() {
        if (!tapFeedbackEnabled) return
        val am = getSystemService(AUDIO_SERVICE) as? AudioManager ?: return
        am.playSoundEffect(AudioManager.FX_KEY_CLICK)
    }

    /** Turns the screen on (and lifts the dock's dimming/clock) when "Find my remote" starts. */
    @Suppress("DEPRECATION")
    private fun wakeForRing() {
        chargeDockMonitor.onUserInteraction()
        val pm = getSystemService(POWER_SERVICE) as? PowerManager ?: return
        if (pm.isInteractive) return
        val flags = PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP or PowerManager.ON_AFTER_RELEASE
        pm.newWakeLock(flags, "astrion:findmyremote").acquire(RING_WAKE_MS)
    }

    @Suppress("DEPRECATION")
    private fun wakeScreen(tiltDeg: Float, linAcc: Float, mag: Float) {
        if (chargeDockMonitor.state.isDocked) {
            Log.i(MOTION_TAG, "wakeScreen skipped: docked (tilt=${f1(tiltDeg)} lin=${f2(linAcc)})")
            return
        }
        val pm = getSystemService(POWER_SERVICE) as? PowerManager ?: return
        if (pm.isInteractive) {
            Log.i(MOTION_TAG, "wakeScreen skipped: already interactive (tilt=${f1(tiltDeg)} lin=${f2(linAcc)})")
            return
        }
        val now = System.currentTimeMillis()
        if (now - lastWakeMs < WAKE_COOLDOWN_MS) {
            val left = WAKE_COOLDOWN_MS - (now - lastWakeMs)
            Log.i(MOTION_TAG, "wakeScreen skipped: cooldown ${left}ms left (tilt=${f1(tiltDeg)} lin=${f2(linAcc)})")
            return
        }
        lastWakeMs = now

        Log.i(MOTION_TAG, "WAKE: tilt=${f1(tiltDeg)} lin=${f2(linAcc)} mag=${f2(mag)} — acquiring wakelock 5000ms")

        // Suppressed deprecation for older Android 8.1 (HA100 remote) compatibility
        val flags =
            PowerManager.SCREEN_BRIGHT_WAKE_LOCK or
                PowerManager.ACQUIRE_CAUSES_WAKEUP or
                PowerManager.ON_AFTER_RELEASE

        val wl = pm.newWakeLock(flags, "astrion:motionwake")
        wl.acquire(5000)
        keyHandler.postDelayed({
            if (wl.isHeld) {
                Log.i(MOTION_TAG, "wakelock released at 4500ms (early release)")
                wl.release()
            }
        }, 4500)
    }

    override fun onDestroy() {
        Log.i("MainActivity", "onDestroy — activity instance ${this.hashCode()}")
        if (DialogKeys.forward == ::dispatchHotkeyFromDialog) DialogKeys.forward = null
        unregisterMotionListener()
        runCatching { unregisterReceiver(screenStateReceiver) }
        standby.stop()
        batteryReporter.stop()
        localWeather.stop()
        chargeDockMonitor.stop()
        releaseWifiLock()
        if (::configServerSupervisor.isInitialized) configServerSupervisor.stop()
        client.disconnect()
        harmonyRegistry.disconnectAll()
        tmdbRegistry?.stop()
        epgRegistry?.stop()
        epsonRegistry.stop()
        jellyfinRegistry.stop()
        musicCastRegistry.stop()
        plexPlayerWatch.stop()
        castRegistry.stop()
        sonosRegistry.stop()
        playniteRegistry.stop()
        spotifyRegistry.stop()
        hueRegistry.stop()
        denonRegistry.stop()
        samsungRegistry.stop()
        skyRegistry.stop()
        lgTvRegistry.stop()
        zidooRegistry.stop()
        androidTvRegistry.stop()
        appleTvRegistry.stop()
        super.onDestroy()
    }
}

/** Stand-in for ActivityRuntime.activeByRoom before the dashboard has created its runtime. */
private val noActiveActivities = MutableStateFlow<Map<String, String?>>(emptyMap())
