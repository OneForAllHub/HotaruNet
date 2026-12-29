package com.v2ray.ang.handler

import android.content.Context
import android.util.Log
import com.v2ray.ang.AppConfig
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.EConfigType
import java.io.File
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID

/**
 * Isolated Emergency-Mode (SOS) ByeDPI (`libciadpi.so`) local SOCKS5 DPI-split manager.
 * Runs strictly in userspace on loopback (`127.0.0.1:<port>`) with zero root permissions.
 * Must remain strictly isolated behind opt-in Emergency Mode so it never pollutes the
 * primary >= 1 MB/s subscription pool.
 */
object HotaruByeDpiManager {
    private const val TAG = "HotaruByeDpi"
    const val MMKV_BYEDPI_GUID = "hotaru_byedpi_sos_profile_guid"
    const val DEFAULT_BYEDPI_PORT = 10889
    const val BYEDPI_REMARKS = "HotaruNet #000 | 🆘 SOS ByeDPI | Local DPI Split (SOCKS5)"

    private val lock = Any()
    @Volatile
    private var process: Process? = null
    @Volatile
    private var activePort: Int = DEFAULT_BYEDPI_PORT

    // Use 1-byte TCP split (-s1) first so unblocked/Cloudflare streams sustain ~1 MB/s
    // without the ~64 KB stall caused by unconditional -r1+s, and auto-fallback (-At,r) to TLS record
    // split (-r1+s) whenever DPI resets or times out the handshake.
    private val defaultArgs = listOf("-s1", "-At,r", "-r1+s", "-An")

    fun findBinary(context: Context): File? {
        val libDir = context.applicationInfo?.nativeLibraryDir ?: return null
        val candidate = File(libDir, "libciadpi.so")
        return candidate.takeIf { it.exists() && it.canExecute() }
    }

    private fun pickFreePort(preferred: Int): Int {
        return runCatching {
            ServerSocket(preferred).use { preferred }
        }.getOrElse {
            runCatching {
                ServerSocket(0).use { it.localPort }
            }.getOrDefault(preferred)
        }
    }

    private fun isProcessAlive(proc: Process): Boolean {
        return try {
            proc.exitValue()
            false
        } catch (_: IllegalThreadStateException) {
            true
        }
    }

    fun startIfAvailable(context: Context, preferredPort: Int = DEFAULT_BYEDPI_PORT): Int? {
        val bin = findBinary(context) ?: return null
        synchronized(lock) {
            val cur = process
            if (cur != null && isProcessAlive(cur)) {
                return activePort
            }
            val port = pickFreePort(preferredPort)
            val cmd = mutableListOf(
                bin.absolutePath,
                "-i", "127.0.0.1",
                "-p", port.toString(),
            ).apply { addAll(defaultArgs) }

            return try {
                val proc = ProcessBuilder(cmd)
                    .redirectErrorStream(true)
                    .start()
                // Drain combined stdout/stderr on a daemon thread so the 64 KB OS pipe buffer
                // can never fill up and deadlock libciadpi.so during long sessions.
                Thread({
                    runCatching {
                        proc.inputStream.use { stream ->
                            val buf = ByteArray(1024)
                            while (stream.read(buf) != -1) {
                                // discard
                            }
                        }
                    }
                }, "byedpi-drain").apply { isDaemon = true }.start()
                process = proc
                activePort = port
                // Wait briefly until loopback SOCKS5 listener is ready.
                repeat(12) {
                    val ready = runCatching {
                        Socket().use { s ->
                            s.connect(InetSocketAddress("127.0.0.1", port), 80)
                        }
                        true
                    }.getOrDefault(false)
                    if (ready) return port
                    Thread.sleep(40)
                }
                port
            } catch (e: Exception) {
                Log.w(TAG, "Failed to start libciadpi.so: ${e.message}")
                null
            }
        }
    }

    fun stop() {
        synchronized(lock) {
            val cur = process
            process = null
            if (cur != null) {
                runCatching { cur.destroy() }
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                    runCatching { cur.destroyForcibly() }
                }
            }
        }
    }

    fun buildSosOutboundJson(port: Int): String = """
        {
          "tag": "${AppConfig.TAG_PROXY}",
          "protocol": "socks",
          "targetStrategy": "UseIPv4",
          "settings": {
            "address": "127.0.0.1",
            "port": $port
          }
        }
    """.trimIndent()

    fun ensureByeDpiSosProfile(port: Int = activePort, subId: String = AppConfig.HOTARU_SUB_ID): String? {
        return try {
            val outboundJson = buildSosOutboundJson(port)
            var guid = MmkvManager.decodeSettingsString(MMKV_BYEDPI_GUID)
            val existingProfile = if (!guid.isNullOrBlank()) MmkvManager.decodeServerConfig(guid) else null
            if (!guid.isNullOrBlank() && existingProfile != null) {
                existingProfile.server = "127.0.0.1"
                existingProfile.serverPort = port.toString()
                existingProfile.remarks = BYEDPI_REMARKS
                MmkvManager.encodeServerRaw(guid, outboundJson)
                MmkvManager.encodeServerConfig(guid, existingProfile)
                return guid
            }
            guid = UUID.randomUUID().toString().replace("-", "")
            val profile = ProfileItem.create(EConfigType.CUSTOM_OUTBOUND).apply {
                remarks = BYEDPI_REMARKS
                server = "127.0.0.1"
                serverPort = port.toString()
                subscriptionId = subId
            }
            MmkvManager.encodeServerRaw(guid, outboundJson)
            MmkvManager.encodeServerConfig(guid, profile)
            MmkvManager.encodeSettings(MMKV_BYEDPI_GUID, guid)
            Log.i(TAG, "ByeDPI SOS profile initialized: guid=$guid port=$port")
            guid
        } catch (e: Exception) {
            Log.e(TAG, "Failed to ensure ByeDPI SOS profile", e)
            null
        }
    }
}
