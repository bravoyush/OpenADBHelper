package com.github.adbhelper.engine

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import android.util.LruCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

object AppMetaCache {
    private const val REMOTE_HELPER = "/data/local/tmp/app_helper.jar"
    private val iconCache = LruCache<String, Bitmap>(300)
    private val labelMap = mutableMapOf<String, String>()
    @Volatile private var pushedForTarget: String = ""

    private fun iconDir(context: Context): File {
        val dir = File(context.cacheDir, "app_icons")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    fun getIcon(context: Context, pkg: String): Bitmap? {
        iconCache.get(pkg)?.let { return it }
        val file = File(iconDir(context), "$pkg.png")
        if (file.exists()) {
            val bmp = BitmapFactory.decodeFile(file.absolutePath)
            if (bmp != null) {
                iconCache.put(pkg, bmp)
                return bmp
            }
        }
        return null
    }

    fun getLabel(pkg: String): String = labelMap[pkg] ?: pkg

    fun getIconFile(context: Context, pkg: String): File? {
        val file = File(iconDir(context), "$pkg.png")
        return if (file.exists()) file else null
    }

    fun getCachedLabelsSnapshot(): Map<String, String> = labelMap.toMap()

    fun resetCacheForTarget() {
        pushedForTarget = ""
        labelMap.clear()
        iconCache.evictAll()
    }

    suspend fun ensureHelperPushed() = withContext(Dispatchers.IO) {
        val target = AdbEngine.currentTarget
        if (pushedForTarget == target && target.isNotEmpty()) return@withContext
        val ok = AdbEngine.push(AdbEngine.appHelperFile.absolutePath, REMOTE_HELPER)
        if (ok) pushedForTarget = target
    }

    suspend fun fetchLabels(): Map<String, String> = withContext(Dispatchers.IO) {
        ensureHelperPushed()
        val out = AdbEngine.shell("CLASSPATH=$REMOTE_HELPER app_process / com.github.adbhelper.server.AppIconHelper --labels")
        out.lines().forEach { line ->
            val tab = line.indexOf('\t')
            if (tab > 0) {
                val pkg = line.substring(0, tab).trim()
                val label = line.substring(tab + 1).trim()
                if (pkg.isNotEmpty() && label.isNotEmpty()) {
                    labelMap[pkg] = label
                }
            }
        }
        labelMap.toMap()
    }

    suspend fun fetchIconsForPackages(
        context: Context,
        pkgs: List<String>,
        onBatchLoaded: suspend () -> Unit
    ) = withContext(Dispatchers.IO) {
        ensureHelperPushed()
        val missing = pkgs.filter { getIcon(context, it) == null }
        if (missing.isEmpty()) return@withContext

        val dir = iconDir(context)
        // Fetch in chunks of 25 so icons appear progressively and command line stays short
        for (chunk in missing.chunked(25)) {
            val args = chunk.joinToString(" ")
            val out = AdbEngine.shell("CLASSPATH=$REMOTE_HELPER app_process / com.github.adbhelper.server.AppIconHelper --icons $args")
            var updated = false
            out.lines().forEach { line ->
                val parts = line.split('\t')
                if (parts.size >= 3) {
                    val pkg = parts[0].trim()
                    val label = parts[1].trim()
                    val b64 = parts[2].trim()
                    if (pkg.isNotEmpty() && label.isNotEmpty()) {
                        labelMap[pkg] = label
                    }
                    if (pkg.isNotEmpty() && b64.isNotEmpty()) {
                        try {
                            val bytes = Base64.decode(b64, Base64.DEFAULT)
                            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                            if (bmp != null) {
                                iconCache.put(pkg, bmp)
                                FileOutputStream(File(dir, "$pkg.png")).use { fos ->
                                    fos.write(bytes)
                                }
                                updated = true
                            }
                        } catch (_: Exception) {}
                    }
                }
            }
            if (updated) {
                onBatchLoaded()
            }
        }
    }
}
