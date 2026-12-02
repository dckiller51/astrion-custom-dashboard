package com.custom.astrion

import android.content.Context
import android.os.Build
import android.os.Environment
import java.io.File

/**
 * Where the remote keeps its files (1.6.4): `dashboard.json`, the icons, the IR database, the
 * logs, the backups.
 *
 * - Android 8 to 10 (the HA100): the shared `/sdcard/astrion`, as always, editable with
 *   `adb push` or a file manager.
 * - Android 11 and later (the HA100 Pro, Android 12): the app's own folder,
 *   `/sdcard/Android/data/<package>/files/astrion`. Android no longer lets an app use a shared
 *   folder of its own (Sanytron confirmed it for the Pro), so the web page is the way in; `adb
 *   push` still reaches that folder.
 *
 * A path written in a dashboard as `/sdcard/astrion/…` (the builder's icons) is read from
 * [root] by [resolve], so the same dashboard works on both.
 */
object AstrionStorage {
    private const val FOLDER = "astrion"

    @Volatile
    private var scoped: File? = null

    /** Called once from [AstrionApp.onCreate]; before (unit tests), the shared folder. */
    fun init(context: Context) {
        if (!isShared()) {
            scoped = File(context.getExternalFilesDir(null) ?: context.filesDir, FOLDER)
        }
    }

    /** True on Android 10 and earlier: the shared `/sdcard/astrion` (and its storage permission). */
    fun isShared(): Boolean = Build.VERSION.SDK_INT <= Build.VERSION_CODES.Q

    private val shared: File
        get() = File(Environment.getExternalStorageDirectory(), FOLDER)

    /** The remote's folder. */
    val root: File
        get() = scoped ?: shared

    /** A file or folder in [root], as `dashboard.json` or `icons`. */
    fun file(relative: String): File = File(root, relative)

    /** The shared folder's names for itself, as dashboards write them. */
    private val SHARED_PREFIXES = listOf("/sdcard/astrion/", "/storage/emulated/0/astrion/", "/mnt/sdcard/astrion/")

    /** [path] as it is on this remote: a `/sdcard/astrion/…` path is moved under [root] when [root] isn't there. */
    fun resolve(path: String): String {
        val own = scoped ?: return path
        val prefix = SHARED_PREFIXES.firstOrNull { path.startsWith(it) } ?: return path
        return File(own, path.removePrefix(prefix)).path
    }
}
