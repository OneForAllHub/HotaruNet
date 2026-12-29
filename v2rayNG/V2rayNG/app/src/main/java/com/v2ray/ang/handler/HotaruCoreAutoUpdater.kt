package com.v2ray.ang.handler

import android.content.Context
import android.net.ConnectivityManager
import android.util.Log
import com.v2ray.ang.util.Utils
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Keeps Xray-core's runtime routing databases (`geosite.dat`, `geoip.dat`,
 * `geoip-only-cn-private.dat`) automatically up to date on-device.
 *
 * Note: Android security policies forbid hot-loading native `.so`/`.aar` code at runtime,
 * so the Xray-core binary (`libv2ray.aar`) is refreshed via scheduled CI builds while
 * geo assets are synced seamlessly over the active tunnel (or Iran-accessible jsDelivr CDN).
 */
internal object HotaruCoreAutoUpdater {
    private const val LOG_TAG = "HotaruCoreAutoUpdater"
    private const val KEY_LAST_GEO_SYNC_MS = "hotaru_geo_assets_last_sync_ms"
    private const val SYNC_INTERVAL_MS = 7L * 24L * 60L * 60L * 1000L // Weekly
    private const val CONNECT_TIMEOUT_MS = 12_000
    private const val READ_TIMEOUT_MS = 25_000

    private val syncing = AtomicBoolean(false)

    private data class GeoAssetSpec(
        val fileName: String,
        val minBytes: Long,
        val urls: List<String>,
    )

    private val GEO_ASSETS = listOf(
        GeoAssetSpec(
            fileName = "geoip.dat",
            minBytes = 100_000L,
            urls = listOf(
                "https://cdn.jsdelivr.net/gh/Loyalsoldier/v2ray-rules-dat@release/geoip.dat",
                "https://github.com/Loyalsoldier/v2ray-rules-dat/releases/latest/download/geoip.dat",
            ),
        ),
        GeoAssetSpec(
            fileName = "geosite.dat",
            minBytes = 100_000L,
            urls = listOf(
                "https://cdn.jsdelivr.net/gh/Loyalsoldier/v2ray-rules-dat@release/geosite.dat",
                "https://github.com/Loyalsoldier/v2ray-rules-dat/releases/latest/download/geosite.dat",
            ),
        ),
        GeoAssetSpec(
            fileName = "geoip-only-cn-private.dat",
            minBytes = 20_000L,
            urls = listOf(
                "https://cdn.jsdelivr.net/gh/Loyalsoldier/v2ray-rules-dat@release/geoip-only-cn-private.dat",
                "https://github.com/Loyalsoldier/v2ray-rules-dat/releases/latest/download/geoip-only-cn-private.dat",
            ),
        ),
    )

    fun isGeoSyncDue(context: Context, nowMs: Long = System.currentTimeMillis()): Boolean {
        val lastSync = MmkvManager.decodeSettingsLong(KEY_LAST_GEO_SYNC_MS, 0L)
        if (lastSync <= 0L || nowMs < lastSync || nowMs - lastSync >= SYNC_INTERVAL_MS) {
            return true
        }
        val assetDir = Utils.userAssetPath(context)
        if (assetDir.isEmpty()) return false
        return GEO_ASSETS.any { spec ->
            val f = File(assetDir, spec.fileName)
            !f.exists() || f.length() < spec.minBytes
        }
    }

    private fun isUnmeteredNetwork(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return true
        return runCatching { !cm.isActiveNetworkMetered }.getOrDefault(true)
    }

    suspend fun syncGeoAssetsIfDue(context: Context, socksPort: Int) = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        if (!isUnmeteredNetwork(appContext)) {
            Log.i(LOG_TAG, "Skipping ~15MB geo asset auto-sync on metered cellular network")
            return@withContext
        }
        if (!isGeoSyncDue(appContext)) return@withContext
        if (!syncing.compareAndSet(false, true)) return@withContext
        try {
            val assetDirPath = Utils.userAssetPath(appContext)
            if (assetDirPath.isEmpty()) return@withContext
            val assetDir = File(assetDirPath)
            if (!assetDir.exists()) assetDir.mkdirs()

            val socksProxy = if (socksPort in 1..65535) {
                Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", socksPort))
            } else {
                Proxy.NO_PROXY
            }

            var updatedCount = 0
            for (spec in GEO_ASSETS) {
                if (downloadAndInstall(assetDir, spec, socksProxy)) {
                    updatedCount++
                }
            }
            if (updatedCount == GEO_ASSETS.size) {
                MmkvManager.encodeSettings(KEY_LAST_GEO_SYNC_MS, System.currentTimeMillis())
                Log.i(LOG_TAG, "Successfully synced all $updatedCount geo assets")
            } else if (updatedCount > 0) {
                Log.i(LOG_TAG, "Partially synced $updatedCount/${GEO_ASSETS.size} geo assets; will retry later")
            } else {
                Log.w(LOG_TAG, "Geo asset sync failed for all assets; will retry next session")
            }
        } catch (e: Exception) {
            Log.w(LOG_TAG, "Geo asset sync error: ${e.message}")
        } finally {
            syncing.set(false)
        }
    }

    private fun downloadAndInstall(assetDir: File, spec: GeoAssetSpec, proxy: Proxy): Boolean {
        val target = File(assetDir, spec.fileName)
        val tmp = File(assetDir, "${spec.fileName}.hotaru.tmp")
        for (urlStr in spec.urls) {
            for (candidateProxy in listOf(proxy, Proxy.NO_PROXY).distinct()) {
                var conn: HttpURLConnection? = null
                try {
                    val url = URL(urlStr)
                    conn = (url.openConnection(candidateProxy) as HttpURLConnection).apply {
                        instanceFollowRedirects = true
                        connectTimeout = CONNECT_TIMEOUT_MS
                        readTimeout = READ_TIMEOUT_MS
                        requestMethod = "GET"
                        setRequestProperty("User-Agent", "HotaruNet-Android")
                    }
                    val code = conn.responseCode
                    if (code !in 200..299) continue
                    conn.inputStream.use { input ->
                        FileOutputStream(tmp).use { output ->
                            val buf = ByteArray(16_384)
                            var total = 0L
                            while (true) {
                                val read = input.read(buf)
                                if (read < 0) break
                                output.write(buf, 0, read)
                                total += read
                            }
                            output.flush()
                            if (total < spec.minBytes) {
                                tmp.delete()
                                throw IllegalStateException("Truncated ${spec.fileName}: $total bytes")
                            }
                        }
                    }
                    if (!tmp.renameTo(target)) {
                        target.delete()
                        if (!tmp.renameTo(target)) {
                            tmp.copyTo(target, overwrite = true)
                            tmp.delete()
                        }
                    }
                    Log.i(LOG_TAG, "Updated ${spec.fileName} (${target.length()} bytes) from $urlStr")
                    return true
                } catch (e: Exception) {
                    runCatching { tmp.delete() }
                    Log.w(LOG_TAG, "Failed ${spec.fileName} from $urlStr (proxy=${candidateProxy.type()}): ${e.message}")
                } finally {
                    runCatching { conn?.disconnect() }
                }
            }
        }
        return false
    }
}
