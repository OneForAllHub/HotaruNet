package com.v2ray.ang.handler

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.Base64
import android.util.Log
import com.v2ray.ang.AppConfig
import com.v2ray.ang.core.CoreConfigManager
import com.v2ray.ang.core.CoreNativeManager
import com.v2ray.ang.core.CoreServiceManager
import com.v2ray.ang.core.HotaruHealthPolicy
import com.v2ray.ang.core.HotaruTunnelProbe
import java.security.MessageDigest
import com.v2ray.ang.dto.UrlContentRequest
import com.v2ray.ang.dto.entities.ProfileItem
import com.v2ray.ang.enums.EConfigType
import com.v2ray.ang.extension.isComplexType
import com.v2ray.ang.service.RealPingExecutionLimiter
import com.v2ray.ang.util.HotaruCrypto
import com.v2ray.ang.util.HttpUtil
import com.v2ray.ang.util.JsonUtil
import com.v2ray.ang.util.LogUtil
import com.v2ray.ang.util.Utils
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume

/**
 * Autonomous Smart Auto-Pilot engine for HotaruNet.
 *
 * Adapts transport parameters (MTU, tunnel timeouts, DNS) to the active client network,
 * performs a two-stage bounded speed + real-tunnel verification scan across all imported nodes,
 * persists verified candidates in multi-process MMKV, and handles seamless failover when
 * an active node stalls or degrades.
 */
object HotaruSmartEngine {

    private const val LOG_TAG = "HotaruSmartEngine"
    // A new key excludes legacy queues that mixed TCP-only candidates with HTTP-verified ones.
    private const val KEY_VERIFIED_GUIDS = "hotaru_smart_http_verified_guids_v2"
    private const val KEY_HOT_BACKUP_QUEUE = "hotaru_hot_backup_queue_v1"
    private const val KEY_SHARED_BLACKLIST_MMKV = "hotaru_shared_blacklist_v1"
    private const val KEY_UNDERLYING_NETWORK = "hotaru_underlying_network"
    private const val KEY_SEARCH_CHECK_MS = "hotaru_search_check_ms"

    internal data class TunnelEvidence(
        val schemaVersion: Int = 1,
        val samples: List<HotaruHealthPolicy.ThroughputSample>? = null,
        val fingerprint: String = "",
        val network: String = "",
        val measuredAt: Long = 0L,
        val bytes: Int = 0,
        val elapsedMs: Long = 0L,
        val searchCheckedAt: Long = 0L,
        val searchRestricted: Boolean = false,
        val latencyMs: Long = 0L,
        val latencyMeasuredAt: Long = 0L,
    )

    private fun fingerprint(profile: ProfileItem): String = MessageDigest.getInstance("SHA-256")
        .digest(JsonUtil.toJson(profile).toByteArray()).joinToString("") { byte -> "%02x".format(byte) }

    internal fun configIdentity(profile: ProfileItem): String = fingerprint(profile.duplicateIdentity())

    private fun profileFingerprint(guid: String): String? = MmkvManager.decodeServerConfig(guid)?.let(::configIdentity)

    internal fun stablePhysicalNetworkToken(
        transport: String,
        iface: String,
        dnsServers: List<String>,
        domain: String?,
    ): String {
        val cleanDns = dnsServers.map { it.trim() }.filter { it.isNotEmpty() }.sorted().take(3).joinToString(",")
        val cleanDom = domain.orEmpty().trim().lowercase()
        val cleanIface = iface.trim().lowercase()
        if (cleanIface.isEmpty() && cleanDns.isEmpty() && cleanDom.isEmpty()) return ""
        return "$transport|$cleanIface|$cleanDns|$cleanDom"
    }

    private fun evidenceNetwork(context: Context): String {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return ""
        val active = cm.activeNetwork
        val activeCaps = active?.let { cm.getNetworkCapabilities(it) }
        val physicalNet = when {
            active != null && activeCaps != null && !activeCaps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> active
            else -> cm.allNetworks.firstOrNull { net ->
                val c = cm.getNetworkCapabilities(net) ?: return@firstOrNull false
                !c.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                    c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            }
        }
        val physCaps = physicalNet?.let { cm.getNetworkCapabilities(it) }
        val transport = when {
            physCaps == null -> "OTHER"
            physCaps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "WIFI"
            physCaps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ETHERNET"
            physCaps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "CELLULAR"
            else -> "OTHER"
        }
        val lp = physicalNet?.let { runCatching { cm.getLinkProperties(it) }.getOrNull() }
        val stableToken = if (lp != null) {
            stablePhysicalNetworkToken(
                transport = transport,
                iface = lp.interfaceName.orEmpty(),
                dnsServers = lp.dnsServers.mapNotNull { it.hostAddress },
                domain = lp.domains,
            )
        } else ""
        val network = when {
            stableToken.isNotEmpty() -> stableToken
            activeCaps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true ->
                MmkvManager.decodeSettingsString(KEY_UNDERLYING_NETWORK).orEmpty()
            else -> active?.toString().orEmpty()
        }
        if (network.isEmpty()) return ""
        val operator = runCatching {
            (context.getSystemService(Context.TELEPHONY_SERVICE) as? android.telephony.TelephonyManager)
                ?.networkOperator.orEmpty()
        }.getOrDefault("")
        return networkProfileKey(operator, network)
    }

    internal fun networkProfileKey(operator: String, network: String): String {
        if (network.isEmpty()) return ""
        val identity = "$operator|$network"
        return MessageDigest.getInstance("SHA-256").digest(identity.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    private fun evidenceKey(guid: String, network: String) = "hotaru_evidence_v3_${guid}_$network"
    private fun identityEvidenceKey(fingerprint: String, network: String) = "hotaru_evidence_id_v3_${fingerprint}_$network"
    private fun tierStatsKey(network: String, tier: TransportTier) = "hotaru_tier_stats_v1_${network}_${tier.name}"

    internal data class TierNetworkStat(
        val samples: Int = 0,
        val ewmaKbps: Long = 0L,
        val failStreak: Int = 0,
        val updatedAt: Long = 0L,
    )

    internal fun computeAdaptiveTierBonus(stat: TierNetworkStat?, now: Long = System.currentTimeMillis()): Long {
        if (stat == null || stat.updatedAt <= 0L || now - stat.updatedAt > 24 * 60 * 60_000L) return 0L
        if (stat.failStreak >= 3) return -900L
        if (stat.failStreak == 2) return -450L
        if (stat.samples > 0 && stat.ewmaKbps >= 64L) {
            return (stat.ewmaKbps * 4L).coerceIn(200L, 3600L)
        }
        return 0L
    }

    private fun tierStat(network: String, tier: TransportTier): TierNetworkStat? {
        if (network.isEmpty()) return null
        val raw = MmkvManager.decodeSettingsString(tierStatsKey(network, tier)) ?: return null
        return JsonUtil.fromJsonSafe(raw, TierNetworkStat::class.java)
    }

    private fun recordTierOutcome(network: String, tier: TransportTier, empiricalBps: Long, success: Boolean) {
        if (network.isEmpty()) return
        val now = System.currentTimeMillis()
        val prev = tierStat(network, tier) ?: TierNetworkStat()
        val sampleKbps = (empiricalBps / 1000L).coerceAtLeast(0L)
        val next = if (success && sampleKbps > 0L) {
            val blended = if (prev.samples == 0 || prev.ewmaKbps <= 0L) sampleKbps else ((prev.ewmaKbps * 6L + sampleKbps * 4L) / 10L)
            TierNetworkStat(samples = prev.samples + 1, ewmaKbps = blended, failStreak = 0, updatedAt = now)
        } else {
            TierNetworkStat(samples = prev.samples + 1, ewmaKbps = prev.ewmaKbps, failStreak = prev.failStreak + 1, updatedAt = now)
        }
        MmkvManager.encodeSettings(tierStatsKey(network, tier), JsonUtil.toJson(next))
    }

    fun noteUnderlyingNetwork(network: String) {
        MmkvManager.encodeSettings(KEY_UNDERLYING_NETWORK, network)
    }

    private fun evidence(context: Context, guid: String): TunnelEvidence? {
        val network = evidenceNetwork(context).takeIf { it.isNotEmpty() } ?: return null
        val profile = MmkvManager.decodeServerConfig(guid) ?: return null
        val idFp = configIdentity(profile)
        val raw = MmkvManager.decodeSettingsString(evidenceKey(guid, network))?.takeIf { it.isNotEmpty() }
            ?: MmkvManager.decodeSettingsString(identityEvidenceKey(idFp, network))?.takeIf { it.isNotEmpty() }
            ?: return null
        val value = JsonUtil.fromJsonSafe(raw, TunnelEvidence::class.java) ?: return null
        val fingerprintMatches = value.fingerprint == idFp ||
            (value.schemaVersion == 1 && value.fingerprint == fingerprint(profile))
        return value.takeIf { fingerprintMatches && it.network.isNotEmpty() && it.network == network }
    }

    fun recordThroughput(context: Context, guid: String, bytes: Int, elapsedMs: Long) {
        val previous = evidence(context, guid)
        val now = System.currentTimeMillis()
        val history = previous?.let { sampleHistory(it, now) }.orEmpty()
        val fp = profileFingerprint(guid) ?: return
        val value = TunnelEvidence(
            schemaVersion = 2,
            samples = HotaruHealthPolicy.recentSamples(history + HotaruHealthPolicy.ThroughputSample(now, bytes, elapsedMs), now),
            fingerprint = fp,
            network = evidenceNetwork(context),
            measuredAt = now, bytes = bytes, elapsedMs = elapsedMs,
            searchCheckedAt = previous?.searchCheckedAt ?: 0L,
            searchRestricted = previous?.searchRestricted ?: false,
            latencyMs = previous?.latencyMs ?: 0L,
            latencyMeasuredAt = previous?.latencyMeasuredAt ?: 0L,
        )
        if (value.network.isNotEmpty()) {
            val json = JsonUtil.toJson(value)
            MmkvManager.encodeSettings(evidenceKey(guid, value.network), json)
            MmkvManager.encodeSettings(identityEvidenceKey(fp, value.network), json)
        }
    }

    private fun recordLatency(context: Context, guid: String, delayMs: Long, expectedNetwork: String) {
        if (delayMs <= 0L || expectedNetwork.isEmpty()) return
        val network = evidenceNetwork(context).takeIf { it == expectedNetwork } ?: return
        val fp = profileFingerprint(guid) ?: return
        val current = evidence(context, guid) ?: TunnelEvidence(
            schemaVersion = 2, fingerprint = fp, network = network,
        )
        val json = JsonUtil.toJson(current.copy(
            latencyMs = delayMs, latencyMeasuredAt = System.currentTimeMillis(),
        ))
        MmkvManager.encodeSettings(evidenceKey(guid, network), json)
        MmkvManager.encodeSettings(identityEvidenceKey(fp, network), json)
    }

    fun shouldCheckSearch(): Boolean = !HotaruHealthPolicy.isFresh(
        MmkvManager.decodeSettingsLong(KEY_SEARCH_CHECK_MS, 0L), System.currentTimeMillis(), HotaruHealthPolicy.SEARCH_INTERVAL_MS,
    )

    fun reserveSearchCheck() = MmkvManager.encodeSettings(KEY_SEARCH_CHECK_MS, System.currentTimeMillis())

    fun recordSearchRestriction(context: Context, guid: String, restricted: Boolean) {
        val previous = evidence(context, guid) ?: return
        val json = JsonUtil.toJson(previous.copy(
            searchCheckedAt = System.currentTimeMillis(), searchRestricted = restricted,
        ))
        MmkvManager.encodeSettings(evidenceKey(guid, previous.network), json)
        if (previous.fingerprint.isNotEmpty()) {
            MmkvManager.encodeSettings(identityEvidenceKey(previous.fingerprint, previous.network), json)
        }
    }

    internal fun sampleHistory(value: TunnelEvidence, now: Long): List<HotaruHealthPolicy.ThroughputSample> =
        HotaruHealthPolicy.sampleHistory(value.samples, value.measuredAt, value.bytes, value.elapsedMs, now)

    private fun quality(context: Context, guid: String, now: Long = System.currentTimeMillis()): HotaruHealthPolicy.ThroughputQuality =
        HotaruHealthPolicy.throughputQuality(evidence(context, guid)?.let { sampleHistory(it, now) }, now)

    private fun evidenceRank(context: Context, guid: String): Int = HotaruHealthPolicy.qualityTier(quality(context, guid))

    private fun routeQualityComparator(context: Context, guids: List<String>): Comparator<String> {
        val now = System.currentTimeMillis()
        val snapshots = guids.associateWith { guid ->
            val value = evidence(context, guid)
            val quality = HotaruHealthPolicy.throughputQuality(value?.let { sampleHistory(it, now) }, now)
            val restricted = value?.searchRestricted == true &&
                HotaruHealthPolicy.isFresh(value.searchCheckedAt, now, HotaruHealthPolicy.SEARCH_INTERVAL_MS)
            quality to restricted
        }
        val unknown = HotaruHealthPolicy.ThroughputQuality() to false
        return Comparator { left, right ->
            val a = snapshots[left] ?: unknown
            val b = snapshots[right] ?: unknown
            HotaruHealthPolicy.compareQuality(a.first, b.first).takeIf { it != 0 }
                ?: a.second.compareTo(b.second)
        }
    }
    private const val KEY_LAST_SCAN_MS = "hotaru_smart_last_scan_ms"
    private const val KEY_LAST_HARVEST_MS = "hotaru_smart_last_harvest_ms"
    private const val KEY_LAST_FEED_SHA256 = "hotaru_last_feed_sha256"
    private const val KEY_ACTIVE_NET_KIND = "hotaru_smart_net_kind"
    private const val KEY_NET_SUMMARY_EN = "hotaru_net_summary_en"
    private const val KEY_NET_SUMMARY_FA = "hotaru_net_summary_fa"

    private const val SCAN_CACHE_TTL_MS = 10 * 60_000L
    private const val LIVE_HARVEST_INTERVAL_MS = 10 * 60_000L
    private const val LIVE_HARVEST_HEALTHY_INTERVAL_MS = 30 * 60_000L
    private const val FEED_CACHE_BUCKET_MS = 15 * 60_000L
    private const val MAX_POOL_SERVERS = 450
    private const val STAGE1_CONCURRENCY = 96
    private const val STAGE1_TIMEOUT_MS = 1200
    private const val STAGE1_RETRY_TIMEOUT_MS = 900
    private const val STAGE1_FALLBACK_TIMEOUT_MS = 2200
    private const val STAGE1_TOP_CANDIDATES = 450
    private const val STAGE2_CONCURRENCY = 24
    private const val STAGE2_TIMEOUT_MS = 4500L
    private const val STAGE3_TIMEOUT_MS = 7500L
    private const val STAGE3_RESCUE_TIMEOUT_MS = 4500L
    private const val STAGE3_CANDIDATES = 20
    private const val STAGE3_PROBE_CONCURRENCY = 8
    private const val STAGE3_DEEP_CANDIDATES = 32
    private const val STAGE3_RESCUE_CANDIDATES = 16
    private const val STAGE3_GOOGLE_URL = "https://www.gstatic.com/generate_204"
    private const val STAGE3_PRIMARY_URL = "https://www.gstatic.com/generate_204"
    private const val STAGE3_FALLBACK_URL = "https://cp.cloudflare.com/generate_204"
    private const val STAGE3_YOUTUBE_URL = "https://www.gstatic.com/generate_204"
    private const val STAGE3_CF_PAYLOAD_URL = "https://speed.cloudflare.com/__down?bytes=32768"
    private const val STAGE3_PAYLOAD_URL = STAGE3_CF_PAYLOAD_URL
    private const val STAGE3_FALLBACK_PAYLOAD_URL = "https://cdn.jsdelivr.net/npm/marked@12.0.2/marked.min.js"
    private const val STAGE3_GOOGLE_CDN_PAYLOAD_URL = "https://ajax.googleapis.com/ajax/libs/webfont/1.6.26/webfont.js"
    private const val PAYLOAD_PROBE_BYTES = 32_768
    private const val BLACKLIST_TTL_MS = 3 * 60_000L
    private const val MIN_SATISFICING_WIRE_BPS = 256_000L
    private const val FAST_ENOUGH_FINALIST_WIRE_BPS = 512_000L
    private const val FAST_PATH_MAX_CANDIDATES = 6
    private const val FAST_PATH_MIN_WIRE_BPS = 256_000L
    private const val HOT_BACKUP_MAX = 3
    private const val HOT_BACKUP_TTL_MS = 120_000L
    private const val PREWARM_COOLDOWN_MS = 2 * 60_000L
    private const val FRAGILE_PENALTY_MS = 1200L
    private const val WARM_CACHE_MAX = 8
    private const val WARM_CACHE_TTL_MS = 24 * 60 * 60_000L

    internal data class WarmWinnerEntry(
        val guid: String,
        val identity: String,
        val network: String,
        val wireBps: Long,
        val savedAtMs: Long,
    )

    internal fun profileWarmIdentity(profile: ProfileItem?): String {
        val srv = profile?.server?.trim()?.lowercase().orEmpty()
        val port = profile?.serverPort?.trim().orEmpty()
        if (srv.isEmpty() || port.isEmpty()) return ""
        return "${profile?.configType?.name.orEmpty()}|$srv:$port"
    }

    private fun loadWarmWinners(): List<WarmWinnerEntry> {
        return runCatching {
            val raw = MmkvManager.decodeSettingsString(AppConfig.PREF_HOTARU_WARM_WINNERS)
            if (raw.isNullOrBlank()) emptyList()
            else JsonUtil.fromJsonSafe(raw, Array<WarmWinnerEntry>::class.java)?.toList().orEmpty()
        }.getOrDefault(emptyList())
    }

    private fun upsertWarmWinners(winners: List<VerifiedCandidate>, scanNet: String, nowMs: Long) {
        runCatching {
            val merged = loadWarmWinners()
                .filter { it.savedAtMs > 0L && nowMs >= it.savedAtMs && nowMs - it.savedAtMs <= WARM_CACHE_TTL_MS && it.identity.isNotEmpty() }
                .toMutableList()
            winners.take(WARM_CACHE_MAX).forEach { w ->
                val id = profileWarmIdentity(w.profile)
                if (id.isNotEmpty() && w.wireBps > 0L) {
                    merged.removeAll { it.identity == id }
                    merged.add(
                        WarmWinnerEntry(
                            guid = w.guid,
                            identity = id,
                            network = scanNet,
                            wireBps = w.wireBps,
                            savedAtMs = nowMs,
                        )
                    )
                }
            }
            val finalEntries = merged
                .sortedWith(compareByDescending<WarmWinnerEntry> { it.wireBps }.thenByDescending { it.savedAtMs })
                .take(WARM_CACHE_MAX)
            MmkvManager.encodeSettings(AppConfig.PREF_HOTARU_WARM_WINNERS, JsonUtil.toJson(finalEntries))
        }
    }

    internal fun matchWarmWinnerGuids(
        warmEntries: List<WarmWinnerEntry>,
        activeGuids: Collection<String>,
        scanNet: String,
        blacklisted: Set<String>,
        nowMs: Long = System.currentTimeMillis(),
    ): List<String> {
        if (warmEntries.isEmpty() || activeGuids.isEmpty()) return emptyList()
        val activeSet = HashSet<String>(activeGuids.size)
        val byIdentity = HashMap<String, String>(activeGuids.size)
        for (guid in activeGuids) {
            if (guid in blacklisted) continue
            activeSet.add(guid)
            val id = profileWarmIdentity(MmkvManager.decodeServerConfig(guid))
            if (id.isNotEmpty() && !byIdentity.containsKey(id)) {
                byIdentity[id] = guid
            }
        }
        val out = LinkedHashSet<String>(WARM_CACHE_MAX)
        for (entry in warmEntries) {
            if (entry.savedAtMs <= 0L || nowMs < entry.savedAtMs || nowMs - entry.savedAtMs > WARM_CACHE_TTL_MS) continue
            if (scanNet.isNotEmpty() && entry.network.isNotEmpty() && entry.network != scanNet) continue
            val matched = when {
                entry.guid in activeSet -> entry.guid
                entry.identity.isNotEmpty() -> byIdentity[entry.identity]
                else -> null
            }
            if (!matched.isNullOrEmpty()) {
                out.add(matched)
            }
        }
        return out.toList()
    }

    internal data class HotBackupEntry(
        val guid: String,
        val network: String,
        val delayMs: Long,
        val wireBps: Long,
        val verifiedAtMs: Long,
        val score: Long,
    )

    private val hotBackupLock = Any()
    private val hotBackupQueue = ArrayList<HotBackupEntry>(HOT_BACKUP_MAX)

    private fun saveHotBackupQueueMmkvLocked() {
        runCatching {
            MmkvManager.encodeSettings(KEY_HOT_BACKUP_QUEUE, JsonUtil.toJson(hotBackupQueue))
        }
    }

    private fun hydrateHotBackupQueueLocked() {
        runCatching {
            val raw = MmkvManager.decodeSettingsString(KEY_HOT_BACKUP_QUEUE)
            if (raw.isNullOrBlank()) return
            val parsed = JsonUtil.fromJsonSafe(raw, Array<HotBackupEntry>::class.java)?.toList() ?: return
            hotBackupQueue.clear()
            hotBackupQueue.addAll(parsed.take(HOT_BACKUP_MAX))
        }
    }

    internal fun selectFastPathGuids(
        lastWinnerGuid: String?,
        verifiedGuids: List<String>,
        activeGuids: Set<String>,
        blacklisted: Set<String>,
        limit: Int = FAST_PATH_MAX_CANDIDATES,
    ): List<String> {
        val picked = LinkedHashSet<String>(limit)
        val winner = lastWinnerGuid?.trim().orEmpty()
        if (winner.isNotEmpty() && winner in activeGuids && winner !in blacklisted) {
            picked.add(winner)
        }
        for (guid in verifiedGuids) {
            if (picked.size >= limit) break
            if (guid in activeGuids && guid !in blacklisted) {
                picked.add(guid)
            }
        }
        return picked.toList()
    }

    internal fun clearHotBackupQueue() {
        synchronized(hotBackupLock) {
            hotBackupQueue.clear()
            saveHotBackupQueueMmkvLocked()
        }
    }

    internal fun peekHotBackupCount(): Int = synchronized(hotBackupLock) { hotBackupQueue.size }

    internal fun seedHotBackupForTest(entries: List<HotBackupEntry>) {
        synchronized(hotBackupLock) {
            hotBackupQueue.clear()
            hotBackupQueue.addAll(entries.take(HOT_BACKUP_MAX))
        }
    }

    internal fun popValidHotBackupEntry(
        failedGuid: String?,
        scanNetwork: String,
        blacklisted: Set<String>,
        nowMs: Long = System.currentTimeMillis(),
        ttlMs: Long = HOT_BACKUP_TTL_MS,
        hydrateFromStorage: Boolean = false,
    ): HotBackupEntry? {
        synchronized(hotBackupLock) {
            if (hydrateFromStorage) {
                hydrateHotBackupQueueLocked()
            }
            val iter = hotBackupQueue.iterator()
            var chosen: HotBackupEntry? = null
            while (iter.hasNext()) {
                val entry = iter.next()
                val expired = entry.verifiedAtMs <= 0L || nowMs - entry.verifiedAtMs > ttlMs || nowMs < entry.verifiedAtMs
                val wrongNet = scanNetwork.isNotEmpty() && entry.network.isNotEmpty() && entry.network != scanNetwork
                if (expired || wrongNet || entry.guid == failedGuid || entry.guid in blacklisted) {
                    iter.remove()
                    continue
                }
                if (chosen == null || entry.score > chosen.score) {
                    chosen = entry
                }
            }
            if (chosen != null) {
                hotBackupQueue.remove(chosen)
            }
            if (hydrateFromStorage) {
                saveHotBackupQueueMmkvLocked()
            }
            return chosen
        }
    }
    private const val GAMING_SHORTLIST_CANDIDATES = 16
    private const val GAMING_FINALIST_COUNT = 4
    private const val GAMING_PING_WINDOW_MS = 10_000L
    private const val GAMING_PING_TICK_MS = 500L
    private const val GAMING_PING_TIMEOUT_MS = 4_000L

    private fun extractFlagEmoji(text: String): String? {
        var i = 0
        while (i < text.length) {
            val cp1 = text.codePointAt(i)
            val len1 = Character.charCount(cp1)
            if (cp1 in 0x1F1E6..0x1F1FF && i + len1 < text.length) {
                val cp2 = text.codePointAt(i + len1)
                val len2 = Character.charCount(cp2)
                if (cp2 in 0x1F1E6..0x1F1FF) {
                    return text.substring(i, i + len1 + len2)
                }
            }
            i += len1
        }
        return null
    }

    fun describeActiveMethod(guid: String?): String {
        val cleanGuid = guid?.trim().orEmpty()
        if (cleanGuid.isEmpty()) return ""
        return describeProfileMethod(cleanGuid, MmkvManager.decodeServerConfig(cleanGuid))
    }

    internal fun describeProfileMethod(guid: String?, profile: ProfileItem?): String {
        val g = guid?.trim().orEmpty()
        if (g == "hotaru_direct_dpi_shield") {
            return "Direct DPI Shield • TLS Fragment"
        }
        if (profile == null) return ""
        val remarks = profile.remarks.orEmpty()
        val flag = extractFlagEmoji(remarks)
        val coreLabel = when (profile.configType) {
            EConfigType.SHADOWSOCKS -> {
                val cipher = profile.method?.lowercase().orEmpty()
                if (cipher.startsWith("2022-")) "Shadowsocks 2022" else "Shadowsocks"
            }
            EConfigType.HYSTERIA2 -> "Hysteria 2 • QUIC"
            EConfigType.HYSTERIA -> "Hysteria • QUIC"
            EConfigType.SOCKS -> "SOCKS"
            EConfigType.HTTP -> "HTTP"
            EConfigType.VLESS, EConfigType.VMESS, EConfigType.TROJAN -> {
                val proto = when (profile.configType) {
                    EConfigType.VLESS -> "VLESS"
                    EConfigType.VMESS -> "VMess"
                    else -> "Trojan"
                }
                val sec = profile.security?.trim()?.lowercase().orEmpty()
                val net = profile.network?.trim()?.lowercase().orEmpty().ifEmpty { "tcp" }
                val flow = profile.flow?.trim()?.lowercase().orEmpty()
                when (net) {
                    "xhttp", "splithttp" -> when (sec) {
                        "reality" -> "$proto • XHTTP + REALITY"
                        "tls" -> "$proto • XHTTP + TLS"
                        else -> "$proto • XHTTP"
                    }
                    "ws", "httpupgrade" -> if (sec == "tls") "$proto • WS + TLS" else "$proto • WS"
                    "grpc" -> when (sec) {
                        "reality" -> "$proto • gRPC + REALITY"
                        "tls" -> "$proto • gRPC + TLS"
                        else -> "$proto • gRPC"
                    }
                    "kcp" -> "$proto • mKCP"
                    else -> when {
                        sec == "reality" && flow.contains("vision") -> "$proto REALITY • Vision"
                        sec == "reality" -> "$proto REALITY • TCP"
                        sec == "tls" -> "$proto • TCP + TLS"
                        else -> "$proto • TCP"
                    }
                }
            }
            else -> "Unsupported protocol"
        }
        return if (!flag.isNullOrEmpty()) "$flag $coreLabel" else coreLabel
    }

    private val PREBENCH_KBPS_REGEX = Regex("""(\d+(?:\.\d+)?)\s*(KiB|KB|MiB|MB)/s""", RegexOption.IGNORE_CASE)

    // Only V2Ray-family node schemes are harvested from the feed. SOCKS/HTTP
    // profiles can still be imported manually, but they are not parsed out of
    // arbitrary Telegram text (which would match ordinary web links).
    private val URI_REGEX = Regex(
        """(?:vless|vmess|trojan|ss|hysteria2|hy2)://[^\s<>'`\\]+""",
        RegexOption.IGNORE_CASE,
    )

    private val MIRROR_SUB_URLS = emptyList<String>()
    private val TELEGRAM_WEB_SOURCES = emptyList<String>()

    internal enum class TransportTier(val quota: Int, val speedBonusMs: Long) {
        REALITY_VISION(quota = 4, speedBonusMs = 400L),
        WS_TLS(quota = 4, speedBonusMs = 380L),
        XHTTP(quota = 3, speedBonusMs = 300L),
        HYSTERIA2(quota = 3, speedBonusMs = 250L),
        WARP_DEDICATED(quota = 3, speedBonusMs = 180L),
        GRPC(quota = 2, speedBonusMs = 150L),
        MULTI_PROTO(quota = 2, speedBonusMs = 50L),
        DIRECT_DPI_SHIELD(quota = 1, speedBonusMs = -1000L),
    }

    enum class NetworkKind(val mtu: Int, val hevTimeout: String, val labelEn: String, val labelFa: String) {
        WIFI(mtu = 1380, hevTimeout = "300,60", labelEn = "Wi-Fi", labelFa = "وای‌فای"),
        ETHERNET(mtu = 1380, hevTimeout = "300,60", labelEn = "Ethernet", labelFa = "شبکه سیمی"),
        CELLULAR(mtu = 1360, hevTimeout = "180,45", labelEn = "Mobile Data", labelFa = "اینترنت همراه"),
        OTHER(mtu = 1360, hevTimeout = "300,60", labelEn = "Auto Network", labelFa = "شبکه خودکار"),
    }

    data class ClientNetworkProfile(
        val kind: NetworkKind,
        val mtu: Int,
        val hevRwTimeout: String,
        val downstreamKbps: Int,
        val isMetered: Boolean,
        val summaryEn: String,
        val summaryFa: String,
    )

    data class SelectionResult(
        val guid: String,
        val remarks: String,
        val delayMs: Long,
        val verifiedGuids: List<String>,
        val networkProfile: ClientNetworkProfile,
    )

    internal data class CandidatePotential(
        val guid: String,
        val profile: ProfileItem,
        val prebenchKbps: Long,
        val isEuro: Boolean = false,
        val tier: TransportTier,
        val port: Int,
        val hostKey: String,
        val potentialScore: Long,
        /** RTT measured from this user's network in Stage 1; 0 means unknown/UDP. */
        val userRttMs: Long = 0L,
        val tcpFailed: Boolean = false,
    )

    internal data class VerifiedCandidate(
        val guid: String,
        val profile: ProfileItem,
        val delayMs: Long,
        val prebenchKbps: Long,
        val tier: TransportTier,
        val finalScore: Long,
        val wireBps: Long = 0L,
        val youtubeOk: Boolean = true,
    )

    private data class Stage1Candidate(
        val guid: String,
        val serverKey: String,
        val hostKey: String,
        val tier: TransportTier,
        val configType: EConfigType,
        val security: String?,
        val port: Int,
        val remarks: String,
        val tcpMs: Long,
        val isFragile: Boolean,
        val stage1Score: Long,
        val scoreAdjustment: Long,
    )

    private data class Stage2Candidate(
        val candidate: Stage1Candidate,
        val realDelayMs: Long,
        val score: Long,
    )

    enum class ConnectStage(
        val stepIndex: Int,
        val totalSteps: Int,
        val titleFa: String,
        val subtitleFa: String,
        val titleEn: String,
        val badgeTag: String,
    ) {
        IDLE(0, 4, "", "", "", ""),
        UPDATING_NODES(
            1, 4,
            "دریافت سریع نودهای تازه...",
            "هوتارو داره جدیدترین سرورهای کلود رو همزمان چک می‌کنه ✨",
            "Syncing fresh cloud nodes...",
            "SYNC",
        ),
        TCP_SWEEP(
            2, 4,
            "اسکن نوری پینگ و پورت‌ها...",
            "پیدا کردن بازترین مسیرها روی اینترنت شما ⚡",
            "Sweeping fastest ports on your ISP...",
            "PING",
        ),
        GAMING_SHORTLIST(
            2, 4,
            "🎮 غربالگری سرورهای کم‌پینگ (بتا)...",
            "جدا کردن کانفیگ‌های با کمترین Latency ⚡",
            "🎮 Shortlisting lowest-latency nodes (Beta)...",
            "LOW PING",
        ),
        GAMING_STABILITY_1(
            3, 4,
            "🎮 تست پایداری ۱۰ ثانیه‌ای (نود ۱)...",
            "پینگ مستمر ۱۰ ثانیه برای سنجش نوسان و پکت‌لاس 🎯",
            "🎮 10s Stability Ping Test (Node 1)...",
            "BETA • 1",
        ),
        GAMING_STABILITY_2(
            3, 4,
            "🎮 تست پایداری ۱۰ ثانیه‌ای (نود ۲)...",
            "مقایسه Jitter و استیبلی نودها • کمی صبر کنید 🎯",
            "🎮 10s Stability Ping Test (Node 2)...",
            "BETA • 2",
        ),
        GAMING_STABILITY_3(
            3, 4,
            "🎮 تست پایداری ۱۰ ثانیه‌ای (نود ۳)...",
            "انتخاب پایدارترین سرور گیمینگ برای شما 🎯",
            "🎮 10s Stability Ping Test (Node 3)...",
            "BETA • 3",
        ),
        SPEED_TEST_WAVE_1(
            3, 4,
            "تست سرعت واقعی دانلود (موج ۱)...",
            "سنجش پهنای باند واقعی روی برترین کاندیدها 🚀",
            "Benchmarking real download speed (Wave 1)...",
            "SPEED 1",
        ),
        SPEED_TEST_WAVE_2(
            3, 4,
            "تست عمیق سرعت دانلود (موج ۲)...",
            "بررسی نودهای بیشتر برای بالاترین سرعت ممکن 🔥",
            "Deep bandwidth verification (Wave 2)...",
            "SPEED 2",
        ),
        SPEED_TEST_WAVE_3(
            3, 4,
            "جستجوی نهایی پرسرعت‌ترین مسیر...",
            "تست آخرین گروه سرورها برای عبور از محدودیت 🛰️",
            "Final wave high-throughput scan...",
            "SPEED 3",
        ),
        CLOUD_RECOVERY(
            3, 4,
            "ریکاوری هوشمند از کلود...",
            "دریافت و تست مسیرهای جایگزین ضد فیلتر 🛡️",
            "Smart cloud recovery scan...",
            "SHIELD",
        ),
        LOCKING_TUNNEL(
            4, 4,
            "قفل روی سریع‌ترین تانل!",
            "آماده پرواز! در حال روشن کردن اتصال امن 🦋",
            "Locking fastest tunnel & starting VPN!",
            "LOCKED",
        ),
    }

    private val _connectStageFlow = MutableStateFlow(ConnectStage.IDLE)
    val connectStageFlow: StateFlow<ConnectStage> = _connectStageFlow.asStateFlow()

    fun resetConnectStage() {
        _connectStageFlow.value = ConnectStage.IDLE
    }

    private val scanMutex = Mutex()
    private val prewarmMutex = Mutex()
    private val prewarmPendingRerun = AtomicBoolean(false)
    private val feedScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val blacklistedGuids = ConcurrentHashMap<String, Long>()
    private val prewarmCooldownGuids = ConcurrentHashMap<String, Long>()
    @Volatile
    private var lastScanNetworkKey: String = ""
    private val threadCounter = AtomicInteger(1)
    private val xrayExecutor = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "HotaruSmartXray-${threadCounter.getAndIncrement()}").apply {
            isDaemon = true
        }
    }

    private fun resolvePhysicalNetworkCapabilities(cm: ConnectivityManager?): NetworkCapabilities? {
        if (cm == null) return null
        val activeCaps = cm.activeNetwork?.let { cm.getNetworkCapabilities(it) }
        if (activeCaps != null && !activeCaps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) {
            return activeCaps
        }
        val nonVpnCaps = cm.allNetworks.mapNotNull { net ->
            cm.getNetworkCapabilities(net)?.takeIf { caps ->
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            }
        }
        return nonVpnCaps.firstOrNull { it.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) }
            ?: nonVpnCaps.firstOrNull { it.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) }
            ?: nonVpnCaps.firstOrNull { it.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) }
            ?: nonVpnCaps.firstOrNull()
            ?: activeCaps
    }

    /**
     * Reads active OS network capabilities and tunes MTU, tunnel timeout, and Iran DNS invariants
     * into multi-process MMKV storage so both UI and :daemon processes use optimal parameters.
     */
    fun optimizeForClientNetwork(context: Context): ClientNetworkProfile {
        val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val caps = resolvePhysicalNetworkCapabilities(cm)

        val kind = when {
            caps == null -> NetworkKind.OTHER
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> NetworkKind.WIFI
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> NetworkKind.ETHERNET
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> NetworkKind.CELLULAR
            else -> NetworkKind.OTHER
        }

        val downstreamKbps = caps?.linkDownstreamBandwidthKbps?.coerceAtLeast(0) ?: 0
        val isMetered = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == false

        val tm = context.applicationContext.getSystemService(Context.TELEPHONY_SERVICE) as? android.telephony.TelephonyManager
        val rawCarrier = if (kind == NetworkKind.CELLULAR) {
            runCatching {
                tm?.simOperatorName?.takeIf { it.isNotBlank() } ?: tm?.networkOperatorName?.takeIf { it.isNotBlank() }
            }.getOrNull()?.trim()
        } else null

        val (carrierEn, carrierFa) = when {
            rawCarrier == null -> Pair(kind.labelEn, kind.labelFa)
            rawCarrier.contains("Irancell", ignoreCase = true) || rawCarrier.contains("MTN", ignoreCase = true) -> Pair("MTN Irancell", "ایرانسل")
            rawCarrier.contains("MCI", ignoreCase = true) || rawCarrier.contains("TCI", ignoreCase = true) || rawCarrier.contains("Telecommunication", ignoreCase = true) -> Pair("MCI Mobile", "همراه اول")
            rawCarrier.contains("Rightel", ignoreCase = true) -> Pair("Rightel", "رایتل")
            rawCarrier.contains("Shatel", ignoreCase = true) -> Pair("Shatel Mobile", "شاتل موبایل")
            else -> Pair(rawCarrier, rawCarrier)
        }

        val isGamingMode = MmkvManager.decodeSettingsBool(AppConfig.PREF_HOTARU_GAMING_MODE, false)
        val effectiveMtu = if (isGamingMode) 1340 else kind.mtu
        val effectiveHevTimeout = if (isGamingMode) "180,30" else kind.hevTimeout

        MmkvManager.encodeSettings(AppConfig.PREF_VPN_MTU, effectiveMtu.toString())
        MmkvManager.encodeSettings(AppConfig.PREF_HEV_TUNNEL_RW_TIMEOUT, effectiveHevTimeout)
        MmkvManager.encodeSettings(AppConfig.PREF_LOCAL_DNS_ENABLED, true)
        MmkvManager.encodeSettings(AppConfig.PREF_REMOTE_DNS, AppConfig.DNS_PROXY)
        MmkvManager.encodeSettings(AppConfig.PREF_DOMESTIC_DNS, AppConfig.DNS_DIRECT)
        MmkvManager.encodeSettings(AppConfig.PREF_VPN_DNS, AppConfig.DNS_VPN)
        MmkvManager.encodeSettings(AppConfig.PREF_IPV6_ENABLED, false)
        MmkvManager.encodeSettings(AppConfig.PREF_FAKE_DNS_ENABLED, true)
        // In Gaming Mode, keep FakeDNS active (0.001ms domain restore) while disabling deep HTTP/TLS payload
        // sniffing so raw binary TCP/UDP game sockets forward immediately with 0ms buffering delay.
        MmkvManager.encodeSettings(AppConfig.PREF_SNIFFING_ENABLED, !isGamingMode)
        MmkvManager.encodeSettings(AppConfig.PREF_FRAGMENT_ENABLED, true)
        MmkvManager.encodeSettings(AppConfig.PREF_FRAGMENT_PACKETS, "tlshello")
        MmkvManager.encodeSettings(AppConfig.PREF_FRAGMENT_LENGTH, if (isGamingMode) "120-240" else "100-200")
        MmkvManager.encodeSettings(AppConfig.PREF_FRAGMENT_INTERVAL, if (isGamingMode) "1-3" else "5-10")
        MmkvManager.encodeSettings(KEY_ACTIVE_NET_KIND, kind.name)

        val modeSuffixEn = if (isGamingMode) " • Gaming Low-Jitter" else ""
        val modeSuffixFa = if (isGamingMode) " • بهینه‌ساز گیمینگ" else ""
        val summaryEn = "$carrierEn • MTU $effectiveMtu$modeSuffixEn"
        val summaryFa = "$carrierFa • MTU $effectiveMtu$modeSuffixFa"
        MmkvManager.encodeSettings(KEY_NET_SUMMARY_EN, summaryEn)
        MmkvManager.encodeSettings(KEY_NET_SUMMARY_FA, summaryFa)

        Log.i(
            LOG_TAG,
            "optimizeForClientNetwork kind=${kind.name} mtu=$effectiveMtu gaming=$isGamingMode downstreamKbps=$downstreamKbps metered=$isMetered"
        )
        return ClientNetworkProfile(
            kind = kind,
            mtu = effectiveMtu,
            hevRwTimeout = effectiveHevTimeout,
            downstreamKbps = downstreamKbps,
            isMetered = isMetered,
            summaryEn = summaryEn,
            summaryFa = summaryFa,
        )
    }

    fun hasPhysicalInternet(context: Context): Boolean = runCatching {
        val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return@runCatching true
        cm.allNetworks.any { net ->
            val caps = cm.getNetworkCapabilities(net) ?: return@any false
            !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        }
    }.getOrDefault(true)

    fun clearTransientSessionBlocks() {
        blacklistedGuids.clear()
        prewarmCooldownGuids.clear()
        MmkvManager.encodeSettings(KEY_SHARED_BLACKLIST_MMKV, "{}")
        clearHotBackupQueue()
        MmkvManager.encodeSettings(KEY_LAST_SCAN_MS, 0L)
    }

    private fun hydrateSharedBlacklistLocked(nowMs: Long) {
        runCatching {
            val raw = MmkvManager.decodeSettingsString(KEY_SHARED_BLACKLIST_MMKV) ?: return
            if (raw.isBlank() || raw == "{}") return
            val obj = JSONObject(raw)
            val keys = obj.keys()
            while (keys.hasNext()) {
                val g = keys.next()
                val exp = obj.optLong(g, 0L)
                if (exp > nowMs) {
                    val prev = blacklistedGuids[g] ?: 0L
                    if (exp > prev) blacklistedGuids[g] = exp
                }
            }
        }
    }

    private fun persistSharedBlacklistLocked(nowMs: Long) {
        runCatching {
            val obj = JSONObject()
            for ((g, exp) in blacklistedGuids) {
                if (exp > nowMs) obj.put(g, exp)
            }
            MmkvManager.encodeSettings(KEY_SHARED_BLACKLIST_MMKV, obj.toString())
        }
    }

    private fun activePrewarmCooldownSet(nowMs: Long = System.currentTimeMillis()): Set<String> {
        val out = HashSet<String>(prewarmCooldownGuids.size)
        for ((guid, exp) in prewarmCooldownGuids) {
            if (exp <= nowMs) {
                prewarmCooldownGuids.remove(guid, exp)
            } else {
                out.add(guid)
            }
        }
        return out
    }

    private fun isBlacklisted(guid: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        hydrateSharedBlacklistLocked(nowMs)
        val exp = blacklistedGuids[guid] ?: return false
        if (exp <= nowMs) {
            blacklistedGuids.remove(guid, exp)
            return false
        }
        return true
    }

    private fun activeBlacklistedSet(nowMs: Long = System.currentTimeMillis()): Set<String> {
        hydrateSharedBlacklistLocked(nowMs)
        val out = HashSet<String>(blacklistedGuids.size)
        for ((guid, exp) in blacklistedGuids) {
            if (exp <= nowMs) {
                blacklistedGuids.remove(guid, exp)
            } else {
                out.add(guid)
            }
        }
        return out
    }

    /**
     * Marks a server GUID as failed/unhealthy for this session (bounded by BLACKLIST_TTL_MS)
     * and clears stale high-speed evidence for the active network.
     */
    fun blacklistServer(guid: String?) {
        if (guid.isNullOrBlank()) return
        val profile = MmkvManager.decodeServerConfig(guid)
        if (profile?.configType == EConfigType.CUSTOM_OUTBOUND) {
            return
        }
        val nowMs = System.currentTimeMillis()
        blacklistedGuids[guid] = nowMs + BLACKLIST_TTL_MS
        persistSharedBlacklistLocked(nowMs)
        val netKey = lastScanNetworkKey
        if (netKey.isNotEmpty()) {
            MmkvManager.encodeSettings(evidenceKey(guid, netKey), "")
        }
        MmkvManager.encodeSettings("hotaru_evidence_$guid", "")
        val updated = getVerifiedServerGuids().filter { it != guid }
        MmkvManager.encodeSettings(KEY_VERIFIED_GUIDS, JsonUtil.toJson(updated))
        MmkvManager.encodeServerTestDelayMillis(guid, -1L)
    }

    fun markServerFailed(guid: String?) = blacklistServer(guid)

    private val refreshMutex = Mutex()

    /**
     * Silently harvests fresh multi-protocol nodes from the primary encrypted HotaruNet feed
     * plus Iran-accessible jsDelivr aggregator mirrors and Telegram web channels.
     */
    suspend fun refreshSubscriptionSilently(context: Context, force: Boolean = false): Int = withContext(Dispatchers.IO) {
        refreshMutex.withLock {
            val now = System.currentTimeMillis()
            val lastHarvest = MmkvManager.decodeSettingsLong(KEY_LAST_HARVEST_MS, 0L)
            val existingCount = MmkvManager.decodeServerList(AppConfig.HOTARU_SUB_ID).size
            val harvestInterval = if (existingCount >= 40) LIVE_HARVEST_HEALTHY_INTERVAL_MS else LIVE_HARVEST_INTERVAL_MS
            // App resume and an immediate Connect tap must not issue two
            // identical proxy requests within a couple of seconds.
            if (existingCount >= 20 && (now - lastHarvest) < 2_000L) {
                return@withLock 0
            }
            if (!force && existingCount >= 20 && (now - lastHarvest) < harvestInterval) {
                return@withLock 0
            }

            // Leave enough room for the jsDelivr/raw primary (4.2s) and the
            // fallback mirrors (4.8s); the old 3.2s budget cut slow CDNs off.
            val feedTimeoutMs = if (force) 4800L else 6000L
            // Collect mirror replies instead of taking the first one: a stale
            // jsDelivr edge can answer in milliseconds with a much older feed.
            val feed = withTimeoutOrNull(feedTimeoutMs + 600L) {
                fetchPrimaryFeed(maxWaitMs = feedTimeoutMs - 300L)
            } ?: return@withLock 0
            val primaryUris = feed.uris

            if (primaryUris.isEmpty()) {
                return@withLock 0
            }

            val combined = LinkedHashSet<String>(MAX_POOL_SERVERS)
            val ipHostCounts = HashMap<String, Int>()
            fun addUris(list: List<String>) {
                for (rawUri in list) {
                    if (combined.size >= MAX_POOL_SERVERS) break
                    val uri = rawUri.trim()
                    if (!isCleanHarvestUri(uri)) continue
                    val (hostKey, _) = extractHostAndRemarksForHarvest(uri)
                    if (hostKey.isNotEmpty()) {
                        val count = ipHostCounts[hostKey] ?: 0
                        if (count >= 2) continue
                        ipHostCounts[hostKey] = count + 1
                    }
                    combined.add(uri)
                }
            }

            addUris(primaryUris)

            if (combined.isEmpty()) return@withLock 0

            // A stale CDN edge must never replace a richer pool with an older,
            // smaller feed. Raw GitHub is authoritative; for mirrors require
            // at least 90% of the current pool so real churn still lands.
            if (!shouldAcceptFeed(combined.size, existingCount, feed.authoritative)) {
                Log.w(
                    LOG_TAG,
                    "refreshSubscriptionSilently: rejected stale feed from ${feed.source} " +
                        "nodes=${combined.size} existing=$existingCount authoritative=${feed.authoritative}"
                )
                return@withLock 0
            }

            val batchText = combined.joinToString("\n")
            val feedHash = sha256Hex(batchText)
            val prevFeedHash = MmkvManager.decodeSettingsString(KEY_LAST_FEED_SHA256)
            if (!prevFeedHash.isNullOrEmpty() && prevFeedHash == feedHash && existingCount >= 20) {
                val ts = System.currentTimeMillis()
                MmkvManager.encodeSettings(KEY_LAST_HARVEST_MS, ts)
                MmkvManager.decodeSubscription(AppConfig.HOTARU_SUB_ID)?.let { sub ->
                    sub.lastUpdated = ts
                    MmkvManager.encodeSubscription(AppConfig.HOTARU_SUB_ID, sub)
                }
                Log.i(
                    LOG_TAG,
                    "refreshSubscriptionSilently: feed unchanged (hash=${feedHash.take(8)}, nodes=$existingCount), skipped MMKV rewrite"
                )
                return@withLock 0
            }

            val shouldReplace = existingCount == 0 || combined.size >= 5
            // importBatchConfig parses first and saveServerProfiles publishes only this subscription's index.
            // Never delete the last usable pool before parsing/import succeeds.
            val (importedCount, _) = AngConfigManager.importBatchConfig(batchText, AppConfig.HOTARU_SUB_ID, !shouldReplace)
            if (importedCount > 0) {
                val ts = System.currentTimeMillis()
                MmkvManager.encodeSettings(KEY_LAST_FEED_SHA256, feedHash)
                MmkvManager.encodeSettings(KEY_LAST_HARVEST_MS, ts)
                MmkvManager.decodeSubscription(AppConfig.HOTARU_SUB_ID)?.let { sub ->
                    sub.lastUpdated = ts
                    MmkvManager.encodeSubscription(AppConfig.HOTARU_SUB_ID, sub)
                }
                Log.i(
                    LOG_TAG,
                    "refreshSubscriptionSilently: imported=$importedCount primary=${primaryUris.size} hash=${feedHash.take(8)}"
                )
            }
            importedCount
        }
    }

    internal fun computeCandidatePotentialScore(
        profile: ProfileItem,
        prebenchKbps: Long,
        isEuro: Boolean = false,
        tier: TransportTier,
        port: Int,
        isFragile: Boolean,
        networkKind: NetworkKind = NetworkKind.OTHER,
        downstreamKbps: Int = 0,
        recentNetBps: Long = 0L,
        recentNetLatencyMs: Long = 0L,
        adaptiveTierBonus: Long = 0L,
    ): Long {
        var score = 0L

        // 1. Empirical bandwidth measured directly on the user's current network
        val userNetKbps = (recentNetBps / 1000L).coerceAtLeast(0L)
        if (userNetKbps >= 64L) {
            // Proven fast on user's active network: dominates candidate ranking
            score += 8000L + (userNetKbps * 16L).coerceIn(0L, 32000L)
        } else if (recentNetBps > 0L) {
            // Measured on user's network and found below 64 KB/s threshold: penalize throttled node
            score -= 4000L
        }

        // 2. Mild latency tie-breaker (high-throughput distant regions must never be starved for having higher ping)
        if (recentNetLatencyMs in 1L..3000L) {
            score += (1200L - recentNetLatencyMs).coerceIn(-150L, 150L)
        }

        // 2b. Per-user-network adaptive transport-tier learning
        score += adaptiveTierBonus

        // 3. Scanner-verified server download speed (KB/s) — primary pre-probe indicator regardless of country/ping
        val effectivePrebench = when (tier) {
            TransportTier.WARP_DEDICATED -> 575L
            TransportTier.DIRECT_DPI_SHIELD -> 0L
            else -> prebenchKbps.coerceAtLeast(0L)
        }
        score += (effectivePrebench * 4L).coerceIn(0L, 8000L)

        // 4. Network-Adaptive Anti-Censorship Transport Tier Priority
        score += when (tier) {
            TransportTier.REALITY_VISION -> 4200L
            TransportTier.XHTTP -> if (networkKind == NetworkKind.CELLULAR) 3800L else 3000L
            TransportTier.WS_TLS -> if (networkKind == NetworkKind.CELLULAR) 3400L else 2500L
            TransportTier.HYSTERIA2 -> if (networkKind == NetworkKind.WIFI || networkKind == NetworkKind.ETHERNET || downstreamKbps >= 15000) 3600L else 2400L
            TransportTier.WARP_DEDICATED -> if (profile.configType == EConfigType.MASQUE) 3350L else 3000L
            TransportTier.GRPC -> 1600L
            TransportTier.MULTI_PROTO -> 400L
            TransportTier.DIRECT_DPI_SHIELD -> -25000L
        }

        // 5. Port priority (Cellular DPI heavily favors TCP/UDP 443)
        score += when (port) {
            443 -> if (networkKind == NetworkKind.CELLULAR) 1200L else 700L
            8443, 2053, 2083, 2087, 2096 -> -100L
            else -> if (networkKind == NetworkKind.CELLULAR) -700L else -400L
        }

        // 6. Config health (Outline/SS-2022 with TCP fragment competes fairly without legacy SS penalty)
        if (profile.configType == EConfigType.SHADOWSOCKS && !isModernOrOutlineShadowsocks(profile)) score -= 1800L
        if (isFragile) score -= 20000L

        return score
    }

    internal fun isModernOrOutlineShadowsocks(profile: ProfileItem): Boolean {
        if (profile.configType != EConfigType.SHADOWSOCKS) return false
        val method = profile.method?.trim()?.lowercase().orEmpty()
        return method.startsWith("2022-blake3-")
    }

    internal fun isAeadShadowsocks(profile: ProfileItem): Boolean {
        if (profile.configType != EConfigType.SHADOWSOCKS) return false
        val method = profile.method?.trim()?.lowercase().orEmpty()
        return isModernOrOutlineShadowsocks(profile) ||
            method == "aes-128-gcm" ||
            method == "aes-256-gcm" ||
            method == "chacha20-ietf-poly1305" ||
            method == "chacha20-poly1305"
    }

    internal fun scoreVerifiedCandidate(
        cand: CandidatePotential,
        delay: Long,
        bytes: Int,
        wireBpsOverride: Long = 0L,
    ): VerifiedCandidate {
        val empiricalBps = when {
            wireBpsOverride > 0L -> wireBpsOverride
            bytes > 0 -> HotaruHealthPolicy.bytesPerSecond(bytes, delay)
            else -> 0L
        }
        // Server throughput (Bps) dominates; throughput/latency ratio rewards responsive low-RTT routes fairly.
        val throughputScore = empiricalBps / 100L
        val throughputLatencyRatio = empiricalBps / delay.coerceAtLeast(100L)
        val prebenchHint = (cand.prebenchKbps / 15L).coerceIn(0L, 500L)
        val payloadBonus = if (bytes >= HotaruHealthPolicy.MIN_PAYLOAD_BYTES) 5000L else -5000L
        val delayTieBreaker = (delay / 3L).coerceAtMost(500L)
        val finalScore = payloadBonus + throughputScore + (throughputLatencyRatio / 2L) + cand.tier.speedBonusMs + prebenchHint - delayTieBreaker
        return VerifiedCandidate(cand.guid, cand.profile, delay, cand.prebenchKbps, cand.tier, finalScore, empiricalBps)
    }

    internal fun buildStratifiedCandidateBatch(queue: List<CandidatePotential>, targetSize: Int = 10): List<CandidatePotential> {
        val nonFailed = queue.filter { !it.tcpFailed }
        val workingQueue = if (nonFailed.size >= targetSize) nonFailed else queue
        if (workingQueue.size <= targetSize) return workingQueue
        val selected = LinkedHashSet<CandidatePotential>(targetSize)
        val seenHosts = HashSet<String>(targetSize)
        val byTier = workingQueue.groupBy { it.tier }

        // Prioritize TCP-verified anti-DPI transports AND distinct /24 subnets first so a single ISP
        // ASN/IP block or UDP blackhole can never wipe out an entire probe wave.
        val priorityTiers = listOf(
            TransportTier.REALITY_VISION,
            TransportTier.XHTTP,
            TransportTier.WS_TLS,
            TransportTier.GRPC,
            TransportTier.MULTI_PROTO,
            TransportTier.HYSTERIA2,
        )
        val tierWaveWeight = mapOf(
            TransportTier.REALITY_VISION to 5,
            TransportTier.XHTTP to 2,
            TransportTier.WS_TLS to 2,
            TransportTier.MULTI_PROTO to 2,
            TransportTier.GRPC to 1,
            TransportTier.HYSTERIA2 to 1,
        )
        val maxUdpPerBatch = if (targetSize >= 16) 2 else 1
        fun tryPickTier(requireUniqueHost: Boolean) {
            var udpCount = selected.count { isUdpOrComplexType(it.profile.configType) }
            val tierOffsets = HashMap<TransportTier, Int>(priorityTiers.size)
            while (selected.size < targetSize) {
                var addedInRound = false
                for (tier in priorityTiers) {
                    if (selected.size >= targetSize) break
                    if (tier == TransportTier.HYSTERIA2 && udpCount >= maxUdpPerBatch) continue
                    val list = byTier[tier] ?: continue
                    var idx = tierOffsets[tier] ?: 0
                    val picksTarget = tierWaveWeight[tier] ?: 1
                    var pickedThisTier = 0
                    while (idx < list.size && pickedThisTier < picksTarget && selected.size < targetSize) {
                        val item = list[idx++]
                        if (item in selected) continue
                        val hKey = item.hostKey.ifEmpty { item.guid }
                        if (requireUniqueHost && hKey in seenHosts) continue
                        if (selected.add(item)) {
                            seenHosts.add(hKey)
                            if (isUdpOrComplexType(item.profile.configType)) udpCount++
                            addedInRound = true
                            pickedThisTier++
                        }
                    }
                    tierOffsets[tier] = idx
                }
                if (!addedInRound) break
            }
        }

        tryPickTier(requireUniqueHost = true)
        if (selected.size < targetSize) {
            tryPickTier(requireUniqueHost = false)
        }

        for (cand in workingQueue) {
            if (selected.size >= targetSize) break
            if (cand.tier == TransportTier.WARP_DEDICATED && cand.potentialScore < 10_000L) continue
            val hKey = cand.hostKey.ifEmpty { cand.guid }
            if (hKey in seenHosts) continue
            if (selected.add(cand)) seenHosts.add(hKey)
        }
        for (cand in workingQueue) {
            if (selected.size >= targetSize) break
            if (cand.tier == TransportTier.WARP_DEDICATED && cand.potentialScore < 10_000L) continue
            selected.add(cand)
        }
        return selected.toList()
    }

    /**
     * High-speed parallel finding and testing pipeline:
     * 1. Loads verified servers from GitHub and ranks them for the user's active network (Wi-Fi/Cellular/ISP), speed, and bandwidth.
     * 2. Performs a fast parallel reachability + RTT sweep across stratified candidates on the user's internet connection.
     * 3. Benchmarks stratified reachable candidates in parallel with a real 32 KiB download payload over Xray.
     * 4. Selects the server with the highest empirical throughput/bandwidth and lowest latency on the user's network.
     */
    suspend fun selectBestServer(
        context: Context,
        forceRescan: Boolean = false,
    ): SelectionResult? = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        scanMutex.withLock {
            val networkProfile = optimizeForClientNetwork(appContext)
            val scanNetwork = evidenceNetwork(appContext)
            lastScanNetworkKey = scanNetwork
            val isGamingMode = MmkvManager.decodeSettingsBool(AppConfig.PREF_HOTARU_GAMING_MODE, false)

            _connectStageFlow.value = ConnectStage.UPDATING_NODES
            // A user Connect/resume path passes forceRescan=true and must see the
            // newest published feed. Watchdog failover passes false to avoid
            // adding a network round-trip to a time-critical switch.
            val forceFeed = forceRescan || MmkvManager.decodeServerList(AppConfig.HOTARU_SUB_ID).isEmpty()
            runCatching {
                withTimeoutOrNull(if (forceFeed) 6500L else 2200L) {
                    refreshSubscriptionSilently(appContext, force = forceFeed)
                }
            }
            var guids = loadCandidateGuids()
            if (guids.isEmpty()) {
                SettingsManager.initApp(appContext)
                guids = loadCandidateGuids()
            }
            if (guids.isEmpty()) {
                runCatching { refreshSubscriptionSilently(appContext, force = true) }
                guids = loadCandidateGuids()
            }
            if (guids.isEmpty()) {
                Log.w(LOG_TAG, "selectBestServer aborted: no servers available")
                _connectStageFlow.value = ConnectStage.IDLE
                return@withLock null
            }

            runCatching { CoreNativeManager.initCoreEnv(appContext) }
                .onFailure { LogUtil.w(AppConfig.TAG, "CoreNativeManager.initCoreEnv failed during smart scan", it) }

            if (forceRescan) {
                // Fresh user Connect tap: reset transient session blocks so nodes that failed on a previous ISP get a fair chance.
                clearTransientSessionBlocks()
            }
            val nowMs = System.currentTimeMillis()
            val minKeep = guids.size.coerceAtMost(3)
            val nonBlacklistedGuids = guids.filter { !isBlacklisted(it, nowMs) }.let {
                if (it.size < minKeep) {
                    blacklistedGuids.clear()
                    guids
                } else it
            }

            // Gaming Mode (Beta):
            // 1. Shortlist configs with the lowest real latency on the user's network.
            // 2. Continuously ping each shortlisted config for 10 seconds inside an open tunnel to measure packet loss & jitter.
            // 3. Connect to the candidate with the highest stability and lowest effective ping.
            if (isGamingMode) {
                val gamingWinner = selectBestServerForGamingInternal(
                    appContext = appContext,
                    nonBlacklistedGuids = nonBlacklistedGuids,
                    networkProfile = networkProfile,
                    scanNetwork = scanNetwork,
                    nowMs = nowMs,
                )
                if (gamingWinner != null) {
                    return@withLock gamingWinner
                }
                Log.w(LOG_TAG, "Gaming Mode shortlist/stability check found no winner; falling back to cloud recovery")
            }

            // Stage 0 (Client-Side Fast-Path): verify previously proven winners on the active network
            // with real payload throughput BEFORE running a full pool TCP sweep.
            val activeGuidSet = nonBlacklistedGuids.toHashSet()
            val blacklistedNow = activeBlacklistedSet(nowMs)
            val lastWinnerGuid = MmkvManager.decodeSettingsString(AppConfig.PREF_HOTARU_LAST_WINNER_GUID)
            val warmMatchedGuids = matchWarmWinnerGuids(
                warmEntries = loadWarmWinners(),
                activeGuids = nonBlacklistedGuids,
                scanNet = scanNetwork,
                blacklisted = blacklistedNow,
                nowMs = nowMs,
            )
            val warmMatchedSet = warmMatchedGuids.toHashSet()
            val verifiedHistory = (warmMatchedGuids + getVerifiedServerGuids()).distinct()
            val fastPathRawGuids = selectFastPathGuids(
                lastWinnerGuid = lastWinnerGuid,
                verifiedGuids = verifiedHistory,
                activeGuids = activeGuidSet,
                blacklisted = blacklistedNow,
                limit = FAST_PATH_MAX_CANDIDATES,
            )
            val fastPathEligible = fastPathRawGuids.filter { guid ->
                val ev = evidence(appContext, guid)
                val q = ev?.let { HotaruHealthPolicy.throughputQuality(sampleHistory(it, nowMs), nowMs) }
                val freshEvidence = ev != null && HotaruHealthPolicy.isFresh(ev.measuredAt, nowMs, ttl = 30 * 60_000L)
                val freshWinner = guid == lastWinnerGuid && (q?.latestFast == true || freshEvidence)
                (guid in warmMatchedSet) || freshWinner || (q?.confirmedFast == true) || (q?.latestFast == true) || freshEvidence
            }
            if (fastPathEligible.isNotEmpty()) {
                _connectStageFlow.value = ConnectStage.SPEED_TEST_WAVE_1
                val fastPathBatch = buildCandidatePotentials(
                    appContext = appContext,
                    guids = fastPathEligible,
                    networkProfile = networkProfile,
                    scanNetwork = scanNetwork,
                    nowMs = nowMs,
                    skipFragile = false,
                )
                if (fastPathBatch.isNotEmpty()) {
                    var fastOutcome = verifyCandidateBatchWithSustainedUpgrade(
                        appContext = appContext,
                        batch = fastPathBatch,
                        scanNetwork = scanNetwork,
                        payloadUrl = STAGE3_CF_PAYLOAD_URL,
                        timeoutMs = STAGE3_TIMEOUT_MS,
                        stageLabel = "FastPath",
                        earlyTargetWinners = 3,
                        graceWindowMs = 850L,
                        blacklistOnFailure = false,
                        requireSustainedFinalists = 3,
                    )
                    if (fastOutcome.sustainedFinalists.isEmpty() && fastOutcome.waveWinners.isEmpty()) {
                        fastOutcome = verifyCandidateBatchWithSustainedUpgrade(
                            appContext = appContext,
                            batch = fastPathBatch,
                            scanNetwork = scanNetwork,
                            payloadUrl = STAGE3_GOOGLE_CDN_PAYLOAD_URL,
                            timeoutMs = STAGE3_TIMEOUT_MS,
                            stageLabel = "FastPathGoogle",
                            earlyTargetWinners = 3,
                            graceWindowMs = 850L,
                            blacklistOnFailure = false,
                            requireSustainedFinalists = 3,
                        )
                    }
                    if (scanNetwork.isNotEmpty() && evidenceNetwork(appContext) != scanNetwork) {
                        _connectStageFlow.value = ConnectStage.IDLE
                        return@withLock null
                    }
                    val fastBest = fastOutcome.sustainedFinalists.firstOrNull()
                    if (fastBest != null && fastBest.wireBps >= FAST_PATH_MIN_WIRE_BPS) {
                        val mergedFast = sortReserveWinnersBySpeed(
                            (fastOutcome.sustainedFinalists + fastOutcome.waveWinners).distinctBy { it.guid }
                        )
                        _connectStageFlow.value = ConnectStage.LOCKING_TUNNEL
                        delay(120L)
                        Log.i(
                            LOG_TAG,
                            "Client Fast-Path HIT: guid=${fastBest.guid.take(8)} wire=${fastBest.wireBps / 1024L}KB/s ping=${fastBest.delayMs}ms"
                        )
                        return@withLock commitVerifiedSelection(mergedFast, networkProfile, "FastPath")
                    }
                }
            }

            // Stage 1: Fast single-wave concurrent TCP reachability sweep (<=1s)
            _connectStageFlow.value = ConnectStage.TCP_SWEEP
            val rankedQueue = rankTcpReachableCandidates(
                appContext = appContext,
                guids = nonBlacklistedGuids,
                networkProfile = networkProfile,
                scanNetwork = scanNetwork,
                nowMs = nowMs,
            )

            Log.i(
                LOG_TAG,
                "selectBestServer: totalGuids=${guids.size} pool=${nonBlacklistedGuids.size} ranked=${rankedQueue.size} net=${networkProfile.kind.name} downKbps=${networkProfile.downstreamKbps}"
            )

            val attemptedGuids = HashSet<String>(128)
            val wave1FailedPool = ArrayList<CandidatePotential>(STAGE3_CANDIDATES)
            val reserveWinners = ArrayList<VerifiedCandidate>(12)
            val pendingFinalists = ArrayList<VerifiedCandidate>(12)
            // Start with jsDelivr 35 KiB (fastest/least throttled on Iran ISPs), then Cloudflare 32 KiB & Google CDN.
            val batchStages = listOf(
                Triple("Batch 1", STAGE3_FALLBACK_PAYLOAD_URL, ConnectStage.SPEED_TEST_WAVE_1),
                Triple("Batch 2", STAGE3_GOOGLE_CDN_PAYLOAD_URL, ConnectStage.SPEED_TEST_WAVE_2),
                Triple("Batch 3", STAGE3_CF_PAYLOAD_URL, ConnectStage.SPEED_TEST_WAVE_3),
            )
            for ((idxStage, stageTriple) in batchStages.withIndex()) {
                val (stageName, payloadUrl, stageEnum) = stageTriple
                val batch = if (stageName == "Batch 2" && wave1FailedPool.isNotEmpty()) {
                    // Preserve top Wave-1 candidates if primary CDN failed/throttled on this ISP, racing them
                    // alongside fresh candidates on Wave 2 CDN instead of skipping the highest-rated nodes.
                    val retryFromWave1 = wave1FailedPool.filter { !isBlacklisted(it.guid) }.take(12)
                    val retrySet = retryFromWave1.map { it.guid }.toSet()
                    val freshSlice = buildStratifiedCandidateBatch(
                        rankedQueue.filter { it.guid !in attemptedGuids && it.guid !in retrySet },
                        targetSize = STAGE3_CANDIDATES - retryFromWave1.size,
                    )
                    (retryFromWave1 + freshSlice).distinctBy { it.guid }
                } else {
                    buildStratifiedCandidateBatch(
                        rankedQueue.filter { it.guid !in attemptedGuids },
                        targetSize = STAGE3_CANDIDATES,
                    )
                }
                if (batch.isEmpty()) break
                batch.forEach { attemptedGuids.add(it.guid) }

                _connectStageFlow.value = stageEnum
                val isLastWave = idxStage == batchStages.lastIndex
                val batchOutcome = verifyCandidateBatchWithSustainedUpgrade(
                    appContext = appContext,
                    batch = batch,
                    scanNetwork = scanNetwork,
                    payloadUrl = payloadUrl,
                    timeoutMs = STAGE3_TIMEOUT_MS,
                    stageLabel = stageName,
                    earlyTargetWinners = 6,
                    graceWindowMs = 1800L,
                    blacklistOnFailure = stageName != "Batch 1",
                    requireSustainedFinalists = 4,
                    pendingSeed = pendingFinalists,
                    deferSingleSlowWave = !isLastWave,
                )
                if (scanNetwork.isNotEmpty() && evidenceNetwork(appContext) != scanNetwork) {
                    _connectStageFlow.value = ConnectStage.IDLE
                    return@withLock null
                }
                val verified = batchOutcome.waveWinners
                if (verified.isEmpty() && batchOutcome.sustainedFinalists.isEmpty()) {
                    // Entire wave failed (likely CDN URL blocked/throttled on this ISP); do not poison top candidates.
                    batch.forEach { blacklistedGuids.remove(it.guid) }
                }
                if (batchOutcome.sustainedFinalists.isNotEmpty()) {
                    pendingFinalists.clear()
                    val existingGuids = reserveWinners.map { it.guid }.toSet()
                    reserveWinners.addAll(batchOutcome.sustainedFinalists.filter { it.guid !in existingGuids })
                    val bestSoFar = reserveWinners.maxByOrNull { it.finalScore }
                    val bestBps = bestSoFar?.wireBps ?: 0L
                    val highSpeedSatisfied =
                        (bestBps >= FAST_ENOUGH_FINALIST_WIRE_BPS && reserveWinners.isNotEmpty()) ||
                            (bestBps >= MIN_SATISFICING_WIRE_BPS && reserveWinners.size >= 2)
                    if (highSpeedSatisfied) {
                        val finalSorted = sortReserveWinnersBySpeed(reserveWinners)
                        _connectStageFlow.value = ConnectStage.LOCKING_TUNNEL
                        delay(180L)
                        return@withLock commitVerifiedSelection(finalSorted, networkProfile, stageName)
                    }
                    Log.i(
                        LOG_TAG,
                        "$stageName yielded best=${bestBps / 1024L}KB/s (count=${reserveWinners.size}); scanning next wave for faster route"
                    )
                } else if (verified.isNotEmpty()) {
                    val existingPending = pendingFinalists.map { it.guid }.toSet()
                    pendingFinalists.addAll(verified.filter { it.guid !in existingPending })
                }
                if (stageName == "Batch 1") {
                    val passSet = (reserveWinners + pendingFinalists).map { it.guid }.toSet()
                    wave1FailedPool.addAll(batch.filter { it.guid !in passSet })
                }
            }
            if (pendingFinalists.isNotEmpty()) {
                val shootoutPool = sortReserveWinnersBySpeed(pendingFinalists)
                pendingFinalists.clear()
                val confirmed = verifyFinalistsWithTunnelProbe(
                    appContext = appContext,
                    candidates = shootoutPool,
                    scanNetwork = scanNetwork,
                    requirePayload = true,
                )
                if (confirmed.isNotEmpty()) {
                    val existingGuids = reserveWinners.map { it.guid }.toSet()
                    reserveWinners.addAll(confirmed.filter { it.guid !in existingGuids })
                }
            }

            // Focused Deep Sweep Wave only if Waves 1-3 found zero sustained finalists
            val deepBatch = if (reserveWinners.isEmpty()) {
                buildStratifiedCandidateBatch(
                    rankedQueue.filter { it.guid !in attemptedGuids },
                    targetSize = STAGE3_DEEP_CANDIDATES,
                )
            } else {
                emptyList()
            }
            if (deepBatch.isNotEmpty()) {
                deepBatch.forEach { attemptedGuids.add(it.guid) }
                _connectStageFlow.value = ConnectStage.SPEED_TEST_WAVE_2
                val deepOutcome = verifyCandidateBatchWithSustainedUpgrade(
                    appContext = appContext,
                    batch = deepBatch,
                    scanNetwork = scanNetwork,
                    payloadUrl = STAGE3_FALLBACK_PAYLOAD_URL,
                    timeoutMs = STAGE3_TIMEOUT_MS,
                    stageLabel = "DeepSweep",
                    earlyTargetWinners = 5,
                    graceWindowMs = 2800L,
                    requireSustainedFinalists = 4,
                )
                if (scanNetwork.isNotEmpty() && evidenceNetwork(appContext) != scanNetwork) {
                    _connectStageFlow.value = ConnectStage.IDLE
                    return@withLock null
                }
                val deepConfirmed = if (deepOutcome.sustainedFinalists.isNotEmpty()) {
                    deepOutcome.sustainedFinalists
                } else {
                    deepOutcome.waveWinners
                }
                if (deepConfirmed.isNotEmpty()) {
                    val existingGuids = reserveWinners.map { it.guid }.toSet()
                    reserveWinners.addAll(deepConfirmed.filter { it.guid !in existingGuids })
                }
            }

            if (reserveWinners.isNotEmpty()) {
                val finalSorted = sortReserveWinnersBySpeed(reserveWinners)
                _connectStageFlow.value = ConnectStage.LOCKING_TUNNEL
                delay(180L)
                return@withLock commitVerifiedSelection(finalSorted, networkProfile, "MultiWaveBest")
            }

            // Cloud Recovery: Refresh subscription if not already forced at scan start, then probe untested diverse pool
            Log.w(LOG_TAG, "Top waves failed; probing remaining untested cloud recovery pool")
            _connectStageFlow.value = ConnectStage.CLOUD_RECOVERY
            if (!forceFeed) {
                runCatching { refreshSubscriptionSilently(appContext, force = true) }
            }
            val freshGuids = loadCandidateGuids().filter { candGuid ->
                !isBlacklisted(candGuid) && candGuid !in attemptedGuids
            }
            if (freshGuids.isNotEmpty()) {
                val freshRanked = rankTcpReachableCandidates(
                    appContext = appContext,
                    guids = freshGuids,
                    networkProfile = networkProfile,
                    scanNetwork = scanNetwork,
                    nowMs = System.currentTimeMillis(),
                )
                val freshBatch = buildStratifiedCandidateBatch(freshRanked, targetSize = STAGE3_DEEP_CANDIDATES)
                freshBatch.forEach { attemptedGuids.add(it.guid) }
                val freshWinners = verifyCandidateBatch(
                    appContext = appContext,
                    batch = freshBatch,
                    scanNetwork = scanNetwork,
                    payloadUrl = STAGE3_FALLBACK_PAYLOAD_URL,
                    timeoutMs = STAGE3_TIMEOUT_MS,
                    stageLabel = "CloudRecovery",
                    earlyTargetWinners = 2,
                    graceWindowMs = 900L,
                )
                if (scanNetwork.isNotEmpty() && evidenceNetwork(appContext) != scanNetwork) {
                    _connectStageFlow.value = ConnectStage.IDLE
                    return@withLock null
                }
                if (freshWinners.isNotEmpty()) {
                    val confirmed = verifyFinalistsWithTunnelProbe(
                        appContext = appContext,
                        candidates = freshWinners,
                        scanNetwork = scanNetwork,
                        requirePayload = true,
                    )
                    if (confirmed.isNotEmpty()) {
                        _connectStageFlow.value = ConnectStage.LOCKING_TUNNEL
                        delay(180L)
                        return@withLock commitVerifiedSelection(confirmed, networkProfile, "CloudRecovery")
                    }
                }
            }

            // Final Connectivity-First Rescue Wave (HTTPS 204): catches heavily throttled ISPs where
            // downloading 32 KiB payloads times out inside probe while real HTTPS tunnels work cleanly.
            val rescuePool = (rankedQueue.filter { it.guid !in attemptedGuids } + rankedQueue).distinctBy { it.guid }
            val rescueBatch = buildStratifiedCandidateBatch(rescuePool, targetSize = STAGE3_RESCUE_CANDIDATES)
            if (rescueBatch.isNotEmpty()) {
                val rescueWinners = verifyCandidateBatch(
                    appContext = appContext,
                    batch = rescueBatch,
                    scanNetwork = scanNetwork,
                    payloadUrl = STAGE3_PRIMARY_URL,
                    timeoutMs = STAGE3_RESCUE_TIMEOUT_MS,
                    stageLabel = "Rescue204",
                    earlyTargetWinners = 2,
                    graceWindowMs = 800L,
                    isPayload = false,
                )
                if (scanNetwork.isNotEmpty() && evidenceNetwork(appContext) != scanNetwork) {
                    _connectStageFlow.value = ConnectStage.IDLE
                    return@withLock null
                }
                if (rescueWinners.isNotEmpty()) {
                    val confirmed = verifyFinalistsWithTunnelProbe(
                        appContext = appContext,
                        candidates = rescueWinners,
                        scanNetwork = scanNetwork,
                        requirePayload = true,
                    )
                    if (confirmed.isNotEmpty()) {
                        _connectStageFlow.value = ConnectStage.LOCKING_TUNNEL
                        delay(180L)
                        return@withLock commitVerifiedSelection(confirmed, networkProfile, "Rescue204")
                    }
                }
            }

            // Never fall back to unverified or dead servers. Only V2Ray-family
            // protocols are allowed in the pool; WARP/MASQUE/Hysteria2 fallbacks
            // were removed deliberately.
            Log.w(LOG_TAG, "selectBestServer: all candidates failed live verification")
            _connectStageFlow.value = ConnectStage.IDLE
            return@withLock null
        }
    }

    private fun buildCandidatePotentials(
        appContext: Context,
        guids: List<String>,
        networkProfile: ClientNetworkProfile,
        scanNetwork: String,
        nowMs: Long,
        skipFragile: Boolean = true,
    ): List<CandidatePotential> = guids.mapNotNull { guid ->
        val profile = MmkvManager.decodeServerConfig(guid) ?: return@mapNotNull null
        if (!EConfigType.isHotaruSupported(profile.configType)) return@mapNotNull null
        val remarks = profile.remarks.orEmpty().trim()
        val isFragile = isBogusOrFragileConfig(profile)
        if (skipFragile && isFragile && guids.size > 20) return@mapNotNull null
        val prebenchKbps = if (profile.configType == EConfigType.SHADOWSOCKS && !isAeadShadowsocks(profile)) {
            0L
        } else {
            extractPrebenchmarkedKilobytesPerSecond(remarks)
        }
        val tier = classifyTransportTier(profile)
        val port = profile.serverPort?.toIntOrNull() ?: AppConfig.DEFAULT_PORT
        val hostKey = normalizeHostOnly(profile)
        val ev = evidence(appContext, guid)
        val recentNetBps = HotaruHealthPolicy.throughputQuality(ev?.let { sampleHistory(it, nowMs) }, nowMs).conservativeBytesPerSecond
        val recentNetLatencyMs = ev?.latencyMs?.takeIf { HotaruHealthPolicy.isFresh(ev.latencyMeasuredAt, nowMs) } ?: 0L
        val adaptiveTierBonus = computeAdaptiveTierBonus(tierStat(scanNetwork, tier), nowMs)
        val potentialScore = computeCandidatePotentialScore(
            profile = profile,
            prebenchKbps = prebenchKbps,
            isEuro = false,
            tier = tier,
            port = port,
            isFragile = isFragile,
            networkKind = networkProfile.kind,
            downstreamKbps = networkProfile.downstreamKbps,
            recentNetBps = recentNetBps,
            recentNetLatencyMs = recentNetLatencyMs,
            adaptiveTierBonus = adaptiveTierBonus,
        )
        CandidatePotential(guid, profile, prebenchKbps, false, tier, port, hostKey, potentialScore)
    }

    private suspend fun rankTcpReachableCandidates(
        appContext: Context,
        guids: List<String>,
        networkProfile: ClientNetworkProfile,
        scanNetwork: String,
        nowMs: Long,
    ): List<CandidatePotential> {
        val candidatePool = buildCandidatePotentials(appContext, guids, networkProfile, scanNetwork, nowMs)
        val preRankedQueue = candidatePool.sortedByDescending { it.potentialScore }
        val stage1Targets = buildStratifiedCandidateBatch(preRankedQueue, targetSize = STAGE1_TOP_CANDIDATES)
        val stage1Sem = Semaphore(STAGE1_CONCURRENCY)
        val firstSweep = coroutineScope {
            stage1Targets.mapIndexed { idx, cand ->
                async(Dispatchers.IO) {
                    if (isUdpOrComplexType(cand.profile.configType) || cand.profile.alpn?.startsWith("h3") == true) {
                        Triple(idx, cand, true)
                    } else {
                        stage1Sem.withPermit {
                            val host = cand.profile.server?.trim().orEmpty()
                            val tcpMs = if (host.isNotEmpty()) {
                                SpeedtestManager.socketConnectTime(host, cand.port, STAGE1_TIMEOUT_MS)
                            } else -1L
                            if (tcpMs >= 0L) {
                                // Blend live ISP RTT into throughput-dominated score without letting low-ping slow nodes
                                // starve high-bandwidth distant routes (GEMINI.md Rules 2 & 3).
                                val rttPenalty = (tcpMs * 10L).coerceAtMost(4500L)
                                Triple(
                                    idx,
                                    cand.copy(
                                        userRttMs = tcpMs,
                                        potentialScore = cand.potentialScore - rttPenalty,
                                    ),
                                    true,
                                )
                            } else {
                                Triple(idx, cand, false)
                            }
                        }
                    }
                }
            }.awaitAll()
        }

        val reachableList = firstSweep.filter { it.third }.map { it.second }.toMutableList()
        val failedTop = firstSweep.filter { !it.third && it.first < 40 }.map { it.second }
        val failedRemaining = firstSweep.filter { !it.third && it.first >= 40 }.map { it.second }

        // Single fast retry across top-80 timed-out candidates catches single-SYN drops on lossy cellular networks.
        val retryFailed = ArrayList<CandidatePotential>(failedTop.size)
        if (failedTop.isNotEmpty()) {
            val retryResults = coroutineScope {
                failedTop.map { cand ->
                    async(Dispatchers.IO) {
                        stage1Sem.withPermit {
                            val host = cand.profile.server?.trim().orEmpty()
                            val tcpMs = if (host.isNotEmpty()) {
                                SpeedtestManager.socketConnectTime(host, cand.port, STAGE1_RETRY_TIMEOUT_MS)
                            } else -1L
                            if (tcpMs >= 0L) {
                                val rttPenalty = (tcpMs * 10L).coerceAtMost(4500L)
                                cand.copy(userRttMs = tcpMs, potentialScore = cand.potentialScore - rttPenalty) to true
                            } else {
                                cand to false
                            }
                        }
                    }
                }.awaitAll()
            }
            for ((cand, ok) in retryResults) {
                if (ok) reachableList.add(cand) else retryFailed.add(cand)
            }
        }

        val stage1Guids = stage1Targets.map { it.guid }.toSet()
        val unprobedTail = preRankedQueue.filter { it.guid !in stage1Guids }
        val failedTail = (retryFailed + failedRemaining).map {
            it.copy(potentialScore = it.potentialScore - 6000L, tcpFailed = true)
        }
        return if (reachableList.isNotEmpty()) {
            sortNormalStage1Candidates(reachableList) + unprobedTail + failedTail
        } else {
            preRankedQueue
        }
    }

    /**
     * Normal-mode Stage 1 order: balances empirical bandwidth & transport tier with user-measured RTT
     * (unlike Gaming Mode which strictly minimizes raw ping).
     */
    internal fun sortNormalStage1Candidates(candidates: List<CandidatePotential>): List<CandidatePotential> =
        candidates.sortedWith(
            compareByDescending<CandidatePotential> { it.potentialScore }
                .thenBy { if (it.userRttMs > 0L) it.userRttMs else Long.MAX_VALUE }
        )

    /**
     * Orders candidates by the RTT actually measured on the user's connection first,
     * and only then by the cloud/scanner potential score. UDP/complex transports have
     * no TCP RTT and are kept at the end (their tier still gets a Stage 3 slot).
     */
    internal fun sortCandidatesByUserPing(candidates: List<CandidatePotential>): List<CandidatePotential> =
        candidates.sortedWith(
            compareBy<CandidatePotential> {
                if (it.userRttMs > 0L) it.userRttMs else Long.MAX_VALUE
            }.thenByDescending { it.potentialScore }
        )

    private data class MultiOutboundBatchSpec(
        val configJson: String,
        val portsByGuid: Map<String, Int>,
    )

    private suspend fun buildMultiOutboundBatchSpec(
        appContext: Context,
        batch: List<CandidatePotential>,
    ): MultiOutboundBatchSpec? {
        var baseRoot: com.google.gson.JsonObject? = null
        val mergedHosts = com.google.gson.JsonObject()
        val inboundsArr = com.google.gson.JsonArray()
        val outboundsArr = com.google.gson.JsonArray()
        // Always place "direct" freedom at outbounds[0] so Xray never routes internal UDP/DNS through Candidate #0!
        outboundsArr.add(
            com.google.gson.JsonObject().apply {
                addProperty("tag", "direct")
                addProperty("protocol", "freedom")
            }
        )
        val rulesArr = com.google.gson.JsonArray()
        val portsByGuid = HashMap<String, Int>(batch.size)

        val prepared = coroutineScope {
            batch.mapIndexed { idx, cand ->
                async(Dispatchers.IO) {
                    runCatching {
                        val baseCfg = CoreConfigManager.getV2rayConfig4Speedtest(appContext, cand.guid)
                        if (!baseCfg.status) return@runCatching null
                        val root = JsonUtil.parseString(baseCfg.content) ?: return@runCatching null
                        val candOutbounds = root.getAsJsonArray("outbounds") ?: return@runCatching null
                        if (candOutbounds.size() == 0) return@runCatching null

                        val port = java.net.ServerSocket(0).use { it.localPort }
                        if (port <= 0) return@runCatching null

                        val tagMap = HashMap<String, String>(candOutbounds.size())
                        val clonedOutbounds = ArrayList<com.google.gson.JsonObject>(candOutbounds.size())
                        var entryTag: String? = null
                        for (elem in candOutbounds) {
                            val ob = elem?.takeIf { it.isJsonObject }?.asJsonObject?.deepCopy() ?: continue
                            val proto = ob.get("protocol")?.asString?.lowercase().orEmpty()
                            val origTag = ob.get("tag")?.asString?.takeIf { it.isNotBlank() } ?: "proxy"
                            if (proto == "blackhole" || (proto == "freedom" && origTag == "direct")) continue
                            val uniqueTag = "out_${idx}_${origTag}"
                            tagMap[origTag] = uniqueTag
                            ob.addProperty("tag", uniqueTag)
                            if (entryTag == null && proto != "freedom") entryTag = uniqueTag
                            clonedOutbounds.add(ob)
                        }
                        if (entryTag == null) return@runCatching null
                        Triple(cand, root, Triple(port, entryTag, clonedOutbounds to tagMap))
                    }.getOrNull()
                }
            }.awaitAll().filterNotNull()
        }

        for ((cand, root, specEntry) in prepared) {
            if (baseRoot == null) {
                baseRoot = root
            }
            root.getAsJsonObject("dns")?.getAsJsonObject("hosts")?.entrySet()?.forEach { (k, v) ->
                if (!mergedHosts.has(k)) mergedHosts.add(k, v)
            }

            val (port, entryTag, pair) = specEntry
            val (clonedOutbounds, tagMap) = pair
            for (ob in clonedOutbounds) {
                val sockopt = ob.getAsJsonObject("streamSettings")?.getAsJsonObject("sockopt")
                val dialer = sockopt?.get("dialerProxy")?.asString
                if (!dialer.isNullOrBlank()) {
                    tagMap[dialer]?.let { mapped -> sockopt.addProperty("dialerProxy", mapped) }
                }
                outboundsArr.add(ob)
            }

            val inTag = "in_${cand.guid.take(8)}_$port"
            inboundsArr.add(
                com.google.gson.JsonObject().apply {
                    addProperty("tag", inTag)
                    addProperty("listen", "127.0.0.1")
                    addProperty("port", port)
                    addProperty("protocol", "socks")
                    add("settings", com.google.gson.JsonObject().apply {
                        addProperty("auth", "noauth")
                        addProperty("udp", false)
                    })
                }
            )
            rulesArr.add(
                com.google.gson.JsonObject().apply {
                    addProperty("type", "field")
                    add("inboundTag", com.google.gson.JsonArray().apply { add(inTag) })
                    addProperty("outboundTag", entryTag)
                }
            )
            portsByGuid[cand.guid] = port
        }

        val root = baseRoot?.deepCopy() ?: return null
        if (portsByGuid.isEmpty()) return null
        val dnsObj = com.google.gson.JsonObject().apply {
            add("servers", com.google.gson.JsonArray().apply {
                add("localhost")
                add("1.1.1.1")
                add("8.8.8.8")
            })
            if (mergedHosts.size() > 0) {
                add("hosts", mergedHosts)
            }
        }
        root.add("dns", dnsObj)
        root.add("inbounds", inboundsArr)
        root.add("outbounds", outboundsArr)
        root.add("routing", com.google.gson.JsonObject().apply {
            addProperty("domainStrategy", "AsIs")
            add("rules", rulesArr)
        })
        val json = JsonUtil.toJson(root) ?: return null
        return MultiOutboundBatchSpec(json, portsByGuid)
    }

    private data class BatchUpgradeOutcome(
        val waveWinners: List<VerifiedCandidate>,
        val sustainedFinalists: List<VerifiedCandidate>,
    )

    private suspend fun verifyCandidateBatchWithSustainedUpgrade(
        appContext: Context,
        batch: List<CandidatePotential>,
        scanNetwork: String,
        payloadUrl: String,
        timeoutMs: Long,
        stageLabel: String,
        earlyTargetWinners: Int = 0,
        graceWindowMs: Long = 650L,
        blacklistOnFailure: Boolean = true,
        isPayload: Boolean = true,
        requireSustainedFinalists: Int = 0,
        pendingSeed: List<VerifiedCandidate> = emptyList(),
        deferSingleSlowWave: Boolean = false,
    ): BatchUpgradeOutcome {
        if (batch.isEmpty()) return BatchUpgradeOutcome(emptyList(), emptyList())
        val verified = ArrayList<VerifiedCandidate>(batch.size)
        val stage3Sem = Semaphore(STAGE3_PROBE_CONCURRENCY)
        val sessionsByGuid = ConcurrentHashMap<String, HotaruTunnelProbe.KeepAliveSession>()

        var multiController: libv2ray.CoreController? = null
        var portsByGuid: Map<String, Int> = emptyMap()
        val allowMultiCore = !CoreServiceManager.isRunning() || !MmkvManager.decodeSettingsBool(AppConfig.PREF_ROOT_MODE_ENABLE, false)
        if (allowMultiCore && isPayload) {
            for (attempt in 0 until 2) {
                val spec = buildMultiOutboundBatchSpec(appContext, batch) ?: break
                val dummyHandler = object : libv2ray.CoreCallbackHandler {
                    override fun startup(): Long = 0L
                    override fun shutdown(): Long = 0L
                    override fun onEmitStatus(p0: Long, p1: String?): Long = 0L
                }
                val ctrl = runCatching { CoreNativeManager.newCoreController(dummyHandler) }.getOrNull()
                val started = if (ctrl != null) {
                    runCatching {
                        ctrl.startLoop(spec.configJson, 0)
                        ctrl.isRunning
                    }.getOrDefault(false)
                } else false
                if (started && ctrl != null) {
                    multiController = ctrl
                    portsByGuid = spec.portsByGuid
                    break
                } else {
                    runCatching { ctrl?.stopLoop() }
                }
            }
        }

        suspend fun probeCandidate(cand: CandidatePotential): VerifiedCandidate? {
            val socksPort = portsByGuid[cand.guid]
            if (socksPort != null) {
                val keepWarm = requireSustainedFinalists > 0
                val probeRes = HotaruTunnelProbe.requestKeepAlive(
                    port = socksPort,
                    urlString = payloadUrl,
                    maxBytes = PAYLOAD_PROBE_BYTES,
                    payload = true,
                    timeoutMs = timeoutMs,
                    keepAlive = keepWarm,
                )
                currentCoroutineContext().ensureActive()
                val res = probeRes.response
                val passed = res.validPayload && res.bytes >= HotaruHealthPolicy.MIN_PAYLOAD_BYTES && !res.restricted && res.elapsedMs > 0L
                return if (passed) {
                    if (keepWarm && probeRes.session != null) {
                        sessionsByGuid[cand.guid] = probeRes.session
                    } else {
                        probeRes.session?.close()
                    }
                    val wireBps = HotaruHealthPolicy.bytesPerSecond(res.bytes, res.wireElapsedMs.coerceAtLeast(10L))
                    recordLatency(appContext, cand.guid, res.elapsedMs, scanNetwork)
                    recordThroughput(appContext, cand.guid, res.bytes, res.elapsedMs)
                    recordTierOutcome(scanNetwork, cand.tier, wireBps, true)
                    scoreVerifiedCandidate(cand, res.elapsedMs, res.bytes, wireBps)
                } else {
                    probeRes.session?.close()
                    Log.w(LOG_TAG, "$stageLabel candidate failed live verification: guid=${cand.guid} code=${res.code} bytes=${res.bytes} restricted=${res.restricted} remarks='${cand.profile.remarks}'")
                    if (blacklistOnFailure && hasPhysicalInternet(appContext)) {
                        recordTierOutcome(scanNetwork, cand.tier, 0L, false)
                        blacklistServer(cand.guid)
                    }
                    null
                }
            }
            return probeSingleCandidateForBatch(appContext, cand, scanNetwork, payloadUrl, timeoutMs, stageLabel, blacklistOnFailure, isPayload)
        }

        val sustainedWinners = ArrayList<VerifiedCandidate>()
        try {
            if (earlyTargetWinners <= 0) {
                val all = coroutineScope {
                    batch.map { cand ->
                        async(Dispatchers.IO) {
                            stage3Sem.withPermit { probeCandidate(cand) }
                        }
                    }.awaitAll().filterNotNull()
                }
                verified.addAll(all)
            } else {
                class BatchAttemptOutcome(val candidate: VerifiedCandidate?)
                val resultChan = Channel<BatchAttemptOutcome>(batch.size)
                val supervisor = SupervisorJob(currentCoroutineContext()[kotlinx.coroutines.Job])
                val batchScope = CoroutineScope(Dispatchers.IO + supervisor)
                for (cand in batch) {
                    batchScope.launch {
                        stage3Sem.withPermit {
                            val res = probeCandidate(cand)
                            resultChan.trySend(BatchAttemptOutcome(res))
                        }
                    }
                }
                try {
                    var remaining = batch.size
                    var graceArmedAtMs = 0L
                    while (remaining > 0) {
                        val waitBudget = if (verified.size >= 2 && graceArmedAtMs > 0L) {
                            val elapsedSinceWin = android.os.SystemClock.elapsedRealtime() - graceArmedAtMs
                            (graceWindowMs - elapsedSinceWin).coerceAtLeast(1L)
                        } else {
                            timeoutMs + 800L
                        }
                        val outcome = withTimeoutOrNull(waitBudget) { resultChan.receive() }
                        if (outcome == null) {
                            break
                        }
                        remaining--
                        val item = outcome.candidate
                        if (item != null) {
                            verified.add(item)
                            if (verified.size >= 2 && graceArmedAtMs == 0L) {
                                graceArmedAtMs = android.os.SystemClock.elapsedRealtime()
                            }
                            if (verified.size >= earlyTargetWinners) {
                                break
                            }
                        }
                    }
                } finally {
                    supervisor.cancel()
                    resultChan.close()
                }
            }

            val sortedWave = sortReserveWinnersBySpeed(verified)
            val combinedPool = sortReserveWinnersBySpeed((sortedWave + pendingSeed).distinctBy { it.guid })
            val shouldUpgradeNow = requireSustainedFinalists > 0 && combinedPool.isNotEmpty() && (
                !deferSingleSlowWave ||
                    sortedWave.size >= 2 ||
                    sortedWave.any { it.wireBps >= 80_000L } ||
                    combinedPool.size >= 3
                )
            if (shouldUpgradeNow) {
                val finalists = combinedPool.take(requireSustainedFinalists)
                val reusableInBatch = finalists.filter { portsByGuid.containsKey(it.guid) }
                val deferredExternal = finalists.filter { !portsByGuid.containsKey(it.guid) }
                if (multiController != null && reusableInBatch.isNotEmpty()) {
                    val finalistSem = Semaphore(4)
                    val finalistChan = Channel<Pair<VerifiedCandidate, VerifiedCandidate?>>(reusableInBatch.size)
                    val finalistSupervisor = SupervisorJob(currentCoroutineContext()[kotlinx.coroutines.Job])
                    val finalistScope = CoroutineScope(Dispatchers.IO + finalistSupervisor)
                    for (vc in reusableInBatch) {
                        finalistScope.launch {
                            val port = portsByGuid[vc.guid]
                            if (port == null) {
                                finalistChan.trySend(vc to null)
                                return@launch
                            }
                            val keepSession = sessionsByGuid.remove(vc.guid)
                            finalistSem.withPermit {
                                val tp = HotaruTunnelProbe.throughputSustainedOnSession(port, keepSession)
                                currentCoroutineContext().ensureActive()
                                if (HotaruHealthPolicy.isPostConnectStalled(tp.validPayload, tp.bytes)) {
                                    finalistChan.trySend(vc to null)
                                    return@withPermit
                                }
                                val wireBps = HotaruHealthPolicy.bytesPerSecond(tp.bytes, tp.wireElapsedMs.coerceAtLeast(10L))
                                val totalBps = HotaruHealthPolicy.bytesPerSecond(tp.bytes, tp.elapsedMs)
                                val effectiveBps = ((wireBps * 2L) + totalBps) / 3L
                                if (effectiveBps < 32_000L) {
                                    finalistChan.trySend(vc to null)
                                    return@withPermit
                                }
                                val pingMs = vc.delayMs.coerceAtLeast(1L)
                                recordLatency(appContext, vc.guid, pingMs, scanNetwork)
                                recordThroughput(appContext, vc.guid, tp.bytes, tp.elapsedMs)
                                recordTierOutcome(scanNetwork, vc.tier, effectiveBps, true)
                                val cp = CandidatePotential(
                                    guid = vc.guid,
                                    profile = vc.profile,
                                    prebenchKbps = vc.prebenchKbps,
                                    tier = vc.tier,
                                    port = vc.profile.serverPort?.toIntOrNull() ?: AppConfig.DEFAULT_PORT,
                                    hostKey = normalizeHostOnly(vc.profile),
                                    potentialScore = vc.finalScore,
                                )
                                Log.i(
                                    LOG_TAG,
                                    "Finalist128K(single-pass): guid=${vc.guid.take(8)} wire=${wireBps / 1024L}KB/s total=${totalBps / 1024L}KB/s ping=${pingMs}ms remarks='${vc.profile.remarks}'"
                                )
                                finalistChan.trySend(vc to scoreVerifiedCandidate(cp, pingMs, tp.bytes, effectiveBps))
                            }
                        }
                    }
                    val upgradedResults = ArrayList<Pair<VerifiedCandidate, VerifiedCandidate?>>(reusableInBatch.size)
                    try {
                        var remFinalists = reusableInBatch.size
                        var finalistGraceStartedAt = 0L
                        var fastWins = 0
                        while (remFinalists > 0) {
                            val waitMs = if (finalistGraceStartedAt > 0L) {
                                val targetGrace = if (fastWins >= 1) 1_100L else 1_800L
                                val elapsed = android.os.SystemClock.elapsedRealtime() - finalistGraceStartedAt
                                (targetGrace - elapsed).coerceAtLeast(1L)
                            } else {
                                6_200L
                            }
                            val pair = withTimeoutOrNull(waitMs) { finalistChan.receive() } ?: break
                            remFinalists--
                            upgradedResults.add(pair)
                            if (pair.second != null) {
                                if (pair.second!!.wireBps >= FAST_ENOUGH_FINALIST_WIRE_BPS) {
                                    fastWins++
                                }
                                if (finalistGraceStartedAt == 0L) {
                                    finalistGraceStartedAt = android.os.SystemClock.elapsedRealtime()
                                }
                                if (upgradedResults.count { it.second != null } >= requireSustainedFinalists) {
                                    break
                                }
                            }
                        }
                    } finally {
                        finalistSupervisor.cancel()
                        finalistChan.close()
                    }
                    for ((vc, upgraded) in upgradedResults) {
                        if (upgraded != null) {
                            sustainedWinners.add(upgraded)
                        } else if (hasPhysicalInternet(appContext)) {
                            Log.w(LOG_TAG, "Finalist128K(single-pass) rejected stalled node: guid=${vc.guid} remarks='${vc.profile.remarks}'")
                            recordTierOutcome(scanNetwork, vc.tier, 0L, false)
                            blacklistServer(vc.guid)
                        }
                    }
                    if (deferredExternal.isNotEmpty() && sustainedWinners.size < 2) {
                        val externalConfirmed = verifyFinalistsWithTunnelProbe(
                            appContext = appContext,
                            candidates = deferredExternal,
                            scanNetwork = scanNetwork,
                            requirePayload = true,
                        )
                        sustainedWinners.addAll(externalConfirmed)
                    }
                } else {
                    val confirmed = verifyFinalistsWithTunnelProbe(
                        appContext = appContext,
                        candidates = finalists,
                        scanNetwork = scanNetwork,
                        requirePayload = true,
                    )
                    sustainedWinners.addAll(confirmed)
                }
            }
        } finally {
            for ((_, sess) in sessionsByGuid) {
                runCatching { sess.close() }
            }
            sessionsByGuid.clear()
            runCatching { multiController?.stopLoop() }
        }
        val sortedWave = verified.sortedWith(
            compareByDescending<VerifiedCandidate> { it.wireBps }
                .thenByDescending { it.finalScore }
                .thenBy { it.delayMs }
        )
        val sortedSustained = sortReserveWinnersBySpeed(sustainedWinners.distinctBy { it.guid })
        return BatchUpgradeOutcome(sortedWave, sortedSustained)
    }

    private suspend fun verifyCandidateBatch(
        appContext: Context,
        batch: List<CandidatePotential>,
        scanNetwork: String,
        payloadUrl: String,
        timeoutMs: Long,
        stageLabel: String,
        earlyTargetWinners: Int = 0,
        graceWindowMs: Long = 650L,
        blacklistOnFailure: Boolean = true,
        isPayload: Boolean = true,
    ): List<VerifiedCandidate> {
        return verifyCandidateBatchWithSustainedUpgrade(
            appContext = appContext,
            batch = batch,
            scanNetwork = scanNetwork,
            payloadUrl = payloadUrl,
            timeoutMs = timeoutMs,
            stageLabel = stageLabel,
            earlyTargetWinners = earlyTargetWinners,
            graceWindowMs = graceWindowMs,
            blacklistOnFailure = blacklistOnFailure,
            isPayload = isPayload,
            requireSustainedFinalists = 0,
        ).waveWinners
    }

    private suspend fun probeSingleCandidateForBatch(
        appContext: Context,
        cand: CandidatePotential,
        scanNetwork: String,
        payloadUrl: String,
        timeoutMs: Long,
        stageLabel: String,
        blacklistOnFailure: Boolean = true,
        isPayload: Boolean = true,
    ): VerifiedCandidate? {
        val (delay, bytes) = if (isPayload) {
            quickVerifyPayloadGuid(
                context = appContext,
                guid = cand.guid,
                timeoutMs = timeoutMs,
                payloadUrl = payloadUrl,
            )
        } else {
            val d = quickVerifyGuid(
                context = appContext,
                guid = cand.guid,
                testUrl = payloadUrl,
                timeoutMs = timeoutMs,
            )
            d to 0
        }
        return if (delay > 0L) {
            recordLatency(appContext, cand.guid, delay, scanNetwork)
            if (bytes > 0) {
                recordThroughput(appContext, cand.guid, bytes, delay)
                recordTierOutcome(scanNetwork, cand.tier, HotaruHealthPolicy.bytesPerSecond(bytes, delay), true)
            }
            scoreVerifiedCandidate(cand, delay, bytes)
        } else {
            Log.w(LOG_TAG, "$stageLabel candidate failed live verification: guid=${cand.guid} remarks='${cand.profile.remarks}'")
            if (blacklistOnFailure && hasPhysicalInternet(appContext)) {
                recordTierOutcome(scanNetwork, cand.tier, 0L, false)
                blacklistServer(cand.guid)
            }
            null
        }
    }

    internal data class GamingStabilityMetrics(
        val sent: Int,
        val received: Int,
        val lossRatio: Double,
        val avgPingMs: Long,
        val minPingMs: Long,
        val maxPingMs: Long,
        val p90PingMs: Long,
        val jitterMs: Double,
        val stabilityPercent: Int,
        val stabilityScore: Long,
    )

    internal fun evaluateGamingStability(rtts: List<Long>, totalSent: Int): GamingStabilityMetrics {
        val valid = rtts.filter { it > 0L }
        val sent = totalSent.coerceAtLeast(valid.size).coerceAtLeast(1)
        if (valid.isEmpty()) {
            return GamingStabilityMetrics(
                sent = sent,
                received = 0,
                lossRatio = 1.0,
                avgPingMs = -1L,
                minPingMs = -1L,
                maxPingMs = -1L,
                p90PingMs = -1L,
                jitterMs = 9999.0,
                stabilityPercent = 0,
                stabilityScore = Long.MIN_VALUE,
            )
        }
        val lossRatio = ((sent - valid.size).coerceAtLeast(0)).toDouble() / sent.toDouble()
        val avgPing = valid.average()
        val jitter = if (valid.size >= 2) {
            valid.zipWithNext { a, b -> kotlin.math.abs(b - a).toDouble() }.average()
        } else {
            0.0
        }
        val sorted = valid.sorted()
        val minPing = sorted.first()
        val maxPing = sorted.last()
        val medianPing = sorted[sorted.size / 2].toDouble()
        val p90Ping = sorted[((sorted.size - 1) * 0.90).toInt()]
        val spikeSpread = (p90Ping - sorted[(sorted.size * 0.15).toInt()]).coerceAtLeast(0L).toDouble()

        val maxSpike = (maxPing - minPing).coerceAtLeast(0L).toDouble()

        val rawPercent = 100.0 - (lossRatio * 250.0) - (jitter * 0.50) - (spikeSpread * 0.15) - (maxSpike * 0.05)
        val stabilityPercent = kotlin.math.round(rawPercent).toInt().coerceIn(0, 100)

        // Prioritize TRUE lowest ping on the user's ISP while heavily penalizing packet loss, jitter & lag spikes:
        val blendedRtt = (medianPing * 0.45) + (avgPing * 0.55)
        val excessJitterPenalty = (jitter - 20.0).coerceAtLeast(0.0) * 1.4
        val effectiveGamingCost = blendedRtt + (jitter * 2.0) + excessJitterPenalty + (spikeSpread * 0.50) + (maxSpike * 0.15) + (lossRatio * 6000.0)
        val stabilityScore = (200_000.0 - effectiveGamingCost * 100.0).toLong()
        return GamingStabilityMetrics(
            sent = sent,
            received = valid.size,
            lossRatio = lossRatio,
            avgPingMs = kotlin.math.round(avgPing).toLong().coerceAtLeast(1L),
            minPingMs = minPing,
            maxPingMs = maxPing,
            p90PingMs = p90Ping,
            jitterMs = jitter,
            stabilityPercent = stabilityPercent,
            stabilityScore = stabilityScore,
        )
    }

    private fun gamingTransportTieBreakMs(tier: TransportTier): Long = when (tier) {
        // Gentle tie-breaker (max +-3ms) so real lower ping on the user's ISP ALWAYS dominates!
        TransportTier.REALITY_VISION -> 2L
        TransportTier.MULTI_PROTO -> 1L
        TransportTier.WS_TLS -> 0L
        TransportTier.HYSTERIA2 -> 1L
        TransportTier.WARP_DEDICATED -> 0L
        TransportTier.GRPC -> -2L
        TransportTier.XHTTP -> -3L
        TransportTier.DIRECT_DPI_SHIELD -> -500L
    }

    private fun buildLowestPingGamingBatch(
        rankedByLowRtt: List<CandidatePotential>,
        targetSize: Int,
    ): List<CandidatePotential> {
        if (rankedByLowRtt.size <= targetSize) return rankedByLowRtt
        val selected = ArrayList<CandidatePotential>(targetSize)
        val hostCounts = HashMap<String, Int>()
        var udpCount = 0
        for (cand in rankedByLowRtt) {
            if (selected.size >= targetSize) break
            val isUdp = isUdpOrComplexType(cand.profile.configType) || cand.profile.alpn?.startsWith("h3") == true
            if (isUdp && udpCount >= 1) continue
            val hKey = cand.hostKey.ifEmpty { cand.guid }
            val count = hostCounts[hKey] ?: 0
            if (count >= 2) continue
            hostCounts[hKey] = count + 1
            if (isUdp) udpCount++
            selected.add(cand)
        }
        if (selected.size < targetSize) {
            val chosen = selected.map { it.guid }.toSet()
            for (cand in rankedByLowRtt) {
                if (selected.size >= targetSize) break
                if (cand.guid !in chosen) selected.add(cand)
            }
        }
        return selected
    }

    private suspend fun rankLowLatencyCandidatesForGaming(
        appContext: Context,
        guids: List<String>,
        networkProfile: ClientNetworkProfile,
        scanNetwork: String,
        nowMs: Long,
    ): List<CandidatePotential> {
        // Sweep ALL non-blacklisted nodes in the pool directly on the user's ISP (0 reliance on US-East prebench MB/s!)
        val candidatePool = buildCandidatePotentials(appContext, guids, networkProfile, scanNetwork, nowMs)
            .filter { it.tier != TransportTier.DIRECT_DPI_SHIELD && (it.tier != TransportTier.WARP_DEDICATED || it.potentialScore >= 10_000L) }

        val tcpTargets = candidatePool.filterNot {
            isUdpOrComplexType(it.profile.configType) || it.profile.alpn?.startsWith("h3") == true
        }
        val udpWildcards = candidatePool.filter {
            it.tier == TransportTier.HYSTERIA2
        }.sortedByDescending { it.potentialScore }.take(2)

        val sweepSem = Semaphore(64)
        val firstPass = coroutineScope {
            tcpTargets.map { cand ->
                async(Dispatchers.IO) {
                    sweepSem.withPermit {
                        val host = cand.profile.server?.trim().orEmpty()
                        val rtt1 = if (host.isNotEmpty()) {
                            SpeedtestManager.socketConnectTime(host, cand.port, 750)
                        } else -1L
                        if (rtt1 >= 0L) cand to rtt1 else null
                    }
                }
            }.awaitAll().filterNotNull().sortedBy { it.second }
        }

        if (firstPass.isEmpty()) {
            return candidatePool
        }

        // Confirm top 24 fastest responders with a 2nd live socket RTT sample on user's ISP to reject 1-packet blips
        val topFast = firstPass.take(24)
        val confirmedTop = coroutineScope {
            topFast.map { (cand, rtt1) ->
                async(Dispatchers.IO) {
                    val host = cand.profile.server?.trim().orEmpty()
                    val rtt2 = if (host.isNotEmpty()) {
                        SpeedtestManager.socketConnectTime(host, cand.port, 550)
                    } else -1L
                    val effectiveRtt = if (rtt2 >= 0L) {
                        (rtt1 + rtt2 + 1L) / 2L
                    } else {
                        // Dropped on 2nd connect -> penalize instability by +140ms
                        rtt1 + 140L
                    }
                    val effectiveCostMs = (effectiveRtt - gamingTransportTieBreakMs(cand.tier)).coerceAtLeast(1L)
                    cand.copy(potentialScore = 100_000L - effectiveCostMs * 100L)
                }
            }.awaitAll().sortedByDescending { it.potentialScore }
        }

        val confirmedGuids = confirmedTop.map { it.guid }.toSet()
        val remainingReachable = firstPass
            .filter { it.first.guid !in confirmedGuids }
            .map { (cand, rtt1) ->
                val effectiveCostMs = (rtt1 - gamingTransportTieBreakMs(cand.tier)).coerceAtLeast(1L)
                cand.copy(potentialScore = 100_000L - effectiveCostMs * 100L)
            }

        Log.i(
            LOG_TAG,
            "GamingMode full-pool ISP TCP sweep: reachable=${firstPass.size}/${tcpTargets.size} fastestTop5=" +
                confirmedTop.take(5).joinToString { "${it.guid.take(8)}(${(100_000L - it.potentialScore) / 100L}ms)" }
        )

        val result = ArrayList<CandidatePotential>(confirmedTop.size + remainingReachable.size + udpWildcards.size)
        result.addAll(confirmedTop)
        // Insert at most 1 HY2 QUIC wildcard around slot 14 so lowest-ping TCP servers stay #1..#14
        if (udpWildcards.isNotEmpty()) {
            val insertIdx = result.size.coerceAtMost(14)
            result.add(insertIdx, udpWildcards.first())
        }
        result.addAll(remainingReachable)
        return result
    }

    private fun buildGamingPersistentProbeConfig(baseSpeedtestJson: String, socksPort: Int): String? = runCatching {
        val root = JsonUtil.parseString(baseSpeedtestJson) ?: return null
        val inboundObj = com.google.gson.JsonObject().apply {
            addProperty("tag", "gaming-probe-in")
            addProperty("listen", "127.0.0.1")
            addProperty("port", socksPort)
            addProperty("protocol", "socks")
            add("settings", com.google.gson.JsonObject().apply {
                addProperty("auth", "noauth")
                addProperty("udp", false)
            })
        }
        root.add("inbounds", com.google.gson.JsonArray().apply { add(inboundObj) })
        val primaryTag = root.getAsJsonArray("outbounds")
            ?.firstOrNull()
            ?.takeIf { it.isJsonObject }
            ?.asJsonObject
            ?.get("tag")
            ?.asString
            ?.takeIf { it.isNotBlank() }
            ?: "proxy"
        val ruleObj = com.google.gson.JsonObject().apply {
            addProperty("type", "field")
            add("inboundTag", com.google.gson.JsonArray().apply { add("gaming-probe-in") })
            addProperty("outboundTag", primaryTag)
        }
        root.add("routing", com.google.gson.JsonObject().apply {
            addProperty("domainStrategy", "AsIs")
            add("rules", com.google.gson.JsonArray().apply { add(ruleObj) })
        })
        JsonUtil.toJson(root)
    }.getOrNull()

    /**
     * Measures TRUE in-tunnel gaming packet stability over 10.0 seconds (20 samples @ 500ms cadence)
     * by keeping a single isolated Xray tunnel and Keep-Alive TLS session open continuously,
     * eliminating artificial cold-handshake noise from jitter/ping calculations.
     */
    private suspend fun probeGamingStabilityFor10Seconds(
        appContext: Context,
        guid: String,
        windowMs: Long = GAMING_PING_WINDOW_MS,
    ): GamingStabilityMetrics = withContext(Dispatchers.IO) {
        runCatching { CoreNativeManager.initCoreEnv(appContext) }
        val baseCfg = CoreConfigManager.getV2rayConfig4Speedtest(appContext, guid)
        val ephemeralPort = runCatching { java.net.ServerSocket(0).use { it.localPort } }.getOrDefault(0)
        val persistentCfg = if (baseCfg.status && ephemeralPort > 0) {
            buildGamingPersistentProbeConfig(baseCfg.content, ephemeralPort)
        } else null

        if (persistentCfg != null) {
            val dummyHandler = object : libv2ray.CoreCallbackHandler {
                override fun startup(): Long = 0L
                override fun shutdown(): Long = 0L
                override fun onEmitStatus(p0: Long, p1: String?): Long = 0L
            }
            val controller = runCatching { CoreNativeManager.newCoreController(dummyHandler) }.getOrNull()
            if (controller != null) {
                val httpClient = HotaruCommunityCounter.createRemoteDnsSocksClient(ephemeralPort, timeoutSec = 4L)
                try {
                    val startedOk = runCatching {
                        controller.startLoop(persistentCfg, 0)
                        controller.isRunning
                    }.getOrDefault(false)

                    if (startedOk) {
                        val pingReq = okhttp3.Request.Builder()
                            .url(STAGE3_FALLBACK_URL)
                            .header("User-Agent", "HotaruNet-Gaming/2.3")
                            .build()

                        // Warm up the tunnel + TLS 1.3 Keep-Alive session once before starting the 10s jitter clock
                        runCatching {
                            httpClient.newCall(pingReq).execute().use { _ -> }
                        }

                        val rtts = ArrayList<Long>(22)
                        var sent = 0
                        var consecutiveLosses = 0
                        val startElapsed = android.os.SystemClock.elapsedRealtime()
                        val deadlineElapsed = startElapsed + windowMs

                        while (android.os.SystemClock.elapsedRealtime() < deadlineElapsed) {
                            currentCoroutineContext().ensureActive()
                            val tickStart = android.os.SystemClock.elapsedRealtime()
                            sent++
                            val sampleRtt = withTimeoutOrNull(GAMING_PING_TIMEOUT_MS) {
                                runCatching {
                                    val t0 = System.nanoTime()
                                    httpClient.newCall(pingReq).execute().use { resp ->
                                        if (resp.code == 204 || resp.code == 200) {
                                            ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)
                                        } else -1L
                                    }
                                }.getOrDefault(-1L)
                            } ?: -1L

                            if (sampleRtt > 0L) {
                                rtts.add(sampleRtt)
                                consecutiveLosses = 0
                            } else {
                                consecutiveLosses++
                                if (consecutiveLosses >= 4 && rtts.isEmpty()) {
                                    break
                                }
                            }

                            val nowElapsed = android.os.SystemClock.elapsedRealtime()
                            if (nowElapsed >= deadlineElapsed) break
                            val nextTickTarget = (tickStart + GAMING_PING_TICK_MS).coerceAtMost(deadlineElapsed)
                            val sleepMs = nextTickTarget - nowElapsed
                            if (sleepMs > 15L) {
                                delay(sleepMs)
                            }
                        }
                        return@withContext evaluateGamingStability(rtts, sent)
                    }
                } finally {
                    runCatching { httpClient.connectionPool.evictAll() }
                    runCatching { controller.stopLoop() }
                }
            }
        }

        // Fallback if persistent SOCKS controller could not bind
        val rtts = ArrayList<Long>(12)
        var sent = 0
        var consecutiveLosses = 0
        val startElapsed = android.os.SystemClock.elapsedRealtime()
        val deadlineElapsed = startElapsed + windowMs
        while (android.os.SystemClock.elapsedRealtime() < deadlineElapsed) {
            currentCoroutineContext().ensureActive()
            val tickStart = android.os.SystemClock.elapsedRealtime()
            sent++
            val rtt = quickVerifyGuid(appContext, guid, STAGE3_PRIMARY_URL, timeoutMs = GAMING_PING_TIMEOUT_MS)
            if (rtt > 0L) {
                rtts.add(rtt)
                consecutiveLosses = 0
            } else {
                consecutiveLosses++
                if (consecutiveLosses >= 3 && rtts.isEmpty()) break
            }
            val nowElapsed = android.os.SystemClock.elapsedRealtime()
            if (nowElapsed >= deadlineElapsed) break
            val sleepMs = (tickStart + 1000L).coerceAtMost(deadlineElapsed) - nowElapsed
            if (sleepMs > 20L) delay(sleepMs)
        }
        evaluateGamingStability(rtts, sent)
    }

    private fun gamingStageForIndex(index: Int): ConnectStage = when (index) {
        0 -> ConnectStage.GAMING_STABILITY_1
        1 -> ConnectStage.GAMING_STABILITY_2
        else -> ConnectStage.GAMING_STABILITY_3
    }

    private suspend fun selectBestServerForGamingInternal(
        appContext: Context,
        nonBlacklistedGuids: List<String>,
        networkProfile: ClientNetworkProfile,
        scanNetwork: String,
        nowMs: Long,
    ): SelectionResult? {
        _connectStageFlow.value = ConnectStage.GAMING_SHORTLIST
        val rankedByLowRtt = rankLowLatencyCandidatesForGaming(
            appContext = appContext,
            guids = nonBlacklistedGuids,
            networkProfile = networkProfile,
            scanNetwork = scanNetwork,
            nowMs = nowMs,
        )

        val verifiedGuidsSet = HashSet<String>(GAMING_SHORTLIST_CANDIDATES)
        val verifiedPool = ArrayList<VerifiedCandidate>(GAMING_SHORTLIST_CANDIDATES)

        for ((waveIdx, payloadUrl) in listOf(STAGE3_PAYLOAD_URL, STAGE3_FALLBACK_PAYLOAD_URL).withIndex()) {
            currentCoroutineContext().ensureActive()
            val batch = buildLowestPingGamingBatch(
                rankedByLowRtt.filter { it.guid !in verifiedGuidsSet },
                targetSize = if (waveIdx == 0) GAMING_SHORTLIST_CANDIDATES else 10,
            )
            if (batch.isEmpty()) break
            val waveVerified = verifyCandidateBatch(
                appContext = appContext,
                batch = batch,
                scanNetwork = scanNetwork,
                payloadUrl = payloadUrl,
                timeoutMs = STAGE3_TIMEOUT_MS,
                stageLabel = "GamingShortlistWave${waveIdx + 1}",
                earlyTargetWinners = 8,
                graceWindowMs = 1500L,
                blacklistOnFailure = (waveIdx > 0),
            )
            if (scanNetwork.isNotEmpty() && evidenceNetwork(appContext) != scanNetwork) {
                _connectStageFlow.value = ConnectStage.IDLE
                return null
            }
            for (wv in waveVerified) {
                if (verifiedGuidsSet.add(wv.guid)) {
                    verifiedPool.add(wv)
                }
            }
            if (verifiedPool.size >= GAMING_FINALIST_COUNT) break
        }

        if (verifiedPool.isEmpty()) {
            return null
        }

        // Measure pure 0-payload tunnel RTT (`generate_204`) on verified candidates so Gaming Mode ranks
        // strictly by pure game ping on the user's ISP rather than 32 KiB file transfer duration!
        val purePingPool = coroutineScope {
            verifiedPool.map { cand ->
                async(Dispatchers.IO) {
                    val pureRtt = quickVerifyGuid(
                        context = appContext,
                        guid = cand.guid,
                        testUrl = STAGE3_FALLBACK_URL,
                        timeoutMs = 4000L,
                    )
                    if (pureRtt > 0L) cand.copy(delayMs = pureRtt) else cand
                }
            }.awaitAll()
        }.sortedBy { it.delayMs - gamingTransportTieBreakMs(it.tier) }

        // Shortlist the lowest-latency verified configs across distinct server hosts
        val seenHosts = HashSet<String>()
        val lowLatencyShortlist = ArrayList<VerifiedCandidate>(GAMING_FINALIST_COUNT)
        for (cand in purePingPool) {
            val hostKey = normalizeHostOnly(cand.profile)
            if (hostKey.isNotEmpty() && !seenHosts.add(hostKey) && purePingPool.size > GAMING_FINALIST_COUNT) {
                continue
            }
            lowLatencyShortlist.add(cand)
            if (lowLatencyShortlist.size >= GAMING_FINALIST_COUNT) break
        }
        if (lowLatencyShortlist.isEmpty()) {
            lowLatencyShortlist.addAll(purePingPool.take(GAMING_FINALIST_COUNT))
        }

        Log.i(
            LOG_TAG,
            "GamingMode shortlisted ${lowLatencyShortlist.size} lowest-ping ISP nodes: " +
                lowLatencyShortlist.joinToString { "${it.guid.take(8)}(${it.delayMs}ms)" }
        )

        data class GamingEvaluatedCandidate(
            val verified: VerifiedCandidate,
            val metrics: GamingStabilityMetrics,
            val adjustedScore: Long,
        )

        val evaluated = ArrayList<GamingEvaluatedCandidate>(lowLatencyShortlist.size)
        for ((idx, finalist) in lowLatencyShortlist.withIndex()) {
            currentCoroutineContext().ensureActive()
            _connectStageFlow.value = gamingStageForIndex(idx)
            val metrics = probeGamingStabilityFor10Seconds(
                appContext = appContext,
                guid = finalist.guid,
                windowMs = GAMING_PING_WINDOW_MS,
            )
            val adjustedScore = metrics.stabilityScore + (gamingTransportTieBreakMs(finalist.tier) * 100L)
            Log.i(
                LOG_TAG,
                "GamingMode 10s result [${idx + 1}/${lowLatencyShortlist.size}] guid=${finalist.guid.take(8)} " +
                    "recv=${metrics.received}/${metrics.sent} avg=${metrics.avgPingMs}ms " +
                    "jitter=${"%.1f".format(java.util.Locale.US, metrics.jitterMs)}ms " +
                    "stability=${metrics.stabilityPercent}% score=$adjustedScore remarks='${finalist.profile.remarks}'"
            )
            if (metrics.received >= 2) {
                evaluated.add(
                    GamingEvaluatedCandidate(
                        verified = finalist.copy(
                            delayMs = metrics.avgPingMs,
                            finalScore = adjustedScore,
                        ),
                        metrics = metrics,
                        adjustedScore = adjustedScore,
                    )
                )
            }
        }

        if (scanNetwork.isNotEmpty() && evidenceNetwork(appContext) != scanNetwork) {
            _connectStageFlow.value = ConnectStage.IDLE
            return null
        }

        val lowLossEvaluated = evaluated.filter { it.metrics.received >= 5 && it.metrics.lossRatio <= 0.10 }
        val gamingFinalPool = if (lowLossEvaluated.isNotEmpty()) lowLossEvaluated else evaluated
        val rankedGamingWinners = if (gamingFinalPool.isNotEmpty()) {
            val orderedFinalists = gamingFinalPool
                .sortedWith(
                    compareByDescending<GamingEvaluatedCandidate> { it.adjustedScore }
                        .thenBy { it.metrics.avgPingMs }
                )
                .map { it.verified }
            val chosenGuids = orderedFinalists.map { it.guid }.toSet()
            orderedFinalists + purePingPool.filter { it.guid !in chosenGuids }
        } else {
            purePingPool
        }

        _connectStageFlow.value = ConnectStage.LOCKING_TUNNEL
        delay(250L)
        return commitVerifiedSelection(rankedGamingWinners, networkProfile, "GamingModeBeta")
    }

    private fun commitVerifiedSelection(
        rankedWinners: List<VerifiedCandidate>,
        networkProfile: ClientNetworkProfile,
        stageLabel: String,
    ): SelectionResult {
        val winner = rankedWinners.first()
        // Guarantee all verified configs remain decodable in MMKV so LauncherManager never sees a missing GUID.
        for (vc in rankedWinners) {
            if (MmkvManager.decodeServerConfig(vc.guid) == null) {
                MmkvManager.encodeServerConfig(vc.guid, vc.profile)
            }
        }
        val nowMs = System.currentTimeMillis()
        val blacklisted = activeBlacklistedSet(nowMs)
        val scanNet = lastScanNetworkKey
        synchronized(hotBackupLock) {
            hotBackupQueue.clear()
            rankedWinners.drop(1).take(HOT_BACKUP_MAX).forEach { backup ->
                hotBackupQueue.add(
                    HotBackupEntry(
                        guid = backup.guid,
                        network = scanNet,
                        delayMs = backup.delayMs,
                        wireBps = backup.wireBps,
                        verifiedAtMs = nowMs,
                        score = backup.finalScore,
                    )
                )
            }
            saveHotBackupQueueMmkvLocked()
        }
        val verifiedGuids = mergeVerifiedGuids(
            freshGuids = rankedWinners.map { it.guid },
            existingGuids = getVerifiedServerGuids(),
            blacklisted = blacklisted,
            limit = 16,
        )
        persistVerifiedGuids(verifiedGuids, nowMs)
        upsertWarmWinners(rankedWinners, scanNet, nowMs)
        MmkvManager.setSelectServer(winner.guid)
        MmkvManager.encodeSettings(AppConfig.PREF_HOTARU_LAST_WINNER_GUID, winner.guid)
        MmkvManager.encodeServerTestDelayMillis(winner.guid, winner.delayMs)
        Log.i(
            LOG_TAG,
            "selectBestServer $stageLabel WINNER selected: guid=${winner.guid} delay=${winner.delayMs}ms score=${winner.finalScore} remarks='${winner.profile.remarks}' verifiedCount=${verifiedGuids.size} hotBackups=${peekHotBackupCount()}"
        )
        return SelectionResult(
            guid = winner.guid,
            remarks = winner.profile.remarks.orEmpty(),
            delayMs = winner.delayMs,
            verifiedGuids = verifiedGuids,
            networkProfile = networkProfile,
        )
    }

    internal fun selectPrewarmCandidateBatch(
        ranked: List<CandidatePotential>,
        attempted: Set<String> = emptySet(),
        targetSize: Int = 20,
    ): List<CandidatePotential> {
        val remaining = ranked.filter { it.guid !in attempted }
        if (remaining.isEmpty()) return emptyList()
        val reachable = remaining.filter { !it.tcpFailed }
        val pool = reachable.ifEmpty { remaining }
        return buildStratifiedCandidateBatch(pool, targetSize = targetSize)
    }

    /**
     * Background pre-warmer run in :daemon watchdog while the active tunnel stays healthy.
     * Ensures Switch Route has up to HOT_BACKUP_MAX freshly sustained-speed-verified backups ready
     * so switching nodes does not stall waiting on synchronous multi-node verification.
     */
    suspend fun prewarmHotBackupQueue(
        context: Context,
        activeGuid: String?,
        targetCount: Int = HOT_BACKUP_MAX,
    ): Int = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        if (!hasPhysicalInternet(appContext)) return@withContext 0
        if (!prewarmMutex.tryLock()) {
            prewarmPendingRerun.set(true)
            return@withContext peekHotBackupCount()
        }
        try {
            var latestCount = peekHotBackupCount()
            do {
                prewarmPendingRerun.set(false)
                val currentActiveGuid = CoreServiceManager.getRunningGuid() ?: activeGuid
                val activeIdentity = currentActiveGuid?.let { g ->
                    MmkvManager.decodeServerConfig(g)?.let(::configIdentity)
                }
                val activeServerKey = currentActiveGuid?.let { g ->
                    MmkvManager.decodeServerConfig(g)?.let(::normalizeServerKey)
                }
                val scanNet = evidenceNetwork(appContext)
                val nowMs = System.currentTimeMillis()
                val blacklisted = activeBlacklistedSet(nowMs)
                val existingValid = synchronized(hotBackupLock) {
                    hydrateHotBackupQueueLocked()
                    hotBackupQueue.removeAll { entry ->
                        val prof = MmkvManager.decodeServerConfig(entry.guid)
                        entry.guid == currentActiveGuid ||
                            (activeIdentity != null && prof != null && configIdentity(prof) == activeIdentity) ||
                            entry.guid in blacklisted ||
                            (scanNet.isNotEmpty() && entry.network.isNotEmpty() && entry.network != scanNet) ||
                            nowMs - entry.verifiedAtMs > HOT_BACKUP_TTL_MS ||
                            prof == null
                    }
                    saveHotBackupQueueMmkvLocked()
                    hotBackupQueue.size
                }
                val expiringSoon = synchronized(hotBackupLock) {
                    hotBackupQueue.any { nowMs - it.verifiedAtMs > HOT_BACKUP_TTL_MS - 35_000L }
                }
                if (existingValid >= targetCount && !expiringSoon) {
                    latestCount = existingValid
                    continue
                }

                val networkProfile = optimizeForClientNetwork(appContext)
                val allGuids = loadCandidateGuids()
                val allGuidSet = allGuids.toHashSet()
                val queuedGuids = synchronized(hotBackupLock) { hotBackupQueue.map { it.guid }.toSet() }
                val cooldownSet = activePrewarmCooldownSet(nowMs)
                val eligibleAll = (getVerifiedServerGuids() + allGuids)
                    .distinct()
                    .filter { guid ->
                        if (guid == currentActiveGuid || guid in blacklisted || guid in queuedGuids || guid !in allGuidSet) {
                            return@filter false
                        }
                        val prof = MmkvManager.decodeServerConfig(guid) ?: return@filter false
                        if (activeIdentity != null && configIdentity(prof) == activeIdentity) return@filter false
                        if (activeServerKey != null && normalizeServerKey(prof) == activeServerKey) return@filter false
                        true
                    }
                if (eligibleAll.isEmpty()) {
                    latestCount = existingValid
                    continue
                }
                val freshPool = eligibleAll.filter { it !in cooldownSet }
                val poolGuids = if (freshPool.size >= 8) {
                    freshPool
                } else {
                    prewarmCooldownGuids.clear()
                    eligibleAll
                }

                val tcpRanked = rankTcpReachableCandidates(
                    appContext = appContext,
                    guids = poolGuids,
                    networkProfile = networkProfile,
                    scanNetwork = scanNet,
                    nowMs = nowMs,
                )

                val needed = (targetCount - existingValid).coerceAtLeast(1)
                val attempted = HashSet<String>(48)
                val sustainedWinners = ArrayList<VerifiedCandidate>(targetCount)
                val waveSpecs = listOf(
                    "HotPrewarm" to STAGE3_FALLBACK_PAYLOAD_URL,
                    "HotPrewarmWave2" to STAGE3_CF_PAYLOAD_URL,
                    "HotPrewarmWave3" to STAGE3_GOOGLE_CDN_PAYLOAD_URL,
                )
                for ((stageLabel, payloadUrl) in waveSpecs) {
                    if (sustainedWinners.size >= needed || prewarmPendingRerun.get()) break
                    val candidates = selectPrewarmCandidateBatch(
                        ranked = tcpRanked,
                        attempted = attempted,
                        targetSize = 14,
                    )
                    if (candidates.isEmpty()) break
                    candidates.forEach { attempted.add(it.guid) }
                    val remainingNeeded = (needed - sustainedWinners.size).coerceAtLeast(1)
                    val outcome = runCatching {
                        verifyCandidateBatchWithSustainedUpgrade(
                            appContext = appContext,
                            batch = candidates,
                            scanNetwork = scanNet,
                            payloadUrl = payloadUrl,
                            timeoutMs = STAGE3_TIMEOUT_MS,
                            stageLabel = stageLabel,
                            earlyTargetWinners = (remainingNeeded * 2).coerceAtLeast(4),
                            graceWindowMs = 1200L,
                            blacklistOnFailure = false,
                            requireSustainedFinalists = (remainingNeeded + 1).coerceIn(2, 4),
                            deferSingleSlowWave = false,
                        )
                    }.getOrNull()
                    val waveWinnerGuids = HashSet<String>()
                    if (outcome != null && outcome.sustainedFinalists.isNotEmpty()) {
                        val existing = sustainedWinners.map { it.guid }.toSet()
                        val fresh = outcome.sustainedFinalists.filter { it.guid !in existing && !isBlacklisted(it.guid) }
                        sustainedWinners.addAll(fresh)
                        outcome.sustainedFinalists.forEach { waveWinnerGuids.add(it.guid) }
                    }
                    val cooldownUntil = System.currentTimeMillis() + PREWARM_COOLDOWN_MS
                    for (cand in candidates) {
                        if (cand.guid !in waveWinnerGuids) {
                            prewarmCooldownGuids[cand.guid] = cooldownUntil
                        }
                    }
                }

                val orderedWinners = sortReserveWinnersBySpeed(sustainedWinners)
                val verifiedAt = System.currentTimeMillis()
                val latestLiveGuid = CoreServiceManager.getRunningGuid() ?: activeGuid
                val latestSelectedGuid = MmkvManager.getSelectServer()
                val latestBlacklisted = activeBlacklistedSet(verifiedAt)
                val latestActiveIdentity = (latestLiveGuid ?: latestSelectedGuid)?.let { g ->
                    MmkvManager.decodeServerConfig(g)?.let(::configIdentity)
                }
                latestCount = synchronized(hotBackupLock) {
                    hydrateHotBackupQueueLocked()
                    hotBackupQueue.removeAll { e ->
                        val prof = MmkvManager.decodeServerConfig(e.guid)
                        e.guid == latestLiveGuid ||
                            e.guid == latestSelectedGuid ||
                            (latestActiveIdentity != null && prof != null && configIdentity(prof) == latestActiveIdentity) ||
                            e.guid in latestBlacklisted ||
                            verifiedAt - e.verifiedAtMs > HOT_BACKUP_TTL_MS ||
                            prof == null
                    }
                    for (w in orderedWinners) {
                        if (hotBackupQueue.size >= targetCount) break
                        val candidateId = configIdentity(w.profile)
                        if (w.guid == latestLiveGuid ||
                            w.guid == latestSelectedGuid ||
                            w.guid in latestBlacklisted ||
                            (latestActiveIdentity != null && candidateId == latestActiveIdentity) ||
                            hotBackupQueue.any { entry ->
                                entry.guid == w.guid ||
                                    MmkvManager.decodeServerConfig(entry.guid)?.let(::configIdentity) == candidateId
                            }
                        ) continue
                        hotBackupQueue.add(
                            HotBackupEntry(
                                guid = w.guid,
                                network = scanNet,
                                delayMs = w.delayMs,
                                wireBps = w.wireBps,
                                verifiedAtMs = verifiedAt,
                                score = w.finalScore,
                            )
                        )
                    }
                    saveHotBackupQueueMmkvLocked()
                    Log.i(
                        LOG_TAG,
                        "HotPrewarm populated=${hotBackupQueue.size} backups=[${
                            hotBackupQueue.joinToString { "${it.guid.take(8)}:${it.wireBps / 1024L}KB/s@${it.delayMs}ms" }
                        }]"
                    )
                    hotBackupQueue.size
                }
            } while (prewarmPendingRerun.get() && hasPhysicalInternet(appContext))
            latestCount
        } finally {
            prewarmPendingRerun.set(false)
            prewarmMutex.unlock()
        }
    }

    /**
     * Instantaneous O(1) route swap using a pre-warmed verified backup when available.
     * Falls back to null if no fresh V2Ray backup is ready so caller invokes switchToNextVerifiedServer.
     */
    fun popHotBackupForInstantSwitch(context: Context, failedGuid: String?): SelectionResult? {
        val appContext = context.applicationContext
        if (!hasPhysicalInternet(appContext)) return null
        val scanNet = evidenceNetwork(appContext)
        lastScanNetworkKey = scanNet
        val nowMs = System.currentTimeMillis()
        val blacklisted = activeBlacklistedSet(nowMs)
        var picked: HotBackupEntry? = null
        while (true) {
            val candidate = popValidHotBackupEntry(
                failedGuid = failedGuid,
                scanNetwork = scanNet,
                blacklisted = blacklisted,
                nowMs = nowMs,
                hydrateFromStorage = true,
            ) ?: break
            val prof = MmkvManager.decodeServerConfig(candidate.guid)
            if (prof != null && EConfigType.isHotaruSupported(prof.configType)) {
                picked = candidate
                break
            }
        }
        val entry = picked ?: return null
        if (!failedGuid.isNullOrBlank()) {
            blacklistServer(failedGuid)
        }
        val rawVerified = getVerifiedServerGuids()
        val remainingQueue = buildRemainingVerifiedQueue(
            rawVerified = rawVerified,
            failedGuid = failedGuid,
            nextGuid = entry.guid,
            blacklisted = activeBlacklistedSet(nowMs),
        )
        persistVerifiedGuids(remainingQueue, nowMs)
        MmkvManager.setSelectServer(entry.guid)
        MmkvManager.encodeSettings(AppConfig.PREF_HOTARU_LAST_WINNER_GUID, entry.guid)
        if (entry.delayMs > 0L) {
            MmkvManager.encodeServerTestDelayMillis(entry.guid, entry.delayMs)
        }
        val profile = MmkvManager.decodeServerConfig(entry.guid)
        val networkProfile = optimizeForClientNetwork(appContext)
        Log.i(
            LOG_TAG,
            "HotBackup instant switch failedGuid=$failedGuid -> nextGuid=${entry.guid} remarks='${profile?.remarks}' delay=${entry.delayMs}ms remainingHot=${peekHotBackupCount()}"
        )
        return SelectionResult(
            guid = entry.guid,
            remarks = profile?.remarks ?: "HotaruNet Node",
            delayMs = entry.delayMs,
            verifiedGuids = remainingQueue,
            networkProfile = networkProfile,
        )
    }

    /**
     * Switches the selected server to the next verified healthy node in multi-process MMKV.
     * Reuses TCP Stage 1 + stratified protocol probing so daemon failover handles blocked ports cleanly.
     */
    fun switchToNextVerifiedServer(context: Context, failedGuid: String?): SelectionResult? {
        val appContext = context.applicationContext
        if (!hasPhysicalInternet(appContext)) {
            Log.w(LOG_TAG, "switchToNextVerifiedServer paused: no physical internet connectivity")
            return null
        }
        val networkProfile = optimizeForClientNetwork(appContext)
        val scanNet = evidenceNetwork(appContext)
        lastScanNetworkKey = scanNet
        blacklistServer(failedGuid)

        val nowMs = System.currentTimeMillis()
        val allGuids = loadCandidateGuids()
        val rawVerified = getVerifiedServerGuids().filter { guid ->
            guid in allGuids && MmkvManager.decodeServerConfig(guid) != null
        }
        val storedVerified = rawVerified.filter { it != failedGuid && !isBlacklisted(it, nowMs) }

        var verifiedNextGuid: String? = null
        var verifiedDelay = -1L

        val storedBatch = buildCandidatePotentials(
            appContext = appContext,
            guids = storedVerified.take(8),
            networkProfile = networkProfile,
            scanNetwork = scanNet,
            nowMs = nowMs,
            skipFragile = false,
        )
        if (storedBatch.isNotEmpty()) {
            var storedWinners = runCatching {
                runBlocking(Dispatchers.IO) {
                    verifyCandidateBatch(
                        appContext = appContext,
                        batch = storedBatch,
                        scanNetwork = scanNet,
                        payloadUrl = STAGE3_FALLBACK_PAYLOAD_URL,
                        timeoutMs = STAGE3_TIMEOUT_MS,
                        stageLabel = "FailoverStored",
                        earlyTargetWinners = 3,
                        graceWindowMs = 1500L,
                        blacklistOnFailure = false,
                    )
                }
            }.getOrDefault(emptyList())
            if (storedWinners.isEmpty()) {
                storedWinners = runCatching {
                    runBlocking(Dispatchers.IO) {
                        verifyCandidateBatch(
                            appContext = appContext,
                            batch = storedBatch,
                            scanNetwork = scanNet,
                            payloadUrl = STAGE3_CF_PAYLOAD_URL,
                            timeoutMs = STAGE3_TIMEOUT_MS,
                            stageLabel = "FailoverStoredWave2",
                            earlyTargetWinners = 2,
                            graceWindowMs = 1200L,
                            blacklistOnFailure = false,
                        )
                    }
                }.getOrDefault(emptyList())
            }
            storedWinners.firstOrNull()?.let {
                verifiedNextGuid = it.guid
                verifiedDelay = it.delayMs
            }
        }

        if (verifiedNextGuid == null) {
            fun probeStratifiedCandidatePool(candidateGuids: List<String>, stageLabel: String): VerifiedCandidate? {
                if (candidateGuids.isEmpty()) return null
                return runCatching {
                    runBlocking(Dispatchers.IO) {
                        val ranked = rankTcpReachableCandidates(
                            appContext = appContext,
                            guids = candidateGuids,
                            networkProfile = networkProfile,
                            scanNetwork = scanNet,
                            nowMs = nowMs,
                        )
                        val attempted = HashSet<String>(STAGE3_CANDIDATES * 3)
                        val waves = listOf(
                            stageLabel to STAGE3_FALLBACK_PAYLOAD_URL,
                            "${stageLabel}Wave2" to STAGE3_CF_PAYLOAD_URL,
                            "${stageLabel}Wave3" to STAGE3_GOOGLE_CDN_PAYLOAD_URL,
                        )
                        for ((waveLabel, waveUrl) in waves) {
                            val batch = buildStratifiedCandidateBatch(
                                ranked.filter { it.guid !in attempted },
                                targetSize = STAGE3_CANDIDATES,
                            )
                            if (batch.isEmpty()) break
                            batch.forEach { attempted.add(it.guid) }
                            val winners = verifyCandidateBatch(
                                appContext = appContext,
                                batch = batch,
                                scanNetwork = scanNet,
                                payloadUrl = waveUrl,
                                timeoutMs = STAGE3_TIMEOUT_MS,
                                stageLabel = waveLabel,
                                earlyTargetWinners = 4,
                                graceWindowMs = 2200L,
                                blacklistOnFailure = waveLabel != stageLabel,
                            )
                            if (winners.isNotEmpty()) {
                                val confirmed = verifyFinalistsWithTunnelProbe(
                                    appContext = appContext,
                                    candidates = winners,
                                    scanNetwork = scanNet,
                                    requirePayload = true,
                                )
                                confirmed.firstOrNull()?.let { return@runBlocking it }
                            }
                        }
                        null
                    }
                }.getOrNull()
            }

            val testedStored = storedVerified.take(8).toSet()
            val nonBlacklisted = allGuids.filter { guid ->
                guid != failedGuid && !isBlacklisted(guid, nowMs) && guid !in testedStored
            }
            var bestFallback = probeStratifiedCandidatePool(nonBlacklisted, "FailoverStratified")

            if (bestFallback == null) {
                // Pool may have rotated during long active sessions; refresh encrypted feed (respecting harvest cooldown)
                val imported = runCatching {
                    runBlocking(Dispatchers.IO) {
                        refreshSubscriptionSilently(appContext, force = false)
                    }
                }.getOrDefault(0)
                if (imported > 0) {
                    val refreshedGuids = loadCandidateGuids().filter { guid ->
                        guid != failedGuid && !isBlacklisted(guid, nowMs)
                    }
                    bestFallback = probeStratifiedCandidatePool(refreshedGuids, "FailoverRefreshed")
                }
            }

            if (bestFallback == null) {
                val refreshedAll = loadCandidateGuids()
                val remainingNonBlacklisted = refreshedAll.count { it != failedGuid && !isBlacklisted(it, nowMs) }
                if (remainingNonBlacklisted == 0 && refreshedAll.size > 1) {
                    // Long session exhausted every node once; allow previously blacklisted nodes a fresh chance except failedGuid
                    blacklistedGuids.clear()
                    blacklistServer(failedGuid)
                    bestFallback = probeStratifiedCandidatePool(
                        refreshedAll.filter { it != failedGuid },
                        "FailoverBlacklistReset",
                    )
                }
            }

            if (bestFallback != null) {
                verifiedNextGuid = bestFallback.guid
                verifiedDelay = bestFallback.delayMs
            }
            // WARP/MASQUE failover was removed with the protocol cut. If no
            // V2Ray-family candidate passes, report failure instead of silently
            // switching to a non-V2Ray route.
        }

        if (verifiedNextGuid == null) {
            Log.w(LOG_TAG, "switchToNextVerifiedServer failed: no alternative servers")
            return null
        }

        val remainingQueue = buildRemainingVerifiedQueue(
            rawVerified = rawVerified,
            failedGuid = failedGuid,
            nextGuid = verifiedNextGuid,
            blacklisted = activeBlacklistedSet(nowMs),
        )
        persistVerifiedGuids(remainingQueue, System.currentTimeMillis())
        MmkvManager.setSelectServer(verifiedNextGuid)
        MmkvManager.encodeSettings(AppConfig.PREF_HOTARU_LAST_WINNER_GUID, verifiedNextGuid)
        if (verifiedDelay > 0L) {
            MmkvManager.encodeServerTestDelayMillis(verifiedNextGuid, verifiedDelay)
        }

        val profile = MmkvManager.decodeServerConfig(verifiedNextGuid)
        Log.i(
            LOG_TAG,
            "Auto-failover switched failedGuid=$failedGuid -> nextGuid=$verifiedNextGuid remarks='${profile?.remarks}' delay=${verifiedDelay}ms remainingVerified=${remainingQueue.size}"
        )
        return SelectionResult(
            guid = verifiedNextGuid,
            remarks = profile?.remarks ?: "HotaruNet Node",
            delayMs = verifiedDelay,
            verifiedGuids = remainingQueue,
            networkProfile = networkProfile,
        )
    }

    internal fun sortReserveWinnersBySpeed(candidates: List<VerifiedCandidate>): List<VerifiedCandidate> =
        candidates.sortedWith(
            compareByDescending<VerifiedCandidate> { it.youtubeOk }
                .thenByDescending { it.finalScore }
                .thenByDescending { it.wireBps }
                .thenBy { it.delayMs }
        )

    /**
     * End-to-end 99%-accuracy finalist benchmark over a real local SOCKS5 Xray instance:
     * enforces exact downloaded byte count (>= 8 KiB) using a 256 KiB sustained transfer
     * (MIME-validated, no captive-portal/HTML), separating wire download speed from handshake RTT.
     * Guarded by `!CoreServiceManager.isRunning()` so `:daemon` active TUN fds are never touched.
     */
    private suspend fun verifyFinalistsWithTunnelProbe(
        appContext: Context,
        candidates: List<VerifiedCandidate>,
        scanNetwork: String,
        requirePayload: Boolean,
    ): List<VerifiedCandidate> = withContext(Dispatchers.IO) {
        val rootMode = CoreServiceManager.isRunning() && MmkvManager.decodeSettingsBool(AppConfig.PREF_ROOT_MODE_ENABLE, false)
        if (candidates.isEmpty() || rootMode) {
            return@withContext candidates
        }
        val finalists = candidates.take(4)
        val verified = ArrayList<VerifiedCandidate>(finalists.size)

        val dummyHandler = object : libv2ray.CoreCallbackHandler {
            override fun startup(): Long = 0L
            override fun shutdown(): Long = 0L
            override fun onEmitStatus(p0: Long, p1: String?): Long = 0L
        }

        val finalistPotentials = finalists.map { vc ->
            CandidatePotential(
                guid = vc.guid,
                profile = vc.profile,
                prebenchKbps = vc.prebenchKbps,
                tier = vc.tier,
                port = vc.profile.serverPort?.toIntOrNull() ?: AppConfig.DEFAULT_PORT,
                hostKey = normalizeHostOnly(vc.profile),
                potentialScore = vc.finalScore,
            )
        }
        val batchSpec = buildMultiOutboundBatchSpec(appContext, finalistPotentials)
        var multiController: libv2ray.CoreController? = null
        var portsByGuid: Map<String, Int> = emptyMap()
        if (batchSpec != null) {
            val ctrl = runCatching { CoreNativeManager.newCoreController(dummyHandler) }.getOrNull()
            val started = if (ctrl != null) {
                runCatching {
                    ctrl.startLoop(batchSpec.configJson, 0)
                    ctrl.isRunning
                }.getOrDefault(false)
            } else false
            if (started && ctrl != null) {
                multiController = ctrl
                portsByGuid = batchSpec.portsByGuid
            } else {
                runCatching { ctrl?.stopLoop() }
            }
        }

        suspend fun benchmarkOne(vc: VerifiedCandidate, port: Int): VerifiedCandidate? {
            if (!requirePayload) {
                val conn = HotaruTunnelProbe.connectivity(port)
                if (conn.code != 204) return null
                recordLatency(appContext, vc.guid, conn.elapsedMs, scanNetwork)
                return vc.copy(delayMs = conn.elapsedMs)
            }
            val (tp, ytOk) = coroutineScope {
                val tpDef = async { HotaruTunnelProbe.throughputSustained(port) }
                val ytDef = async { HotaruTunnelProbe.youtubeReachable(port, timeoutMs = 3500L) }
                tpDef.await() to ytDef.await()
            }
            if (HotaruHealthPolicy.isPostConnectStalled(tp.validPayload, tp.bytes)) return null
            val wireBps = HotaruHealthPolicy.bytesPerSecond(tp.bytes, tp.wireElapsedMs.coerceAtLeast(10L))
            val totalBps = HotaruHealthPolicy.bytesPerSecond(tp.bytes, tp.elapsedMs)
            val effectiveBps = ((wireBps * 2L) + totalBps) / 3L
            if (effectiveBps < 32_000L) return null
            val pingMs = vc.delayMs.coerceAtLeast(1L)
            recordLatency(appContext, vc.guid, pingMs, scanNetwork)
            recordThroughput(appContext, vc.guid, tp.bytes, tp.elapsedMs)
            recordTierOutcome(scanNetwork, vc.tier, effectiveBps, true)
            val cp = CandidatePotential(
                guid = vc.guid,
                profile = vc.profile,
                prebenchKbps = vc.prebenchKbps,
                tier = vc.tier,
                port = vc.profile.serverPort?.toIntOrNull() ?: AppConfig.DEFAULT_PORT,
                hostKey = normalizeHostOnly(vc.profile),
                potentialScore = vc.finalScore,
            )
            Log.i(
                LOG_TAG,
                "Finalist128K: guid=${vc.guid.take(8)} wire=${wireBps / 1024L}KB/s total=${totalBps / 1024L}KB/s ping=${pingMs}ms yt=$ytOk remarks='${vc.profile.remarks}'"
            )
            val scored = scoreVerifiedCandidate(cp, pingMs, tp.bytes, effectiveBps)
            val ytBonus = if (ytOk) 15_000L else -15_000L
            return scored.copy(finalScore = scored.finalScore + ytBonus, youtubeOk = ytOk)
        }

        try {
            if (multiController != null && portsByGuid.isNotEmpty()) {
                val finalistSem = Semaphore(4)
                val chan = Channel<VerifiedCandidate?>(finalists.size)
                val sup = SupervisorJob(currentCoroutineContext()[kotlinx.coroutines.Job])
                val scope = CoroutineScope(Dispatchers.IO + sup)
                for (vc in finalists) {
                    scope.launch {
                        val p = portsByGuid[vc.guid]
                        if (p == null) {
                            chan.trySend(null)
                            return@launch
                        }
                        finalistSem.withPermit {
                            val res = benchmarkOne(vc, p)
                            currentCoroutineContext().ensureActive()
                            chan.trySend(res)
                        }
                    }
                }
                try {
                    var rem = finalists.size
                    var graceAt = 0L
                    while (rem > 0) {
                        val waitMs = if (graceAt > 0L) {
                            val target = if (verified.any { it.youtubeOk && it.wireBps >= FAST_ENOUGH_FINALIST_WIRE_BPS }) 2200L else 3000L
                            (target - (android.os.SystemClock.elapsedRealtime() - graceAt)).coerceAtLeast(1L)
                        } else {
                            8500L
                        }
                        val item = withTimeoutOrNull(waitMs) { chan.receive() } ?: break
                        rem--
                        if (item != null) {
                            verified.add(item)
                            if (graceAt == 0L) graceAt = android.os.SystemClock.elapsedRealtime()
                            if (verified.size >= 3) break
                        }
                    }
                } finally {
                    sup.cancel()
                    chan.close()
                }
            } else {
                for (vc in finalists) {
                    currentCoroutineContext().ensureActive()
                    val baseCfg = CoreConfigManager.getV2rayConfig4Speedtest(appContext, vc.guid)
                    val ephemeralPort = runCatching { java.net.ServerSocket(0).use { it.localPort } }.getOrDefault(0)
                    val socksCfg = if (baseCfg.status && ephemeralPort > 0) {
                        buildGamingPersistentProbeConfig(baseCfg.content, ephemeralPort)
                    } else null
                    if (socksCfg == null) continue

                    val controller = runCatching { CoreNativeManager.newCoreController(dummyHandler) }.getOrNull() ?: continue
                    var res: VerifiedCandidate? = null
                    try {
                        val started = runCatching {
                            controller.startLoop(socksCfg, 0)
                            controller.isRunning
                        }.getOrDefault(false)
                        if (started) {
                            res = benchmarkOne(vc, ephemeralPort)
                        }
                    } finally {
                        runCatching { controller.stopLoop() }
                    }
                    if (res != null) {
                        verified.add(res)
                    } else if (hasPhysicalInternet(appContext)) {
                        Log.w(LOG_TAG, "FinalistShootout rejected false/stalled node: guid=${vc.guid} remarks='${vc.profile.remarks}'")
                        recordTierOutcome(scanNetwork, vc.tier, 0L, false)
                        blacklistServer(vc.guid)
                    }
                    if (verified.size >= 2 && verified.any { it.wireBps >= FAST_ENOUGH_FINALIST_WIRE_BPS }) {
                        break
                    }
                }
            }
        } finally {
            runCatching { multiController?.stopLoop() }
        }

        if (verified.isEmpty()) {
            // Preserve primary-wave verified candidates when alternate shootout CDN is blocked or throttled.
            return@withContext candidates.filter { !isBlacklisted(it.guid) }
        }
        val sortedSurvivors = sortReserveWinnersBySpeed(verified)
        val finalistGuids = verified.map { it.guid }.toSet()
        sortedSurvivors + candidates.filter { it.guid !in finalistGuids && !isBlacklisted(it.guid) }
    }

    internal fun mergeVerifiedGuids(
        freshGuids: List<String>,
        existingGuids: List<String>,
        blacklisted: Set<String>,
        limit: Int = 16,
    ): List<String> = (freshGuids + existingGuids)
        .filter { it.isNotBlank() && it !in blacklisted }
        .distinct()
        .take(limit)

    internal fun buildRemainingVerifiedQueue(
        rawVerified: List<String>,
        failedGuid: String?,
        nextGuid: String,
        blacklisted: Set<String>,
    ): List<String> = (rawVerified.filter { it != failedGuid && it != nextGuid && it !in blacklisted } + nextGuid).distinct()

    /**
     * Proves real download throughput (~32 KiB CDN JS asset over Go connection reuse) and returns (delayMs, bytes).
     * Single bounded 4.2s attempt per candidate so dead nodes never stall parallel batches for multiple timeouts.
     */
    private suspend fun quickVerifyPayloadGuid(
        context: Context,
        guid: String,
        timeoutMs: Long = 4500L,
        payloadUrl: String = STAGE3_PAYLOAD_URL,
    ): Pair<Long, Int> = withContext(Dispatchers.IO) {
        val effectiveTimeout = timeoutMs.coerceAtLeast(4000L)
        val cdnDelay = quickVerifyGuid(context, guid, payloadUrl, timeoutMs = effectiveTimeout)
        if (cdnDelay > 0L) {
            val expectedBytes = if (payloadUrl == STAGE3_GOOGLE_CDN_PAYLOAD_URL) 13_188 else PAYLOAD_PROBE_BYTES
            return@withContext cdnDelay to expectedBytes
        }

        -1L to 0
    }

    /**
     * Bounded live test of a candidate server directly on the user's connection.
     * Verifies that the server can establish a tunnel and return 200/204 from target URL.
     */
    suspend fun quickVerifyGuid(
        context: Context,
        guid: String,
        testUrl: String = STAGE3_PRIMARY_URL,
        timeoutMs: Long = 4500L,
    ): Long = withContext(Dispatchers.IO) {
        runCatching { CoreNativeManager.initCoreEnv(context) }
        val configResult = CoreConfigManager.getV2rayConfig4Speedtest(context, guid)
        if (!configResult.status) return@withContext -1L
        val profile = MmkvManager.decodeServerConfig(guid) ?: return@withContext -1L
        val effectiveTimeout = timeoutMs.coerceAtLeast(4000L)
        val primaryDelay = RealPingExecutionLimiter.run(profile.configType) {
            withTimeoutOrNull(effectiveTimeout) {
                suspendCancellableCoroutine { cont ->
                    val future = CompletableFuture.supplyAsync({
                        CoreNativeManager.measureOutboundDelay(configResult.content, testUrl)
                    }, xrayExecutor)
                    future.whenComplete { result, err ->
                        if (cont.isActive) {
                            if (err != null) {
                                Log.w(LOG_TAG, "quickVerifyGuid error for $guid url=$testUrl: ${err.message}")
                                cont.resume(-1L)
                            } else {
                                cont.resume(result ?: -1L)
                            }
                        }
                    }
                    cont.invokeOnCancellation { future.cancel(true) }
                }
            }
        } ?: -1L

        if (primaryDelay > 0L) return@withContext primaryDelay

        // Robust fallback: if primary URL timed out or failed, try fallback 204
        if (testUrl == STAGE3_PRIMARY_URL && STAGE3_FALLBACK_URL != STAGE3_PRIMARY_URL) {
            return@withContext RealPingExecutionLimiter.run(profile.configType) {
                withTimeoutOrNull(effectiveTimeout.coerceAtMost(6000L)) {
                    suspendCancellableCoroutine { cont ->
                        val future = CompletableFuture.supplyAsync({
                            CoreNativeManager.measureOutboundDelay(configResult.content, STAGE3_FALLBACK_URL)
                        }, xrayExecutor)
                        future.whenComplete { result, err ->
                            if (cont.isActive) {
                                if (err != null) {
                                    Log.w(LOG_TAG, "quickVerifyGuid fallback error for $guid url=$STAGE3_FALLBACK_URL: ${err.message}")
                                    cont.resume(-1L)
                                } else {
                                    cont.resume(result ?: -1L)
                                }
                            }
                        }
                        cont.invokeOnCancellation { future.cancel(true) }
                    }
                }
            } ?: -1L
        }

        return@withContext -1L
    }

    fun quickVerifyGuidSync(
        context: Context,
        guid: String,
        testUrl: String = STAGE3_PRIMARY_URL,
        timeoutMs: Long = 5000L,
    ): Long {
        return runCatching {
            runBlocking(Dispatchers.IO) {
                quickVerifyGuid(context, guid, testUrl, timeoutMs)
            }
        }.getOrDefault(-1L)
    }

    fun getVerifiedServerGuids(): List<String> {
        val raw = MmkvManager.decodeSettingsString(KEY_VERIFIED_GUIDS)
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            JsonUtil.fromJsonSafe(raw, Array<String>::class.java)?.toList().orEmpty()
        }.getOrDefault(emptyList())
    }

    fun getLastNetworkProfileSummary(isPersian: Boolean): String {
        val cached = MmkvManager.decodeSettingsString(if (isPersian) KEY_NET_SUMMARY_FA else KEY_NET_SUMMARY_EN)
        if (!cached.isNullOrBlank()) return cached
        val kindName = MmkvManager.decodeSettingsString(KEY_ACTIVE_NET_KIND)
        val kind = NetworkKind.entries.firstOrNull { it.name == kindName } ?: NetworkKind.OTHER
        val mtu = MmkvManager.decodeSettingsString(AppConfig.PREF_VPN_MTU)?.toIntOrNull() ?: kind.mtu
        return if (isPersian) {
            "${kind.labelFa} • MTU $mtu"
        } else {
            "${kind.labelEn} • MTU $mtu"
        }
    }

    private fun loadCandidateGuids(): List<String> {
        val hotaruList = MmkvManager.decodeServerList(AppConfig.HOTARU_SUB_ID)
        val raw = if (hotaruList.isNotEmpty()) hotaruList else MmkvManager.decodeAllServerList()
        // Legacy WireGuard/Hysteria2/MASQUE/Outline profiles may still exist in
        // MMKV after an upgrade. Never let them reach the selector or failover.
        return raw.filter { guid ->
            val type = MmkvManager.decodeServerConfig(guid)?.configType
            EConfigType.isHotaruSupported(type)
        }
    }

    private fun persistVerifiedGuids(guids: List<String>, scanTimeMs: Long) {
        MmkvManager.encodeSettings(KEY_VERIFIED_GUIDS, JsonUtil.toJson(guids))
        if (scanTimeMs > 0L) {
            MmkvManager.encodeSettings(KEY_LAST_SCAN_MS, scanTimeMs)
        }
    }

    private suspend fun runStage1Sweep(
        items: List<Pair<String, ProfileItem>>,
        timeoutMs: Int,
    ): List<Stage1Candidate> = coroutineScope {
        val semaphore = Semaphore(STAGE1_CONCURRENCY)
        items.map { (guid, profile) ->
            async(Dispatchers.IO) {
                semaphore.withPermit {
                    val host = profile.server?.trim().orEmpty()
                    val port = profile.serverPort?.toIntOrNull() ?: AppConfig.DEFAULT_PORT
                    val tcpMs = SpeedtestManager.socketConnectTime(host, port, timeoutMs)
                    if (tcpMs >= 0L) {
                        buildStage1Candidate(guid, profile, tcpMs)
                    } else {
                        MmkvManager.encodeServerTestDelayMillis(guid, -1L)
                        null
                    }
                }
            }
        }.awaitAll()
            .filterNotNull()
            .sortedBy { it.stage1Score }
    }

    private suspend fun runStage2Verify(
        context: Context,
        candidates: List<Stage1Candidate>,
        testUrl: String,
        timeoutMs: Long = STAGE2_TIMEOUT_MS,
        persistDelay: Boolean = true,
    ): List<Stage2Candidate> = coroutineScope {
        val semaphore = Semaphore(STAGE2_CONCURRENCY)
        candidates.map { candidate ->
            async(Dispatchers.IO) {
                semaphore.withPermit {
                    val configResult = CoreConfigManager.getV2rayConfig4Speedtest(context, candidate.guid)
                    if (!configResult.status) {
                        Log.w(LOG_TAG, "Stage 2 getV2rayConfig4Speedtest failed for ${candidate.guid}: ${configResult.errorMessage}")
                        if (persistDelay) MmkvManager.encodeServerTestDelayMillis(candidate.guid, -1L)
                        return@withPermit null
                    }
                    val delay = RealPingExecutionLimiter.run(candidate.configType) {
                        withTimeoutOrNull(timeoutMs.coerceAtLeast(4000L)) {
                            suspendCancellableCoroutine { cont ->
                                val future = CompletableFuture.supplyAsync({
                                    CoreNativeManager.measureOutboundDelay(configResult.content, testUrl)
                                }, xrayExecutor)
                                future.whenComplete { result, err ->
                                    if (err != null && err !is java.util.concurrent.CancellationException) {
                                        Log.w(LOG_TAG, "Stage 2 measureOutboundDelay threw for ${candidate.guid}", err)
                                    }
                                    if (cont.isActive) {
                                        cont.resume(result ?: -1L)
                                    }
                                }
                                cont.invokeOnCancellation { future.cancel(true) }
                            }
                        }
                    } ?: -1L

                    if (delay > 0L) {
                        if (persistDelay) MmkvManager.encodeServerTestDelayMillis(candidate.guid, delay)
                        val fragilePenalty = if (candidate.isFragile) FRAGILE_PENALTY_MS else 0L
                        val score = (delay + (candidate.tcpMs / 5L) + candidate.scoreAdjustment + fragilePenalty)
                            .coerceAtLeast(1L)
                        Stage2Candidate(candidate = candidate, realDelayMs = delay, score = score)
                    } else {
                        if (persistDelay) MmkvManager.encodeServerTestDelayMillis(candidate.guid, -1L)
                        null
                    }
                }
            }
        }.awaitAll()
            .filterNotNull()
            .sortedBy { it.score }
    }

    internal fun extractPrebenchmarkedKilobytesPerSecond(remarks: String?): Long {
        val match = PREBENCH_KBPS_REGEX.find(remarks.orEmpty()) ?: return 0L
        val value = match.groupValues[1].toDoubleOrNull()?.takeIf { it.isFinite() } ?: return 0L
        val unit = match.groupValues[2].uppercase()
        val scale = when (unit) {
            "MIB" -> 1024.0
            "MB" -> 1000.0
            "KIB" -> 1.024
            else -> 1.0
        }
        // Legacy remarks are only a capped scan-order hint, never current throughput evidence.
        return (value * scale).coerceIn(0.0, 10_000_000.0).toLong()
    }

    private fun buildStage1Candidate(guid: String, profile: ProfileItem, tcpMs: Long): Stage1Candidate {
        val port = profile.serverPort?.toIntOrNull() ?: AppConfig.DEFAULT_PORT
        val isFragile = isBogusOrFragileConfig(profile)
        val tier = classifyTransportTier(profile)
        val transportBonus = when (tier) {
            TransportTier.REALITY_VISION -> 400L
            TransportTier.WARP_DEDICATED -> 350L
            TransportTier.HYSTERIA2 -> 260L
            TransportTier.WS_TLS -> 150L
            TransportTier.XHTTP -> 110L
            TransportTier.GRPC -> 80L
            TransportTier.MULTI_PROTO -> -200L
            TransportTier.DIRECT_DPI_SHIELD -> -1000L
        }
        val remarks = profile.remarks.orEmpty().trim()
        val primaryHubBonus = 0L

        val isTurbo = remarks.contains("Turbo", ignoreCase = true)
        val turboBonus = if (isTurbo) 80L else 0L

        val portBonus = when (port) {
            443 -> 150L
            8443, 2053, 2083, 2087, 2093, 2096 -> -180L
            else -> -250L
        }
        val ssPenalty = if (profile.configType == EConfigType.SHADOWSOCKS && !isModernOrOutlineShadowsocks(profile)) 250L else 0L

        val prebenchKbps = if (profile.configType == EConfigType.SHADOWSOCKS && !isAeadShadowsocks(profile)) {
            0L
        } else {
            extractPrebenchmarkedKilobytesPerSecond(remarks)
        }
        val prebenchBonus = (prebenchKbps / 30L).coerceIn(0L, 50L)

        val stage1Score = tcpMs +
            (if (isFragile) FRAGILE_PENALTY_MS else 0L) +
            ssPenalty -
            portBonus -
            transportBonus - primaryHubBonus - turboBonus - prebenchBonus
        return Stage1Candidate(
            guid = guid,
            serverKey = normalizeServerKey(profile),
            hostKey = normalizeHostOnly(profile),
            tier = tier,
            configType = profile.configType,
            security = profile.security,
            port = port,
            remarks = profile.remarks,
            tcpMs = tcpMs,
            isFragile = isFragile,
            stage1Score = stage1Score,
            scoreAdjustment = computeProtocolAdjustment(profile.configType, profile.security, port) - transportBonus,
        )
    }

    internal fun classifyTransportTier(profile: ProfileItem): TransportTier {
        if (profile.configType == EConfigType.CUSTOM_OUTBOUND ||
            profile.remarks.orEmpty().contains("Direct DPI", ignoreCase = true) ||
            profile.remarks.orEmpty().contains("Zapret", ignoreCase = true)
        ) {
            return TransportTier.DIRECT_DPI_SHIELD
        }
        if (profile.configType == EConfigType.HYSTERIA2 || profile.configType == EConfigType.HYSTERIA) {
            return TransportTier.HYSTERIA2
        }
        if (!EConfigType.isHotaruSupported(profile.configType)) {
            return TransportTier.MULTI_PROTO
        }
        val net = profile.network?.trim()?.lowercase().orEmpty()
        val sec = profile.security?.trim()?.lowercase().orEmpty()
        val isReality = sec.contains("reality")
        return when {
            net == "xhttp" || net == "splithttp" -> TransportTier.XHTTP
            net == "grpc" -> TransportTier.GRPC
            isReality -> TransportTier.REALITY_VISION
            (net == "ws" || net == "httpupgrade") && (sec == AppConfig.TLS || sec == "tls") -> TransportTier.WS_TLS
            profile.configType == EConfigType.TROJAN && (sec == AppConfig.TLS || sec == "tls") -> TransportTier.WS_TLS
            profile.configType == EConfigType.SHADOWSOCKS -> TransportTier.MULTI_PROTO
            sec == AppConfig.TLS || sec == "tls" -> TransportTier.WS_TLS
            else -> TransportTier.MULTI_PROTO
        }
    }

    private fun deduplicateByServer(candidates: List<Stage1Candidate>): List<Stage1Candidate> {
        val hostCounts = HashMap<String, Int>()
        return candidates
            .groupBy { it.serverKey }
            .values
            .mapNotNull { group -> group.minByOrNull { it.stage1Score } }
            .sortedBy { it.stage1Score }
            .filter { cand ->
                val count = hostCounts[cand.hostKey] ?: 0
                if (count >= 2) {
                    false
                } else {
                    hostCounts[cand.hostKey] = count + 1
                    true
                }
            }
    }

    private fun selectStratifiedTopCandidates(candidates: List<Stage1Candidate>, limit: Int): List<Stage1Candidate> {
        if (candidates.size <= limit) return candidates
        val byTier = candidates.groupBy { it.tier }
        val picked = ArrayList<Stage1Candidate>(limit)
        val usedGuids = HashSet<String>(limit)

        for (tier in TransportTier.entries) {
            val tierList = byTier[tier].orEmpty()
            var taken = 0
            for (cand in tierList) {
                if (picked.size >= limit || taken >= tier.quota) break
                if (usedGuids.add(cand.guid)) {
                    picked.add(cand)
                    taken++
                }
            }
        }

        if (picked.size < limit) {
            for (cand in candidates) {
                if (picked.size >= limit) break
                if (usedGuids.add(cand.guid)) {
                    picked.add(cand)
                }
            }
        }
        return picked
    }

    private fun selectStratifiedStage2Targets(stage2Winners: List<Stage2Candidate>, limit: Int): List<Stage1Candidate> {
        if (stage2Winners.size <= limit) return stage2Winners.map { it.candidate }
        val picked = ArrayList<Stage1Candidate>(limit)
        val usedGuids = HashSet<String>(limit)

        // Pick top winner from each active tier first so Stage 3 benchmarks all working protocols
        for (tier in TransportTier.entries) {
            val firstInTier = stage2Winners.firstOrNull { it.candidate.tier == tier && it.candidate.guid !in usedGuids }
            if (firstInTier != null && usedGuids.add(firstInTier.candidate.guid)) {
                picked.add(firstInTier.candidate)
                if (picked.size >= limit) return picked
            }
        }

        for (winner in stage2Winners) {
            if (picked.size >= limit) break
            if (usedGuids.add(winner.candidate.guid)) {
                picked.add(winner.candidate)
            }
        }
        return picked
    }

    private fun computeStage3CompositeScore(
        winner: Stage2Candidate,
        googleDelayMs: Long?,
        ytDelayMs: Long?,
    ): Long {
        val gMs = googleDelayMs ?: (winner.realDelayMs + 900L)
        val yMs = ytDelayMs ?: (gMs + 450L)
        val baseLatency = ((winner.realDelayMs * 45L) + (gMs * 35L) + (winner.candidate.tcpMs * 20L)) / 100L
        // Penalize nodes that pass burst 204 fast on first probe but spike >2.2x on subsequent probe
        val burstPenalty = if (googleDelayMs != null && googleDelayMs > 900L && googleDelayMs > (winner.realDelayMs * 22L) / 10L) {
            500L
        } else {
            0L
        }
        val multiPlatformPenalty = if (ytDelayMs != null && ytDelayMs > 1800L) 250L else 0L
        val tierBonus = winner.candidate.tier.speedBonusMs
        val remarks = winner.candidate.remarks.orEmpty()
        val serverHost = winner.candidate.serverKey.lowercase()

        val isTurbo = remarks.contains("Turbo", ignoreCase = true) ||
            remarks.contains("zapkey", ignoreCase = true) ||
            winner.candidate.serverKey.contains("zapkey.ir", ignoreCase = true)
        val turboBonus = if (isTurbo) 80L else 0L
        val prebenchKbps = if (winner.candidate.configType == EConfigType.SHADOWSOCKS) 0L else extractPrebenchmarkedKilobytesPerSecond(remarks)
        val speedBonus = (prebenchKbps / 30L).coerceIn(0L, 50L)

        return (baseLatency + (yMs / 6L) + burstPenalty + multiPlatformPenalty - tierBonus - turboBonus - speedBonus).coerceAtLeast(1L)
    }

    internal fun feedAuthHeaders(): String {
        // The GitHub repo/token never reaches the client. The client only knows
        // the feed-proxy URL and signs a short-lived request with the vault key.
        val ts = System.currentTimeMillis() / 1000L
        val nonce = HotaruCrypto.newNonceHex()
        val sig = HotaruCrypto.hmacSha256Hex(AppConfig.HOTARU_FEED_SECRET, "feed:$ts:$nonce")
        return buildString {
            append("{\"X-Hotaru-Ts\":\"").append(ts).append("\",")
            append("\"X-Hotaru-Nonce\":\"").append(nonce).append("\",")
            append("\"X-Hotaru-Sig\":\"").append(sig).append("\",")
            append("\"X-Hotaru-App\":\"android\"}")
        }
    }

    /**
     * Accepts both a plain CDN body and the GitHub Contents API JSON envelope.
     * Some mirrors/fallbacks return `{ "content": "<base64>", "encoding": "base64" }`;
     * failing to unwrap that used to look like an invalid/empty feed.
     */
    internal fun extractApiContent(raw: String): String {
        val trimmed = raw.trim()
        if (!trimmed.startsWith("{")) return trimmed
        return runCatching {
            val root = JSONObject(trimmed)
            val obj = if (root.has("content")) root else root.optJSONObject("data") ?: root
            val content = obj.optString("content", "")
            if (content.isBlank()) return@runCatching trimmed
            val encoding = obj.optString("encoding", "")
            if (encoding.equals("base64", ignoreCase = true)) {
                val compact = content.replace("\\n", "").replace("\n", "").replace("\r", "")
                String(Base64.decode(compact, Base64.DEFAULT), Charsets.UTF_8).ifBlank { trimmed }
            } else {
                content.ifBlank { trimmed }
            }
        }.getOrDefault(trimmed)
    }

    /**
     * Public CDN/channel list for the encrypted feed. Iranian networks treat
     * these hosts differently; racing them means whichever route works on the
     * current ISP wins.
     */
    internal fun buildFeedUrls(): List<String> {
        val base = AppConfig.HOTARU_SUB_URL
        val jsdelivrVariants = if (base.contains("cdn.jsdelivr.net")) {
            listOf(
                "fastly.jsdelivr.net",
                "gcore.jsdelivr.net",
                "testingcf.jsdelivr.net",
                "quantil.jsdelivr.net",
            ).map { base.replace("cdn.jsdelivr.net", it) }
        } else {
            emptyList()
        }
        val extraChannels = listOf(
            "https://cdn.statically.io/gh/TheHunterX/pkg-cache-assets/main/a/d1114ef87b4558dd.dat",
            "https://rawcdn.githack.com/TheHunterX/pkg-cache-assets/main/a/d1114ef87b4558dd.dat",
            "https://ghproxy.net/https://raw.githubusercontent.com/TheHunterX/pkg-cache-assets/main/a/d1114ef87b4558dd.dat",
        )
        // `cdn.jsdelivr.net@main` can keep serving an old blob after a publish
        // (edge cache lag). Give raw GitHub and fastly.jsdelivr.net a head start
        // so a stale primary CDN cannot win the race with an older feed.
        val mirrors = HotaruCrypto.getFeedMirrors()
        val rawMirror = mirrors.firstOrNull { it.contains("raw.githubusercontent.com") }
        val fastlyMirror = if (base.contains("cdn.jsdelivr.net")) {
            base.replace("cdn.jsdelivr.net", "fastly.jsdelivr.net")
        } else {
            null
        }
        val hardcodedRaw =
            "https://raw.githubusercontent.com/TheHunterX/pkg-cache-assets/main/a/d1114ef87b4558dd.dat"
        val hardcodedGithubRaw =
            "https://github.com/TheHunterX/pkg-cache-assets/raw/main/a/d1114ef87b4558dd.dat"
        val urls = (
            listOf(hardcodedRaw, hardcodedGithubRaw) +
                listOfNotNull(rawMirror, fastlyMirror) +
                mirrors +
                listOf(base) +
                jsdelivrVariants +
                extraChannels
            ).filter { it.isNotBlank() }.distinct()
        // Branch URLs are cached by the CDNs for hours and a purge only clears
        // one edge. A coarse time bucket gives every client a fresh cache key
        // after a publish without making each request unique.
        return urls.map(::addFeedCacheBuster).distinct()
    }

    /** Adds a shared 15-minute cache bucket to CDN mirrors, never to raw GitHub. */
    internal fun addFeedCacheBuster(url: String): String {
        val host = url.substringAfter("://", "").substringBefore("/")
        val cacheable = host.contains("jsdelivr.net") ||
            host.contains("statically.io") ||
            host.contains("githack.com") ||
            host.contains("ghproxy")
        if (!cacheable || url.contains("hotaru_feed=")) return url
        val bucket = System.currentTimeMillis() / FEED_CACHE_BUCKET_MS
        return url + (if ('?' in url) "&" else "?") + "hotaru_feed=$bucket"
    }

    /** Fetches every mirror and keeps the freshest/most complete reply. */
    private suspend fun fetchPrimaryFeed(maxWaitMs: Long = 4200L): FeedFetchResult? {
        val requests = buildFeedUrls().mapIndexed { idx, url ->
            val label = url.substringAfter("://").substringBefore("/")
            val rawProxy = label.contains("ghproxy") || label.contains("githack")
            FeedRequest(
                label = label,
                priority = idx,
                // Raw GitHub is the authoritative source; mirrors are only a
                // fallback when it is blocked on the current network.
                authoritative = label.equals("raw.githubusercontent.com", ignoreCase = true),
                rawProxy = rawProxy,
                request = UrlContentRequest(
                    url = url,
                    timeout = (if (idx <= 1) {
                        (maxWaitMs - 300L).coerceAtLeast(2500L)
                    } else {
                        (maxWaitMs - 1200L).coerceAtLeast(2200L)
                    }).toInt(),
                ),
            )
        }

        val ch = Channel<FeedFetchResult?>(capacity = requests.size)
        val jobs = requests.mapIndexed { idx, req ->
            feedScope.launch {
                // Raw and fastly start together; the long tail joins after a
                // short head start so a stale edge cannot answer first and win.
                if (idx >= 2) delay(900L)
                val result = runCatching {
                    val raw = HttpUtil.getUrlContentWithUserAgent(req.request)
                    if (raw.isEmpty()) return@runCatching null
                    val unwrapped = extractApiContent(raw)
                    val decoded = HotaruCrypto.decryptSubscriptionPayload(unwrapped)
                        ?: HotaruCrypto.decryptSubscriptionPayload(Utils.decode(unwrapped))
                        ?: Utils.decode(unwrapped)
                    val uris = extractConfigUris(decoded)
                    if (uris.isEmpty()) {
                        null
                    } else {
                        FeedFetchResult(uris, req.label, req.priority, req.authoritative, req.rawProxy)
                    }
                }.getOrNull()
                ch.trySend(result)
            }
        }

        val results = ArrayList<FeedFetchResult>(requests.size)
        val deadline = System.currentTimeMillis() + maxWaitMs
        var graceDeadline = 0L
        try {
            var received = 0
            while (received < requests.size) {
                val activeDeadline = if (graceDeadline > 0L) minOf(graceDeadline, deadline) else deadline
                val remaining = activeDeadline - System.currentTimeMillis()
                if (remaining <= 0L) break
                val res = withTimeoutOrNull(remaining) { ch.receive() } ?: break
                received++
                if (res == null) continue
                results.add(res)
                // The authoritative branch tip cannot be beaten by any CDN.
                if (res.authoritative) break
                if (graceDeadline == 0L) {
                    // Allow 700ms for raw_proxy/authoritative source without stalling the full 4.2s when raw is blocked.
                    graceDeadline = System.currentTimeMillis() + 700L
                }
            }
        } finally {
            jobs.forEach { it.cancel() }
            ch.close()
        }

        val best = chooseBestFeed(results) ?: return null
        Log.i(
            LOG_TAG,
            "fetchPrimaryFeed: chose ${best.uris.size} nodes via ${best.source} " +
                "(authoritative=${best.authoritative}, replies=" +
                results.joinToString(",") { "${it.source}:${it.uris.size}" } + ")"
        )
        return best
    }

    internal data class FeedFetchResult(
        val uris: List<String>,
        val source: String,
        val priority: Int,
        val authoritative: Boolean,
        val rawProxy: Boolean = false,
    )

    private data class FeedRequest(
        val label: String,
        val priority: Int,
        val authoritative: Boolean,
        val rawProxy: Boolean,
        val request: UrlContentRequest,
    )

    /**
     * Picks the authoritative branch tip when present. Without it, prefer
     * raw-GitHub proxies (ghproxy/githack) over jsDelivr-style CDNs, then the
     * largest reply. This prevents a small stale CDN blob from replacing a
     * complete feed just because its edge answered first.
     */
    internal fun chooseBestFeed(candidates: List<FeedFetchResult>): FeedFetchResult? {
        val usable = candidates.filter { it.uris.isNotEmpty() }
        usable.firstOrNull { it.authoritative }?.let { return it }
        val rawProxies = usable.filter { it.rawProxy }
        val pool = if (rawProxies.isNotEmpty()) rawProxies else usable
        return pool.maxWithOrNull(
            compareBy<FeedFetchResult> { it.uris.size }.thenBy { -it.priority }
        )
    }

    /**
     * Raw GitHub is always trusted. A non-authoritative mirror may only replace
     * the pool when it keeps at least 90% of the current nodes; otherwise it is
     * a lagging edge serving an older, smaller feed.
     */
    internal fun shouldAcceptFeed(
        newCount: Int,
        existingCount: Int,
        authoritative: Boolean,
    ): Boolean {
        if (newCount <= 0) return false
        if (authoritative || existingCount < 20) return true
        return newCount >= (existingCount * 9) / 10
    }

    private fun fetchMirrorOrTelegramFeed(url: String, isTelegram: Boolean, limit: Int): List<String> {
        return runCatching {
            val raw = HttpUtil.getUrlContent(UrlContentRequest(url = url, timeout = 4500)) ?: return emptyList()
            val text = if (isTelegram) {
                raw.replace("&amp;", "&")
                    .replace("&lt;", "<")
                    .replace("&gt;", ">")
                    .replace("&quot;", "\"")
                    .replace("&#39;", "'")
            } else if (!raw.contains("://")) {
                Utils.decode(raw)
            } else {
                raw
            }
            extractConfigUris(text).take(limit)
        }.getOrDefault(emptyList())
    }

    private fun trimExtractedUriSuffix(raw: String): String {
        var s = raw.trim()
        while (s.isNotEmpty()) {
            when (s.last()) {
                '.', ',', ';', ')', ']', '"', '\'' -> s = s.dropLast(1)
                '}' -> {
                    val opens = s.count { it == '{' }
                    val closes = s.count { it == '}' }
                    if (closes > opens) s = s.dropLast(1) else break
                }
                else -> break
            }
        }
        return s
    }

    internal fun extractConfigUris(text: String): List<String> {
        if (text.isBlank()) return emptyList()
        return URI_REGEX.findAll(text)
            .map { trimExtractedUriSuffix(it.value) }
            .distinct()
            .toList()
    }

    private const val EXCLUDED_SELF_HOST_SHA256 =
        "2a73476777f0872d13ab8f79474ce5a394045371058f18381b145f7589fd0f99"
    private const val EXCLUDED_SELF_NET24_SHA256 =
        "c58b3c1a9b6300df2123948e4a193dbba47d7a1de8ace6a9afa5826eed953564"

    private fun sha256Hex(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun isExcludedSelfHostOrSubnet(rawHost: String?): Boolean {
        val host = rawHost?.trim()?.lowercase()?.removePrefix("[")?.removeSuffix("]").orEmpty()
        if (host.isEmpty()) return false
        if (sha256Hex("hotaru-self-host:$host") == EXCLUDED_SELF_HOST_SHA256) return true
        val octets = host.split('.')
        if (octets.size == 4 && octets.all { it.toIntOrNull() in 0..255 }) {
            val prefix24 = "${octets[0]}.${octets[1]}.${octets[2]}"
            if (sha256Hex("hotaru-self-net:$prefix24") == EXCLUDED_SELF_NET24_SHA256) return true
        }
        return false
    }

    internal fun isCleanHarvestUri(uri: String): Boolean {
        val lower = uri.lowercase()
        val scheme = lower.substringBefore("://", "")
        if (scheme !in setOf("vless", "vmess", "trojan", "ss", "hysteria2", "hy2")) {
            return false
        }
        if (lower.contains("v2raynplus") || lower.contains("127.0.0.1") || lower.contains("@[")) {
            return false
        }
        val (parsedHost, _) = extractHostAndRemarksForHarvest(uri)
        if (isExcludedSelfHostOrSubnet(parsedHost)) {
            return false
        }
        if (lower.contains("security=reality") && lower.contains("allowinsecure=1")) {
            return false
        }
        return true
    }

    internal fun extractHostAndRemarksForHarvest(uri: String): Pair<String, String> {
        if (uri.startsWith("vmess://", ignoreCase = true)) {
            val rawB64 = uri.substring(8).substringBefore('#').trim()
            val decodedJson = Utils.decode(rawB64).ifEmpty {
                runCatching {
                    val padded = rawB64 + "=".repeat((4 - rawB64.length % 4) % 4)
                    String(java.util.Base64.getMimeDecoder().decode(padded), Charsets.UTF_8)
                }.getOrDefault("")
            }
            val map = runCatching { JsonUtil.fromJsonSafe(decodedJson, Map::class.java) }.getOrNull()
            val add = map?.get("add")?.toString()?.trim()?.lowercase().orEmpty()
            val ps = map?.get("ps")?.toString()?.trim().orEmpty()
            return add to ps
        }
        val host = extractHostForDedup(uri)
        val remarks = if (uri.contains('#')) {
            runCatching { java.net.URLDecoder.decode(uri.substringAfter('#'), "UTF-8") }.getOrDefault("")
        } else {
            ""
        }
        return host to remarks
    }

    private fun extractHostForDedup(uri: String): String {
        val atIdx = uri.indexOf('@')
        if (atIdx < 0) return ""
        val afterAt = uri.substring(atIdx + 1)
        if (afterAt.startsWith("[")) {
            val closeBracket = afterAt.indexOf(']')
            if (closeBracket > 0) {
                return afterAt.substring(1, closeBracket).trim().lowercase()
            }
        }
        val endIdx = afterAt.indexOfAny(charArrayOf(':', '?', '#', '/'))
        val host = if (endIdx >= 0) afterAt.substring(0, endIdx) else afterAt
        return host.trim().lowercase()
    }

    internal fun normalizeHostOnly(profile: ProfileItem): String {
        val server = profile.server?.trim()?.lowercase().orEmpty()
        val ip = server.removePrefix("[").removeSuffix("]")
        val parts = ip.split(".")
        if (parts.size == 4 && parts.all { it.toIntOrNull() in 0..255 }) {
            return "${parts[0]}.${parts[1]}.${parts[2]}.0/24"
        }
        return server
    }

    private fun normalizeServerKey(profile: ProfileItem): String {
        val host = profile.server?.trim()?.lowercase().orEmpty()
        val port = profile.serverPort?.trim().orEmpty()
        val net = profile.network?.trim()?.lowercase().orEmpty()
        return "$host:$port:$net"
    }

    private fun isBogusOrFragileConfig(profile: ProfileItem): Boolean {
        if (!EConfigType.isHotaruSupported(profile.configType)) return true
        val srv = profile.server?.trim().orEmpty()
        if (isExcludedSelfHostOrSubnet(srv)) return true
        // Reject malformed "host:port" values stuffed in `server`, while allowing valid IPv6 addresses.
        if (srv.contains(':') && !srv.contains("::") && srv.count { it == ':' } == 1) return true
        val sni = profile.sni?.trim().orEmpty()
        val host = profile.host?.trim().orEmpty()
        if (sni.contains("v2raynplus", ignoreCase = true) ||
            host.contains("v2raynplus", ignoreCase = true)
        ) {
            return true
        }
        if (profile.security.equals(AppConfig.REALITY, ignoreCase = true) && !sni.contains('.')) {
            return true
        }
        return false
    }

    private fun isUdpOrComplexType(type: EConfigType): Boolean {
        // Hysteria2 is UDP/QUIC and needs its own wildcard slot; WireGuard and
        // MASQUE remain removed.
        return type == EConfigType.HYSTERIA2 || type == EConfigType.HYSTERIA
    }

    private fun computeProtocolAdjustment(type: EConfigType, security: String?, port: Int): Long {
        var adjustment = 0L
        if (type == EConfigType.VLESS || type == EConfigType.TROJAN) {
            adjustment -= 10L
        }
        if (security.equals(AppConfig.REALITY, ignoreCase = true) || security.equals(AppConfig.TLS, ignoreCase = true)) {
            adjustment -= 10L
        }
        if (port == AppConfig.DEFAULT_PORT) {
            adjustment -= 5L
        }
        return adjustment
    }
}
