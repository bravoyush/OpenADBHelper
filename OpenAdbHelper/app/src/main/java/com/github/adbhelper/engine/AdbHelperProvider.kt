package com.github.adbhelper.engine

import android.content.ContentProvider
import android.content.ContentValues
import android.content.UriMatcher
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import kotlinx.coroutines.runBlocking

/**
 * Read-only exported ContentProvider (`content://com.github.adbhelper.provider/...`)
 * so external launchers, taskbars, widgets, or rooted scripts can query:
 * - `/devices`: connected ADB devices (serial, name, state, active)
 * - `/apps`: cached phone apps (package_name, label, icon_path, launch_mode, preset, flex_mode)
 * - `/status`: active target and USB mode state
 */
class AdbHelperProvider : ContentProvider() {

    companion object {
        const val AUTHORITY = "com.github.adbhelper.provider"
        private const val CODE_DEVICES = 1
        private const val CODE_APPS = 2
        private const val CODE_STATUS = 3

        private val uriMatcher = UriMatcher(UriMatcher.NO_MATCH).apply {
            addURI(AUTHORITY, "devices", CODE_DEVICES)
            addURI(AUTHORITY, "apps", CODE_APPS)
            addURI(AUTHORITY, "status", CODE_STATUS)
        }
    }

    override fun onCreate(): Boolean = true

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?
    ): Cursor? {
        val ctx = context ?: return null
        return when (uriMatcher.match(uri)) {
            CODE_DEVICES -> {
                val cursor = MatrixCursor(arrayOf("serial", "name", "state", "active"))
                runBlocking {
                    val devices = AdbEngine.getDeviceList()
                    for (serial in devices) {
                        val name = AdbEngine.getDeviceDisplayName(serial)
                        cursor.addRow(arrayOf<Any>(serial, name, "device", if (serial == AdbEngine.currentTarget) 1 else 0))
                    }
                }
                cursor
            }
            CODE_APPS -> {
                val cursor = MatrixCursor(arrayOf("package_name", "label", "icon_path", "launch_mode", "preset", "flex_mode"))
                val target = AdbEngine.currentTarget
                val labels = AppMetaCache.getCachedLabelsSnapshot()
                labels.entries.sortedBy { it.value.lowercase() }.forEach { (pkg, label) ->
                    val cfg = AppLaunchPrefs.getEffective(ctx, target, pkg)
                    val iconPath = AppMetaCache.getIconFile(ctx, pkg)?.absolutePath ?: ""
                    cursor.addRow(arrayOf(pkg, label, iconPath, cfg.launchMode.id, cfg.presetName, if (cfg.flexMode) 1 else 0))
                }
                cursor
            }
            CODE_STATUS -> {
                val cursor = MatrixCursor(arrayOf("active_target", "is_usb"))
                cursor.addRow(arrayOf(AdbEngine.currentTarget, if (AdbEngine.isUsbMode) 1 else 0))
                cursor
            }
            else -> null
        }
    }

    override fun getType(uri: Uri): String? = when (uriMatcher.match(uri)) {
        CODE_DEVICES -> "vnd.android.cursor.dir/vnd.com.github.adbhelper.device"
        CODE_APPS -> "vnd.android.cursor.dir/vnd.com.github.adbhelper.app"
        CODE_STATUS -> "vnd.android.cursor.item/vnd.com.github.adbhelper.status"
        else -> null
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}
