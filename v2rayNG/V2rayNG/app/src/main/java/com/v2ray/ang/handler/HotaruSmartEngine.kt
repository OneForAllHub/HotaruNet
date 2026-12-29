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
import com.v2ray.ang.core.HotaruSingboxManager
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
    private const val KEY_PROTOCOL_LOCK_MMKV = "hotaru_protocol_lock_v1"
    private const val KEY_SCAN_REJECTED_MMKV = "hotaru_scan_rejected_v1"
    private const val KEY_GATE_ORDER_GUIDS_MMKV = "hotaru_gate_order_guids_v1"
    private const val SCAN_REJECT_TTL_MS = 10 * 60_000L

    // Full-pool real-latency sweep (Wi-Fi / SIM / any ISP): single-URL 0-byte HTTP 204 through
    // each candidate's own proxy tunnel. Timeout >= 4000ms per GEMINI.md so cold TLS handshakes succeed.
    // Bounded to 32 concurrent probes on mobile to prevent CPU/RAM/radio spikes and TLS contention.
    private const val REAL_PING_BATCH_SIZE = 32
    private const val REAL_PING_TIMEOUT_MS = 4_000L
    internal const val FAILOVER_STRATIFIED_BUDGET_MS = 52_000L
    internal const val FAILOVER_SWEEP_RESERVE_MS = 28_000L
    private const val REAL_PING_BATCH_RESERVE_MS = 500L
    private const val SPEED_STAGE_RESERVE_MS = 11_000L
    private const val GATE_ORDER_MMKV_LIMIT = 80
    private const val KEY_UNDERLYING_NETWORK = "hotaru_underlying_network"
    private const val KEY_SEARCH_CHECK_MS = "hotaru_search_check_ms"
    private const val KEY_HAS_IDENTITY_EVIDENCE = "hotaru_has_identity_evidence_v1"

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

    private fun fingerprint(profile: ProfileItem): String = sha256Hex(JsonUtil.toJson(profile))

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

    internal fun currentEvidenceNetwork(context: Context): String =
        runCatching { evidenceNetwork(context.applicationContext) }.getOrDefault("")

    private fun resolveActiveDataTelephonyManager(
        context: Context,
        caps: NetworkCapabilities?,
    ): android.telephony.TelephonyManager? {
        val baseTm = context.getSystemService(Context.TELEPHONY_SERVICE) as? android.telephony.TelephonyManager
            ?: return null
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R && caps != null) {
            val spec = runCatching { caps.networkSpecifier }.getOrNull()
            if (spec is android.net.TelephonyNetworkSpecifier) {
                val subId = spec.subscriptionId
                if (subId != android.telephony.SubscriptionManager.INVALID_SUBSCRIPTION_ID) {
                    return runCatching { baseTm.createForSubscriptionId(subId) }.getOrDefault(baseTm)
                }
            }
        }
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.N) {
            val dataSubId = runCatching {
                android.telephony.SubscriptionManager.getDefaultDataSubscriptionId()
            }.getOrDefault(android.telephony.SubscriptionManager.INVALID_SUBSCRIPTION_ID)
            if (dataSubId != android.telephony.SubscriptionManager.INVALID_SUBSCRIPTION_ID) {
                return runCatching { baseTm.createForSubscriptionId(dataSubId) }.getOrDefault(baseTm)
            }
        }
        return baseTm
    }

    private fun resolvePhysicalNetwork(cm: ConnectivityManager?): Pair<android.net.Network?, NetworkCapabilities?> {
        if (cm == null) return null to null
        val active = cm.activeNetwork
        val activeCaps = active?.let { cm.getNetworkCapabilities(it) }
        if (active != null && activeCaps != null &&
            !activeCaps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
            activeCaps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
        ) {
            return active to activeCaps
        }
        val candidates = cm.allNetworks.mapNotNull { net ->
            val c = cm.getNetworkCapabilities(net) ?: return@mapNotNull null
            if (c.hasTransport(NetworkCapabilities.TRANSPORT_VPN) ||
                !c.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ||
                !c.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
            ) {
                return@mapNotNull null
            }
            net to c
        }
        val best = candidates.maxWithOrNull(
            compareBy<Pair<android.net.Network, NetworkCapabilities>>(
                { (_, c) -> if (c.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) 1 else 0 },
                { (_, c) ->
                    when {
                        c.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> 3
                        c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> 2
                        c.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> 1
                        else -> 0
                    }
                },
            )
        )
        return best ?: (active to activeCaps)
    }

    internal fun isGlobalIpv6Address(address: java.net.InetAddress?): Boolean {
        if (address !is java.net.Inet6Address) return false
        val bytes = address.address
        // RFC 4291 Global Unicast IPv6 is 2000::/3 (excludes ULA fc00::/7, link-local fe80::/10,
        // site-local fec0::/10, loopback ::1, unspecified ::, and multicast ff00::/8).
        return bytes.size == 16 && (bytes[0].toInt() and 0xE0) == 0x20
    }

    internal fun computeAdaptiveMtu(
        kind: NetworkKind,
        linkMtu: Int,
        isGamingMode: Boolean,
        hasGlobalIpv6: Boolean = false,
    ): Int {
        val baseMax = when {
            isGamingMode -> 1340
            kind == NetworkKind.WIFI || kind == NetworkKind.ETHERNET -> {
                if (linkMtu in 1280..1492) 1380 else 1400
            }
            kind == NetworkKind.CELLULAR -> if (hasGlobalIpv6) 1340 else 1360
            else -> 1360
        }
        if (linkMtu !in 1280..1500) {
            return baseMax
        }
        val overhead = when {
            kind == NetworkKind.CELLULAR && hasGlobalIpv6 -> 100
            kind == NetworkKind.CELLULAR || hasGlobalIpv6 -> 92
            else -> 80
        }
        return (linkMtu - overhead).coerceIn(1280, baseMax)
    }

    internal fun computeAdaptiveHevTimeout(kind: NetworkKind, isGamingMode: Boolean): String =
        if (isGamingMode) "180,30" else kind.hevTimeout

    private fun evidenceNetwork(context: Context): String {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return ""
        val active = cm.activeNetwork
        val activeCaps = active?.let { cm.getNetworkCapabilities(it) }
        val (physicalNet, physCaps) = resolvePhysicalNetwork(cm)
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
        val operator = if (transport == "CELLULAR") {
            runCatching {
                resolveActiveDataTelephonyManager(context, physCaps)?.networkOperator.orEmpty()
            }.getOrDefault("")
        } else {
            ""
        }
        return networkProfileKey(operator, network)
    }

    internal fun networkProfileKey(operator: String, network: String): String {
        if (network.isEmpty()) return ""
        return sha256Hex("$operator|$network")
    }

    private fun monotonicNowMs(): Long = android.os.SystemClock.elapsedRealtime()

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

    private fun evidence(
        context: Context,
        guid: String,
        cachedNetwork: String? = null,
        cachedProfile: ProfileItem? = null,
    ): TunnelEvidence? {
        val network = cachedNetwork?.takeIf { it.isNotEmpty() }
            ?: evidenceNetwork(context).takeIf { it.isNotEmpty() }
            ?: return null
        val directRaw = MmkvManager.decodeSettingsString(evidenceKey(guid, network))?.takeIf { it.isNotEmpty() }
        val raw = if (directRaw != null) {
            directRaw
        } else {
            if (!MmkvManager.decodeSettingsBool(KEY_HAS_IDENTITY_EVIDENCE, false)) {
                return null
            }
            val profile = cachedProfile ?: MmkvManager.decodeServerConfig(guid) ?: return null
            val idFp = configIdentity(profile)
            MmkvManager.decodeSettingsString(identityEvidenceKey(idFp, network))?.takeIf { it.isNotEmpty() } ?: return null
        }
        val profile = cachedProfile ?: MmkvManager.decodeServerConfig(guid) ?: return null
        val idFp = configIdentity(profile)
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
            MmkvManager.encodeSettings(KEY_HAS_IDENTITY_EVIDENCE, true)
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
        MmkvManager.encodeSettings(KEY_HAS_IDENTITY_EVIDENCE, true)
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
            MmkvManager.encodeSettings(KEY_HAS_IDENTITY_EVIDENCE, true)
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
    private const val KEY_ACTIVE_NET_METERED = "hotaru_smart_net_metered"
    private const val KEY_ACTIVE_NET_HAS_IPV6 = "hotaru_smart_net_has_ipv6"
    private const val KEY_NET_SUMMARY_EN = "hotaru_net_summary_en"
    private const val KEY_NET_SUMMARY_FA = "hotaru_net_summary_fa"

    private const val SCAN_CACHE_TTL_MS = 10 * 60_000L
    private const val LIVE_HARVEST_INTERVAL_MS = 10 * 60_000L
    private const val LIVE_HARVEST_HEALTHY_INTERVAL_MS = 30 * 60_000L
    private const val FEED_CACHE_BUCKET_MS = 15 * 60_000L
    private const val MAX_POOL_SERVERS = 450
    private const val STAGE1_CONCURRENCY = 48
    private const val STAGE1_TIMEOUT_MS = 1200
    private const val STAGE1_RETRY_TIMEOUT_MS = 900
    private const val STAGE1_FALLBACK_TIMEOUT_MS = 2200
    private const val STAGE1_TOP_CANDIDATES = 450
    private const val STAGE2_CONCURRENCY = 12
    private const val STAGE2_TIMEOUT_MS = 4500L
    private const val STAGE3_TIMEOUT_MS = 7_500L
    private const val SCAN_TOTAL_BUDGET_MS = 56_000L
    private const val MIN_WAVE_BUDGET_MS = 4_000L
    private fun probeConcurrency(cores: Int): Int = cores.coerceIn(2, 4)
    internal fun batchProbeConcurrency(batchSize: Int, multiOutbound: Boolean, cores: Int): Int =
        if (multiOutbound) batchSize.coerceIn(1, 10) else probeConcurrency(cores)
    private fun remainingBudgetMs(startMs: Long, nowMs: Long, totalMs: Long = SCAN_TOTAL_BUDGET_MS): Long =
        (totalMs - (nowMs - startMs).coerceAtLeast(0L)).coerceAtLeast(0L)
    private const val FAST_PATH_TIMEOUT_MS = 4_500L
    private const val STAGE3_RESCUE_TIMEOUT_MS = 4_500L
    private const val STAGE3_CANDIDATES = 6
    private const val STAGE3_DEEP_CANDIDATES = 8
    private const val STAGE3_RESCUE_CANDIDATES = 6
    private const val STAGE3_GOOGLE_URL = "https://www.gstatic.com/generate_204"
    private const val STAGE3_PRIMARY_URL = "https://www.gstatic.com/generate_204"
    private const val STAGE3_FALLBACK_URL = "https://cp.cloudflare.com/generate_204"
    private const val STAGE3_YOUTUBE_URL = "https://www.gstatic.com/generate_204"
    private const val STAGE3_CF_PAYLOAD_URL = "https://speed.cloudflare.com/__down?bytes=32768"
    private const val STAGE3_GOOGLE_CDN_PAYLOAD_URL = "https://ajax.googleapis.com/ajax/libs/jquery/3.7.1/jquery.min.js"
    private const val STAGE3_PAYLOAD_URL = STAGE3_GOOGLE_CDN_PAYLOAD_URL
    private const val STAGE3_FALLBACK_PAYLOAD_URL = STAGE3_CF_PAYLOAD_URL
    private const val PAYLOAD_PROBE_BYTES = 32_768
    private const val BLACKLIST_TTL_MS = 3 * 60_000L
    // Latency-first selector (v2rayNG "Test real delays" style): global real-delay sweep,
    // then sustained speed race among the 10 lowest-latency nodes.
    private const val LATENCY_FIRST_SHORTLIST = 10
    private const val LATENCY_FIRST_PING_CONCURRENCY_COLD = 48
    private const val LATENCY_FIRST_PING_CONCURRENCY_WARM = 24
    private const val LATENCY_FIRST_SPEED_CONCURRENCY = 5
    private const val LATENCY_FIRST_PING_TIMEOUT_MS = 2_000L
    private const val LATENCY_FIRST_SPEED_BUDGET_MS = 6_500L
    private const val LATENCY_FIRST_SPEED_STALL_MS = 2_800L
    private const val LATENCY_FIRST_WARM_URL = STAGE3_CF_PAYLOAD_URL
    private const val LATENCY_FIRST_WARM_BYTES = 64 * 1024
    private const val LATENCY_FIRST_WARM_TIMEOUT_MS = 3_000L
    private const val LATENCY_FIRST_WARM_CAP_MS = 1_800L
    private const val LATENCY_FIRST_WARM_STALL_MS = 900L
    private const val ALIVE_CACHE_KEY = "hotaru_alive_cache_v1"
    private const val ALIVE_CACHE_TTL_MS = 30 * 60_000L
    private const val ALIVE_CACHE_SAMPLE_DEAD = 12
    private const val MIN_SATISFICING_WIRE_BPS = 64_000L
    private const val FAST_ENOUGH_FINALIST_WIRE_BPS = 250_000L
    private const val FAST_PATH_MAX_CANDIDATES = 2
    private const val FAST_PATH_MIN_WIRE_BPS = 64_000L
    private const val HOT_BACKUP_MAX = 3
    private const val HOT_BACKUP_TTL_MS = 15 * 60_000L
    private const val HOT_BACKUP_REFRESH_MARGIN_MS = 60_000L
    private const val PREWARM_COOLDOWN_MS = 10 * 60_000L
    private const val FRAGILE_PENALTY_MS = 1200L
    private const val WARM_CACHE_MAX = 8
    private const val WARM_CACHE_TTL_MS = 24 * 60 * 60_000L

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

    private fun isHotBackupEntryValid(
        entry: HotBackupEntry,
        failedGuid: String?,
        scanNetwork: String,
        blacklisted: Set<String>,
        nowMs: Long,
        ttlMs: Long,
    ): Boolean {
        val expired = entry.verifiedAtMs <= 0L || nowMs - entry.verifiedAtMs > ttlMs || nowMs < entry.verifiedAtMs
        val wrongNet = scanNetwork.isNotEmpty() && entry.network.isNotEmpty() && entry.network != scanNetwork
        // Legacy builds stored unmeasured GateFallback placeholders with wireBps=1L in the
        // hot-backup queue. Only genuinely measured backups may be used for instant switch.
        val unmeasured = entry.wireBps <= 1L
        return !expired && !wrongNet && !unmeasured && entry.guid != failedGuid && entry.guid !in blacklisted
    }

    internal fun hasValidHotBackup(
        context: Context,
        excludeGuid: String?,
        nowMs: Long = System.currentTimeMillis(),
        ttlMs: Long = HOT_BACKUP_TTL_MS,
    ): Boolean {
        val scanNetwork = evidenceNetwork(context.applicationContext)
        val blacklisted = activeBlacklistedSet(nowMs)
        synchronized(hotBackupLock) {
            if (hotBackupQueue.isEmpty()) {
                hydrateHotBackupQueueLocked()
            }
            return hotBackupQueue.any {
                isHotBackupEntryValid(it, excludeGuid, scanNetwork, blacklisted, nowMs, ttlMs)
            }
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
                if (!isHotBackupEntryValid(entry, failedGuid, scanNetwork, blacklisted, nowMs, ttlMs)) {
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

    internal fun isAetherMasqueProfile(profile: ProfileItem?): Boolean {
        if (profile == null || profile.configType != EConfigType.CUSTOM_OUTBOUND) return false
        return profile.remarks.orEmpty().contains("Aether MASQUE", ignoreCase = true)
    }

    internal fun isWarpInWarpProfile(profile: ProfileItem?): Boolean {
        if (profile == null || profile.configType != EConfigType.CUSTOM_OUTBOUND) return false
        val rem = profile.remarks.orEmpty()
        return rem.contains("WARP-in-WARP", ignoreCase = true) || rem.contains("| WoW", ignoreCase = true)
    }

    internal fun isByeDpiSosProfile(profile: ProfileItem?): Boolean {
        if (profile == null || profile.configType != EConfigType.CUSTOM_OUTBOUND) return false
        return profile.remarks.orEmpty().contains("ByeDPI", ignoreCase = true)
    }

    internal fun isHotaruSelectableProfile(
        profile: ProfileItem?,
        emergencyAllowed: Boolean = isEmergencyModeEnabled(),
    ): Boolean {
        if (profile == null) return false
        if (isWarpInWarpProfile(profile) || isAetherMasqueProfile(profile)) return true
        if (isByeDpiSosProfile(profile)) return emergencyAllowed
        return EConfigType.isHotaruSupported(profile.configType)
    }

    internal fun describeProfileMethod(guid: String?, profile: ProfileItem?): String {
        val g = guid?.trim().orEmpty()
        if (isAetherMasqueProfile(profile)) {
            return "Cloudflare Aether • MASQUE GFW"
        }
        if (isWarpInWarpProfile(profile)) {
            return "Cloudflare WARP-in-WARP • WoW"
        }
        if (isByeDpiSosProfile(profile)) {
            return "SOS ByeDPI • Local DPI Split"
        }
        if (g == "hotaru_direct_dpi_shield") {
            return "Direct DPI Shield • TLS Fragment"
        }
        if (profile == null) return ""
        val coreLabel = when (profile.configType) {
            EConfigType.SHADOWSOCKS -> {
                val cipher = profile.method?.lowercase().orEmpty()
                if (cipher.startsWith("2022-")) "Shadowsocks 2022" else "Shadowsocks"
            }
            EConfigType.HYSTERIA2 -> "Hysteria 2 • QUIC"
            EConfigType.HYSTERIA -> "Hysteria • QUIC"
            EConfigType.TUIC -> "TUIC v5 • QUIC"
            EConfigType.ANYTLS -> "AnyTLS • Padding"
            EConfigType.SHADOWTLS -> "ShadowTLS v3"
            EConfigType.WIREGUARD -> if (profile.finalMask.isNullOrBlank()) "Cloudflare WARP • WG" else "Cloudflare WARP • AWG"
            EConfigType.MASQUE -> if (profile.alpn.equals("h2", ignoreCase = true)) "Cloudflare MASQUE • H2" else "Cloudflare MASQUE • H3"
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
        return coreLabel
    }

    private val PREBENCH_KBPS_REGEX = Regex("""(\d+(?:\.\d+)?)\s*(KiB|KB|MiB|MB)/s""", RegexOption.IGNORE_CASE)

    // Only V2Ray-family node schemes are harvested from the feed. SOCKS/HTTP
    // profiles can still be imported manually, but they are not parsed out of
    // arbitrary Telegram text (which would match ordinary web links).
    private val URI_REGEX = Regex(
        """(?:vless|vmess|trojan|ss|hysteria2|hy2|hysteria|tuic|anytls|shadowtls|wireguard|wg|masque)://[^\s<>'`\\]+""",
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

    /** Verified server that actually answered on the user's current network/ISP. */
    data class HealthyServerInfo(
        val guid: String,
        val remarks: String,
        val countryLabel: String,
        val protocolLabel: String,
        val rttMs: Long,
        val rankKey: Long,
        val stableTested: Boolean = false,
        val stableBytes: Int = 0,
        val stableKbps: Long = 0L,
        val stableOk: Boolean = false,
        val bestVariant: String = "",
        val stagesPassed: Int = 0,
        val youtubeOk: Boolean = false,
    )

    private val _networkScanPercentFlow = MutableStateFlow(0)
    val networkScanPercentFlow: StateFlow<Int> = _networkScanPercentFlow.asStateFlow()

    private val _networkScanRunningFlow = MutableStateFlow(false)
    val networkScanRunningFlow: StateFlow<Boolean> = _networkScanRunningFlow.asStateFlow()

    private val _networkScanDoneFlow = MutableStateFlow(false)
    val networkScanDoneFlow: StateFlow<Boolean> = _networkScanDoneFlow.asStateFlow()

    private val _networkHealthyServersFlow = MutableStateFlow<List<HealthyServerInfo>>(emptyList())
    val networkHealthyServersFlow: StateFlow<List<HealthyServerInfo>> = _networkHealthyServersFlow.asStateFlow()

    const val PROTOCOL_LOCK_SOS_BYEDPI = "sos_byedpi"

    enum class ProtocolFamily(val key: String, val label: String) {
        VLESS_REALITY("vless_reality", "VLESS REALITY"),
        VLESS_XHTTP("vless_xhttp", "VLESS XHTTP"),
        WS_GRPC_TLS("ws_grpc_tls", "WS/gRPC+TLS"),
        TROJAN("trojan", "Trojan"),
        SHADOWSOCKS("shadowsocks", "Shadowsocks"),
        HYSTERIA2("hysteria2", "Hysteria v1/v2"),
        TUIC("tuic", "TUIC v5"),
        ANYTLS("anytls", "AnyTLS"),
        SHADOWTLS("shadowtls", "ShadowTLS v3"),
        WARP_MASQUE("warp_masque", "WARP / MASQUE"),
    }

    data class ProtocolHealthEntry(
        val family: ProtocolFamily,
        val status: String = "idle", // "idle" | "testing" | "working" | "degraded" | "fake" | "blocked" | "unavailable"
        val availableNodes: Int = 0,
        val testedNodes: Int = 0,
        val workingNodes: Int = 0,
        val bestSpeedBps: Long = 0L,
        val bestDelayMs: Long = 0L,
        val webOk: Boolean = false,
        val youtubeOk: Boolean = false,
        val fakeDetected: Boolean = false,
        val updatedAtMs: Long = 0L,
    )

    private val protocolHealthLock = Any()
    @Volatile
    private var activeConnectedProtocolFamily: ProtocolFamily? = null
    private val protocolHealthMap = LinkedHashMap<ProtocolFamily, ProtocolHealthEntry>().apply {
        ProtocolFamily.entries.forEach { put(it, ProtocolHealthEntry(family = it)) }
    }
    private val _protocolHealthMatrixFlow = MutableStateFlow(protocolHealthMap.values.toList())
    val protocolHealthMatrixFlow: StateFlow<List<ProtocolHealthEntry>> = _protocolHealthMatrixFlow.asStateFlow()

    private val _protocolLockFlow = MutableStateFlow(
        normalizeProtocolLock(
            runCatching { MmkvManager.decodeSettingsString(KEY_PROTOCOL_LOCK_MMKV) }.getOrNull()
        )
    )
    val protocolLockFlow: StateFlow<String> = _protocolLockFlow.asStateFlow()

    /**
     * Wave 3 Isolated Emergency Mode (opt-in only, default OFF).
     * Strictly isolated from the primary >= 1 MB/s subscription pool; enables Direct DPI Shield
     * (TLS ClientHello fragmentation + UDP noise) only when the user explicitly opts in.
     */
    private val _emergencyModeFlow = MutableStateFlow(
        runCatching { MmkvManager.decodeSettingsBool(AppConfig.PREF_HOTARU_EMERGENCY_MODE, false) }.getOrDefault(false)
    )
    val emergencyModeFlow: StateFlow<Boolean> = _emergencyModeFlow.asStateFlow()

    fun isEmergencyModeEnabled(): Boolean {
        val persisted = runCatching { MmkvManager.decodeSettingsBool(AppConfig.PREF_HOTARU_EMERGENCY_MODE, false) }
            .getOrDefault(_emergencyModeFlow.value)
        if (_emergencyModeFlow.value != persisted) {
            _emergencyModeFlow.value = persisted
        }
        return persisted
    }

    fun setEmergencyModeEnabled(enabled: Boolean): Boolean {
        runCatching { MmkvManager.encodeSettings(AppConfig.PREF_HOTARU_EMERGENCY_MODE, enabled) }
        _emergencyModeFlow.value = enabled
        if (!enabled) {
            HotaruByeDpiManager.stop()
            if (_protocolLockFlow.value == PROTOCOL_LOCK_SOS_BYEDPI) {
                setProtocolLock("auto")
            }
        }
        return enabled
    }

    fun normalizeProtocolLock(raw: String?): String {
        val clean = raw?.trim()?.lowercase().orEmpty()
        if (clean.isEmpty() || clean == "auto") return "auto"
        if (clean == PROTOCOL_LOCK_SOS_BYEDPI) return PROTOCOL_LOCK_SOS_BYEDPI
        return ProtocolFamily.entries.firstOrNull { it.key == clean }?.key ?: "auto"
    }

    fun getProtocolLock(): String {
        val persisted = runCatching { MmkvManager.decodeSettingsString(KEY_PROTOCOL_LOCK_MMKV) }.getOrNull()
        var norm = normalizeProtocolLock(persisted ?: _protocolLockFlow.value)
        if (norm == PROTOCOL_LOCK_SOS_BYEDPI && !isEmergencyModeEnabled()) {
            norm = "auto"
            runCatching { MmkvManager.encodeSettings(KEY_PROTOCOL_LOCK_MMKV, norm) }
        }
        if (_protocolLockFlow.value != norm) {
            _protocolLockFlow.value = norm
        }
        return norm
    }

    fun setProtocolLock(familyKey: String): String {
        val norm = normalizeProtocolLock(familyKey)
        runCatching { MmkvManager.encodeSettings(KEY_PROTOCOL_LOCK_MMKV, norm) }
        _protocolLockFlow.value = norm
        return norm
    }

    fun classifyProtocolFamily(config: ProfileItem): ProtocolFamily {
        if (isWarpInWarpProfile(config) || isAetherMasqueProfile(config)) {
            return ProtocolFamily.WARP_MASQUE
        }
        val net = config.network?.lowercase().orEmpty()
        val sec = config.security?.lowercase().orEmpty()
        val isReality = sec == "reality" || !config.publicKey.isNullOrBlank()
        return when (config.configType) {
            EConfigType.VLESS -> when {
                isReality -> ProtocolFamily.VLESS_REALITY
                net == "xhttp" || net == "splithttp" -> ProtocolFamily.VLESS_XHTTP
                else -> ProtocolFamily.WS_GRPC_TLS
            }
            EConfigType.VMESS -> ProtocolFamily.WS_GRPC_TLS
            EConfigType.TROJAN -> ProtocolFamily.TROJAN
            EConfigType.SHADOWSOCKS -> ProtocolFamily.SHADOWSOCKS
            EConfigType.HYSTERIA2, EConfigType.HYSTERIA -> ProtocolFamily.HYSTERIA2
            EConfigType.TUIC -> ProtocolFamily.TUIC
            EConfigType.ANYTLS -> ProtocolFamily.ANYTLS
            EConfigType.SHADOWTLS -> ProtocolFamily.SHADOWTLS
            EConfigType.WIREGUARD, EConfigType.MASQUE -> ProtocolFamily.WARP_MASQUE
            else -> ProtocolFamily.WS_GRPC_TLS
        }
    }

    internal fun filterConfigsByProtocolLock(
        configs: List<ProfileItem>,
        lock: String = getProtocolLock(),
    ): List<ProfileItem> {
        val norm = normalizeProtocolLock(lock)
        if (norm == "auto") return configs
        if (norm == PROTOCOL_LOCK_SOS_BYEDPI) {
            return configs.filter { isByeDpiSosProfile(it) }
        }
        return configs.filter { !isByeDpiSosProfile(it) && classifyProtocolFamily(it).key == norm }
    }

    internal fun seedProtocolHealthMatrixFromConfigs(
        configs: List<ProfileItem>,
        markTesting: Boolean,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        val counts = HashMap<ProtocolFamily, Int>()
        for (c in configs) {
            if (isByeDpiSosProfile(c)) continue
            val fam = classifyProtocolFamily(c)
            counts[fam] = (counts[fam] ?: 0) + 1
        }
        synchronized(protocolHealthLock) {
            for (fam in ProtocolFamily.entries) {
                val avail = counts[fam] ?: 0
                val prev = protocolHealthMap[fam] ?: ProtocolHealthEntry(family = fam)
                val next = when {
                    avail == 0 && fam == activeConnectedProtocolFamily -> prev.copy(
                        availableNodes = maxOf(prev.availableNodes, 1),
                        status = if (prev.status == "unavailable" || prev.status == "blocked") "testing" else prev.status,
                        updatedAtMs = nowMs,
                    )
                    avail == 0 -> ProtocolHealthEntry(
                        family = fam,
                        status = "unavailable",
                        availableNodes = 0,
                        updatedAtMs = nowMs,
                    )
                    markTesting -> ProtocolHealthEntry(
                        family = fam,
                        status = "testing",
                        availableNodes = avail,
                        updatedAtMs = nowMs,
                    )
                    else -> prev.copy(
                        availableNodes = avail,
                        status = if (prev.status == "unavailable") "idle" else prev.status,
                        updatedAtMs = nowMs,
                    )
                }
                protocolHealthMap[fam] = next
            }
            _protocolHealthMatrixFlow.value = ProtocolFamily.entries.mapNotNull { protocolHealthMap[it] }
        }
    }

    fun refreshProtocolMatrixSnapshot() {
        seedProtocolHealthMatrix(loadCandidateGuids(), markTesting = false)
    }

    private fun seedProtocolHealthMatrix(guids: List<String>, markTesting: Boolean) {
        val configs = guids.mapNotNull { runCatching { MmkvManager.decodeServerConfig(it) }.getOrNull() }
        seedProtocolHealthMatrixFromConfigs(configs, markTesting)
    }

    fun recordProtocolProbe(
        config: ProfileItem?,
        ok: Boolean,
        speedBps: Long,
        delayMs: Long,
        youtubeOk: Boolean,
        nowMs: Long = System.currentTimeMillis(),
        webOk: Boolean = ok,
        fakeDetected: Boolean = false,
    ) {
        if (config == null || isByeDpiSosProfile(config)) return
        val fam = classifyProtocolFamily(config)
        synchronized(protocolHealthLock) {
            val prev = protocolHealthMap[fam] ?: ProtocolHealthEntry(family = fam)
            val tested = prev.testedNodes + 1
            val next = if (ok || webOk) {
                val working = prev.workingNodes + 1
                val bestSpd = maxOf(prev.bestSpeedBps, speedBps)
                val bestDelay = if (delayMs > 0L && (prev.bestDelayMs <= 0L || delayMs < prev.bestDelayMs)) {
                    delayMs
                } else {
                    prev.bestDelayMs
                }
                val web = true
                val yt = prev.youtubeOk || youtubeOk
                val st = if (bestSpd >= 64_000L && web && yt) "working" else "degraded"
                prev.copy(
                    status = st,
                    testedNodes = tested,
                    workingNodes = working,
                    bestSpeedBps = bestSpd,
                    bestDelayMs = bestDelay,
                    webOk = web,
                    youtubeOk = yt,
                    fakeDetected = false,
                    updatedAtMs = nowMs,
                )
            } else {
                val isFake = prev.fakeDetected || fakeDetected || youtubeOk
                val nextStatus = when {
                    prev.workingNodes > 0 -> prev.status
                    fam == activeConnectedProtocolFamily -> "testing"
                    isFake -> "fake"
                    else -> "blocked"
                }
                prev.copy(
                    status = nextStatus,
                    testedNodes = tested,
                    fakeDetected = if (prev.workingNodes > 0) false else isFake,
                    updatedAtMs = nowMs,
                )
            }
            protocolHealthMap[fam] = next
            _protocolHealthMatrixFlow.value = ProtocolFamily.entries.mapNotNull { protocolHealthMap[it] }
        }
    }

    internal fun selectZeroSkipProtocolRepresentatives(
        configs: List<Pair<String, ProfileItem>>,
        maxPerFamily: Int = 2,
    ): Map<ProtocolFamily, List<Pair<String, ProfileItem>>> {
        val cap = maxPerFamily.coerceAtLeast(1)
        val grouped = LinkedHashMap<ProtocolFamily, MutableList<Pair<String, ProfileItem>>>()
        for (pair in configs) {
            val fam = classifyProtocolFamily(pair.second)
            grouped.getOrPut(fam) { ArrayList() }.add(pair)
        }
        val out = LinkedHashMap<ProtocolFamily, List<Pair<String, ProfileItem>>>()
        for (fam in ProtocolFamily.entries) {
            val list = grouped[fam] ?: continue
            val sorted = list.sortedByDescending { extractPrebenchmarkedKilobytesPerSecond(it.second.remarks) }
            val chosen = ArrayList<Pair<String, ProfileItem>>(cap)
            val seenSubnets = HashSet<String>()
            for (item in sorted) {
                if (chosen.size >= cap) break
                val sub = item.second.server.orEmpty().substringBeforeLast('.')
                if (seenSubnets.add(sub)) {
                    chosen.add(item)
                }
            }
            for (item in sorted) {
                if (chosen.size >= cap) break
                if (chosen.none { it.first == item.first }) {
                    chosen.add(item)
                }
            }
            if (chosen.isNotEmpty()) {
                out[fam] = chosen
            }
        }
        return out
    }

    fun markProtocolActiveConnecting(
        config: ProfileItem?,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        if (config == null || isByeDpiSosProfile(config)) return
        val fam = classifyProtocolFamily(config)
        synchronized(protocolHealthLock) {
            activeConnectedProtocolFamily = fam
            val prev = protocolHealthMap[fam] ?: ProtocolHealthEntry(family = fam)
            if (prev.status != "working" && prev.status != "degraded") {
                protocolHealthMap[fam] = prev.copy(
                    status = "testing",
                    availableNodes = maxOf(prev.availableNodes, 1),
                    updatedAtMs = nowMs,
                )
                _protocolHealthMatrixFlow.value = ProtocolFamily.entries.mapNotNull { protocolHealthMap[it] }
            }
        }
    }

    fun clearActiveConnectedProtocol(nowMs: Long = System.currentTimeMillis()) {
        synchronized(protocolHealthLock) {
            val prevFam = activeConnectedProtocolFamily
            activeConnectedProtocolFamily = null
            if (prevFam != null) {
                val cur = protocolHealthMap[prevFam]
                if (cur != null && cur.status == "testing") {
                    val finalStatus = when {
                        cur.workingNodes > 0 -> if (cur.bestSpeedBps >= 64_000L && cur.webOk && cur.youtubeOk) "working" else "degraded"
                        cur.testedNodes > 0 -> if (cur.fakeDetected) "fake" else "blocked"
                        cur.availableNodes == 0 -> "unavailable"
                        else -> "idle"
                    }
                    protocolHealthMap[prevFam] = cur.copy(status = finalStatus, updatedAtMs = nowMs)
                    _protocolHealthMatrixFlow.value = ProtocolFamily.entries.mapNotNull { protocolHealthMap[it] }
                }
            }
        }
    }

    fun finalizeProtocolHealthScan(nowMs: Long = System.currentTimeMillis()) {
        synchronized(protocolHealthLock) {
            for (fam in ProtocolFamily.entries) {
                val cur = protocolHealthMap[fam] ?: continue
                if (cur.status == "testing") {
                    if (fam == activeConnectedProtocolFamily) {
                        continue
                    }
                    val finalStatus = when {
                        cur.workingNodes > 0 -> if (cur.bestSpeedBps >= 64_000L && cur.webOk && cur.youtubeOk) "working" else "degraded"
                        cur.testedNodes > 0 -> if (cur.fakeDetected) "fake" else "blocked"
                        cur.availableNodes == 0 -> "unavailable"
                        else -> "idle"
                    }
                    protocolHealthMap[fam] = cur.copy(status = finalStatus, updatedAtMs = nowMs)
                }
            }
            _protocolHealthMatrixFlow.value = ProtocolFamily.entries.mapNotNull { protocolHealthMap[it] }
        }
    }

    private data class VariantSpec(
        val key: String,
        val fingerprint: String?,
        val tlsFragment: Boolean,
        val overrideAddress: String? = null,
    )

    private val CF_CLEAN_IP_CANDIDATES = listOf(
        "104.16.132.229",
        "104.17.148.22",
        "104.18.2.161",
        "104.19.16.10",
        "104.21.16.1",
        "104.26.10.228",
        "172.67.73.37",
        "162.159.135.42",
        "188.114.97.3",
        "141.101.120.1",
    )

    private fun isCloudflareAddress(address: String?): Boolean {
        val a = address.orEmpty().trim().lowercase()
        if (a.isEmpty()) return false
        if (a.endsWith("cloudflare.com") || a.endsWith("workers.dev") || a.endsWith("pages.dev")) return true
        val parts = a.split(".")
        if (parts.size != 4) return false
        val o1 = parts[0].toIntOrNull() ?: return false
        val o2 = parts[1].toIntOrNull() ?: return false
        return (o1 == 104 && o2 in 16..27) ||
            (o1 == 172 && o2 in 64..71) ||
            (o1 == 162 && (o2 == 158 || o2 == 159)) ||
            (o1 == 188 && o2 == 114) ||
            (o1 == 198 && o2 == 41) ||
            (o1 == 141 && o2 == 101)
    }

    private suspend fun probeCleanCloudflareIps(maxCount: Int = 2): List<String> = coroutineScope {
        CF_CLEAN_IP_CANDIDATES.map { ip ->
            async(Dispatchers.IO) {
                val t0 = System.nanoTime()
                val ok = runCatching {
                    java.net.Socket().use { sock ->
                        sock.connect(java.net.InetSocketAddress(ip, 443), 700)
                        true
                    }
                }.getOrDefault(false)
                if (ok) ip to ((System.nanoTime() - t0) / 1_000_000L) else null
            }
        }.awaitAll()
            .filterNotNull()
            .sortedBy { it.second }
            .take(maxCount)
            .map { it.first }
    }

    private val STAGED_PAYLOAD_STEPS = listOf(
        65_536 to 6_500L,   // Stage 1: 64 KiB (exceeds 30-50 KiB DPI cut; avoids cold TLS false-0)
        131_072 to 6_500L,  // Stage 2: 128 KiB
        262_144 to 7_500L,  // Stage 3: 256 KiB (total 448 KiB)
    )

    private val TLS_VARIANTS = listOf(
        VariantSpec("default", null, false),
        VariantSpec("fp=random", "randomized", false),
        VariantSpec("frag", "randomized", true),
    )

    private val PHASE2_MAX_NODES = 12
    private val PHASE2_CONCURRENCY = 4
    private val PHASE2_MAX_WALL_MS = 55_000L

    private val PLAIN_VARIANTS = listOf(
        VariantSpec("default", null, false),
    )

    private val winningVariantByGuid = ConcurrentHashMap<String, VariantSpec>()
    @Volatile
    private var fragmentAutoEnabledByVariant: Boolean = false

    /**
     * Applies the winning TLS/REALITY fingerprint discovered during the scan to the selected
     * server profile so connecting uses the best verified mode on this ISP.
     */
    fun applyWinningVariantToProfile(guid: String) {
        val winner = winningVariantByGuid[guid] ?: return
        val fp = winner.fingerprint
        val addr = winner.overrideAddress
        runCatching {
            if (winner.tlsFragment) {
                if (!MmkvManager.decodeSettingsBool(AppConfig.PREF_FRAGMENT_ENABLED, false)) {
                    fragmentAutoEnabledByVariant = true
                }
                MmkvManager.encodeSettings(AppConfig.PREF_FRAGMENT_ENABLED, true)
                MmkvManager.encodeSettings(AppConfig.PREF_FRAGMENT_PACKETS, "tlshello")
                MmkvManager.encodeSettings(AppConfig.PREF_FRAGMENT_LENGTH, "10-20")
                MmkvManager.encodeSettings(AppConfig.PREF_FRAGMENT_MAXSPLIT, "12")
                Log.i(LOG_TAG, "Applied winning variant mode=${winner.key} fragment=true (10-20/12) to guid=${guid.take(8)}")
            } else if (fragmentAutoEnabledByVariant) {
                fragmentAutoEnabledByVariant = false
                MmkvManager.encodeSettings(AppConfig.PREF_FRAGMENT_ENABLED, false)
                Log.i(LOG_TAG, "Cleared auto-enabled fragment for mode=${winner.key} guid=${guid.take(8)}")
            }
        }
        if (fp == null && addr == null) return
        runCatching {
            val profile = MmkvManager.decodeServerConfig(guid) ?: return
            var changed = false
            if (fp != null && profile.fingerPrint != fp) {
                profile.fingerPrint = fp
                changed = true
            }
            if (addr != null && profile.server != addr) {
                profile.server = addr
                changed = true
            }
            if (changed) {
                MmkvManager.encodeServerConfig(guid, profile)
                Log.i(LOG_TAG, "Applied winning variant mode=${winner.key} fp=$fp addr=$addr to guid=${guid.take(8)}")
            }
        }
    }

    private data class VariantProbeEntry(
        val guid: String,
        val variant: VariantSpec,
        val port: Int,
    )

    private suspend fun buildVariantMultiOutboundSpec(
        appContext: Context,
        candidates: List<CandidatePotential>,
    ): Pair<String, List<VariantProbeEntry>>? {
        val logLevel = MmkvManager.decodeSettingsString(AppConfig.PREF_LOGLEVEL) ?: "warning"
        val preResolvedHosts = preResolveBatchDomains(candidates)
        var baseRoot: com.google.gson.JsonObject? = null
        val mergedHosts = com.google.gson.JsonObject()
        val inboundsArr = com.google.gson.JsonArray()
        val outboundsArr = com.google.gson.JsonArray()
        outboundsArr.add(
            com.google.gson.JsonObject().apply {
                addProperty("tag", "direct")
                addProperty("protocol", "freedom")
            }
        )
        val rulesArr = com.google.gson.JsonArray()
        val entries = ArrayList<VariantProbeEntry>()
        var globalIdx = 0
        val kernelVer = System.getProperty("os.version").orEmpty()
        val sniSpoofEligible = isKernelEligibleForSniSpoof(kernelVer)
        Log.i(LOG_TAG, "CoreProbeEnv: kernel=$kernelVer sniSpoofEligible=$sniSpoofEligible xrayCore=v26.12.22")
        val cleanCfIps = runCatching { probeCleanCloudflareIps(maxCount = 1) }.getOrDefault(emptyList())
        if (cleanCfIps.isNotEmpty()) {
            Log.i(LOG_TAG, "CloudflareCleanIPs: top=${cleanCfIps.joinToString(",")}")
        }

        for (cand in candidates) {
            val baseCfg = runCatching { CoreConfigManager.getV2rayConfig4Speedtest(appContext, cand.guid) }.getOrNull()
                ?: continue
            if (!baseCfg.status) continue
            val parsedRoot = JsonUtil.parseString(baseCfg.content) ?: continue
            val candOutbounds = parsedRoot.getAsJsonArray("outbounds") ?: continue
            if (candOutbounds.size() == 0) continue

            if (baseRoot == null) baseRoot = parsedRoot
            parsedRoot.getAsJsonObject("dns")?.getAsJsonObject("hosts")?.entrySet()?.forEach { (k, v) ->
                if (!mergedHosts.has(k)) mergedHosts.add(k, v)
            }

            // Detect whether this node uses TLS or REALITY so we only probe relevant variants.
            val hasTlsOrReality = candOutbounds.any { elem ->
                val sec = elem?.takeIf { it.isJsonObject }?.asJsonObject
                    ?.getAsJsonObject("streamSettings")
                    ?.get("security")?.asString?.lowercase().orEmpty()
                sec == "tls" || sec == "reality"
            }
            val isCfFrontedTls = candOutbounds.any { elem ->
                val obj = elem?.takeIf { it.isJsonObject }?.asJsonObject ?: return@any false
                val ss = obj.getAsJsonObject("streamSettings") ?: return@any false
                val sec = ss.get("security")?.asString?.lowercase().orEmpty()
                val net = ss.get("network")?.asString?.lowercase().orEmpty()
                if (sec != "tls" || (net != "ws" && net != "xhttp" && net != "grpc")) return@any false
                val settingsObj = obj.getAsJsonObject("settings")
                val flatAddr = settingsObj?.get("address")?.asString
                val vnextAddr = settingsObj?.getAsJsonArray("vnext")
                    ?.firstOrNull()?.takeIf { it.isJsonObject }?.asJsonObject?.get("address")?.asString
                val srvAddr = settingsObj?.getAsJsonArray("servers")
                    ?.firstOrNull()?.takeIf { it.isJsonObject }?.asJsonObject?.get("address")?.asString
                val sni = ss.getAsJsonObject("tlsSettings")?.get("serverName")?.asString
                val effectiveAddr = flatAddr ?: vnextAddr ?: srvAddr
                val isCdnFrontedDomain = !effectiveAddr.isNullOrBlank() &&
                    !sni.isNullOrBlank() &&
                    !effectiveAddr.equals(sni, ignoreCase = true)
                isCdnFrontedDomain ||
                    isCloudflareAddress(flatAddr) || isCloudflareAddress(vnextAddr) || isCloudflareAddress(srvAddr) || isCloudflareAddress(sni)
            }
            val variants = if (hasTlsOrReality) {
                val baseList = ArrayList(TLS_VARIANTS)
                if (isCfFrontedTls && cleanCfIps.isNotEmpty()) {
                    for (cfIp in cleanCfIps) {
                        baseList.add(VariantSpec("cf=$cfIp", "randomized", false, overrideAddress = cfIp))
                        baseList.add(VariantSpec("cf=$cfIp+frag", "randomized", true, overrideAddress = cfIp))
                    }
                }
                baseList
            } else {
                PLAIN_VARIANTS
            }

            for (variant in variants) {
                val port = runCatching { java.net.ServerSocket(0).use { it.localPort } }.getOrDefault(0)
                if (port <= 0) continue
                val idx = globalIdx++
                val tagMap = HashMap<String, String>(candOutbounds.size())
                val clonedOutbounds = ArrayList<com.google.gson.JsonObject>(candOutbounds.size())
                var entryOb: com.google.gson.JsonObject? = null
                var entryTag: String? = null

                for (elem in candOutbounds) {
                    val obj = elem?.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                    val ob = obj.deepCopy()
                    val proto = ob.get("protocol")?.asString?.lowercase().orEmpty()
                    val origTag = ob.get("tag")?.asString?.takeIf { it.isNotBlank() } ?: "proxy"
                    if (proto == "blackhole" || proto == "dns" || (proto == "freedom" && origTag == "direct")) continue
                    val uniqueTag = "vout_${idx}_${origTag}"
                    tagMap[origTag] = uniqueTag
                    ob.addProperty("tag", uniqueTag)
                    if (entryTag == null && proto != "freedom") {
                        entryTag = uniqueTag
                        entryOb = ob
                    }
                    clonedOutbounds.add(ob)
                }
                if (entryTag == null || entryOb == null) continue

                // Patch clean Cloudflare IP on CF-fronted TLS nodes (keeping SNI/Host intact).
                if (variant.overrideAddress != null) {
                    val settings = entryOb.getAsJsonObject("settings")
                    if (settings != null && settings.has("address")) {
                        settings.addProperty("address", variant.overrideAddress)
                    }
                    settings?.getAsJsonArray("vnext")?.firstOrNull()?.takeIf { it.isJsonObject }?.asJsonObject
                        ?.addProperty("address", variant.overrideAddress)
                    settings?.getAsJsonArray("servers")?.firstOrNull()?.takeIf { it.isJsonObject }?.asJsonObject
                        ?.addProperty("address", variant.overrideAddress)
                }

                // Patch TLS/REALITY fingerprint and optional TLS hello fragment on the entry outbound.
                val ss = entryOb.getAsJsonObject("streamSettings")
                if (ss != null) {
                    if (variant.fingerprint != null) {
                        val sec = ss.get("security")?.asString?.lowercase().orEmpty()
                        if (sec == "tls") {
                            ss.getAsJsonObject("tlsSettings")?.addProperty("fingerprint", variant.fingerprint)
                        } else if (sec == "reality") {
                            ss.getAsJsonObject("realitySettings")?.addProperty("fingerprint", variant.fingerprint)
                        }
                    }
                    if (variant.tlsFragment) {
                        val finalmask = com.google.gson.JsonObject().apply {
                            add("tcp", com.google.gson.JsonArray().apply {
                                add(com.google.gson.JsonObject().apply {
                                    addProperty("type", "fragment")
                                    add("settings", com.google.gson.JsonObject().apply {
                                        addProperty("packets", "tlshello")
                                        addProperty("length", "10-20")
                                        addProperty("delay", "10-20")
                                        addProperty("maxSplit", "10")
                                    })
                                })
                            })
                        }
                        ss.add("finalmask", finalmask)
                    }
                }

                for (ob in clonedOutbounds) {
                    val sockopt = ob.getAsJsonObject("streamSettings")?.getAsJsonObject("sockopt")
                    val dialer = sockopt?.get("dialerProxy")?.asString
                    if (!dialer.isNullOrBlank()) {
                        tagMap[dialer]?.let { mapped -> sockopt.addProperty("dialerProxy", mapped) }
                    }
                    outboundsArr.add(ob)
                }

                val inTag = "vin_${idx}_$port"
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
                entries.add(VariantProbeEntry(cand.guid, variant, port))
            }
        }

        val root = baseRoot?.deepCopy() ?: return null
        if (entries.isEmpty()) return null
        for ((domain, ips) in preResolvedHosts) {
            if (ips.isEmpty() || mergedHosts.has(domain)) continue
            if (ips.size == 1) {
                mergedHosts.addProperty(domain, ips[0])
            } else {
                mergedHosts.add(domain, com.google.gson.JsonArray().apply { ips.forEach { add(it) } })
            }
        }
        val dnsObj = com.google.gson.JsonObject().apply {
            add("servers", com.google.gson.JsonArray().apply {
                add("1.1.1.1")
                add("8.8.8.8")
                add("localhost")
            })
            if (mergedHosts.size() > 0) add("hosts", mergedHosts)
        }
        root.add("dns", dnsObj)
        root.add("log", com.google.gson.JsonObject().apply { addProperty("loglevel", logLevel) })
        root.add("inbounds", inboundsArr)
        root.add("outbounds", outboundsArr)
        root.add("routing", com.google.gson.JsonObject().apply {
            addProperty("domainStrategy", "AsIs")
            add("rules", rulesArr)
        })
        return JsonUtil.toJson(root) to entries
    }

    private data class StagedResult(
        val guid: String,
        val variant: VariantSpec,
        val totalBytes: Int,
        val totalElapsedMs: Long,
        val stagesPassed: Int,
        val avgKbps: Long,
        val stableOk: Boolean,
        val youtubeOk: Boolean,
        val fakeDetected: Boolean = false,
    )

    private suspend fun runStagedProbeOnPort(entry: VariantProbeEntry): StagedResult {
        var totalBytes = 0
        var totalElapsedMs = 0L
        var stagesPassed = 0
        // Start with non-Cloudflare Google CDN so Cloudflare-fronted WS+TLS/XHTTP workers never
        // waste 6.5s timing out against speed.cloudflare.com (Cloudflare self-dial block).
        // Fall back to speed.cloudflare.com if Google CDN is unavailable on a specific egress.
        var preferCloudflareCdn = false
        for ((stepIdx, step) in STAGED_PAYLOAD_STEPS.withIndex()) {
            val (targetBytes, timeoutMs) = step
            val googleUrl = if (targetBytes <= 450_000) {
                "https://ajax.googleapis.com/ajax/libs/threejs/r84/three.min.js"
            } else {
                "https://dl.google.com/dl/chrome/install/googlechromestandaloneenterprise64.msi"
            }
            val cfUrl = "https://speed.cloudflare.com/__down?bytes=$targetBytes"
            var res = HotaruTunnelProbe.request(
                port = entry.port,
                urlString = if (preferCloudflareCdn) cfUrl else googleUrl,
                maxBytes = targetBytes,
                payload = true,
                timeoutMs = timeoutMs,
            )
            if (!preferCloudflareCdn && stepIdx == 0 && (!res.validPayload || res.bytes < (targetBytes * 9) / 10)) {
                val cfRes = HotaruTunnelProbe.request(
                    port = entry.port,
                    urlString = cfUrl,
                    maxBytes = targetBytes,
                    payload = true,
                    timeoutMs = timeoutMs,
                )
                if (cfRes.validPayload && cfRes.bytes >= (targetBytes * 9) / 10) {
                    res = cfRes
                    preferCloudflareCdn = true
                } else {
                    if (cfRes.bytes > res.bytes) res = cfRes
                    if (res.bytes == 0) {
                        val jsdRes = HotaruTunnelProbe.request(
                            port = entry.port,
                            urlString = "https://cdn.jsdelivr.net/npm/typescript@5.7.3/lib/typescript.js",
                            maxBytes = targetBytes,
                            payload = true,
                            timeoutMs = timeoutMs,
                        )
                        if (jsdRes.validPayload || jsdRes.bytes > res.bytes) res = jsdRes
                    }
                }
            }
            totalBytes += res.bytes
            totalElapsedMs += res.elapsedMs.coerceAtLeast(1L)
            if (res.validPayload && res.bytes >= (targetBytes * 9) / 10) {
                stagesPassed++
            } else {
                break
            }
        }
        val webOk = stagesPassed > 0 && totalBytes >= HotaruHealthPolicy.MIN_PAYLOAD_BYTES
        val fakeDetected = if (!webOk) {
            val ping204 = HotaruTunnelProbe.fastPing204(port = entry.port, timeoutMs = 3_000L)
            ping204.code == 204 || totalBytes > 0
        } else {
            false
        }
        val ytOk = if (webOk || fakeDetected) {
            HotaruTunnelProbe.youtubeReachable(
                port = entry.port,
                timeoutMs = 4_000L,
            )
        } else {
            false
        }
        val avgKbps = if (totalElapsedMs > 0L) (totalBytes.toLong() * 1000L / totalElapsedMs) / 1024L else 0L
        val stableOk = stagesPassed == STAGED_PAYLOAD_STEPS.size && avgKbps >= 64L && ytOk
        val hollowFake = !webOk && (fakeDetected || ytOk)
        return StagedResult(entry.guid, entry.variant, totalBytes, totalElapsedMs, stagesPassed, avgKbps, stableOk, ytOk, hollowFake)
    }

    private val networkScanMutex = Mutex()
    @Volatile
    private var lastNetworkScanToken: String = ""

    /** Checks Linux kernel >= 4.19 (required for zero-copy SNI-spoofing / modern anti-DPI socket opts). */
    internal fun isKernelEligibleForSniSpoof(osVersion: String = System.getProperty("os.version").orEmpty()): Boolean {
        val m = Regex("""(\d+)\.(\d+)""").find(osVersion) ?: return false
        val major = m.groupValues[1].toIntOrNull() ?: return false
        val minor = m.groupValues[2].toIntOrNull() ?: return false
        return major > 4 || (major == 4 && minor >= 19)
    }

    private const val FALLBACK_GUID = "hotaru-last-resort-fallback"
    private val FALLBACK_B64_XOR: String = System.getenv("HOTARU_FALLBACK_B64_XOR").orEmpty()

    private fun decodeLastResortFallbackUri(): String? = runCatching {
        val raw = android.util.Base64.decode(FALLBACK_B64_XOR, android.util.Base64.DEFAULT)
        String(ByteArray(raw.size) { i -> (raw[i].toInt() xor 0x5A).toByte() }, Charsets.UTF_8)
    }.getOrNull()

    /**
     * Imports the private last-resort fallback server (capped server-side at 400 KB/s) into MMKV
     * only when needed. Never published in the public GitHub feed.
     */
    internal fun ensureLastResortFallbackGuid(): String? = runCatching {
        val existing = MmkvManager.decodeServerConfig(FALLBACK_GUID)
        if (existing != null &&
            existing.server == "198.51.100.1" &&
            existing.serverPort == "2083" &&
            existing.sni == "www.sony.com"
        ) {
            return@runCatching FALLBACK_GUID
        }
        val uri = decodeLastResortFallbackUri() ?: return@runCatching null
        val parsed = com.v2ray.ang.fmt.VlessFmt.parse(uri) ?: return@runCatching null
        parsed.remarks = "🇩🇪 Emergency Fallback"
        parsed.subscriptionId = ""
        MmkvManager.encodeServerConfig(FALLBACK_GUID, parsed)
        FALLBACK_GUID
    }.getOrNull()

    private fun extractCountryLabel(remarks: String?): String {
        val raw = remarks.orEmpty()
        val parts = raw.split("|").map { it.trim() }.filter { it.isNotEmpty() }
        if (parts.size >= 2) {
            return parts[1]
        }
        val flag = extractFlagEmoji(raw).orEmpty()
        return if (flag.isNotBlank()) flag else "🌐 Global"
    }

    /**
     * Full unified ISP-adaptive scan (0% -> 100%):
     * 1) Fast HTTP 204 sweep across all live nodes (5% -> 48%)
     * 2) Staged sustained download (128KB -> 256KB -> 512KB) across all TLS/REALITY variants
     *    (default, fp=edge, fp=random, frag, frag+edge) on responsive nodes (48% -> 99%)
     * Selection stays locked in the UI until this finishes at 100%.
     */
    suspend fun scanHealthyServersForCurrentNetwork(context: Context, force: Boolean = false) {
        val appContext = context.applicationContext
        if (CoreServiceManager.isRunning() || scanMutex.isLocked) return
        if (!networkScanMutex.tryLock()) return
        try {
            val netProfile = optimizeForClientNetwork(appContext)
            val scanNetwork = evidenceNetwork(appContext)
            val token = "${netProfile.kind.name}|$scanNetwork"
            if (!force && _networkScanDoneFlow.value && token == lastNetworkScanToken && _networkHealthyServersFlow.value.isNotEmpty()) {
                return
            }
            _networkScanRunningFlow.value = true
            _networkScanDoneFlow.value = false
            _networkScanPercentFlow.value = 5
            if (force || token != lastNetworkScanToken) {
                _networkHealthyServersFlow.value = emptyList()
                winningVariantByGuid.clear()
            }
            lastNetworkScanToken = token

            // Refresh feed first so the user always sees newly published servers.
            runCatching {
                withTimeoutOrNull(6_000L) {
                    refreshSubscriptionSilently(appContext, force = force)
                }
            }
            _networkScanPercentFlow.value = 10
            if (CoreServiceManager.isRunning() || scanMutex.isLocked) return

            runCatching { CoreNativeManager.initCoreEnv(appContext) }
            val guids = loadCandidateGuids()
            seedProtocolHealthMatrix(guids, markTesting = true)
            val candidates = buildCandidatePotentials(
                appContext = appContext,
                guids = guids,
                networkProfile = netProfile,
                scanNetwork = scanNetwork,
                nowMs = System.currentTimeMillis(),
                skipFragile = false,
            )
            if (candidates.isEmpty()) {
                _networkScanPercentFlow.value = 100
                _networkScanDoneFlow.value = true
                return
            }

            val dummyHandler = object : libv2ray.CoreCallbackHandler {
                override fun startup(): Long = 0L
                override fun shutdown(): Long = 0L
                override fun onEmitStatus(l: Long, s: String?): Long = 0L
            }
            val responsive = ArrayList<RealPingSample>()
            val testedGuids = HashSet<String>()
            val sem = Semaphore(REAL_PING_BATCH_SIZE)
            val chunks = candidates.chunked(REAL_PING_BATCH_SIZE)
            val totalChunks = chunks.size.coerceAtLeast(1)

            // Phase 1: fast HTTP 204 sweep (10% -> 48%)
            for ((idx, chunk) in chunks.withIndex()) {
                if (CoreServiceManager.isRunning() || scanMutex.isLocked) break
                probeRealLatencyChunk(appContext, chunk, dummyHandler, sem, scanNetwork, responsive, testedGuids)
                val pct = 10 + ((idx + 1) * 38) / totalChunks
                _networkScanPercentFlow.value = pct.coerceIn(10, 48)
                val partialList = responsive
                    .distinctBy { it.candidate.guid }
                    .map { sample ->
                        val p = sample.candidate.profile
                        HealthyServerInfo(
                            guid = sample.candidate.guid,
                            remarks = p.remarks.orEmpty(),
                            countryLabel = extractCountryLabel(p.remarks),
                            protocolLabel = describeProfileMethod(sample.candidate.guid, p).ifBlank { p.configType.name },
                            rttMs = sample.rttMs.coerceAtLeast(1L),
                            rankKey = computeRealPingRankKey(sample.rttMs, sample.wallElapsedMs),
                        )
                    }
                    .sortedBy { it.rankKey }
                _networkHealthyServersFlow.value = partialList
            }

            // Phase 2: fast multi-threaded staged download + top variants stratified across ALL responsive
            // protocol families so no responsive family is silently skipped (48% -> 99%)
            val baseHealthy = _networkHealthyServersFlow.value
            if (baseHealthy.isNotEmpty() && !CoreServiceManager.isRunning() && !scanMutex.isLocked) {
                val baseByGuid = baseHealthy.associateBy { it.guid }.toMutableMap()
                val stratifiedTop = ArrayList<HealthyServerInfo>(PHASE2_MAX_NODES)
                val seenGuids = HashSet<String>()
                val byFamHealthy = LinkedHashMap<ProtocolFamily, MutableList<HealthyServerInfo>>()
                for (info in baseHealthy) {
                    val cfg = runCatching { MmkvManager.decodeServerConfig(info.guid) }.getOrNull() ?: continue
                    val fam = classifyProtocolFamily(cfg)
                    byFamHealthy.getOrPut(fam) { ArrayList() }.add(info)
                }
                // Pass 1: guarantee at least 1 representative from every responsive protocol family
                for ((_, list) in byFamHealthy) {
                    val first = list.firstOrNull() ?: continue
                    if (seenGuids.add(first.guid)) {
                        stratifiedTop.add(first)
                    }
                }
                // Pass 2: fill remaining slots with overall fastest nodes
                for (info in baseHealthy) {
                    if (stratifiedTop.size >= PHASE2_MAX_NODES) break
                    if (seenGuids.add(info.guid)) {
                        stratifiedTop.add(info)
                    }
                }
                val topForPhase2 = stratifiedTop
                val healthyCandidates = buildCandidatePotentials(
                    appContext = appContext,
                    guids = topForPhase2.map { it.guid },
                    networkProfile = netProfile,
                    scanNetwork = scanNetwork,
                    nowMs = System.currentTimeMillis(),
                    skipFragile = false,
                )
                val variantSpec = buildVariantMultiOutboundSpec(appContext, healthyCandidates)
                if (variantSpec != null) {
                    val (configJson, entries) = variantSpec
                    val ctrl = runCatching { CoreNativeManager.newCoreController(dummyHandler) }.getOrNull()
                    val started = ctrl != null && runCatching {
                        ctrl.startLoop(configJson, 0)
                        ctrl.isRunning
                    }.getOrDefault(false)
                    if (started) {
                        try {
                            val totalProbes = entries.size.coerceAtLeast(1)
                            val doneCount = AtomicInteger(0)
                            val bestByGuid = ConcurrentHashMap<String, StagedResult>()
                            val probeSem = Semaphore(PHASE2_CONCURRENCY)
                            withTimeoutOrNull(PHASE2_MAX_WALL_MS) {
                                coroutineScope {
                                    entries.map { entry ->
                                        async(Dispatchers.IO) {
                                            probeSem.withPermit {
                                                if (CoreServiceManager.isRunning() || scanMutex.isLocked) return@withPermit
                                                val result = runStagedProbeOnPort(entry)
                                                val prev = bestByGuid[result.guid]
                                                val isBetter = prev == null ||
                                                    (result.stableOk && !prev.stableOk) ||
                                                    (result.stableOk == prev.stableOk && result.stagesPassed > prev.stagesPassed) ||
                                                    (result.stableOk == prev.stableOk && result.stagesPassed == prev.stagesPassed && result.avgKbps > prev.avgKbps) ||
                                                    (result.stableOk == prev.stableOk && result.stagesPassed == prev.stagesPassed && result.avgKbps == prev.avgKbps && result.totalBytes > prev.totalBytes) ||
                                                    (result.stableOk == prev.stableOk && result.stagesPassed == prev.stagesPassed && result.avgKbps == prev.avgKbps && result.totalBytes == prev.totalBytes && result.youtubeOk && !prev.youtubeOk)
                                                if (isBetter) {
                                                    bestByGuid[result.guid] = result
                                                    winningVariantByGuid[result.guid] = result.variant
                                                    runCatching { MmkvManager.decodeServerConfig(result.guid) }
                                                        .getOrNull()
                                                        ?.let { cfg ->
                                                            val webPassed = result.stableOk || result.totalBytes >= HotaruHealthPolicy.MIN_PAYLOAD_BYTES
                                                            recordProtocolProbe(
                                                                config = cfg,
                                                                ok = webPassed && result.youtubeOk,
                                                                speedBps = result.avgKbps * 1024L,
                                                                delayMs = baseByGuid[result.guid]?.rttMs ?: 0L,
                                                                youtubeOk = result.youtubeOk,
                                                                webOk = webPassed,
                                                                fakeDetected = !webPassed && (result.fakeDetected || result.youtubeOk),
                                                            )
                                                        }
                                                    synchronized(baseByGuid) {
                                                        val info = baseByGuid[result.guid]
                                                        if (info != null) {
                                                            baseByGuid[result.guid] = info.copy(
                                                                stableTested = true,
                                                                stableBytes = result.totalBytes,
                                                                stableKbps = result.avgKbps,
                                                                stableOk = result.stableOk,
                                                                bestVariant = result.variant.key,
                                                                stagesPassed = result.stagesPassed,
                                                                youtubeOk = result.youtubeOk,
                                                            )
                                                            _networkHealthyServersFlow.value = baseByGuid.values.sortedWith(
                                                                compareByDescending<HealthyServerInfo> { it.stableOk }
                                                                    .thenByDescending { it.stagesPassed }
                                                                    .thenByDescending { it.stableKbps }
                                                                    .thenByDescending { it.stableBytes }
                                                                    .thenByDescending { it.youtubeOk }
                                                                    .thenBy { it.rankKey }
                                                            )
                                                        }
                                                    }
                                                }
                                                val done = doneCount.incrementAndGet()
                                                val pct = 48 + (done * 51) / totalProbes
                                                _networkScanPercentFlow.value = pct.coerceIn(48, 99)
                                            }
                                        }
                                    }.awaitAll()
                                }
                            }
                            bestByGuid.values
                                .sortedWith(
                                    compareByDescending<StagedResult> { it.stableOk }
                                        .thenByDescending { it.stagesPassed }
                                        .thenByDescending { it.totalBytes }
                                        .thenByDescending { it.avgKbps }
                                )
                                .forEach { r ->
                                    Log.i(
                                        LOG_TAG,
                                        "VariantBest: guid=${r.guid.take(8)} mode=${r.variant.key} yt=${r.youtubeOk} stages=${r.stagesPassed}/3 bytes=${r.totalBytes} kbps=${r.avgKbps} ok=${r.stableOk}"
                                    )
                                }
                        } finally {
                            runCatching { ctrl.stopLoop() }
                        }
                    } else {
                        ctrl?.let { runCatching { it.stopLoop() } }
                    }
                }
                val singboxHealthy = healthyCandidates.filter { EConfigType.usesSingbox(it.profile.configType) }
                if (singboxHealthy.isNotEmpty() && HotaruSingboxManager.isAvailable(appContext) &&
                    !CoreServiceManager.isRunning() && !scanMutex.isLocked
                ) {
                    val sbSem = Semaphore(2)
                    val minSustainedBps = if (isEmergencyModeEnabled()) 8_192L else HotaruHealthPolicy.FAST_BYTES_PER_SECOND
                    withTimeoutOrNull(PHASE2_MAX_WALL_MS) {
                        coroutineScope {
                            singboxHealthy.map { cand ->
                                async(Dispatchers.IO) {
                                    sbSem.withPermit {
                                        if (CoreServiceManager.isRunning() || scanMutex.isLocked) return@withPermit
                                        val res = HotaruSingboxManager.probeSustainedAndYoutube(
                                            context = appContext,
                                            profile = cand.profile,
                                            minSustainedBps = minSustainedBps,
                                            attemptTimeoutMs = 5_000L,
                                            youtubeTimeoutMs = 4_500L,
                                        )
                                        val rttMs = baseByGuid[cand.guid]?.rttMs ?: 0L
                                        recordSingboxSustainedOutcome(cand.profile, rttMs, res)
                                        synchronized(baseByGuid) {
                                            val info = baseByGuid[cand.guid]
                                            if (info != null) {
                                                baseByGuid[cand.guid] = info.copy(
                                                    stableTested = true,
                                                    stableBytes = res.bytes,
                                                    stableKbps = res.speedBps / 1024L,
                                                    stableOk = res.ok,
                                                    bestVariant = "singbox",
                                                    stagesPassed = if (res.ok) 2 else if (res.bytes >= HotaruHealthPolicy.MIN_PAYLOAD_BYTES) 1 else 0,
                                                    youtubeOk = res.youtubeOk,
                                                )
                                                _networkHealthyServersFlow.value = baseByGuid.values.sortedWith(
                                                    compareByDescending<HealthyServerInfo> { it.stableOk }
                                                        .thenByDescending { it.stagesPassed }
                                                        .thenByDescending { it.stableKbps }
                                                        .thenByDescending { it.stableBytes }
                                                        .thenByDescending { it.youtubeOk }
                                                        .thenBy { it.rankKey }
                                                )
                                            }
                                        }
                                    }
                                }
                            }.awaitAll()
                        }
                    }
                }
            }

            var finalList = _networkHealthyServersFlow.value
            val anySolidFree = finalList.any { it.stableOk && it.youtubeOk } ||
                finalList.any { it.stableBytes >= 65_536 && it.youtubeOk }
            if (!anySolidFree) {
                val fbGuid = ensureLastResortFallbackGuid()
                if (fbGuid != null && finalList.none { it.guid == fbGuid }) {
                    val fbInfo = HealthyServerInfo(
                        guid = fbGuid,
                        remarks = "🇩🇪 Emergency Fallback",
                        countryLabel = "🇩🇪 Emergency Fallback",
                        protocolLabel = "VLESS REALITY • Last Resort (≤400KB/s)",
                        rttMs = 150L,
                        rankKey = Long.MAX_VALUE - 1,
                        stableTested = true,
                        stableBytes = 0,
                        stableKbps = 400L,
                        stableOk = false,
                        bestVariant = "fallback",
                        stagesPassed = 0,
                        youtubeOk = true,
                    )
                    // Append as a last-resort backup rather than promoting an unverified fallback
                    // ahead of nodes that already passed Phase 1/2 live probes on this ISP.
                    finalList = finalList + listOf(fbInfo)
                    _networkHealthyServersFlow.value = finalList
                    Log.i(LOG_TAG, "LastResortFallback appended as backup (no free node >= 64KB + YouTube on ${netProfile.kind.name})")
                }
            }
            if (finalList.isNotEmpty()) {
                val topGuids = finalList.map { it.guid }
                lastGateOrderedGuids = topGuids
                persistGateOrderGuids(topGuids)
            }
            _networkScanPercentFlow.value = 100
            _networkScanDoneFlow.value = true
            Log.i(LOG_TAG, "NetworkScan 100%: healthy=${finalList.size}/${testedGuids.size} net=${netProfile.kind.name}")
            if (!CoreServiceManager.isRunning()) {
                CoroutineScope(Dispatchers.IO).launch {
                    scanAllProtocolFamiliesZeroSkip(appContext, force = false)
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(LOG_TAG, "scanHealthyServersForCurrentNetwork failed: ${e.message}")
            _networkScanPercentFlow.value = 100
            _networkScanDoneFlow.value = true
        } finally {
            finalizeProtocolHealthScan()
            _networkScanRunningFlow.value = false
            networkScanMutex.unlock()
        }
    }

    private val deepProtocolScanMutex = Mutex()
    private val _deepProtocolScanRunningFlow = MutableStateFlow(false)
    val deepProtocolScanRunningFlow: StateFlow<Boolean> = _deepProtocolScanRunningFlow.asStateFlow()

    /**
     * Zero-skip per-protocol verification + built-in Anti-Fake Access Test (General Web payload +
     * Dual YouTube reachability). Probing runs exclusively on ephemeral local loopback ports
     * without starting or disrupting Android VpnService / tun0.
     */
    suspend fun scanAllProtocolFamiliesZeroSkip(context: Context, force: Boolean = true) {
        val appContext = context.applicationContext
        if (CoreServiceManager.isRunning() || scanMutex.isLocked) return
        if (!deepProtocolScanMutex.tryLock()) return
        _deepProtocolScanRunningFlow.value = true
        try {
            runCatching { CoreNativeManager.initCoreEnv(appContext) }
            val guids = loadCandidateGuids()
            val pairs = guids.mapNotNull { g ->
                runCatching { MmkvManager.decodeServerConfig(g) }.getOrNull()?.let { g to it }
            }.toMutableList()
            val netProfile = optimizeForClientNetwork(appContext)
            val scanNetwork = evidenceNetwork(appContext)
            val existingGuids = pairs.map { it.first }.toHashSet()
            val aetherPort = runCatching {
                HotaruAetherManager.startIfAvailable(appContext, readyTimeoutMs = 14_000L, networkKey = scanNetwork)
            }.getOrNull()
            val aetherGuid = if (aetherPort != null) {
                runCatching { HotaruAetherManager.ensureAetherProfile(aetherPort, AppConfig.HOTARU_SUB_ID) }.getOrNull()
            } else {
                null
            }
            if (aetherGuid != null) {
                pairs.removeAll { it.first == aetherGuid }
                existingGuids.add(aetherGuid)
                runCatching { MmkvManager.decodeServerConfig(aetherGuid) }.getOrNull()?.let {
                    pairs.add(0, aetherGuid to it)
                }
            }
            val ensuredWarpGuids = listOfNotNull(
                runCatching { HotaruWarpManager.ensureDedicatedWarpProfile() }.getOrNull(),
                runCatching { HotaruWarpManager.ensureDedicatedMasqueProfile() }.getOrNull(),
                runCatching { HotaruWarpManager.ensureDedicatedMasqueH2Profile() }.getOrNull(),
                runCatching { HotaruWarpManager.ensureDedicatedWarpInWarpProfile() }.getOrNull(),
            )
            for (wGuid in ensuredWarpGuids) {
                if (existingGuids.add(wGuid)) {
                    runCatching { MmkvManager.decodeServerConfig(wGuid) }.getOrNull()?.let { pairs.add(wGuid to it) }
                }
            }
            seedProtocolHealthMatrixFromConfigs(pairs.map { it.second }, markTesting = force)
            val reps = selectZeroSkipProtocolRepresentatives(pairs, maxPerFamily = 5)
            val currentByFam = _protocolHealthMatrixFlow.value.associateBy { it.family }
            val targets = reps.filter { (fam, _) ->
                force ||
                    (currentByFam[fam]?.testedNodes ?: 0) == 0 ||
                    (fam == ProtocolFamily.WARP_MASQUE && aetherPort != null && (currentByFam[fam]?.workingNodes ?: 0) == 0)
            }
            if (targets.isEmpty()) return

            val dummyHandler = object : libv2ray.CoreCallbackHandler {
                override fun startup(): Long = 0L
                override fun shutdown(): Long = 0L
                override fun onEmitStatus(l: Long, s: String?): Long = 0L
            }

            // Split targets cleanly between sing-box protocols, direct Aether MASQUE, and Xray-core protocols
            val xrayPairs = ArrayList<Pair<String, ProfileItem>>()
            val singboxPairs = ArrayList<Pair<String, ProfileItem>>()
            val shouldProbeAetherDirect = aetherPort != null && aetherGuid != null &&
                targets.containsKey(ProtocolFamily.WARP_MASQUE)
            for ((_, list) in targets) {
                for (pair in list) {
                    if (shouldProbeAetherDirect && pair.first == aetherGuid) {
                        continue // Probed directly on 127.0.0.1:aetherPort without double-SOCKS Xray wrapping
                    }
                    if (EConfigType.usesSingbox(pair.second.configType)) {
                        singboxPairs.add(pair)
                    } else {
                        xrayPairs.add(pair)
                    }
                }
            }

            // Run direct Aether MASQUE, Xray-core (bounded <=6), and sing-box (bounded <=2) in parallel
            // with per-family early-exit: as soon as candidate #1 of a family passes Web✓ + YT✓ + fast speed,
            // skip remaining candidates of that family to save CPU/battery/bandwidth without sacrificing accuracy.
            val verifiedFamilies = ConcurrentHashMap<ProtocolFamily, Boolean>()
            val minSustainedBps = if (isEmergencyModeEnabled()) 8_192L else HotaruHealthPolicy.FAST_BYTES_PER_SECOND

            coroutineScope {
                val aetherJob = async(Dispatchers.IO) {
                    if (!shouldProbeAetherDirect || aetherPort == null || aetherGuid == null || CoreServiceManager.isRunning()) {
                        return@async
                    }
                    val aetherCfg = runCatching { MmkvManager.decodeServerConfig(aetherGuid) }.getOrNull() ?: return@async
                    var activeAetherPort = aetherPort
                    var result = runStagedProbeOnPort(
                        VariantProbeEntry(
                            guid = aetherGuid,
                            variant = VariantSpec(if (HotaruAetherManager.isHttp2Active()) "aether-h2" else "aether-h3", null, false),
                            port = activeAetherPort,
                        )
                    )
                    if (result.totalBytes < HotaruHealthPolicy.MIN_PAYLOAD_BYTES && !CoreServiceManager.isRunning()) {
                        if (!HotaruAetherManager.isHttp2Active()) {
                            // UDP/QUIC (H3) may be blocked on cellular carriers like MCI; automatically fall back to MASQUE HTTP/2 + TLS fragment.
                            val h2Port = runCatching {
                                HotaruAetherManager.startIfAvailable(
                                    appContext,
                                    readyTimeoutMs = 12_000L,
                                    networkKey = scanNetwork,
                                    useHttp2 = true,
                                )
                            }.getOrNull()
                            if (h2Port != null) {
                                activeAetherPort = h2Port
                                runCatching { HotaruAetherManager.ensureAetherProfile(h2Port, AppConfig.HOTARU_SUB_ID) }
                                val h2Res = runStagedProbeOnPort(
                                    VariantProbeEntry(
                                        guid = aetherGuid,
                                        variant = VariantSpec("aether-h2", null, false),
                                        port = h2Port,
                                    )
                                )
                                if (h2Res.totalBytes > result.totalBytes || (h2Res.stableOk && !result.stableOk)) {
                                    result = h2Res
                                    if (h2Res.totalBytes >= HotaruHealthPolicy.MIN_PAYLOAD_BYTES && h2Res.youtubeOk) {
                                        HotaruAetherManager.markHttp2PreferredForNetwork(scanNetwork, true)
                                    }
                                }
                            }
                        } else {
                            delay(1_200L)
                            val retry = runStagedProbeOnPort(
                                VariantProbeEntry(
                                    guid = aetherGuid,
                                    variant = VariantSpec("aether-h2", null, false),
                                    port = activeAetherPort,
                                )
                            )
                            if (retry.totalBytes > result.totalBytes || (retry.stableOk && !result.stableOk)) {
                                result = retry
                            }
                        }
                    }
                    val webPassed = result.stableOk || result.totalBytes >= HotaruHealthPolicy.MIN_PAYLOAD_BYTES
                    val speedBps = result.avgKbps * 1024L
                    val ok = webPassed && result.youtubeOk
                    Log.i(
                        LOG_TAG,
                        "DeepScan Aether direct probe: port=$activeAetherPort h2=${HotaruAetherManager.isHttp2Active()} ok=$ok web=$webPassed yt=${result.youtubeOk} kbps=${result.avgKbps} bytes=${result.totalBytes} ms=${result.totalElapsedMs}"
                    )
                    recordProtocolProbe(
                        config = aetherCfg,
                        ok = ok,
                        speedBps = speedBps,
                        delayMs = result.totalElapsedMs.coerceAtLeast(1L),
                        youtubeOk = result.youtubeOk,
                        webOk = webPassed,
                        fakeDetected = !webPassed && (result.fakeDetected || result.youtubeOk),
                    )
                    if (ok && speedBps >= minSustainedBps) {
                        verifiedFamilies[ProtocolFamily.WARP_MASQUE] = true
                    }
                }
                val xrayJob = async(Dispatchers.IO) {
                    if (xrayPairs.isEmpty() || CoreServiceManager.isRunning()) return@async
                    val cands = buildCandidatePotentials(
                        appContext = appContext,
                        guids = xrayPairs.map { it.first },
                        networkProfile = netProfile,
                        scanNetwork = scanNetwork,
                        nowMs = System.currentTimeMillis(),
                        skipFragile = false,
                    )
                    val spec = buildVariantMultiOutboundSpec(appContext, cands) ?: return@async
                    val (configJson, entries) = spec
                    val ctrl = runCatching { CoreNativeManager.newCoreController(dummyHandler) }.getOrNull()
                    val started = ctrl != null && runCatching {
                        ctrl.startLoop(configJson, 0)
                        ctrl.isRunning
                    }.getOrDefault(false)
                    if (!started) {
                        ctrl?.let { runCatching { it.stopLoop() } }
                        return@async
                    }
                    try {
                        val sem = Semaphore(6)
                        // Group all variants by guid (preserving frag and cf=<cleanIp>+frag variants
                        // instead of discarding them with distinctBy) and then group by protocol family.
                        val variantsByGuid = entries.groupBy { it.guid }
                        val guidsByFamily = variantsByGuid.entries.groupBy { (guid, _) ->
                            val cfg = runCatching { MmkvManager.decodeServerConfig(guid) }.getOrNull()
                            if (cfg != null) classifyProtocolFamily(cfg) else ProtocolFamily.WS_GRPC_TLS
                        }
                        withTimeoutOrNull(38_000L) {
                            coroutineScope {
                                guidsByFamily.map { (fam, rawFamGuidEntries) ->
                                    async(Dispatchers.IO) {
                                        val famGuidEntries = if (fam == ProtocolFamily.WARP_MASQUE) {
                                            rawFamGuidEntries.sortedByDescending { (guid, _) ->
                                                val cfg = runCatching { MmkvManager.decodeServerConfig(guid) }.getOrNull()
                                                if (isAetherMasqueProfile(cfg)) 1 else 0
                                            }
                                        } else {
                                            rawFamGuidEntries
                                        }
                                        for ((guid, guidVariants) in famGuidEntries) {
                                            if (CoreServiceManager.isRunning() || verifiedFamilies[fam] == true) break
                                            sem.withPermit {
                                                if (CoreServiceManager.isRunning() || verifiedFamilies[fam] == true) return@withPermit
                                                val cfg = runCatching { MmkvManager.decodeServerConfig(guid) }.getOrNull()
                                                // Pick primary variant + at most one anti-DPI fallback variant (cf+frag or frag)
                                                val primary = guidVariants.first()
                                                val antiDpiFallback = guidVariants.firstOrNull {
                                                    it.variant.overrideAddress != null && it.variant.tlsFragment
                                                } ?: guidVariants.firstOrNull { it.variant.tlsFragment && it != primary }
                                                // Fast TCP pre-check for TCP-based protocols (unless we have a clean CF IP override)
                                                val isUdpProto = cfg != null && (isUdpOrComplexType(cfg.configType) || cfg.alpn?.startsWith("h3") == true)
                                                val hasCfOverride = antiDpiFallback?.variant?.overrideAddress != null
                                                var directTcpOk = true
                                                if (!isUdpProto && cfg != null) {
                                                    val host = cfg.server?.trim().orEmpty()
                                                    val port = cfg.serverPort?.toIntOrNull() ?: 0
                                                    if (host.isNotEmpty() && port in 1..65535 && SpeedtestManager.socketConnectTime(host, port, 1200) < 0L) {
                                                        directTcpOk = false
                                                        if (!hasCfOverride) {
                                                            recordProtocolProbe(
                                                                config = cfg,
                                                                ok = false,
                                                                speedBps = 0L,
                                                                delayMs = 0L,
                                                                youtubeOk = false,
                                                                webOk = false,
                                                                fakeDetected = false,
                                                            )
                                                            return@withPermit
                                                        }
                                                    }
                                                }
                                                var chosenEntry = if (directTcpOk) primary else antiDpiFallback!!
                                                var result = runStagedProbeOnPort(chosenEntry)
                                                if (directTcpOk && result.totalBytes < HotaruHealthPolicy.MIN_PAYLOAD_BYTES && antiDpiFallback != null) {
                                                    val altRes = runStagedProbeOnPort(antiDpiFallback)
                                                    if (altRes.totalBytes > result.totalBytes || (altRes.stableOk && !result.stableOk)) {
                                                        result = altRes
                                                        chosenEntry = antiDpiFallback
                                                    }
                                                }
                                                val webPassed = result.stableOk || result.totalBytes >= HotaruHealthPolicy.MIN_PAYLOAD_BYTES
                                                val speedBps = result.avgKbps * 1024L
                                                val ok = webPassed && result.youtubeOk
                                                if (ok) {
                                                    winningVariantByGuid[guid] = chosenEntry.variant
                                                }
                                                recordProtocolProbe(
                                                    config = cfg,
                                                    ok = ok,
                                                    speedBps = speedBps,
                                                    delayMs = result.totalElapsedMs.coerceAtLeast(1L),
                                                    youtubeOk = result.youtubeOk,
                                                    webOk = webPassed,
                                                    fakeDetected = !webPassed && (result.fakeDetected || result.youtubeOk),
                                                )
                                                if (ok && speedBps >= minSustainedBps) {
                                                    verifiedFamilies[fam] = true
                                                }
                                            }
                                        }
                                    }
                                }.awaitAll()
                            }
                        }
                    } finally {
                        runCatching { ctrl.stopLoop() }
                    }
                }

                val singboxJob = async(Dispatchers.IO) {
                    if (singboxPairs.isEmpty() || !HotaruSingboxManager.isAvailable(appContext) || CoreServiceManager.isRunning()) {
                        return@async
                    }
                    val sbSem = Semaphore(2)
                    val sbByFamily = singboxPairs.groupBy { classifyProtocolFamily(it.second) }
                    withTimeoutOrNull(22_000L) {
                        coroutineScope {
                            sbByFamily.map { (fam, famPairs) ->
                                async(Dispatchers.IO) {
                                    for ((_, profile) in famPairs) {
                                        if (CoreServiceManager.isRunning() || verifiedFamilies[fam] == true) break
                                        sbSem.withPermit {
                                            if (CoreServiceManager.isRunning() || verifiedFamilies[fam] == true) return@withPermit
                                            val isUdpSb = profile.configType == EConfigType.TUIC || profile.configType == EConfigType.HYSTERIA
                                            if (!isUdpSb) {
                                                val host = profile.server?.trim().orEmpty()
                                                val port = profile.serverPort?.toIntOrNull() ?: 0
                                                if (host.isNotEmpty() && port in 1..65535 && SpeedtestManager.socketConnectTime(host, port, 1200) < 0L) {
                                                    recordProtocolProbe(
                                                        config = profile,
                                                        ok = false,
                                                        speedBps = 0L,
                                                        delayMs = 0L,
                                                        youtubeOk = false,
                                                        webOk = false,
                                                        fakeDetected = false,
                                                    )
                                                    return@withPermit
                                                }
                                            }
                                            val res = HotaruSingboxManager.probeSustainedAndYoutube(
                                                context = appContext,
                                                profile = profile,
                                                minSustainedBps = minSustainedBps,
                                                attemptTimeoutMs = 5_000L,
                                                youtubeTimeoutMs = 4_500L,
                                            )
                                            val webPassed = res.ok || res.bytes >= HotaruHealthPolicy.MIN_PAYLOAD_BYTES
                                            val ok = webPassed && res.youtubeOk
                                            recordProtocolProbe(
                                                config = profile,
                                                ok = ok,
                                                speedBps = res.speedBps,
                                                delayMs = res.elapsedMs.coerceAtLeast(1L),
                                                youtubeOk = res.youtubeOk,
                                                webOk = webPassed,
                                                fakeDetected = !webPassed && (res.fakeDetected || res.youtubeOk),
                                            )
                                            if (ok && res.speedBps >= minSustainedBps) {
                                                verifiedFamilies[fam] = true
                                            }
                                        }
                                    }
                                }
                            }.awaitAll()
                        }
                    }
                }

                aetherJob.await()
                xrayJob.await()
                singboxJob.await()
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(LOG_TAG, "scanAllProtocolFamiliesZeroSkip failed: ${e.message}")
        } finally {
            finalizeProtocolHealthScan()
            if (!CoreServiceManager.isRunning()) {
                HotaruAetherManager.stop()
            }
            _deepProtocolScanRunningFlow.value = false
            deepProtocolScanMutex.unlock()
        }
    }

    private val scanMutex = Mutex()
    private val prewarmMutex = Mutex()
    private val prewarmPendingRerun = AtomicBoolean(false)
    private val feedScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val blacklistedGuids = ConcurrentHashMap<String, Long>()
    // Candidates that already failed a live probe in the current connect/failover session.
    // Unlike the blacklist this is not "dead": it only moves them behind untried candidates so
    // GateFallback / gate rotation never immediately re-pick a node the scan just rejected.
    private val scanRejectedGuids = ConcurrentHashMap<String, Long>()
    private val prewarmCooldownGuids = ConcurrentHashMap<String, Long>()
    // Stage-1 TCP-reachability/RTT order from the latest scan, reused by the fast gate
    // rotation so failover never picks an already TCP-dead top-remark node.
    @Volatile
    private var lastGateOrderedGuids: List<String> = emptyList()
    @Volatile
    private var lastScanNetworkKey: String = ""
    private val threadCounter = AtomicInteger(1)
    private val xrayExecutor = Executors.newFixedThreadPool(16) { runnable ->
        Thread(runnable, "HotaruSmartXray-${threadCounter.getAndIncrement()}").apply {
            isDaemon = true
        }
    }

    fun isActiveNetworkMetered(): Boolean =
        MmkvManager.decodeSettingsBool(KEY_ACTIVE_NET_METERED, false)

    fun isActiveNetworkIpv6Capable(): Boolean =
        MmkvManager.decodeSettingsBool(KEY_ACTIVE_NET_HAS_IPV6, false)

    /**
     * Reads active OS network capabilities & link properties (real MTU, IPv6 stack, Dual-SIM data
     * carrier, metering) and tunes VPN/tunnel parameters into multi-process MMKV storage so both
     * UI and :daemon processes adapt automatically to any network and device worldwide.
     */
    fun optimizeForClientNetwork(context: Context): ClientNetworkProfile {
        val appContext = context.applicationContext
        val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
        val (physicalNet, caps) = resolvePhysicalNetwork(cm)

        val kind = when {
            caps == null -> NetworkKind.OTHER
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> NetworkKind.ETHERNET
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> NetworkKind.WIFI
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> NetworkKind.CELLULAR
            else -> NetworkKind.OTHER
        }

        val lp = physicalNet?.let { runCatching { cm?.getLinkProperties(it) }.getOrNull() }
        val lpMtu = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
            lp?.mtu ?: 0
        } else {
            0
        }
        val linkMtu = if (lpMtu > 0) {
            lpMtu
        } else {
            runCatching {
                lp?.interfaceName?.takeIf { it.isNotBlank() }?.let { iface ->
                    java.net.NetworkInterface.getByName(iface)?.mtu?.takeIf { it > 0 }
                } ?: 0
            }.getOrDefault(0)
        }
        val hasGlobalIpv6 = lp?.linkAddresses?.any { isGlobalIpv6Address(it.address) } == true
        val downstreamKbps = caps?.linkDownstreamBandwidthKbps?.coerceAtLeast(0) ?: 0
        val isMetered = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == false

        val dataTm = if (kind == NetworkKind.CELLULAR) {
            resolveActiveDataTelephonyManager(appContext, caps)
        } else null
        val rawCarrier = if (kind == NetworkKind.CELLULAR) {
            runCatching {
                dataTm?.simOperatorName?.takeIf { it.isNotBlank() }
                    ?: dataTm?.networkOperatorName?.takeIf { it.isNotBlank() }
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
        val effectiveMtu = computeAdaptiveMtu(
            kind = kind,
            linkMtu = linkMtu,
            isGamingMode = isGamingMode,
            hasGlobalIpv6 = hasGlobalIpv6,
        )
        val effectiveHevTimeout = computeAdaptiveHevTimeout(kind, isGamingMode)

        MmkvManager.encodeSettings(AppConfig.PREF_VPN_MTU, effectiveMtu.toString())
        MmkvManager.encodeSettings(AppConfig.PREF_HEV_TUNNEL_RW_TIMEOUT, effectiveHevTimeout)
        MmkvManager.encodeSettings(AppConfig.PREF_LOCAL_DNS_ENABLED, true)
        MmkvManager.encodeSettings(AppConfig.PREF_REMOTE_DNS, AppConfig.DNS_PROXY)
        MmkvManager.encodeSettings(AppConfig.PREF_DOMESTIC_DNS, AppConfig.DNS_DIRECT)
        MmkvManager.encodeSettings(AppConfig.PREF_VPN_DNS, AppConfig.DNS_VPN)
        MmkvManager.encodeSettings(AppConfig.PREF_IPV6_ENABLED, false)
        MmkvManager.encodeSettings(AppConfig.PREF_PREFER_IPV6, false)
        MmkvManager.encodeSettings(AppConfig.PREF_MUX_ENABLED, false)
        MmkvManager.encodeSettings(AppConfig.PREF_FAKE_DNS_ENABLED, false)
        // In Gaming Mode, disable deep HTTP/TLS payload sniffing so raw binary TCP/UDP game sockets
        // forward immediately with 0ms buffering delay.
        MmkvManager.encodeSettings(AppConfig.PREF_SNIFFING_ENABLED, !isGamingMode)
        val activeNetworkKey = evidenceNetwork(appContext)
        val learnedFrag = learnedFragmentForNetwork(activeNetworkKey)
        val fragLength = when {
            isGamingMode -> "120-240"
            kind == NetworkKind.CELLULAR -> "10-40"
            else -> "100-200"
        }
        val fragInterval = when {
            isGamingMode -> "1-3"
            kind == NetworkKind.CELLULAR -> "5-15"
            else -> "5-10"
        }
        MmkvManager.encodeSettings(AppConfig.PREF_FRAGMENT_ENABLED, learnedFrag)
        MmkvManager.encodeSettings(AppConfig.PREF_FRAGMENT_PACKETS, "tlshello")
        MmkvManager.encodeSettings(AppConfig.PREF_FRAGMENT_LENGTH, fragLength)
        MmkvManager.encodeSettings(AppConfig.PREF_FRAGMENT_INTERVAL, fragInterval)
        MmkvManager.encodeSettings(KEY_ACTIVE_NET_KIND, kind.name)
        MmkvManager.encodeSettings(KEY_ACTIVE_NET_METERED, isMetered)
        MmkvManager.encodeSettings(KEY_ACTIVE_NET_HAS_IPV6, hasGlobalIpv6)

        val modeSuffixEn = if (isGamingMode) " • Gaming" else ""
        val modeSuffixFa = if (isGamingMode) " • بهینه‌ساز گیمینگ" else ""
        val summaryEn = "$carrierEn • MTU $effectiveMtu$modeSuffixEn"
        val summaryFa = "$carrierFa • MTU $effectiveMtu$modeSuffixFa"
        MmkvManager.encodeSettings(KEY_NET_SUMMARY_EN, summaryEn)
        MmkvManager.encodeSettings(KEY_NET_SUMMARY_FA, summaryFa)

        val aetherH2Pref = HotaruAetherManager.isHttp2PreferredForNetwork(activeNetworkKey)
        Log.i(
            LOG_TAG,
            "optimizeForClientNetwork kind=${kind.name} carrier=$carrierEn netKey=$activeNetworkKey linkMtu=$linkMtu mtu=$effectiveMtu ipv6=$hasGlobalIpv6 hevTimeout=$effectiveHevTimeout frag=$learnedFrag($fragLength/$fragInterval) aetherH2=$aetherH2Pref gaming=$isGamingMode downstreamKbps=$downstreamKbps metered=$isMetered"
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

    fun currentPhysicalNetworkKey(context: Context): String = evidenceNetwork(context.applicationContext)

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
        scanRejectedGuids.clear()
        prewarmCooldownGuids.clear()
        lastGateOrderedGuids = emptyList()
        MmkvManager.encodeSettings(KEY_SHARED_BLACKLIST_MMKV, "{}")
        MmkvManager.encodeSettings(KEY_SCAN_REJECTED_MMKV, "{}")
        clearHotBackupQueue()
        MmkvManager.encodeSettings(KEY_LAST_SCAN_MS, 0L)
    }

    private fun hydrateScanRejectedLocked(nowMs: Long) {
        runCatching {
            val raw = MmkvManager.decodeSettingsString(KEY_SCAN_REJECTED_MMKV) ?: return
            if (raw.isBlank() || raw == "{}") return
            val obj = JSONObject(raw)
            val keys = obj.keys()
            while (keys.hasNext()) {
                val g = keys.next()
                val exp = obj.optLong(g, 0L)
                if (exp > nowMs) {
                    val prev = scanRejectedGuids[g] ?: 0L
                    if (exp > prev) scanRejectedGuids[g] = exp
                }
            }
        }
    }

    private fun persistScanRejectedLocked(nowMs: Long) {
        runCatching {
            val obj = JSONObject()
            for ((g, exp) in scanRejectedGuids) {
                if (exp > nowMs) obj.put(g, exp)
            }
            MmkvManager.encodeSettings(KEY_SCAN_REJECTED_MMKV, obj.toString())
        }
    }

    internal fun markScanRejected(guid: String?, nowMs: Long = System.currentTimeMillis()) {
        if (guid.isNullOrBlank()) return
        hydrateScanRejectedLocked(nowMs)
        scanRejectedGuids[guid] = nowMs + SCAN_REJECT_TTL_MS
        persistScanRejectedLocked(nowMs)
    }

    private fun markScanRejectedBatch(guids: Collection<String>, nowMs: Long = System.currentTimeMillis()) {
        if (guids.isEmpty()) return
        hydrateScanRejectedLocked(nowMs)
        val expiry = nowMs + SCAN_REJECT_TTL_MS
        for (g in guids) {
            if (g.isNotBlank()) scanRejectedGuids[g] = expiry
        }
        persistScanRejectedLocked(nowMs)
    }

    internal fun clearScanRejected(guid: String?, nowMs: Long = System.currentTimeMillis()) {
        if (guid.isNullOrBlank()) return
        hydrateScanRejectedLocked(nowMs)
        if (scanRejectedGuids.remove(guid) != null) {
            persistScanRejectedLocked(nowMs)
        }
    }

    internal fun shouldMarkScanRejectedOnWaveFailure(failureCount: Int, userRttMs: Long): Boolean =
        userRttMs <= 0L || failureCount >= 2

    private fun isScanRejectedNow(guid: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        val exp = scanRejectedGuids[guid] ?: return false
        if (exp <= nowMs) {
            scanRejectedGuids.remove(guid, exp)
            return false
        }
        return true
    }

    private fun persistGateOrderGuids(guids: List<String>) {
        runCatching {
            MmkvManager.encodeSettings(KEY_GATE_ORDER_GUIDS_MMKV, JsonUtil.toJson(guids.take(GATE_ORDER_MMKV_LIMIT)))
        }
    }

    private fun loadGateOrderGuids(): List<String> {
        val raw = MmkvManager.decodeSettingsString(KEY_GATE_ORDER_GUIDS_MMKV) ?: return emptyList()
        return runCatching {
            JsonUtil.fromJsonSafe(raw, Array<String>::class.java)?.toList().orEmpty()
        }.getOrDefault(emptyList())
    }

    private fun learnedFragmentForNetwork(networkKey: String): Boolean {
        if (networkKey.isEmpty()) return MmkvManager.decodeSettingsBool(AppConfig.PREF_FRAGMENT_ENABLED, false)
        return MmkvManager.decodeSettingsBool("hotaru_frag_net_$networkKey", false)
    }

    private fun saveLearnedFragmentForNetwork(networkKey: String, enabled: Boolean) {
        if (networkKey.isNotEmpty()) {
            MmkvManager.encodeSettings("hotaru_frag_net_$networkKey", enabled)
        }
    }

    private fun activeScanRejectedSet(nowMs: Long = System.currentTimeMillis()): Set<String> {
        hydrateScanRejectedLocked(nowMs)
        val out = HashSet<String>(scanRejectedGuids.size)
        for ((guid, exp) in scanRejectedGuids) {
            if (exp <= nowMs) {
                scanRejectedGuids.remove(guid, exp)
            } else {
                out.add(guid)
            }
        }
        return out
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

    private fun clearAllSharedBlacklist(nowMs: Long = System.currentTimeMillis()) {
        hydrateSharedBlacklistLocked(nowMs)
        blacklistedGuids.clear()
        persistSharedBlacklistLocked(nowMs)
    }

    private fun removeFromSharedBlacklist(guids: Collection<String>, nowMs: Long = System.currentTimeMillis()) {
        if (guids.isEmpty()) return
        hydrateSharedBlacklistLocked(nowMs)
        for (g in guids) blacklistedGuids.remove(g)
        persistSharedBlacklistLocked(nowMs)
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
        // Hydrate first so this process never overwrites blacklist entries written by the other process.
        hydrateSharedBlacklistLocked(nowMs)
        blacklistedGuids[guid] = nowMs + BLACKLIST_TTL_MS
        persistSharedBlacklistLocked(nowMs)
        val netKey = lastScanNetworkKey
        if (netKey.isNotEmpty()) {
            MmkvManager.encodeSettings(evidenceKey(guid, netKey), "")
            val fp = profile?.let(::configIdentity) ?: profileFingerprint(guid)
            if (!fp.isNullOrEmpty()) {
                MmkvManager.encodeSettings(identityEvidenceKey(fp, netKey), "")
            }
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
            // Never overwrite MMKV server GUIDs out from under an active selectBestServer scan.
            if (!force && scanMutex.isLocked && existingCount >= 20) {
                Log.i(LOG_TAG, "refreshSubscriptionSilently: deferred while selectBestServer scan is active (existing=$existingCount)")
                return@withLock 0
            }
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
            val tFeedMs = android.os.SystemClock.elapsedRealtime()
            val feed = withTimeoutOrNull(feedTimeoutMs + 600L) {
                fetchPrimaryFeed(maxWaitMs = feedTimeoutMs - 300L)
            }
            if (feed == null) {
                Log.w(
                    LOG_TAG,
                    "refreshSubscriptionSilently: no feed reply elapsedMs=${android.os.SystemClock.elapsedRealtime() - tFeedMs} existing=$existingCount"
                )
                return@withLock 0
            }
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

        // Seed the top 2 overall fastest ranked candidates first (respecting unique host) so a #1
        // responsive WARP/MASQUE or Hysteria2 node is never starved out of Wave 1 by tier weights.
        for (cand in workingQueue) {
            if (selected.size >= minOf(2, targetSize)) break
            val hKey = cand.hostKey.ifEmpty { cand.guid }
            if (hKey in seenHosts) continue
            if (selected.add(cand)) seenHosts.add(hKey)
        }

        // Prioritize CDN-resilient WS+TLS & XHTTP alongside REALITY_VISION, WARP, and HYSTERIA2 so
        // ISP-filtered clusters can never crowd out live alternative protocols.
        val priorityTiers = listOf(
            TransportTier.WS_TLS,
            TransportTier.XHTTP,
            TransportTier.REALITY_VISION,
            TransportTier.WARP_DEDICATED,
            TransportTier.HYSTERIA2,
            TransportTier.GRPC,
            TransportTier.MULTI_PROTO,
        )
        val tierWaveWeight = mapOf(
            TransportTier.WS_TLS to 2,
            TransportTier.XHTTP to 2,
            TransportTier.REALITY_VISION to 2,
            TransportTier.WARP_DEDICATED to 1,
            TransportTier.HYSTERIA2 to 1,
            TransportTier.GRPC to 1,
            TransportTier.MULTI_PROTO to 1,
        )
        val maxUdpPerBatch = when {
            targetSize > 48 -> (targetSize / 16).coerceAtLeast(3)
            targetSize >= 16 -> 3
            else -> 1
        }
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
            val hKey = cand.hostKey.ifEmpty { cand.guid }
            if (hKey in seenHosts) continue
            if (selected.add(cand)) seenHosts.add(hKey)
        }
        for (cand in workingQueue) {
            if (selected.size >= targetSize) break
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
        excludeGuids: Set<String> = emptySet(),
    ): SelectionResult? = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        scanMutex.withLock {
            var returnedSelection = false
            try {
            val networkProfile = optimizeForClientNetwork(appContext)
            val scanNetwork = evidenceNetwork(appContext)
            val networkChanged = lastScanNetworkKey.isNotEmpty() && scanNetwork.isNotEmpty() && lastScanNetworkKey != scanNetwork
            lastScanNetworkKey = scanNetwork
            val isGamingMode = MmkvManager.decodeSettingsBool(AppConfig.PREF_HOTARU_GAMING_MODE, false)

            _connectStageFlow.value = ConnectStage.UPDATING_NODES
            val tSelectMs = android.os.SystemClock.elapsedRealtime()
            // A user Connect/resume path passes forceRescan=true and must see the
            // newest published feed. Keep wait tightly bounded (2.5s) when a healthy pool exists.
            val hasHealthyPool = MmkvManager.decodeServerList(AppConfig.HOTARU_SUB_ID).size >= 20
            val feedAgeMs = System.currentTimeMillis() - MmkvManager.decodeSettingsLong(KEY_LAST_HARVEST_MS, 0L)
            val skipDuplicateFeedFetch = hasHealthyPool && feedAgeMs in 0L..12_000L
            val forceFeed = !skipDuplicateFeedFetch && (forceRescan || MmkvManager.decodeServerList(AppConfig.HOTARU_SUB_ID).isEmpty())
            val feedSyncBudgetMs = when {
                skipDuplicateFeedFetch -> 0L
                !forceFeed -> 1800L
                hasHealthyPool && refreshMutex.isLocked -> 1200L
                hasHealthyPool -> 2500L
                else -> 5000L
            }
            if (feedSyncBudgetMs > 0L) {
                runCatching {
                    withTimeoutOrNull(feedSyncBudgetMs) {
                        refreshSubscriptionSilently(appContext, force = forceFeed)
                    }
                }
            }
            val afterFeedMs = android.os.SystemClock.elapsedRealtime()
            var guids = loadCandidateGuids()
            if (guids.isEmpty()) {
                SettingsManager.initApp(appContext)
                guids = loadCandidateGuids()
            }
            if (guids.isEmpty()) {
                runCatching { refreshSubscriptionSilently(appContext, force = true) }
                guids = loadCandidateGuids()
            }
            // Inject built-in serverless Cloudflare WARP (AmneziaWG + MASQUE) safely (rate-limit-protected, bounded).
            val hasWarpOrMasque = guids.any { g ->
                val t = MmkvManager.decodeServerConfig(g)?.configType
                t == EConfigType.WIREGUARD || t == EConfigType.MASQUE
            }
            val currentLock = getProtocolLock()
            val emergencyModeOn = isEmergencyModeEnabled()
            var aetherActivePort: Int? = null
            var aetherActiveGuid: String? = null
            if (currentLock == "auto" || currentLock == ProtocolFamily.WARP_MASQUE.key || emergencyModeOn) {
                val aetherBudgetMs = when {
                    HotaruAetherManager.isRunning() -> 3_000L
                    currentLock == ProtocolFamily.WARP_MASQUE.key -> 16_000L
                    else -> 14_000L
                }
                val aetherPort = runCatching {
                    withTimeoutOrNull(aetherBudgetMs) {
                        withContext(Dispatchers.IO) {
                            HotaruAetherManager.startIfAvailable(
                                appContext,
                                readyTimeoutMs = aetherBudgetMs - 500L,
                                networkKey = scanNetwork,
                            )
                        }
                    }
                }.getOrNull()
                if (aetherPort != null) {
                    val aetherGuid = runCatching {
                        HotaruAetherManager.ensureAetherProfile(aetherPort, AppConfig.HOTARU_SUB_ID)
                    }.getOrNull()
                    if (aetherGuid != null) {
                        aetherActivePort = aetherPort
                        aetherActiveGuid = aetherGuid
                        guids = listOf(aetherGuid) + guids.filter { it != aetherGuid }
                    }
                }
            }
            if (!hasWarpOrMasque && (currentLock == "auto" || currentLock == ProtocolFamily.WARP_MASQUE.key || emergencyModeOn)) {
                val warpBudgetMs = if (currentLock == ProtocolFamily.WARP_MASQUE.key || emergencyModeOn) 4000L else 2500L
                runCatching {
                    withTimeoutOrNull(warpBudgetMs) {
                        coroutineScope {
                            val dWarp = async { HotaruWarpManager.ensureDedicatedWarpProfile(AppConfig.HOTARU_SUB_ID) }
                            val dH3 = async { HotaruWarpManager.ensureDedicatedMasqueProfile(AppConfig.HOTARU_SUB_ID, networkKey = scanNetwork) }
                            val dH2 = async { HotaruWarpManager.ensureDedicatedMasqueH2Profile(AppConfig.HOTARU_SUB_ID, networkKey = scanNetwork) }
                            dWarp.await()
                            dH3.await()
                            dH2.await()
                        }
                        HotaruWarpManager.ensureDedicatedWarpInWarpProfile(AppConfig.HOTARU_SUB_ID)
                    }
                }
                guids = loadCandidateGuids()
            }
            var activeByeDpiGuid: String? = null
            if (emergencyModeOn) {
                if (currentLock == "auto" || currentLock == PROTOCOL_LOCK_SOS_BYEDPI) {
                    val byedpiPort = runCatching { HotaruByeDpiManager.startIfAvailable(appContext) }.getOrNull()
                    if (byedpiPort != null) {
                        val byedpiGuid = runCatching {
                            HotaruByeDpiManager.ensureByeDpiSosProfile(byedpiPort, AppConfig.HOTARU_SUB_ID)
                        }.getOrNull()
                        if (byedpiGuid != null) {
                            activeByeDpiGuid = byedpiGuid
                            if (byedpiGuid !in guids) {
                                guids = guids + byedpiGuid
                            }
                        }
                    }
                }
            } else {
                HotaruByeDpiManager.stop()
            }
            if (guids.isEmpty()) {
                Log.w(LOG_TAG, "selectBestServer aborted: no servers available")
                return@withLock null
            }

            runCatching { CoreNativeManager.initCoreEnv(appContext) }
                .onFailure { LogUtil.w(AppConfig.TAG, "CoreNativeManager.initCoreEnv failed during smart scan", it) }
            val afterCoreInitMs = android.os.SystemClock.elapsedRealtime()

            if (networkChanged) {
                // Only clear transient session blocks when switching physical ISP/network;
                // retrying Connect on the same ISP must skip nodes that just failed moments ago.
                clearTransientSessionBlocks()
            }
            seedProtocolHealthMatrix(guids, markTesting = true)
            val activeLock = getProtocolLock()
            val lockFilteredGuids = when (activeLock) {
                "auto" -> guids
                PROTOCOL_LOCK_SOS_BYEDPI -> guids.filter { g ->
                    val cfg = runCatching { MmkvManager.decodeServerConfig(g) }.getOrNull()
                    cfg != null && isByeDpiSosProfile(cfg)
                }
                else -> guids.filter { g ->
                    val cfg = runCatching { MmkvManager.decodeServerConfig(g) }.getOrNull()
                    cfg != null && !isByeDpiSosProfile(cfg) && classifyProtocolFamily(cfg).key == activeLock
                }
            }
            if (activeLock != "auto" && lockFilteredGuids.isEmpty()) {
                finalizeProtocolHealthScan()
                Log.w(LOG_TAG, "selectBestServer aborted: no servers available for locked protocol=$activeLock")
                return@withLock null
            }
            val eligibleGuids = if (excludeGuids.isEmpty()) lockFilteredGuids else lockFilteredGuids.filter { it !in excludeGuids }
            if (eligibleGuids.isEmpty()) {
                Log.w(LOG_TAG, "selectBestServer aborted: all candidates excluded (${excludeGuids.size})")
                return@withLock null
            }
            // Fast direct verification of built-in Aether MASQUE (no Xray double-SOCKS overhead).
            // When WARP/MASQUE is locked, verify immediately; in AUTO mode, verify as soon as
            // Batch 1/2 feed nodes fail to yield a verified payload winner.
            suspend fun tryDirectAetherSelection(reason: String): SelectionResult? {
                val port0 = aetherActivePort ?: return null
                val guid = aetherActiveGuid ?: return null
                if (guid in excludeGuids || isBlacklisted(guid)) return null
                val cfg = runCatching { MmkvManager.decodeServerConfig(guid) }.getOrNull() ?: return null
                var activePort = port0
                var res = runStagedProbeOnPort(
                    VariantProbeEntry(
                        guid = guid,
                        variant = VariantSpec(if (HotaruAetherManager.isHttp2Active()) "aether-h2" else "aether-h3", null, false),
                        port = activePort,
                    )
                )
                if ((res.totalBytes < HotaruHealthPolicy.MIN_PAYLOAD_BYTES || !res.youtubeOk) && !HotaruAetherManager.isHttp2Active()) {
                    val h2Port = runCatching {
                        HotaruAetherManager.startIfAvailable(
                            appContext,
                            readyTimeoutMs = 12_000L,
                            networkKey = scanNetwork,
                            useHttp2 = true,
                        )
                    }.getOrNull()
                    if (h2Port != null) {
                        activePort = h2Port
                        aetherActivePort = h2Port
                        runCatching { HotaruAetherManager.ensureAetherProfile(h2Port, AppConfig.HOTARU_SUB_ID) }
                        val h2Res = runStagedProbeOnPort(
                            VariantProbeEntry(
                                guid = guid,
                                variant = VariantSpec("aether-h2", null, false),
                                port = h2Port,
                            )
                        )
                        if (h2Res.totalBytes > res.totalBytes || (h2Res.stableOk && !res.stableOk)) {
                            res = h2Res
                            if (h2Res.totalBytes >= HotaruHealthPolicy.MIN_PAYLOAD_BYTES && h2Res.youtubeOk) {
                                HotaruAetherManager.markHttp2PreferredForNetwork(scanNetwork, true)
                            }
                        }
                    }
                }
                val webOk = res.stableOk || res.totalBytes >= HotaruHealthPolicy.MIN_PAYLOAD_BYTES
                val speedBps = res.avgKbps * 1024L
                val ok = webOk && res.youtubeOk && speedBps >= 32_768L
                Log.i(
                    LOG_TAG,
                    "selectBestServer direct Aether ($reason): port=$activePort h2=${HotaruAetherManager.isHttp2Active()} ok=$ok web=$webOk yt=${res.youtubeOk} kbps=${res.avgKbps} bytes=${res.totalBytes} ms=${res.totalElapsedMs}"
                )
                recordProtocolProbe(
                    config = cfg,
                    ok = ok,
                    speedBps = speedBps,
                    delayMs = res.totalElapsedMs.coerceAtLeast(1L),
                    youtubeOk = res.youtubeOk,
                    webOk = webOk,
                    fakeDetected = !webOk && (res.fakeDetected || res.youtubeOk),
                )
                if (!ok) return null
                recordThroughput(appContext, guid, res.totalBytes, res.totalElapsedMs.coerceAtLeast(1L))
                MmkvManager.setSelectServer(guid)
                finalizeProtocolHealthScan()
                // Release UI-process libaether.so so :daemon VpnService has exclusive WARP identity & port 10891.
                HotaruAetherManager.stop()
                return SelectionResult(
                    guid = guid,
                    remarks = cfg.remarks.orEmpty().ifBlank { HotaruAetherManager.AETHER_REMARKS },
                    delayMs = res.totalElapsedMs.coerceAtLeast(1L),
                    verifiedGuids = listOf(guid),
                    networkProfile = networkProfile,
                )
            }
            // Priority #1: Always try built-in serverless WARP / MASQUE (Aether) first in AUTO mode
            // (and when locked to WARP/MASQUE). On networks where WARP/MASQUE works, this connects
            // in ~3-4s with full Telegram/Instagram/YouTube/TikTok support and zero 64KB DPI cuts.
            // If blocked on the user's ISP, Aether fails fast (~2s) and seamlessly falls through to
            // the full multi-protocol subscription pool.
            if (activeLock == ProtocolFamily.WARP_MASQUE.key || activeLock == "auto") {
                val reason = if (activeLock == ProtocolFamily.WARP_MASQUE.key) "locked-warp-masque" else "priority-warp-masque"
                tryDirectAetherSelection(reason)?.let { return@withLock it }
            }
            val nowMs = System.currentTimeMillis()
            hydrateScanRejectedLocked(nowMs)
            // Never wipe the full shared blacklist just because fewer than three healthy nodes
            // remain: that made SmartWatchdog cycle between the same dead top-3 nodes. Prefer
            // non-blacklisted candidates and only fall back to the remaining (non-excluded) pool
            // when every eligible node is currently blacklisted.
            val nonBlacklisted = eligibleGuids.filter { !isBlacklisted(it, nowMs) }
            val nonBlacklistedGuids = nonBlacklisted.ifEmpty { eligibleGuids }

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
                    returnedSelection = true
                    return@withLock gamingWinner
                }
                Log.w(LOG_TAG, "Gaming Mode shortlist/stability check found no winner; falling back to cloud recovery")
            }

            // Stage 0 (Client-Side Fast-Path): verify previously proven winners on the active network
            // with real payload throughput BEFORE running a full pool TCP sweep.
            val activeGuidSet = nonBlacklistedGuids.toHashSet()
            val blacklistedNow = activeBlacklistedSet(nowMs)
            val lastWinnerGuid = MmkvManager.decodeSettingsString(AppConfig.PREF_HOTARU_LAST_WINNER_GUID)
            val verifiedHistory = getVerifiedServerGuids()
            val fastPathRawGuids = selectFastPathGuids(
                lastWinnerGuid = lastWinnerGuid,
                verifiedGuids = verifiedHistory,
                activeGuids = activeGuidSet,
                blacklisted = blacklistedNow,
                limit = FAST_PATH_MAX_CANDIDATES,
            )
            val fastPathEligible = fastPathRawGuids.filter { guid ->
                val ev = evidence(appContext, guid, cachedNetwork = scanNetwork)
                val q = ev?.let { HotaruHealthPolicy.throughputQuality(sampleHistory(it, nowMs), nowMs) }
                val freshEvidence = ev != null && HotaruHealthPolicy.isFresh(ev.measuredAt, nowMs, ttl = 30 * 60_000L)
                val freshWinner = guid == lastWinnerGuid && (q?.latestFast == true || freshEvidence)
                freshWinner || (q?.confirmedFast == true) || (q?.latestFast == true) || freshEvidence
            }
            Log.i(
                LOG_TAG,
                "selectBestServer prep feedMs=${afterFeedMs - tSelectMs} coreInitMs=${afterCoreInitMs - afterFeedMs} " +
                    "poolMs=${android.os.SystemClock.elapsedRealtime() - afterCoreInitMs} guids=${nonBlacklistedGuids.size}"
            )
            if (!isGamingMode && fastPathEligible.isNotEmpty()) {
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
                    val fastOutcome = verifyCandidateBatchWithSustainedUpgrade(
                        appContext = appContext,
                        batch = fastPathBatch,
                        scanNetwork = scanNetwork,
                        payloadUrl = STAGE3_CF_PAYLOAD_URL,
                        timeoutMs = FAST_PATH_TIMEOUT_MS,
                        stageLabel = "FastPath",
                        earlyTargetWinners = 1,
                        graceWindowMs = 400L,
                        blacklistOnFailure = false,
                        requireSustainedFinalists = 1,
                    )
                    if (scanNetwork.isNotEmpty() && evidenceNetwork(appContext) != scanNetwork) {
                        return@withLock null
                    }
                    // Only sustained + YouTube-verified survivors may win FastPath.
                    val fastCandidates = fastOutcome.sustainedFinalists.filter { it.youtubeOk }
                        .ifEmpty { fastOutcome.sustainedFinalists }
                    val fastBest = fastCandidates.firstOrNull()
                    if (fastBest != null && fastBest.wireBps >= FAST_PATH_MIN_WIRE_BPS && fastBest.youtubeOk) {
                        val mergedFast = sortReserveWinnersBySpeed(
                            fastCandidates.distinctBy { it.guid }
                        )
                        _connectStageFlow.value = ConnectStage.LOCKING_TUNNEL
                        delay(80L)
                        Log.i(
                            LOG_TAG,
                            "Client Fast-Path HIT: guid=${fastBest.guid.take(8)} wire=${fastBest.wireBps / 1024L}KB/s ping=${fastBest.delayMs}ms yt=${fastBest.youtubeOk}"
                        )
                        returnedSelection = true
                        return@withLock commitVerifiedSelection(mergedFast, networkProfile, "FastPath")
                    }
                }
            }

            // Stage 1: full-pool REAL latency sweep through each config's own tunnel. A plain
            // TCP-connect sweep is useless on DPI/SYN-proxy Wi-Fi where every dead node looks
            // reachable, so real HTTP-204 round trips decide ordering and feed the speed stage.
            val scanStartedAtMs = monotonicNowMs()
            val scanDeadlineElapsedAtMs = android.os.SystemClock.elapsedRealtime() +
                remainingBudgetMs(scanStartedAtMs, monotonicNowMs(), SCAN_TOTAL_BUDGET_MS)
            val probeCores = Runtime.getRuntime().availableProcessors()
            _connectStageFlow.value = ConnectStage.TCP_SWEEP
            val allPotentials = buildCandidatePotentials(
                appContext = appContext,
                guids = nonBlacklistedGuids,
                networkProfile = networkProfile,
                scanNetwork = scanNetwork,
                nowMs = nowMs,
            ).sortedByDescending { it.potentialScore }
            val sweepTargetsBase = allPotentials.filter { !isScanRejectedNow(it.guid, nowMs) }
            val sweepTargets = if (sweepTargetsBase.size >= REAL_PING_BATCH_SIZE) {
                sweepTargetsBase
            } else {
                val baseSet = sweepTargetsBase.map { it.guid }.toHashSet()
                sweepTargetsBase + allPotentials.filter { it.guid !in baseSet }
            }
            val realRanked = runCatching {
                rankCandidatesByRealLatency(
                    appContext = appContext,
                    candidates = sweepTargets,
                    scanNetwork = scanNetwork,
                    scanStartedAtMs = scanStartedAtMs,
                )
            }.getOrNull()
            val rankedQueue = if (realRanked != null) {
                val rankedGuids = HashSet<String>(realRanked.size * 2)
                realRanked.mapTo(rankedGuids) { it.guid }
                realRanked + allPotentials.filter { it.guid !in rankedGuids }
            } else {
                Log.w(LOG_TAG, "RealPingSweep unavailable; falling back to TCP reachability ranking")
                rankTcpReachableCandidates(
                    appContext = appContext,
                    guids = nonBlacklistedGuids,
                    networkProfile = networkProfile,
                    scanNetwork = scanNetwork,
                    nowMs = nowMs,
                )
            }
            lastGateOrderedGuids = rankedQueue.map { it.guid }
            persistGateOrderGuids(lastGateOrderedGuids)

            Log.i(
                LOG_TAG,
                "selectBestServer: totalGuids=${eligibleGuids.size} pool=${nonBlacklistedGuids.size} ranked=${rankedQueue.size} realResponsive=${rankedQueue.count { it.userRttMs > 0L }} net=${networkProfile.kind.name} downKbps=${networkProfile.downstreamKbps} excluded=${excludeGuids.size}"
            )

            val wave1UserRttByGuid = allPotentials.associate { it.guid to 0L }.toMutableMap()
            rankedQueue.forEach { if (it.userRttMs > 0L) wave1UserRttByGuid[it.guid] = it.userRttMs }

            val attemptedGuids = HashSet<String>(128)
            val wave1FailedPool = ArrayList<CandidatePotential>(STAGE3_CANDIDATES)
            val reserveWinners = ArrayList<VerifiedCandidate>(12)
            val pendingFinalists = ArrayList<VerifiedCandidate>(12)
            val burstFallbackPool = ArrayList<VerifiedCandidate>(32)
            val scanFailureCounts = HashMap<String, Int>(32)
            val scanFailureTiers = HashMap<String, TransportTier>(32)
            fun registerWaveFailures(failedGuids: Collection<String>, batch: List<CandidatePotential>) {
                if (failedGuids.isEmpty()) return
                val tierByGuid = batch.associate { it.guid to it.tier }
                val hasInternet = hasPhysicalInternet(appContext)
                for (fg in failedGuids) {
                    val count = (scanFailureCounts[fg] ?: 0) + 1
                    scanFailureCounts[fg] = count
                    tierByGuid[fg]?.let { scanFailureTiers[fg] = it }
                    val hadRealPing = (wave1UserRttByGuid[fg] ?: 0L) > 0L
                    // Never push a node that just passed RealPingSweep behind untested tail
                    // configs on a single CDN timeout; only mark session-rejected once two
                    // independent checks fail or when no RealPingSweep RTT was observed.
                    if (shouldMarkScanRejectedOnWaveFailure(count, if (hadRealPing) 1L else 0L)) {
                        markScanRejected(fg)
                    }
                    if (!hasInternet || isBlacklisted(fg)) continue
                    // A single CDN timeout/reset must not poison a healthy node; require two
                    // independent failed live checks (usually different CDNs) before blacklisting.
                    // Never blacklist a node that just passed RealPingSweep (real HTTPS 204 over
                    // this ISP) so GateFallback does not discard live routes for untested delay=0ms nodes.
                    if (count >= 2 && !hadRealPing) {
                        recordTierOutcome(scanNetwork, scanFailureTiers[fg] ?: TransportTier.MULTI_PROTO, 0L, false)
                        blacklistServer(fg)
                    }
                }
            }
            val realResponsiveCount = rankedQueue.count { it.userRttMs > 0L }
            // Smart Engine v3: Wave 1 uses non-Cloudflare Google CDN so Cloudflare-fronted WS+TLS/XHTTP
            // nodes never self-block on Cloudflare IPs; Wave 2 falls back to Cloudflare 32 KiB.
            val batchStages = listOf(
                Triple("Batch 1", STAGE3_GOOGLE_CDN_PAYLOAD_URL, ConnectStage.SPEED_TEST_WAVE_1),
                Triple("Batch 2", STAGE3_CF_PAYLOAD_URL, ConnectStage.SPEED_TEST_WAVE_2),
            )
            for ((idxStage, stageTriple) in batchStages.withIndex()) {
                val (stageName, payloadUrl, stageEnum) = stageTriple
                val remainingStageBudgetMs = remainingBudgetMs(scanStartedAtMs, monotonicNowMs(), SCAN_TOTAL_BUDGET_MS)
                if (remainingStageBudgetMs < MIN_WAVE_BUDGET_MS) {
                    Log.i(LOG_TAG, "selectBestServer scan budget reached before $stageName; skipping remaining waves")
                    break
                }
                val rawBatchSize = STAGE3_CANDIDATES
                val targetBatchSize = if (idxStage < batchStages.lastIndex) {
                    minOf(rawBatchSize, probeConcurrency(probeCores) * 2)
                } else {
                    rawBatchSize
                }
                val batch = run {
                    val base = rankedQueue.filter { it.guid !in attemptedGuids && !isBlacklisted(it.guid) }
                    val nonRejected = base.filter { !isScanRejectedNow(it.guid) }
                    val responsiveOnly = base.filter { (wave1UserRttByGuid[it.guid] ?: 0L) > 0L }
                    val paddedPool = if (responsiveOnly.size >= targetBatchSize) {
                        responsiveOnly
                    } else if (responsiveOnly.isNotEmpty()) {
                        val rSet = responsiveOnly.map { it.guid }.toHashSet()
                        responsiveOnly + nonRejected.filter { it.guid !in rSet }
                    } else if (nonRejected.size >= targetBatchSize) {
                        nonRejected
                    } else {
                        val nrSet = nonRejected.map { it.guid }.toHashSet()
                        nonRejected + base.filter { it.guid !in nrSet }
                    }
                    // If a node already passed RealPingSweep (real 204 over this ISP) but timed out on
                    // Batch 1's CDN (Cloudflare), always retry it on Batch 2's independent CDN (jsDelivr).
                    val responsiveRetry = if (idxStage > 0) {
                        wave1FailedPool
                            .filter { (wave1UserRttByGuid[it.guid] ?: 0L) > 0L && !isBlacklisted(it.guid) }
                            .take(2)
                    } else {
                        emptyList()
                    }
                    val retrySet = responsiveRetry.map { it.guid }.toHashSet()
                    val freshSlice = buildRealLatencyPrioritizedBatch(
                        paddedPool.filter { it.guid !in retrySet },
                        targetSize = (targetBatchSize - responsiveRetry.size).coerceAtLeast(1),
                    )
                    val combined = (responsiveRetry + freshSlice).distinctBy { it.guid }
                    if (combined.isNotEmpty()) {
                        combined
                    } else if (idxStage > 0 && wave1FailedPool.isNotEmpty()) {
                        wave1FailedPool.filter { !isBlacklisted(it.guid) }.take(targetBatchSize)
                    } else {
                        emptyList()
                    }
                }
                if (batch.isEmpty()) break
                batch.forEach { attemptedGuids.add(it.guid) }

                _connectStageFlow.value = stageEnum
                val isLastWave = idxStage == batchStages.lastIndex
                val waveRtts = batch.mapNotNull { it.userRttMs.takeIf { rtt -> rtt > 0L } }.sorted()
                val medianWaveRttMs = waveRtts.getOrNull(waveRtts.size / 2) ?: 0L
                val adaptiveStageTimeout = (STAGE3_TIMEOUT_MS + (medianWaveRttMs / 2L)).coerceIn(STAGE3_TIMEOUT_MS, STAGE3_TIMEOUT_MS + 1_000L)
                val stageTimeoutMs = remainingStageBudgetMs.coerceIn(2_500L, adaptiveStageTimeout)
                val batchOutcome = verifyCandidateBatchWithSustainedUpgrade(
                    appContext = appContext,
                    batch = batch,
                    scanNetwork = scanNetwork,
                    payloadUrl = payloadUrl,
                    timeoutMs = stageTimeoutMs,
                    stageLabel = stageName,
                    earlyTargetWinners = 3,
                    graceWindowMs = if (idxStage == 0) 1_000L else 800L,
                    blacklistOnFailure = false,
                    requireSustainedFinalists = 2,
                    pendingSeed = pendingFinalists,
                    deferSingleSlowWave = false,
                    deadlineElapsedAtMs = scanDeadlineElapsedAtMs,
                )
                if (scanNetwork.isNotEmpty() && evidenceNetwork(appContext) != scanNetwork) {
                    return@withLock null
                }
                registerWaveFailures(batchOutcome.failedGuids, batch)
                val verified = batchOutcome.waveWinners.filterNot { it.guid in batchOutcome.failedGuids }
                (verified + batchOutcome.sustainedFinalists).forEach { clearScanRejected(it.guid) }
                if (verified.isNotEmpty()) {
                    val existingBurst = burstFallbackPool.map { it.guid }.toSet()
                    burstFallbackPool.addAll(verified.filter { it.guid !in existingBurst })
                }
                if (batchOutcome.sustainedFinalists.isNotEmpty()) {
                    pendingFinalists.clear()
                    val existingGuids = reserveWinners.map { it.guid }.toSet()
                    reserveWinners.addAll(batchOutcome.sustainedFinalists.filter { it.guid !in existingGuids })
                    val ytWinners = reserveWinners.filter { it.youtubeOk }
                    val bestBps = (ytWinners.maxOfOrNull { it.wireBps } ?: reserveWinners.maxOfOrNull { it.wireBps } ?: 0L)
                    val highSpeedSatisfied =
                        (ytWinners.isNotEmpty() && bestBps >= MIN_SATISFICING_WIRE_BPS) ||
                            (bestBps >= FAST_ENOUGH_FINALIST_WIRE_BPS && reserveWinners.isNotEmpty())
                    if (highSpeedSatisfied) {
                        val finalSorted = sortReserveWinnersBySpeed(ytWinners.ifEmpty { reserveWinners })
                        _connectStageFlow.value = ConnectStage.LOCKING_TUNNEL
                        delay(100L)
                        returnedSelection = true
                        return@withLock commitVerifiedSelection(finalSorted, networkProfile, stageName)
                    }
                    Log.i(
                        LOG_TAG,
                        "$stageName yielded best=${bestBps / 1024L}KB/s (count=${reserveWinners.size}); scanning next wave for faster route"
                    )
                } else if (verified.isNotEmpty()) {
                    val existingPending = pendingFinalists.map { it.guid }.toSet()
                    val cleanVerified = verified.filter { it.guid !in batchOutcome.failedGuids }
                    pendingFinalists.addAll(cleanVerified.filter { it.guid !in existingPending })
                    if (isLastWave) {
                        val nativeYtReady = burstFallbackPool
                            .filter { it.youtubeOk && it.delayMs > 0L && !isBlacklisted(it.guid) }
                            .distinctBy { it.guid }
                            .sortedBy { it.delayMs }
                        if (nativeYtReady.isNotEmpty()) {
                            _connectStageFlow.value = ConnectStage.LOCKING_TUNNEL
                            delay(100L)
                            Log.i(
                                LOG_TAG,
                                "selectBestServer $stageName NativeYtEarly winner guid=${nativeYtReady.first().guid.take(8)} ytMs=${nativeYtReady.first().delayMs}ms"
                            )
                            returnedSelection = true
                            return@withLock commitVerifiedSelection(nativeYtReady, networkProfile, "${stageName}NativeYt")
                        }
                    }
                }
                if (idxStage < batchStages.lastIndex) {
                    val passSet = (reserveWinners + pendingFinalists).map { it.guid }.toSet()
                    wave1FailedPool.removeAll { it.guid in passSet || isBlacklisted(it.guid) }
                    val existingRetry = wave1FailedPool.map { it.guid }.toSet()
                    wave1FailedPool.addAll(
                        batch.filter { it.guid !in passSet && !isBlacklisted(it.guid) && it.guid !in existingRetry }
                    )
                }
            }
            if (pendingFinalists.isNotEmpty() && remainingBudgetMs(scanStartedAtMs, monotonicNowMs(), SCAN_TOTAL_BUDGET_MS) >= 6_000L) {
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
            } else if (pendingFinalists.isNotEmpty()) {
                Log.i(LOG_TAG, "selectBestServer scan budget reached before finalist shootout; deferring to gate rotation")
                pendingFinalists.clear()
            }

            if (reserveWinners.isEmpty() && (activeLock == "auto" || activeLock == ProtocolFamily.WARP_MASQUE.key)) {
                tryDirectAetherSelection("auto-post-batch")?.let { return@withLock it }
            }

            // Adaptive fragment=true payload retry: even if WS+TLS/XHTTP+TLS passed 204 RealPingSweep
            // with fragment=false, DPI can stall payload transfer after the TLS handshake. Retry a small
            // TLS slice with fragment=true before burning time on DeepSweep or falling back to GateFallback.
            val fragPayloadBefore = MmkvManager.decodeSettingsBool(AppConfig.PREF_FRAGMENT_ENABLED, false)
            val fragPayloadRemainingMs = remainingBudgetMs(scanStartedAtMs, monotonicNowMs(), SCAN_TOTAL_BUDGET_MS)
            val fragPayloadCandidates = rankedQueue
                .filter {
                    !isBlacklisted(it.guid) &&
                        (it.tier == TransportTier.WS_TLS || (it.tier == TransportTier.XHTTP && it.profile.security == AppConfig.TLS))
                }
                .sortedByDescending { if ((wave1UserRttByGuid[it.guid] ?: 0L) > 0L) 1 else 0 }
                .take(8)
            if (shouldRetryPayloadWithFragment(
                    currentFragmentEnabled = fragPayloadBefore,
                    hasVerifiedPayloadWinner = reserveWinners.isNotEmpty(),
                    tlsCandidatesAvailable = fragPayloadCandidates.isNotEmpty(),
                    remainingBudgetMs = fragPayloadRemainingMs,
                )
            ) {
                var fragPayloadWon = false
                try {
                    MmkvManager.encodeSettings(AppConfig.PREF_FRAGMENT_ENABLED, true)
                    val fragTimeoutMs = fragPayloadRemainingMs.coerceIn(3_500L, STAGE3_TIMEOUT_MS)
                    Log.i(
                        LOG_TAG,
                        "selectBestServer: 0 verified payload winners with fragment=false; retrying ${fragPayloadCandidates.size} WS/XHTTP+TLS nodes with fragment=true"
                    )
                    val fragOutcome = verifyCandidateBatchWithSustainedUpgrade(
                        appContext = appContext,
                        batch = fragPayloadCandidates,
                        scanNetwork = scanNetwork,
                        payloadUrl = STAGE3_CF_PAYLOAD_URL,
                        timeoutMs = fragTimeoutMs,
                        stageLabel = "FragPayloadRetry",
                        earlyTargetWinners = 2,
                        graceWindowMs = 900L,
                        blacklistOnFailure = false,
                        requireSustainedFinalists = 1,
                        deadlineElapsedAtMs = scanDeadlineElapsedAtMs,
                    )
                    if (scanNetwork.isNotEmpty() && evidenceNetwork(appContext) != scanNetwork) {
                        return@withLock null
                    }
                    val fragBurst = fragOutcome.waveWinners.filterNot { it.guid in fragOutcome.failedGuids }
                    val fragSustained = fragOutcome.sustainedFinalists.distinctBy { it.guid }
                    if (fragSustained.isNotEmpty() || fragBurst.isNotEmpty()) {
                        fragPayloadWon = true
                        (fragBurst + fragSustained).forEach { clearScanRejected(it.guid) }
                        if (fragBurst.isNotEmpty()) {
                            val existingBurst = burstFallbackPool.map { it.guid }.toSet()
                            burstFallbackPool.addAll(fragBurst.filter { it.guid !in existingBurst })
                        }
                        if (fragSustained.isNotEmpty()) {
                            val existingGuids = reserveWinners.map { it.guid }.toSet()
                            reserveWinners.addAll(fragSustained.filter { it.guid !in existingGuids })
                        }
                        saveLearnedFragmentForNetwork(scanNetwork, true)
                        Log.i(
                            LOG_TAG,
                            "selectBestServer: adaptive fragment=true payload retry WON (sustained=${fragSustained.size}, burst=${fragBurst.size}); saved learned fragment=true for $scanNetwork"
                        )
                    } else {
                        Log.i(LOG_TAG, "selectBestServer: adaptive fragment=true payload retry returned 0 winners; restoring fragment=false")
                    }
                } finally {
                    if (!fragPayloadWon) {
                        MmkvManager.encodeSettings(AppConfig.PREF_FRAGMENT_ENABLED, fragPayloadBefore)
                    }
                }
            }

            // Focused Deep Sweep Wave only if Waves 1-3 found zero sustained finalists
            val deepRemainingMs = remainingBudgetMs(scanStartedAtMs, monotonicNowMs(), SCAN_TOTAL_BUDGET_MS)
            val deepBatch = if (reserveWinners.isEmpty() && deepRemainingMs >= MIN_WAVE_BUDGET_MS) {
                val deepBase = rankedQueue.filter { it.guid !in attemptedGuids && !isBlacklisted(it.guid) }
                val deepNonRejected = deepBase.filter { !isScanRejectedNow(it.guid) }
                buildRealLatencyPrioritizedBatch(
                    deepNonRejected.ifEmpty { deepBase },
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
                    blacklistOnFailure = false,
                    requireSustainedFinalists = 4,
                    deadlineElapsedAtMs = scanDeadlineElapsedAtMs,
                )
                if (scanNetwork.isNotEmpty() && evidenceNetwork(appContext) != scanNetwork) {
                    return@withLock null
                }
                registerWaveFailures(deepOutcome.failedGuids, deepBatch)
                val deepBurst = deepOutcome.waveWinners.filterNot { it.guid in deepOutcome.failedGuids }
                (deepBurst + deepOutcome.sustainedFinalists).forEach { clearScanRejected(it.guid) }
                if (deepBurst.isNotEmpty()) {
                    val existingBurst = burstFallbackPool.map { it.guid }.toSet()
                    burstFallbackPool.addAll(deepBurst.filter { it.guid !in existingBurst })
                }
                // Prefer only nodes that passed the sustained payload benchmark; burst-only
                // waveWinners are kept solely as a last-resort fallback after every other stage.
                val deepConfirmed = deepOutcome.sustainedFinalists.distinctBy { it.guid }
                if (deepConfirmed.isNotEmpty()) {
                    val existingGuids = reserveWinners.map { it.guid }.toSet()
                    reserveWinners.addAll(deepConfirmed.filter { it.guid !in existingGuids })
                }
            }

            if (reserveWinners.isNotEmpty()) {
                val finalSorted = sortReserveWinnersBySpeed(reserveWinners)
                _connectStageFlow.value = ConnectStage.LOCKING_TUNNEL
                delay(180L)
                returnedSelection = true
                return@withLock commitVerifiedSelection(finalSorted, networkProfile, "MultiWaveBest")
            }

            // Cloud Recovery: Refresh subscription if not already forced at scan start, then probe untested diverse pool
            val cloudRemainingMs = remainingBudgetMs(scanStartedAtMs, monotonicNowMs(), SCAN_TOTAL_BUDGET_MS)
            if (cloudRemainingMs >= MIN_WAVE_BUDGET_MS) {
                Log.w(LOG_TAG, "Top waves failed; probing remaining untested cloud recovery pool")
                _connectStageFlow.value = ConnectStage.CLOUD_RECOVERY
                if (!forceFeed) {
                    runCatching {
                        withTimeoutOrNull(1_500L) { refreshSubscriptionSilently(appContext, force = true) }
                    }
                }
                val freshGuidsBase = loadCandidateGuids().filter { candGuid ->
                    candGuid !in excludeGuids &&
                        !isBlacklisted(candGuid) &&
                        candGuid !in attemptedGuids &&
                        (activeLock == "auto" ||
                            runCatching { MmkvManager.decodeServerConfig(candGuid) }.getOrNull()
                                ?.let { classifyProtocolFamily(it).key == activeLock } == true)
                }
                val freshGuids = freshGuidsBase.filter { !isScanRejectedNow(it) }.ifEmpty { freshGuidsBase }
                if (freshGuids.isNotEmpty()) {
                    val freshRanked = rankTcpReachableCandidates(
                        appContext = appContext,
                        guids = freshGuids,
                        networkProfile = networkProfile,
                        scanNetwork = scanNetwork,
                        nowMs = System.currentTimeMillis(),
                    )
                    val freshBudgetMs = remainingBudgetMs(scanStartedAtMs, monotonicNowMs(), SCAN_TOTAL_BUDGET_MS)
                    val freshBatch = buildStratifiedCandidateBatch(
                        freshRanked,
                        targetSize = STAGE3_CANDIDATES,
                    )
                    freshBatch.forEach { attemptedGuids.add(it.guid) }
                    val freshTimeoutMs = freshBudgetMs.coerceIn(2_500L, STAGE3_TIMEOUT_MS)
                    val freshWinners = verifyCandidateBatch(
                        appContext = appContext,
                        batch = freshBatch,
                        scanNetwork = scanNetwork,
                        payloadUrl = STAGE3_FALLBACK_PAYLOAD_URL,
                        timeoutMs = freshTimeoutMs,
                        stageLabel = "CloudRecovery",
                        earlyTargetWinners = 2,
                        graceWindowMs = 900L,
                        blacklistOnFailure = false,
                    )
                    if (scanNetwork.isNotEmpty() && evidenceNetwork(appContext) != scanNetwork) {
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
                            returnedSelection = true
                            return@withLock commitVerifiedSelection(confirmed, networkProfile, "CloudRecovery")
                        }
                    }
                }
            } else {
                Log.i(LOG_TAG, "selectBestServer scan budget reached before CloudRecovery; skipping")
            }

            // Final Connectivity-First Rescue Wave (HTTPS 204): catches heavily throttled ISPs where
            // downloading 32 KiB payloads times out inside probe while real HTTPS tunnels work cleanly.
            val rescueRemainingMs = remainingBudgetMs(scanStartedAtMs, monotonicNowMs(), SCAN_TOTAL_BUDGET_MS)
            if (rescueRemainingMs >= MIN_WAVE_BUDGET_MS) {
                val rescueBlacklist = activeBlacklistedSet()
                val rescueBase = (
                    rankedQueue.filter { it.guid !in attemptedGuids && it.guid !in rescueBlacklist } +
                        rankedQueue.filter { it.guid !in rescueBlacklist }
                    ).distinctBy { it.guid }
                val rescuePool = rescueBase.filter { !isScanRejectedNow(it.guid) }.ifEmpty { rescueBase }
                val rescueBatch = buildStratifiedCandidateBatch(
                    rescuePool,
                    targetSize = STAGE3_RESCUE_CANDIDATES,
                )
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
                        blacklistOnFailure = false,
                        isPayload = false,
                    )
                    if (scanNetwork.isNotEmpty() && evidenceNetwork(appContext) != scanNetwork) {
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
                            returnedSelection = true
                            return@withLock commitVerifiedSelection(confirmed, networkProfile, "Rescue204")
                        }
                    }
                }
            } else {
                Log.i(LOG_TAG, "selectBestServer scan budget reached before Rescue204; skipping")
            }

            // Last-resort fallback: a heavily throttled/filtered ISP may stall every sustained
            // benchmark even though some nodes still pass the 32 KiB live probe and the strict
            // SmartWatchdog. Prefer sustained winners above, but never leave the user with no
            // route while a burst-verified candidate exists (SmartWatchdog still verifies
            // 204 + payload + speed and rotates immediately on mid-stream cut).
            if (burstFallbackPool.isNotEmpty()) {
                val endBlacklist = activeBlacklistedSet()
                val fallback = sortReserveWinnersBySpeed(
                    burstFallbackPool
                        .filter { it.guid !in endBlacklist && it.wireBps >= 64_000L }
                        .distinctBy { it.guid }
                )
                if (fallback.isNotEmpty()) {
                    _connectStageFlow.value = ConnectStage.LOCKING_TUNNEL
                    delay(180L)
                    Log.w(
                        LOG_TAG,
                        "selectBestServer BurstFallback winner guid=${fallback.first().guid.take(8)} wire=${fallback.first().wireBps / 1024L}KB/s"
                    )
                    returnedSelection = true
                    return@withLock commitVerifiedSelection(fallback, networkProfile, "BurstFallback")
                }
            }

            // Prefer any node verified by native Go HTTP/2 against YouTube 204 over unverified GateFallback.
            val endBlacklistForYt = activeBlacklistedSet()
            val directNativeYt = burstFallbackPool
                .filter { it.guid !in endBlacklistForYt && it.youtubeOk && it.delayMs > 0L }
                .distinctBy { it.guid }
                .sortedBy { it.delayMs }
            if (directNativeYt.isNotEmpty()) {
                _connectStageFlow.value = ConnectStage.LOCKING_TUNNEL
                delay(120L)
                Log.i(
                    LOG_TAG,
                    "selectBestServer NativeYtDirect winner guid=${directNativeYt.first().guid.take(8)} ytMs=${directNativeYt.first().delayMs}ms"
                )
                returnedSelection = true
                return@withLock commitVerifiedSelection(directNativeYt, networkProfile, "NativeYtDirect")
            }

            // Live-verified last-resort fallback before touching any unverified GateFallback node.
            val fbGuid = if (activeLock == "auto" || activeLock == ProtocolFamily.VLESS_REALITY.key) {
                ensureLastResortFallbackGuid()
            } else {
                null
            }
            if (fbGuid != null && fbGuid !in excludeGuids) {
                val fbBatch = buildCandidatePotentials(
                    appContext = appContext,
                    guids = listOf(fbGuid),
                    networkProfile = networkProfile,
                    scanNetwork = scanNetwork,
                    nowMs = System.currentTimeMillis(),
                    skipFragile = false,
                )
                if (fbBatch.isNotEmpty()) {
                    val fbVerified = runCatching {
                        verifyCandidateBatch(
                            appContext = appContext,
                            batch = fbBatch,
                            scanNetwork = scanNetwork,
                            payloadUrl = STAGE3_CF_PAYLOAD_URL,
                            timeoutMs = 5_000L,
                            stageLabel = "LastResortFallback",
                            earlyTargetWinners = 1,
                            graceWindowMs = 500L,
                            blacklistOnFailure = false,
                        )
                    }.getOrNull().orEmpty()
                    if (fbVerified.isNotEmpty()) {
                        _connectStageFlow.value = ConnectStage.LOCKING_TUNNEL
                        delay(100L)
                        Log.w(
                            LOG_TAG,
                            "selectBestServer LastResortFallback VERIFIED winner wire=${fbVerified.first().wireBps / 1024L}KB/s ping=${fbVerified.first().delayMs}ms"
                        )
                        returnedSelection = true
                        return@withLock commitVerifiedSelection(fbVerified, networkProfile, "LastResortFallback")
                    }
                    Log.w(LOG_TAG, "selectBestServer LastResortFallback failed live verification on $scanNetwork")
                }
            }

            // Smart Auto-Survival: when opt-in Emergency Mode is enabled and all primary nodes +
            // LastResortFallback failed, guarantee live verification of SOS ByeDPI before GateFallback
            // so ByeDPI is never starved out by top-N Stage-1 candidate limits.
            if (emergencyModeOn && activeByeDpiGuid != null && activeByeDpiGuid !in excludeGuids &&
                (activeLock == "auto" || activeLock == PROTOCOL_LOCK_SOS_BYEDPI)
            ) {
                val sosBatch = buildCandidatePotentials(
                    appContext = appContext,
                    guids = listOf(activeByeDpiGuid),
                    networkProfile = networkProfile,
                    scanNetwork = scanNetwork,
                    nowMs = System.currentTimeMillis(),
                    skipFragile = false,
                )
                if (sosBatch.isNotEmpty()) {
                    val sosVerified = runCatching {
                        verifyCandidateBatch(
                            appContext = appContext,
                            batch = sosBatch,
                            scanNetwork = scanNetwork,
                            payloadUrl = STAGE3_CF_PAYLOAD_URL,
                            timeoutMs = 5_000L,
                            stageLabel = "EmergencyByeDpiFallback",
                            earlyTargetWinners = 1,
                            graceWindowMs = 500L,
                            blacklistOnFailure = false,
                        )
                    }.getOrNull().orEmpty()
                    if (sosVerified.isNotEmpty()) {
                        _connectStageFlow.value = ConnectStage.LOCKING_TUNNEL
                        delay(100L)
                        Log.w(
                            LOG_TAG,
                            "selectBestServer EmergencyByeDpiFallback VERIFIED winner wire=${sosVerified.first().wireBps / 1024L}KB/s ping=${sosVerified.first().delayMs}ms"
                        )
                        returnedSelection = true
                        return@withLock commitVerifiedSelection(sosVerified, networkProfile, "EmergencyByeDpiFallback")
                    }
                }
            }

            // Final gate-delegated fallback: only allow nodes that actually returned a real
            // HTTPS-204 RTT during THIS scan so we never falsely report Connected on a dead node.
            val endBlacklistForGate = activeBlacklistedSet()
            val failedThisScan = scanFailureCounts.keys
            val gateBase = rankedQueue.map { it.guid }
                .filter { it !in excludeGuids && it !in endBlacklistForGate }
            val gateResponsiveNow = gateBase
                .filter { (wave1UserRttByGuid[it] ?: 0L) > 0L && it !in failedThisScan }
                .sortedBy { wave1UserRttByGuid[it] ?: Long.MAX_VALUE }
                .take(12)
            val rankedByGuid = rankedQueue.associateBy { it.guid }
            val gateFallback = gateResponsiveNow.mapNotNull { guid ->
                val p = rankedByGuid[guid] ?: return@mapNotNull null
                VerifiedCandidate(
                    guid = p.guid,
                    profile = p.profile,
                    delayMs = p.userRttMs,
                    prebenchKbps = p.prebenchKbps,
                    tier = p.tier,
                    finalScore = p.potentialScore,
                    wireBps = 0L,
                    youtubeOk = false,
                )
            }
            if (gateFallback.isNotEmpty()) {
                _connectStageFlow.value = ConnectStage.LOCKING_TUNNEL
                delay(120L)
                Log.w(
                    LOG_TAG,
                    "selectBestServer GateFallback winner guid=${gateFallback.first().guid.take(8)} " +
                        "prebench=${gateFallback.first().prebenchKbps}KB/s pool=${gateFallback.size} " +
                        "(SmartWatchdog will verify+rotate)"
                )
                returnedSelection = true
                return@withLock commitVerifiedSelection(gateFallback, networkProfile, "GateFallback")
            }

            // Never fall back to unverified or dead servers. Only V2Ray/Xray-supported
            // protocols (VLESS, VMess, Trojan, Shadowsocks, Hysteria2/Hysteria) are allowed
            // in the pool; WireGuard/WARP, AmneziaWG, MASQUE, and Outline are excluded.
            Log.w(LOG_TAG, "selectBestServer: all candidates failed live verification")
            return@withLock null
            } finally {
                finalizeProtocolHealthScan()
                if (!CoreServiceManager.isRunning()) {
                    HotaruAetherManager.stop()
                }
                if (!returnedSelection) {
                    _connectStageFlow.value = ConnectStage.IDLE
                }
            }
        }
    }

    private fun buildCandidatePotentials(
        appContext: Context,
        guids: List<String>,
        networkProfile: ClientNetworkProfile,
        scanNetwork: String,
        nowMs: Long,
        skipFragile: Boolean = true,
    ): List<CandidatePotential> {
        val tierStats = if (scanNetwork.isEmpty()) {
            emptyMap()
        } else {
            TransportTier.entries.associateWith { tierStat(scanNetwork, it) }
        }
        return guids.mapNotNull { guid ->
            val profile = MmkvManager.decodeServerConfig(guid) ?: return@mapNotNull null
            if (!isHotaruSelectableProfile(profile)) return@mapNotNull null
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
            val ev = evidence(appContext, guid, cachedNetwork = scanNetwork, cachedProfile = profile)
            val recentNetBps = HotaruHealthPolicy.throughputQuality(ev?.let { sampleHistory(it, nowMs) }, nowMs).conservativeBytesPerSecond
            val recentNetLatencyMs = ev?.latencyMs?.takeIf { HotaruHealthPolicy.isFresh(ev.latencyMeasuredAt, nowMs) } ?: 0L
            val adaptiveTierBonus = computeAdaptiveTierBonus(tierStats[tier], nowMs)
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
    }

    private data class RealPingSample(
        val candidate: CandidatePotential,
        val rttMs: Long,
        val wallElapsedMs: Long = rttMs,
    )

    internal fun computeRealPingRankKey(rttMs: Long, wallElapsedMs: Long): Long {
        val safeRtt = rttMs.coerceAtLeast(1L)
        val safeWall = wallElapsedMs.coerceAtLeast(safeRtt)
        // Prefer nodes that return their ping quickly in real wall-clock time (low handshake/retry stall).
        return safeWall + (safeRtt / 2L)
    }

    /**
     * Measures REAL tunnel latency (plain HTTP 204 through each config's own SOCKS inbound)
     * across the whole candidate pool in parallel batches. On networks where TCP handshakes are
     * answered by a DPI/SYN proxy (so every node looks "reachable"), this is the only honest
     * way to discover which concrete v2ray configs actually work and which has the lowest ping
     * on this SIM / Wi-Fi / ISP. Returns null only when no batch core could be started at all.
     */
    private suspend fun probeRealLatencyChunk(
        appContext: Context,
        chunk: List<CandidatePotential>,
        dummyHandler: libv2ray.CoreCallbackHandler,
        realPingSem: Semaphore,
        scanNetwork: String,
        responsive: MutableList<RealPingSample>,
        testedGuids: MutableSet<String>,
        depth: Int = 0,
    ): Boolean {
        if (chunk.isEmpty()) return false
        val (singboxCands, xrayCands) = chunk.partition { EConfigType.usesSingbox(it.profile.configType) }
        var anyStarted = false

        if (xrayCands.isNotEmpty()) {
            val spec = buildMultiOutboundBatchSpec(appContext, xrayCands)
            val ctrl = if (spec != null) runCatching { CoreNativeManager.newCoreController(dummyHandler) }.getOrNull() else null
            val started = if (spec != null && ctrl != null) {
                runCatching {
                    ctrl.startLoop(spec.configJson, 0)
                    ctrl.isRunning
                }.getOrDefault(false)
            } else false
            if (!started) {
                runCatching { ctrl?.stopLoop() }
                if (xrayCands.size >= 4 && depth < 3) {
                    val mid = xrayCands.size / 2
                    val leftOk = probeRealLatencyChunk(
                        appContext, xrayCands.subList(0, mid), dummyHandler, realPingSem, scanNetwork, responsive, testedGuids, depth + 1,
                    )
                    val rightOk = probeRealLatencyChunk(
                        appContext, xrayCands.subList(mid, xrayCands.size), dummyHandler, realPingSem, scanNetwork, responsive, testedGuids, depth + 1,
                    )
                    anyStarted = leftOk || rightOk
                }
            } else if (spec != null && ctrl != null) {
                anyStarted = true
                testedGuids.addAll(spec.portsByGuid.keys)
                try {
                    val targetResponsive = xrayCands.size
                    class RealPingOutcome(val sample: RealPingSample?)
                    val sampleChan = Channel<RealPingOutcome>(xrayCands.size)
                    val chunkSup = SupervisorJob(currentCoroutineContext()[kotlinx.coroutines.Job])
                    val chunkScope = CoroutineScope(Dispatchers.IO + chunkSup)
                    var launchedCount = 0
                    val chunkStartedAtMs = android.os.SystemClock.elapsedRealtime()
                    val chunkDeadlineMs = chunkStartedAtMs + REAL_PING_TIMEOUT_MS + 1_200L
                    for (cand in xrayCands) {
                        val port = spec.portsByGuid[cand.guid] ?: continue
                        launchedCount++
                        chunkScope.launch {
                            realPingSem.withPermit {
                                val t0 = android.os.SystemClock.elapsedRealtime()
                                val res = HotaruTunnelProbe.fastPing204(port, timeoutMs = REAL_PING_TIMEOUT_MS.coerceAtLeast(1_500L))
                                val nowMs = android.os.SystemClock.elapsedRealtime()
                                val rtt = res.elapsedMs.takeIf { it > 0L } ?: (nowMs - t0).coerceAtLeast(1L)
                                val wallMs = (nowMs - chunkStartedAtMs).coerceAtLeast(rtt)
                                sampleChan.trySend(
                                    RealPingOutcome(
                                        if (res.code == 204) RealPingSample(cand.copy(userRttMs = rtt), rtt, wallMs) else null
                                    )
                                )
                            }
                        }
                    }
                    val samples = ArrayList<RealPingSample>(targetResponsive)
                    try {
                        var rem = launchedCount
                        while (rem > 0) {
                            val waitMs = (chunkDeadlineMs - android.os.SystemClock.elapsedRealtime()).coerceAtLeast(0L)
                            if (waitMs <= 0L) break
                            val outcome = withTimeoutOrNull(waitMs) { sampleChan.receive() } ?: break
                            rem--
                            val sample = outcome.sample
                            if (sample != null) {
                                samples.add(sample)
                            }
                        }
                    } finally {
                        chunkSup.cancel()
                        sampleChan.close()
                    }
                    for (sample in samples) {
                        clearScanRejected(sample.candidate.guid)
                        recordLatency(appContext, sample.candidate.guid, sample.rttMs, scanNetwork)
                        MmkvManager.encodeServerTestDelayMillis(sample.candidate.guid, sample.rttMs)
                        responsive.add(sample)
                    }
                } finally {
                    runCatching { ctrl.stopLoop() }
                }
            }
        }

        if (singboxCands.isNotEmpty() && HotaruSingboxManager.isAvailable(appContext)) {
            anyStarted = true
            val sbSem = Semaphore(2)
            val sbStartedAtMs = android.os.SystemClock.elapsedRealtime()
            val sbSamples = coroutineScope {
                singboxCands.map { cand ->
                    async(Dispatchers.IO) {
                        sbSem.withPermit {
                            testedGuids.add(cand.guid)
                            val t0 = android.os.SystemClock.elapsedRealtime()
                            val res = HotaruSingboxManager.probeConnectivity(
                                context = appContext,
                                profile = cand.profile,
                                urlString = "https://www.gstatic.com/generate_204",
                                timeoutMs = REAL_PING_TIMEOUT_MS.coerceAtLeast(4_000L),
                            )
                            val nowMs = android.os.SystemClock.elapsedRealtime()
                            val rtt = res?.elapsedMs?.takeIf { it > 0L } ?: (nowMs - t0).coerceAtLeast(1L)
                            val wallMs = (nowMs - sbStartedAtMs).coerceAtLeast(rtt)
                            if (res != null && res.code == 204) {
                                RealPingSample(cand.copy(userRttMs = rtt), rtt, wallMs)
                            } else {
                                recordProtocolProbe(cand.profile, ok = false, speedBps = 0L, delayMs = 0L, youtubeOk = false)
                                null
                            }
                        }
                    }
                }.awaitAll().filterNotNull()
            }
            for (sample in sbSamples) {
                clearScanRejected(sample.candidate.guid)
                recordLatency(appContext, sample.candidate.guid, sample.rttMs, scanNetwork)
                MmkvManager.encodeServerTestDelayMillis(sample.candidate.guid, sample.rttMs)
                responsive.add(sample)
            }
        }
        return anyStarted
    }

    private suspend fun rankCandidatesByRealLatency(
        appContext: Context,
        candidates: List<CandidatePotential>,
        scanNetwork: String,
        scanStartedAtMs: Long,
        totalBudgetMs: Long = SCAN_TOTAL_BUDGET_MS,
        reserveMs: Long = SPEED_STAGE_RESERVE_MS + REAL_PING_BATCH_RESERVE_MS,
    ): List<CandidatePotential>? {
        if (candidates.isEmpty()) return emptyList()
        if (CoreServiceManager.isRunning() && MmkvManager.decodeSettingsBool(AppConfig.PREF_ROOT_MODE_ENABLE, false)) {
            return null
        }
        val responsive = ArrayList<RealPingSample>(candidates.size)
        val testedGuids = HashSet<String>(candidates.size)
        var startedAnyBatch = false
        val realPingSem = Semaphore(REAL_PING_BATCH_SIZE)
        val dummyHandler = object : libv2ray.CoreCallbackHandler {
            override fun startup(): Long = 0L
            override fun shutdown(): Long = 0L
            override fun onEmitStatus(p0: Long, p1: String?): Long = 0L
        }
        val sweepStartedAtMs = monotonicNowMs()
        val sweepMaxTarget = minOf(candidates.size, REAL_PING_BATCH_SIZE * 2)
        val stratifiedCandidates = buildStratifiedCandidateBatch(candidates, targetSize = sweepMaxTarget)
        for (chunk in stratifiedCandidates.chunked(REAL_PING_BATCH_SIZE)) {
            currentCoroutineContext().ensureActive()
            val remainingMs = remainingBudgetMs(scanStartedAtMs, monotonicNowMs(), totalBudgetMs)
            if (remainingMs < reserveMs) break
            if (responsive.size >= 8) break
            if (startedAnyBatch && monotonicNowMs() - sweepStartedAtMs >= 9_500L) break
            if (probeRealLatencyChunk(appContext, chunk, dummyHandler, realPingSem, scanNetwork, responsive, testedGuids)) {
                startedAnyBatch = true
            }
        }
        if (!startedAnyBatch) return null
        val responsiveBeforeRetry = responsive.map { it.candidate.tier }
        val fragBefore = MmkvManager.decodeSettingsBool(AppConfig.PREF_FRAGMENT_ENABLED, false)
        val remainingBeforeFragRetry = remainingBudgetMs(scanStartedAtMs, monotonicNowMs(), totalBudgetMs)
        val responsiveGuidsBeforeRetry = responsive.map { it.candidate.guid }.toHashSet()
        val tlsRetrySlice = stratifiedCandidates
            .filter {
                (it.tier == TransportTier.WS_TLS || (it.tier == TransportTier.XHTTP && it.profile.security == AppConfig.TLS)) &&
                    it.guid !in responsiveGuidsBeforeRetry
            }
            .take(8)
        if (shouldRetryRealPingWithFragment(
                currentFragmentEnabled = fragBefore,
                responsiveTiers = responsiveBeforeRetry,
                tlsCandidatesAvailable = tlsRetrySlice.isNotEmpty(),
                remainingBudgetMs = remainingBeforeFragRetry,
                reserveMs = reserveMs,
            )
        ) {
            val fragResponsive = ArrayList<RealPingSample>(tlsRetrySlice.size)
            val fragTestedGuids = HashSet<String>(tlsRetrySlice.size)
            var fragWon = false
            try {
                MmkvManager.encodeSettings(AppConfig.PREF_FRAGMENT_ENABLED, true)
                Log.i(LOG_TAG, "RealPingSweep: 0 TLS winners with fragment=false; retrying ${tlsRetrySlice.size} WS/XHTTP+TLS nodes with fragment=true")
                if (probeRealLatencyChunk(appContext, tlsRetrySlice, dummyHandler, realPingSem, scanNetwork, fragResponsive, fragTestedGuids) &&
                    fragResponsive.isNotEmpty()
                ) {
                    fragWon = true
                    val existingGuids = responsive.map { it.candidate.guid }.toHashSet()
                    fragResponsive.forEach { sample ->
                        if (existingGuids.add(sample.candidate.guid)) {
                            responsive.add(sample)
                        }
                    }
                    testedGuids.addAll(fragTestedGuids)
                    saveLearnedFragmentForNetwork(scanNetwork, true)
                    Log.i(LOG_TAG, "RealPingSweep: adaptive fragment=true retry WON (${fragResponsive.size}/${tlsRetrySlice.size} TLS responsive); saved learned fragment=true for $scanNetwork")
                } else {
                    saveLearnedFragmentForNetwork(scanNetwork, false)
                    Log.i(LOG_TAG, "RealPingSweep: adaptive fragment=true retry returned 0 TLS winners; restoring fragment=false")
                }
            } finally {
                if (!fragWon) {
                    MmkvManager.encodeSettings(AppConfig.PREF_FRAGMENT_ENABLED, fragBefore)
                }
            }
        } else if (!fragBefore && responsiveBeforeRetry.any { it == TransportTier.WS_TLS || it == TransportTier.XHTTP }) {
            saveLearnedFragmentForNetwork(scanNetwork, false)
        }

        val responsiveSorted = responsive.sortedWith(
            compareBy<RealPingSample> { computeRealPingRankKey(it.rttMs, it.wallElapsedMs) }
                .thenBy { it.rttMs }
                .thenByDescending { it.candidate.potentialScore }
        )
        val responsiveGuids = responsiveSorted.map { it.candidate.guid }.toHashSet()
        // Configs that were actually probed and gave no real tunnel response are marked
        // session-rejected so gate rotation, prewarm and later failover waves spend their
        // time on responsive configs instead of re-testing dead ones.
        markScanRejectedBatch(testedGuids.filter { it !in responsiveGuids })
        val responsiveCandidates = responsiveSorted.map { it.candidate }
        // Interleave responsive candidates across protocols/tiers so GateFallback and SmartWatchdog
        // never burn all 6 attempts on one DPI-throttled transport when WS+TLS/XHTTP/HY2 also passed.
        val stratifiedResponsive = if (responsiveCandidates.size > 2) {
            buildStratifiedCandidateBatch(responsiveCandidates, targetSize = responsiveCandidates.size)
        } else {
            responsiveCandidates
        }
        val rest = stratifiedCandidates.filter { it.guid !in responsiveGuids }
        Log.i(
            LOG_TAG,
            "RealPingSweep: responsive=${responsiveSorted.size}/${stratifiedCandidates.size} fastest=" +
                responsiveSorted.take(24).joinToString {
                    "${it.candidate.guid.take(8)}(${it.rttMs}ms/wall=${it.wallElapsedMs}ms/${it.candidate.tier.name.take(4)})"
                }
        )
        return stratifiedResponsive + rest
    }

    /** Puts configs that answered the real-latency sweep first (stratified across transports when abundant), then fills the rest. */
    internal fun buildRealLatencyPrioritizedBatch(
        queue: List<CandidatePotential>,
        targetSize: Int,
    ): List<CandidatePotential> {
        if (targetSize <= 0 || queue.isEmpty()) return emptyList()
        val allResponsive = queue.filter { it.userRttMs > 0L }.sortedBy { it.userRttMs }
        val responsive = if (allResponsive.size > targetSize) {
            buildStratifiedCandidateBatch(allResponsive, targetSize)
        } else {
            allResponsive
        }
        if (responsive.size >= targetSize) return responsive.take(targetSize)
        val chosen = responsive.map { it.guid }.toHashSet()
        val stratifiedFill = buildStratifiedCandidateBatch(
            queue.filter { it.guid !in chosen },
            targetSize = targetSize - responsive.size,
        )
        return responsive + stratifiedFill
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

    private data class AliveCacheEntry(val alive: Boolean, val atMs: Long)
    private val aliveCacheLock = Any()

    private fun loadAliveCache(networkKey: String, nowMs: Long): Map<String, AliveCacheEntry>? {
        if (networkKey.isEmpty()) return null
        synchronized(aliveCacheLock) {
            return runCatching {
                val raw = MmkvManager.decodeSettingsString(ALIVE_CACHE_KEY) ?: return null
                val root = JsonUtil.parseString(raw) ?: return null
                val netObj = root.getAsJsonObject(networkKey) ?: return null
                val updatedAt = netObj.get("updatedAtMs")?.asLong ?: 0L
                if (updatedAt <= 0L || nowMs - updatedAt > ALIVE_CACHE_TTL_MS || nowMs < updatedAt) return null
                val nodesObj = netObj.getAsJsonObject("nodes") ?: return null
                val out = HashMap<String, AliveCacheEntry>(nodesObj.size())
                for ((k, v) in nodesObj.entrySet()) {
                    val o = v.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                    out[k] = AliveCacheEntry(
                        alive = o.get("alive")?.asBoolean ?: false,
                        atMs = o.get("atMs")?.asLong ?: 0L,
                    )
                }
                if (out.isEmpty()) null else out
            }.getOrNull()
        }
    }

    private fun saveAliveCache(
        networkKey: String,
        previous: Map<String, AliveCacheEntry>,
        tested: Map<String, Boolean>,
        nowMs: Long,
    ) {
        if (networkKey.isEmpty() || tested.isEmpty()) return
        synchronized(aliveCacheLock) {
            runCatching {
                val root = MmkvManager.decodeSettingsString(ALIVE_CACHE_KEY)
                    ?.let { JsonUtil.parseString(it) }
                    ?: com.google.gson.JsonObject()
                if (root.size() >= 8 && !root.has(networkKey)) {
                    val oldestKey = root.entrySet()
                        .minByOrNull { it.value.takeIf { v -> v.isJsonObject }?.asJsonObject?.get("updatedAtMs")?.asLong ?: 0L }
                        ?.key
                    if (oldestKey != null) root.remove(oldestKey)
                }
                val merged = HashMap<String, AliveCacheEntry>(previous)
                for ((g, ok) in tested) merged[g] = AliveCacheEntry(ok, nowMs)
                val netObj = com.google.gson.JsonObject()
                netObj.addProperty("updatedAtMs", nowMs)
                val nodesObj = com.google.gson.JsonObject()
                for ((g, e) in merged) {
                    nodesObj.add(g, com.google.gson.JsonObject().apply {
                        addProperty("alive", e.alive)
                        addProperty("atMs", e.atMs)
                    })
                }
                netObj.add("nodes", nodesObj)
                root.add(networkKey, netObj)
                MmkvManager.encodeSettings(ALIVE_CACHE_KEY, JsonUtil.toJson(root))
            }
        }
    }

    private data class LatencyFirstProbeResult(
        val vc: VerifiedCandidate,
        val bytes: Int,
        val elapsedMs: Long,
        val mode: String,
    )

    /**
     * Latency-first selector, modelled on v2rayNG's "Test real delays":
     *  1. Real-delay sweep across the candidate pool in one multi-outbound core. A per-network
     *     alive cache skips nodes that recently failed, keeping warm sweeps fast (~3s for ~40 nodes).
     *  2. Take the [LATENCY_FIRST_SHORTLIST] (10) lowest-latency healthy nodes.
     *  3. Race two throughput probes per shortlisted node IN PARALLEL:
     *       - "warm": one large keep-alive-style download (256 KiB, duration-capped) which
     *         accurately measures healthy high-RTT links without per-chunk handshake overhead;
     *       - "segmented": four parallel streams of 24 KiB range chunks, which measures the
     *         real aggregate speed on networks that cut every single flow after ~30-50 KiB.
     *     Whichever finishes healthy first (warm) or validates (segmented) is used.
     *  4. Connect to the FASTEST verified node, lowest real latency as tie-breaker.
     *  5. Remaining lower-latency nodes stay in the gate order as the next failover choices.
     * Returns null when nothing sustains so the caller can fall back to the legacy selector.
     */
    private val batchDnsCache = ConcurrentHashMap<String, Pair<List<String>, Long>>()
    private const val BATCH_DNS_CACHE_TTL_MS = 5 * 60_000L
    private const val BATCH_DNS_DEADLINE_MS = 1_200L
    private val batchDnsExecutor by lazy {
        Executors.newFixedThreadPool(16) { runnable ->
            Thread(runnable, "hotaru-batch-dns").apply { isDaemon = true }
        }
    }

    internal fun shouldRetryRealPingWithFragment(
        currentFragmentEnabled: Boolean,
        responsiveTiers: Collection<TransportTier>,
        tlsCandidatesAvailable: Boolean,
        remainingBudgetMs: Long,
        reserveMs: Long,
    ): Boolean {
        if (currentFragmentEnabled || !tlsCandidatesAvailable) return false
        if (remainingBudgetMs < reserveMs + 3_500L) return false
        val hasTlsWinner = responsiveTiers.any { it == TransportTier.WS_TLS || it == TransportTier.XHTTP }
        return !hasTlsWinner
    }

    internal fun shouldRetryPayloadWithFragment(
        currentFragmentEnabled: Boolean,
        hasVerifiedPayloadWinner: Boolean,
        tlsCandidatesAvailable: Boolean,
        remainingBudgetMs: Long,
        minBudgetMs: Long = MIN_WAVE_BUDGET_MS,
    ): Boolean {
        if (currentFragmentEnabled || hasVerifiedPayloadWinner || !tlsCandidatesAvailable) return false
        return remainingBudgetMs >= minBudgetMs
    }

    internal fun collectCachedBatchDomains(
        domains: Collection<String>,
        cache: Map<String, Pair<List<String>, Long>>,
        nowMs: Long,
        ttlMs: Long = BATCH_DNS_CACHE_TTL_MS,
    ): Pair<MutableMap<String, List<String>>, List<String>> {
        val hits = HashMap<String, List<String>>(domains.size)
        val misses = ArrayList<String>()
        for (domain in domains) {
            val cached = cache[domain]
            if (cached != null && nowMs - cached.second in 0L..ttlMs) {
                if (cached.first.isNotEmpty()) hits[domain] = cached.first
            } else {
                misses.add(domain)
            }
        }
        return hits to misses
    }

    private suspend fun preResolveBatchDomains(batch: List<CandidatePotential>): Map<String, List<String>> {
        if (batch.isEmpty()) return emptyMap()
        val nowMs = System.currentTimeMillis()
        val uniqueDomains = batch.mapNotNull { cand ->
            cand.profile.server?.trim()?.takeIf { it.isNotEmpty() && !Utils.isPureIpAddress(it) }
        }.distinct()
        if (uniqueDomains.isEmpty()) return emptyMap()

        val (result, toResolve) = collectCachedBatchDomains(uniqueDomains, batchDnsCache, nowMs)
        // Never run InetAddress.getAllByName through an active (potentially degraded) VPN tunnel inside :daemon.
        // Return already-cached in-memory IP entries so failover builds BatchSpec with zero network I/O.
        if (CoreServiceManager.isRunning() || toResolve.isEmpty()) return result

        // Dispatch blocking InetAddress.getAllByName calls onto a bounded daemon executor so a
        // single slow/censored domain (5s+ OS timeout) never stalls BatchSpec construction.
        // Any lookup that finishes after the deadline still populates batchDnsCache for later chunks.
        val futures = toResolve.map { domain ->
            domain to CompletableFuture.supplyAsync({
                val ips = runCatching {
                    HttpUtil.resolveHostToIP(domain, ipv6Preferred = false)
                        .orEmpty()
                        .filter { ip ->
                            !ip.startsWith("10.") &&
                                !ip.startsWith("127.") &&
                                !ip.startsWith("0.") &&
                                !ip.startsWith("192.168.") &&
                                !ip.startsWith("198.18.") &&
                                !ip.startsWith("198.19.")
                        }
                }.getOrDefault(emptyList())
                batchDnsCache[domain] = ips to System.currentTimeMillis()
                ips
            }, batchDnsExecutor)
        }
        val deadlineMs = android.os.SystemClock.elapsedRealtime() + BATCH_DNS_DEADLINE_MS
        while (android.os.SystemClock.elapsedRealtime() < deadlineMs) {
            currentCoroutineContext().ensureActive()
            if (futures.all { it.second.isDone }) break
            delay(25L)
        }
        for ((domain, future) in futures) {
            if (future.isDone) {
                val ips = runCatching { future.getNow(emptyList()) }.getOrDefault(emptyList())
                if (ips.isNotEmpty()) result[domain] = ips
            }
        }
        return result
    }

    private suspend fun buildMultiOutboundBatchSpec(
        appContext: Context,
        batch: List<CandidatePotential>,
        preResolvedHosts: Map<String, List<String>> = emptyMap(),
    ): MultiOutboundBatchSpec? {
        val startedAtMs = android.os.SystemClock.elapsedRealtime()
        val effectivePreResolvedHosts = if (preResolvedHosts.isNotEmpty()) {
            preResolvedHosts
        } else {
            preResolveBatchDomains(batch)
        }
        val logLevel = MmkvManager.decodeSettingsString(AppConfig.PREF_LOGLEVEL) ?: "warning"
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
                        if (EConfigType.usesSingbox(cand.profile.configType)) {
                            // sing-box-backed profiles are not Xray outbounds; skip Xray batch merger cleanly.
                            return@runCatching null
                        }
                        val baseCfg = CoreConfigManager.getV2rayConfig4Speedtest(appContext, cand.guid)
                        if (!baseCfg.status) return@runCatching null
                        val root = JsonUtil.parseString(baseCfg.content) ?: return@runCatching null
                        val candOutbounds = root.getAsJsonArray("outbounds") ?: return@runCatching null
                        val needsDeepCopy = true
                        if (candOutbounds.size() == 0) return@runCatching null

                        val port = java.net.ServerSocket(0).use { it.localPort }
                        if (port <= 0) return@runCatching null

                        val tagMap = HashMap<String, String>(candOutbounds.size())
                        val clonedOutbounds = ArrayList<com.google.gson.JsonObject>(candOutbounds.size())
                        var entryTag: String? = null
                        for (elem in candOutbounds) {
                            val obj = elem?.takeIf { it.isJsonObject }?.asJsonObject ?: continue
                            val ob = if (needsDeepCopy) obj.deepCopy() else obj
                            val proto = ob.get("protocol")?.asString?.lowercase().orEmpty()
                            val origTag = ob.get("tag")?.asString?.takeIf { it.isNotBlank() } ?: "proxy"
                            if (proto == "blackhole" || proto == "dns" || (proto == "freedom" && origTag == "direct")) continue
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

        val diagProtoCounts = HashMap<String, Int>()
        val diagFragCount = java.util.concurrent.atomic.AtomicInteger(0)
        var byeDpiEntryTag: String? = null
        for ((cand, root, specEntry) in prepared) {
            if (baseRoot == null) {
                baseRoot = root
            }
            root.getAsJsonObject("dns")?.getAsJsonObject("hosts")?.entrySet()?.forEach { (k, v) ->
                if (!mergedHosts.has(k)) mergedHosts.add(k, v)
            }

            val (port, entryTag, pair) = specEntry
            if (isByeDpiSosProfile(cand.profile) && byeDpiEntryTag == null) {
                byeDpiEntryTag = entryTag
            }
            val (clonedOutbounds, tagMap) = pair
            for (ob in clonedOutbounds) {
                val proto = ob.get("protocol")?.asString?.lowercase().orEmpty()
                if (proto != "freedom" && proto != "blackhole") {
                    val ss = ob.getAsJsonObject("streamSettings")
                    val net = ss?.get("network")?.asString?.lowercase().orEmpty().ifEmpty { "tcp" }
                    val sec = ss?.get("security")?.asString?.lowercase().orEmpty().ifEmpty { "none" }
                    val hasFrag = ss?.getAsJsonObject("finalmask")?.has("tcp") == true
                    if (hasFrag) diagFragCount.incrementAndGet()
                    val fp = when (sec) {
                        "tls" -> ss?.getAsJsonObject("tlsSettings")?.get("fingerprint")?.asString.orEmpty()
                        "reality" -> ss?.getAsJsonObject("realitySettings")?.get("fingerprint")?.asString.orEmpty()
                        else -> ""
                    }.ifEmpty { "def" }
                    val key = "$proto/$net/$sec/fp=$fp/frag=$hasFrag"
                    diagProtoCounts[key] = (diagProtoCounts[key] ?: 0) + 1
                }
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
        for ((domain, ips) in effectivePreResolvedHosts) {
            if (ips.isEmpty() || mergedHosts.has(domain)) continue
            if (ips.size == 1) {
                mergedHosts.addProperty(domain, ips[0])
            } else {
                mergedHosts.add(
                    domain,
                    com.google.gson.JsonArray().apply { ips.forEach { add(it) } },
                )
            }
        }
        val dnsObj = if (byeDpiEntryTag != null) {
            // SOS ByeDPI batch: route encrypted IP-literal DoH through ByeDPI (ciadpi) so
            // Iran ISP UDP/TCP:53 DNS poisoning (10.10.34.34) cannot break probe resolution.
            rulesArr.add(
                com.google.gson.JsonObject().apply {
                    addProperty("type", "field")
                    add("inboundTag", com.google.gson.JsonArray().apply { add(AppConfig.TAG_DNS) })
                    addProperty("outboundTag", byeDpiEntryTag)
                }
            )
            com.google.gson.JsonObject().apply {
                addProperty("tag", AppConfig.TAG_DNS)
                addProperty("queryStrategy", "UseIPv4")
                addProperty("enableParallelQuery", true)
                add("servers", com.google.gson.JsonArray().apply {
                    add("https://8.8.8.8/dns-query")
                    add("https://1.1.1.1/dns-query")
                    add("https://1.0.0.1/dns-query")
                })
                if (mergedHosts.size() > 0) {
                    add("hosts", mergedHosts)
                }
            }
        } else {
            com.google.gson.JsonObject().apply {
                add("servers", com.google.gson.JsonArray().apply {
                    add("1.1.1.1")
                    add("8.8.8.8")
                    add("localhost")
                })
                if (mergedHosts.size() > 0) {
                    add("hosts", mergedHosts)
                }
            }
        }
        root.add("dns", dnsObj)
        root.add("inbounds", inboundsArr)
        root.add("outbounds", outboundsArr)
        root.add("routing", com.google.gson.JsonObject().apply {
            addProperty("domainStrategy", "AsIs")
            add("rules", rulesArr)
        })
        val json = JsonUtil.toJson(root).ifBlank { return null }
        Log.i(
            LOG_TAG,
            "BatchSpec built batch=${batch.size} outbounds=${portsByGuid.size} frag=${diagFragCount.get()} elapsedMs=${android.os.SystemClock.elapsedRealtime() - startedAtMs} kinds=${diagProtoCounts.entries.sortedByDescending { it.value }.joinToString { "${it.key}:${it.value}" }}"
        )
        return MultiOutboundBatchSpec(json, portsByGuid)
    }

    private data class BatchUpgradeOutcome(
        val waveWinners: List<VerifiedCandidate>,
        val sustainedFinalists: List<VerifiedCandidate>,
        val failedGuids: Set<String> = emptySet(),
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
        deadlineElapsedAtMs: Long = 0L,
    ): BatchUpgradeOutcome {
        if (batch.isEmpty()) return BatchUpgradeOutcome(emptyList(), emptyList(), emptySet())
        val verified = ArrayList<VerifiedCandidate>(batch.size)
        val failedGuids = ConcurrentHashMap.newKeySet<String>()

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
        val stage3Sem = Semaphore(
            batchProbeConcurrency(
                batchSize = batch.size,
                multiOutbound = multiController != null,
                cores = Runtime.getRuntime().availableProcessors(),
            )
        )

        fun markFailure(cand: CandidatePotential) {
            failedGuids.add(cand.guid)
            if (blacklistOnFailure && hasPhysicalInternet(appContext)) {
                recordTierOutcome(scanNetwork, cand.tier, 0L, false)
                blacklistServer(cand.guid)
            }
        }

        suspend fun probeCandidate(cand: CandidatePotential): VerifiedCandidate? {
            val socksPort = portsByGuid[cand.guid]
            if (socksPort != null) {
                val res = HotaruTunnelProbe.request(
                    port = socksPort,
                    urlString = payloadUrl,
                    maxBytes = PAYLOAD_PROBE_BYTES,
                    payload = true,
                    timeoutMs = timeoutMs.coerceAtLeast(4_000L),
                )
                currentCoroutineContext().ensureActive()
                val passed = res.validPayload && res.bytes >= HotaruHealthPolicy.MIN_PAYLOAD_BYTES && !res.restricted && res.elapsedMs > 0L
                return if (passed) {
                    val wireBps = HotaruHealthPolicy.bytesPerSecond(res.bytes, res.elapsedMs.coerceAtLeast(10L))
                    recordLatency(appContext, cand.guid, res.elapsedMs, scanNetwork)
                    recordThroughput(appContext, cand.guid, res.bytes, res.elapsedMs)
                    recordTierOutcome(scanNetwork, cand.tier, wireBps, true)
                    scoreVerifiedCandidate(cand, res.elapsedMs, res.bytes, wireBps)
                } else {
                    Log.w(LOG_TAG, "$stageLabel candidate failed live verification: guid=${cand.guid} code=${res.code} bytes=${res.bytes} restricted=${res.restricted} remarks='${cand.profile.remarks}'")
                    markFailure(cand)
                    null
                }
            }
            val fallback = probeSingleCandidateForBatch(appContext, cand, scanNetwork, payloadUrl, timeoutMs, stageLabel, isPayload)
            if (fallback == null) markFailure(cand)
            return fallback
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
                        val deadlineRemaining = if (deadlineElapsedAtMs > 0L) {
                            (deadlineElapsedAtMs - android.os.SystemClock.elapsedRealtime()).coerceAtLeast(0L)
                        } else Long.MAX_VALUE
                        if (deadlineRemaining <= 0L) break
                        val waitBudget = if (graceArmedAtMs > 0L) {
                            val elapsedSinceWin = android.os.SystemClock.elapsedRealtime() - graceArmedAtMs
                            (graceWindowMs - elapsedSinceWin).coerceAtLeast(1L)
                        } else {
                            timeoutMs + 800L
                        }
                        val outcome = withTimeoutOrNull(minOf(waitBudget, deadlineRemaining)) { resultChan.receive() }
                        if (outcome == null) {
                            break
                        }
                        remaining--
                        val item = outcome.candidate
                        if (item != null) {
                            verified.add(item)
                            // Arm the grace window after the FIRST winner so a single fast
                            // survivor never waits for the full timeout behind dead/stalled peers.
                            if (graceArmedAtMs == 0L) {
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
            val hasTimeForUpgrade = deadlineElapsedAtMs <= 0L ||
                android.os.SystemClock.elapsedRealtime() < deadlineElapsedAtMs
            if (shouldUpgradeNow && hasTimeForUpgrade) {
                val finalists = combinedPool.take(requireSustainedFinalists)
                val reusableInBatch = finalists.filter { portsByGuid.containsKey(it.guid) }
                val deferredExternal = finalists.filter { !portsByGuid.containsKey(it.guid) }
                if (multiController != null && reusableInBatch.isNotEmpty()) {
                    // Low concurrency = 2 so finalists NEVER cannibalize each other's bandwidth on mobile/ADSL
                    val finalistSem = Semaphore(2)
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
                            finalistSem.withPermit {
                                val (tp, ytOk, tgOk) = coroutineScope {
                                    val tpDef = async {
                                        HotaruTunnelProbe.throughput(
                                            port = port,
                                            targetBytes = HotaruTunnelProbe.FINALIST_ANTI_DPI_BYTES,
                                            attemptTimeoutMs = 6_500L,
                                            maxAttempts = 2,
                                        )
                                    }
                                    val ytDef = async { HotaruTunnelProbe.youtubeReachable(port, timeoutMs = 4_500L) }
                                    val tgDef = async { HotaruTunnelProbe.telegramReachable(port, timeoutMs = 4_500L) }
                                    Triple(tpDef.await(), ytDef.await(), tgDef.await())
                                }
                                currentCoroutineContext().ensureActive()
                                if (!HotaruHealthPolicy.isSustainedStreamHealthy(tp.validPayload, tp.bytes, tp.elapsedMs) ||
                                    tp.bytes < HotaruTunnelProbe.FINALIST_ANTI_DPI_BYTES ||
                                    !tgOk
                                ) {
                                    recordProtocolProbe(vc.profile, ok = false, speedBps = 0L, delayMs = 0L, youtubeOk = false)
                                    finalistChan.trySend(vc to null)
                                    return@withPermit
                                }
                                val wireBps = HotaruHealthPolicy.bytesPerSecond(tp.bytes, tp.elapsedMs.coerceAtLeast(10L))
                                val effectiveBps = wireBps
                                val minSustainedBps = if (isEmergencyModeEnabled()) 8_192L else HotaruHealthPolicy.FAST_BYTES_PER_SECOND
                                if (effectiveBps < minSustainedBps) {
                                    recordProtocolProbe(vc.profile, ok = false, speedBps = effectiveBps, delayMs = vc.delayMs, youtubeOk = ytOk)
                                    finalistChan.trySend(vc to null)
                                    return@withPermit
                                }
                                val pingMs = vc.delayMs.coerceAtLeast(1L)
                                recordLatency(appContext, vc.guid, pingMs, scanNetwork)
                                recordThroughput(appContext, vc.guid, tp.bytes, tp.elapsedMs)
                                recordTierOutcome(scanNetwork, vc.tier, effectiveBps, true)
                                recordProtocolProbe(vc.profile, ok = true, speedBps = effectiveBps, delayMs = pingMs, youtubeOk = ytOk)
                                val cp = CandidatePotential(
                                    guid = vc.guid,
                                    profile = vc.profile,
                                    prebenchKbps = vc.prebenchKbps,
                                    tier = vc.tier,
                                    port = vc.profile.serverPort?.toIntOrNull() ?: AppConfig.DEFAULT_PORT,
                                    hostKey = normalizeHostOnly(vc.profile),
                                    potentialScore = vc.finalScore,
                                )
                                val scored = scoreVerifiedCandidate(cp, pingMs, tp.bytes, effectiveBps)
                                val ytBonus = if (ytOk) 15_000L else -15_000L
                                Log.i(
                                    LOG_TAG,
                                    "Finalist64K(v3): guid=${vc.guid.take(8)} wire=${wireBps / 1024L}KB/s ping=${pingMs}ms yt=$ytOk remarks='${vc.profile.remarks}'"
                                )
                                finalistChan.trySend(vc to scored.copy(finalScore = scored.finalScore + ytBonus, youtubeOk = ytOk))
                            }
                        }
                    }
                    val upgradedResults = ArrayList<Pair<VerifiedCandidate, VerifiedCandidate?>>(reusableInBatch.size)
                    try {
                        var remFinalists = reusableInBatch.size
                        var finalistGraceStartedAt = 0L
                        var fastWins = 0
                        while (remFinalists > 0) {
                            val deadlineRemaining = if (deadlineElapsedAtMs > 0L) {
                                (deadlineElapsedAtMs - android.os.SystemClock.elapsedRealtime()).coerceAtLeast(0L)
                            } else Long.MAX_VALUE
                            if (deadlineRemaining <= 0L) break
                            val waitMs = if (finalistGraceStartedAt > 0L) {
                                val targetGrace = if (fastWins >= 1) 400L else 1_500L
                                val elapsed = android.os.SystemClock.elapsedRealtime() - finalistGraceStartedAt
                                (targetGrace - elapsed).coerceAtLeast(1L)
                            } else {
                                8_500L
                            }
                            val pair = withTimeoutOrNull(minOf(waitMs, deadlineRemaining)) { finalistChan.receive() } ?: break
                            remFinalists--
                            upgradedResults.add(pair)
                            val win = pair.second
                            if (win != null) {
                                if (win.youtubeOk && win.wireBps >= FAST_ENOUGH_FINALIST_WIRE_BPS) {
                                    fastWins++
                                    // Instant win: >= 250 KB/s sustained + YouTube verified!
                                    break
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
                            clearScanRejected(vc.guid)
                            sustainedWinners.add(upgraded)
                        } else {
                            failedGuids.add(vc.guid)
                            markScanRejected(vc.guid)
                            Log.w(LOG_TAG, "Finalist128K(single-pass) rejected stalled node: guid=${vc.guid} remarks='${vc.profile.remarks}'")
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
            runCatching { multiController?.stopLoop() }
        }
        val sortedWave = verified.sortedWith(
            compareByDescending<VerifiedCandidate> { it.wireBps }
                .thenByDescending { it.finalScore }
                .thenBy { it.delayMs }
        )
        val sortedSustained = sortReserveWinnersBySpeed(sustainedWinners.distinctBy { it.guid })
        return BatchUpgradeOutcome(sortedWave, sortedSustained, failedGuids.toSet())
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

    /**
     * Runs a real payload probe through a dedicated single-candidate Xray instance on an
     * ephemeral local SOCKS port. Used only when the shared multi-outbound batch core is not
     * available (root-mode session or per-candidate config failure). Measures actual bytes and
     * validates MIME/HTML/truncation instead of trusting latency-only measurements.
     */
    private suspend fun probePayloadOnDedicatedCore(
        appContext: Context,
        guid: String,
        payloadUrl: String,
        timeoutMs: Long,
    ): HotaruTunnelProbe.Response? = withContext(Dispatchers.IO) {
        runCatching { CoreNativeManager.initCoreEnv(appContext) }
        val baseCfg = CoreConfigManager.getV2rayConfig4Speedtest(appContext, guid)
        if (!baseCfg.status) return@withContext null
        val ephemeralPort = runCatching { java.net.ServerSocket(0).use { it.localPort } }.getOrDefault(0)
        if (ephemeralPort <= 0) return@withContext null
        val socksCfg = buildGamingPersistentProbeConfig(baseCfg.content, ephemeralPort) ?: return@withContext null
        val dummyHandler = object : libv2ray.CoreCallbackHandler {
            override fun startup(): Long = 0L
            override fun shutdown(): Long = 0L
            override fun onEmitStatus(p0: Long, p1: String?): Long = 0L
        }
        val controller = runCatching { CoreNativeManager.newCoreController(dummyHandler) }.getOrNull()
            ?: return@withContext null
        try {
            val started = runCatching {
                controller.startLoop(socksCfg, 0)
                controller.isRunning
            }.getOrDefault(false)
            if (!started) return@withContext null
            val probe = HotaruTunnelProbe.request(
                port = ephemeralPort,
                urlString = payloadUrl,
                maxBytes = PAYLOAD_PROBE_BYTES,
                payload = true,
                timeoutMs = timeoutMs.coerceAtLeast(4000L),
            )
            currentCoroutineContext().ensureActive()
            probe
        } finally {
            runCatching { controller.stopLoop() }
        }
    }

    internal fun recordSingboxSustainedOutcome(
        profile: ProfileItem,
        delayMs: Long,
        result: HotaruSingboxManager.SingboxSustainedProbeResult,
    ) {
        recordProtocolProbe(
            config = profile,
            ok = result.ok,
            speedBps = result.speedBps,
            delayMs = if (result.ok) delayMs.coerceAtLeast(1L) else 0L,
            youtubeOk = result.youtubeOk,
        )
    }

    internal suspend fun probeSingboxCandidateForBatch(
        appContext: Context,
        cand: CandidatePotential,
        scanNetwork: String,
        payloadUrl: String,
        timeoutMs: Long,
        stageLabel: String,
        isPayload: Boolean = true,
        persistMetrics: Boolean = true,
    ): VerifiedCandidate? {
        val effectiveTimeout = timeoutMs.coerceAtLeast(4_000L)
        if (isPayload) {
            val res = HotaruSingboxManager.probePayload(
                context = appContext,
                profile = cand.profile,
                payloadUrl = payloadUrl,
                maxBytes = PAYLOAD_PROBE_BYTES,
                timeoutMs = effectiveTimeout,
            )
            if (res != null && res.validPayload &&
                res.bytes >= HotaruHealthPolicy.MIN_PAYLOAD_BYTES && !res.restricted && res.elapsedMs > 0L
            ) {
                val wireBps = HotaruHealthPolicy.bytesPerSecond(res.bytes, res.elapsedMs.coerceAtLeast(10L))
                if (persistMetrics) {
                    recordLatency(appContext, cand.guid, res.elapsedMs, scanNetwork)
                    recordThroughput(appContext, cand.guid, res.bytes, res.elapsedMs)
                    recordTierOutcome(scanNetwork, cand.tier, wireBps, true)
                }
                return scoreVerifiedCandidate(cand, res.elapsedMs, res.bytes, wireBps)
            }
            recordProtocolProbe(cand.profile, ok = false, speedBps = 0L, delayMs = 0L, youtubeOk = false)
            runCatching {
                Log.w(
                    LOG_TAG,
                    "$stageLabel sing-box candidate failed payload verification: guid=${cand.guid} " +
                        "type=${cand.profile.configType} code=${res?.code ?: -1} bytes=${res?.bytes ?: 0} " +
                        "restricted=${res?.restricted ?: false} remarks='${cand.profile.remarks}'",
                )
            }
            return null
        }
        val res = HotaruSingboxManager.probeConnectivity(
            context = appContext,
            profile = cand.profile,
            urlString = payloadUrl,
            timeoutMs = effectiveTimeout,
        )
        return if (res != null && (res.code == 204 || (res.code in 200..399 && !res.restricted)) && res.elapsedMs > 0L) {
            if (persistMetrics) {
                recordLatency(appContext, cand.guid, res.elapsedMs, scanNetwork)
            }
            scoreVerifiedCandidate(cand, res.elapsedMs, 0)
        } else {
            recordProtocolProbe(cand.profile, ok = false, speedBps = 0L, delayMs = 0L, youtubeOk = false)
            runCatching {
                Log.w(LOG_TAG, "$stageLabel sing-box candidate failed connectivity verification: guid=${cand.guid} type=${cand.profile.configType} remarks='${cand.profile.remarks}'")
            }
            null
        }
    }

    private suspend fun probeSingleCandidateForBatch(
        appContext: Context,
        cand: CandidatePotential,
        scanNetwork: String,
        payloadUrl: String,
        timeoutMs: Long,
        stageLabel: String,
        isPayload: Boolean = true,
    ): VerifiedCandidate? {
        if (EConfigType.usesSingbox(cand.profile.configType)) {
            return probeSingboxCandidateForBatch(
                appContext = appContext,
                cand = cand,
                scanNetwork = scanNetwork,
                payloadUrl = payloadUrl,
                timeoutMs = timeoutMs,
                stageLabel = stageLabel,
                isPayload = isPayload,
            )
        }
        if (isPayload) {
            val res = probePayloadOnDedicatedCore(appContext, cand.guid, payloadUrl, timeoutMs)
            if (res != null && res.validPayload &&
                res.bytes >= HotaruHealthPolicy.MIN_PAYLOAD_BYTES && !res.restricted && res.elapsedMs > 0L
            ) {
                val wireBps = HotaruHealthPolicy.bytesPerSecond(res.bytes, res.elapsedMs.coerceAtLeast(10L))
                recordLatency(appContext, cand.guid, res.elapsedMs, scanNetwork)
                recordThroughput(appContext, cand.guid, res.bytes, res.elapsedMs)
                recordTierOutcome(scanNetwork, cand.tier, wireBps, true)
                return scoreVerifiedCandidate(cand, res.elapsedMs, res.bytes, wireBps)
            }
            Log.w(
                LOG_TAG,
                "$stageLabel candidate failed dedicated payload verification: guid=${cand.guid} " +
                    "code=${res?.code ?: -1} bytes=${res?.bytes ?: 0} restricted=${res?.restricted ?: false} " +
                    "remarks='${cand.profile.remarks}'",
            )
            return null
        }
        val delay = quickVerifyGuid(
            context = appContext,
            guid = cand.guid,
            testUrl = payloadUrl,
            timeoutMs = timeoutMs,
        )
        return if (delay > 0L) {
            recordLatency(appContext, cand.guid, delay, scanNetwork)
            scoreVerifiedCandidate(cand, delay, 0)
        } else {
            Log.w(LOG_TAG, "$stageLabel candidate failed live verification: guid=${cand.guid} remarks='${cand.profile.remarks}'")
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
            .filter { it.tier != TransportTier.DIRECT_DPI_SHIELD }

        val tcpTargets = candidatePool.filterNot {
            isUdpOrComplexType(it.profile.configType) || it.profile.alpn?.startsWith("h3") == true
        }
        val udpWildcards = candidatePool.filter {
            it.tier == TransportTier.HYSTERIA2
        }.sortedByDescending { it.potentialScore }.take(2)

        val sweepSem = Semaphore(STAGE1_CONCURRENCY)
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

        val rankedGamingWinners = rankGamingFinalists(evaluated, purePingPool)
        if (rankedGamingWinners == null) {
            Log.w(
                LOG_TAG,
                "GamingMode 10s stability check produced no measurable finalist; deferring to standard verification"
            )
            return null
        }

        _connectStageFlow.value = ConnectStage.LOCKING_TUNNEL
        delay(250L)
        return commitVerifiedSelection(rankedGamingWinners, networkProfile, "GamingModeBeta")
    }

    internal data class GamingEvaluatedCandidate(
        val verified: VerifiedCandidate,
        val metrics: GamingStabilityMetrics,
        val adjustedScore: Long,
    )

    /**
     * Orders Gaming Mode winners strictly from finalists that actually produced live 10s stability
     * samples. Returns null when no finalist could be measured so the caller falls back to the
     * standard verified selection path instead of presenting an unmeasured node as a gaming winner.
     */
    internal fun rankGamingFinalists(
        evaluated: List<GamingEvaluatedCandidate>,
        purePingPool: List<VerifiedCandidate>,
    ): List<VerifiedCandidate>? {
        if (evaluated.isEmpty()) return null
        val lowLossEvaluated = evaluated.filter { it.metrics.received >= 5 && it.metrics.lossRatio <= 0.10 }
        val gamingFinalPool = lowLossEvaluated.ifEmpty { evaluated }
        val orderedFinalists = gamingFinalPool
            .sortedWith(
                compareByDescending<GamingEvaluatedCandidate> { it.adjustedScore }
                    .thenBy { it.metrics.avgPingMs }
            )
            .map { it.verified }
        val chosenGuids = orderedFinalists.map { it.guid }.toSet()
        return orderedFinalists + purePingPool.filter { it.guid !in chosenGuids }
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
            // Only genuinely measured backups belong in the instant-switch queue; GateFallback
            // candidates (wireBps == 0) must still go through SmartWatchdog verification.
            rankedWinners.drop(1).filter { it.wireBps > 0L }.take(HOT_BACKUP_MAX).forEach { backup ->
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
            freshGuids = rankedWinners.filter { it.wireBps > 0L }.map { it.guid },
            existingGuids = getVerifiedServerGuids(),
            blacklisted = blacklisted,
            limit = 16,
        )
        persistVerifiedGuids(verifiedGuids, nowMs)
        MmkvManager.setSelectServer(winner.guid)
        MmkvManager.encodeSettings(AppConfig.PREF_HOTARU_LAST_WINNER_GUID, winner.guid)
        MmkvManager.encodeServerTestDelayMillis(winner.guid, winner.delayMs)
        rankedWinners.filter { it.wireBps > 0L }.forEach { vc ->
            recordProtocolProbe(
                config = vc.profile,
                ok = true,
                speedBps = vc.wireBps,
                delayMs = vc.delayMs,
                youtubeOk = vc.youtubeOk,
            )
        }
        finalizeProtocolHealthScan()
        if (winner.wireBps <= 0L) {
            markProtocolActiveConnecting(winner.profile, nowMs = nowMs)
        }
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
     * Ensures automatic failover has up to HOT_BACKUP_MAX freshly sustained-speed-verified backups ready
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
                            nowMs < entry.verifiedAtMs ||
                            nowMs - entry.verifiedAtMs > HOT_BACKUP_TTL_MS - HOT_BACKUP_REFRESH_MARGIN_MS ||
                            prof == null
                    }
                    saveHotBackupQueueMmkvLocked()
                    hotBackupQueue.size
                }
                if (existingValid >= targetCount) {
                    latestCount = existingValid
                    continue
                }

                val networkProfile = optimizeForClientNetwork(appContext)
                val allGuids = loadCandidateGuids()
                val allGuidSet = allGuids.toHashSet()
                val queuedGuids = synchronized(hotBackupLock) { hotBackupQueue.map { it.guid }.toSet() }
                val cooldownSet = activePrewarmCooldownSet(nowMs)
                val rejectedNow = activeScanRejectedSet(nowMs)
                val eligibleAll = (getVerifiedServerGuids() + allGuids)
                    .distinct()
                    .filter { guid ->
                        if (guid == currentActiveGuid || guid in blacklisted || guid in rejectedNow || guid in queuedGuids || guid !in allGuidSet) {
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
                        targetSize = 8,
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
                        if (fresh.isNotEmpty()) {
                            // Publish each sustained backup immediately instead of waiting for all
                            // three prewarm waves (dead feed nodes can keep later waves busy for
                            // 30s+ and a failover during that window had no hot backup to swap in).
                            val verifiedNow = System.currentTimeMillis()
                            val liveGuidNow = CoreServiceManager.getRunningGuid() ?: activeGuid
                            val selectedGuidNow = MmkvManager.getSelectServer()
                            val blNow = activeBlacklistedSet(verifiedNow)
                            synchronized(hotBackupLock) {
                                hydrateHotBackupQueueLocked()
                                hotBackupQueue.removeAll { e ->
                                    val prof = MmkvManager.decodeServerConfig(e.guid)
                                    e.guid == liveGuidNow ||
                                        e.guid == selectedGuidNow ||
                                        e.guid in blNow ||
                                        (activeIdentity != null && prof != null && configIdentity(prof) == activeIdentity) ||
                                        (scanNet.isNotEmpty() && e.network.isNotEmpty() && e.network != scanNet) ||
                                        prof == null
                                }
                                for (w in sortReserveWinnersBySpeed(fresh)) {
                                    if (hotBackupQueue.size >= targetCount) break
                                    val candidateId = configIdentity(w.profile)
                                    if (w.guid == liveGuidNow || w.guid == selectedGuidNow || w.guid in blNow) continue
                                    if (activeIdentity != null && candidateId == activeIdentity) continue
                                    if (hotBackupQueue.any { entry ->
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
                                            verifiedAtMs = verifiedNow,
                                            score = w.finalScore,
                                        )
                                    )
                                }
                                saveHotBackupQueueMmkvLocked()
                            }
                        }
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
                            (scanNet.isNotEmpty() && e.network.isNotEmpty() && e.network != scanNet) ||
                            verifiedAt < e.verifiedAtMs ||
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
    fun popHotBackupForInstantSwitch(
        context: Context,
        failedGuid: String?,
        blacklistFailed: Boolean = true,
    ): SelectionResult? {
        val appContext = context.applicationContext
        if (!hasPhysicalInternet(appContext)) return null
        val scanNet = evidenceNetwork(appContext)
        lastScanNetworkKey = scanNet
        val nowMs = System.currentTimeMillis()
        val blacklisted = activeBlacklistedSet(nowMs)
        val activeLock = getProtocolLock()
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
            val lockOk = when (activeLock) {
                "auto" -> true
                PROTOCOL_LOCK_SOS_BYEDPI -> prof != null && isByeDpiSosProfile(prof)
                else -> prof != null && !isByeDpiSosProfile(prof) && classifyProtocolFamily(prof).key == activeLock
            }
            if (prof != null && isHotaruSelectableProfile(prof) && lockOk) {
                picked = candidate
                break
            }
        }
        val entry = picked ?: return null
        if (blacklistFailed && !failedGuid.isNullOrBlank()) {
            blacklistServer(failedGuid)
        }
        val rawVerified = getVerifiedServerGuids()
        val remainingQueue = buildRemainingVerifiedQueue(
            rawVerified = rawVerified,
            failedGuid = if (blacklistFailed) failedGuid else null,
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
    fun switchToNextVerifiedServer(
        context: Context,
        failedGuid: String?,
        blacklistFailed: Boolean = true,
    ): SelectionResult? {
        val appContext = context.applicationContext
        if (!hasPhysicalInternet(appContext)) {
            Log.w(LOG_TAG, "switchToNextVerifiedServer paused: no physical internet connectivity")
            return null
        }
        val networkProfile = optimizeForClientNetwork(appContext)
        val scanNet = evidenceNetwork(appContext)
        lastScanNetworkKey = scanNet
        if (blacklistFailed) {
            blacklistServer(failedGuid)
        }

        val nowMs = System.currentTimeMillis()
        val activeLock = getProtocolLock()
        val allGuids = loadCandidateGuids().filter { guid ->
            if (activeLock == "auto") return@filter true
            val cfg = runCatching { MmkvManager.decodeServerConfig(guid) }.getOrNull()
            cfg != null && classifyProtocolFamily(cfg).key == activeLock
        }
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
                        val failoverStartedMs = monotonicNowMs()
                        val failoverBudgetMs = FAILOVER_STRATIFIED_BUDGET_MS
                        val failoverDeadlineElapsedAtMs = android.os.SystemClock.elapsedRealtime() + failoverBudgetMs
                        val allPotentials = buildCandidatePotentials(
                            appContext = appContext,
                            guids = candidateGuids,
                            networkProfile = networkProfile,
                            scanNetwork = scanNet,
                            nowMs = nowMs,
                        ).sortedByDescending { it.potentialScore }
                        val untestedFirst = allPotentials.filter { !isScanRejectedNow(it.guid, nowMs) }
                        val sweepPool = if (untestedFirst.size >= maxOf(STAGE3_CANDIDATES, 8)) {
                            untestedFirst
                        } else {
                            val untestedSet = untestedFirst.map { it.guid }.toHashSet()
                            untestedFirst + allPotentials.filter { it.guid !in untestedSet }
                        }
                        val ranked = rankCandidatesByRealLatency(
                            appContext = appContext,
                            candidates = sweepPool,
                            scanNetwork = scanNet,
                            scanStartedAtMs = failoverStartedMs,
                            totalBudgetMs = failoverBudgetMs,
                            reserveMs = FAILOVER_SWEEP_RESERVE_MS,
                        ) ?: buildRealLatencyPrioritizedBatch(sweepPool, sweepPool.size)

                        val waveBatchSize = maxOf(STAGE3_CANDIDATES, 8)
                        val attempted = HashSet<String>(ranked.size)
                        val payloadUrls = listOf(
                            STAGE3_FALLBACK_PAYLOAD_URL,
                            STAGE3_CF_PAYLOAD_URL,
                            STAGE3_GOOGLE_CDN_PAYLOAD_URL,
                        )
                        val maxWaves = 8
                        for (waveIdx in 0 until maxWaves) {
                            val remainingMs = remainingBudgetMs(failoverStartedMs, monotonicNowMs(), failoverBudgetMs)
                            if (remainingMs < 3_500L) break
                            val batch = buildStratifiedCandidateBatch(
                                ranked.filter { it.guid !in attempted },
                                targetSize = waveBatchSize,
                            )
                            if (batch.isEmpty()) break
                            batch.forEach { attempted.add(it.guid) }
                            val waveLabel = if (waveIdx == 0) stageLabel else "${stageLabel}Wave${waveIdx + 1}"
                            val waveUrl = payloadUrls[waveIdx % payloadUrls.size]
                            val outcome = verifyCandidateBatchWithSustainedUpgrade(
                                appContext = appContext,
                                batch = batch,
                                scanNetwork = scanNet,
                                payloadUrl = waveUrl,
                                timeoutMs = STAGE3_TIMEOUT_MS,
                                stageLabel = waveLabel,
                                earlyTargetWinners = 4,
                                graceWindowMs = 2200L,
                                // Never permanently blacklist on a single CDN failure; instead
                                // mark session-rejected across ALL waves (including Wave 1) so
                                // subsequent failover cycles advance to untested nodes.
                                blacklistOnFailure = false,
                                deadlineElapsedAtMs = failoverDeadlineElapsedAtMs,
                            )
                            if (outcome.failedGuids.isNotEmpty()) {
                                markScanRejectedBatch(outcome.failedGuids)
                            }
                            if (outcome.waveWinners.isNotEmpty()) {
                                val confirmed = verifyFinalistsWithTunnelProbe(
                                    appContext = appContext,
                                    candidates = outcome.waveWinners,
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
                    clearAllSharedBlacklist(nowMs)
                    if (blacklistFailed) blacklistServer(failedGuid)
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
            failedGuid = if (blacklistFailed) failedGuid else null,
            nextGuid = verifiedNextGuid,
            blacklisted = activeBlacklistedSet(nowMs),
        )
        persistVerifiedGuids(remainingQueue, System.currentTimeMillis())
        applyWinningVariantToProfile(verifiedNextGuid)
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
        if (candidates.isEmpty()) {
            return@withContext candidates
        }
        val finalists = candidates.take(4)
        val verified = ArrayList<VerifiedCandidate>(finalists.size)
        val rejectedGuids = ConcurrentHashMap.newKeySet<String>()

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
        // Root mode keeps the active daemon TUN untouched; probe finalists through the same
        // sequential dedicated single-candidate cores instead of skipping live payload checks.
        val batchSpec = if (rootMode) null else buildMultiOutboundBatchSpec(appContext, finalistPotentials)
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
                if (conn.code != 204) {
                    recordProtocolProbe(vc.profile, ok = false, speedBps = 0L, delayMs = 0L, youtubeOk = false)
                    return null
                }
                recordLatency(appContext, vc.guid, conn.elapsedMs, scanNetwork)
                return vc.copy(delayMs = conn.elapsedMs)
            }
            val (tp, ytOk) = coroutineScope {
                val tpDef = async {
                    HotaruTunnelProbe.throughput(
                        port = port,
                        targetBytes = HotaruHealthPolicy.SUSTAINED_PAYLOAD_BYTES,
                        attemptTimeoutMs = 5_000L,
                        maxAttempts = 2,
                    )
                }
                val ytDef = async { HotaruTunnelProbe.youtubeReachable(port, timeoutMs = 4_500L) }
                tpDef.await() to ytDef.await()
            }
            if (!HotaruHealthPolicy.isSustainedStreamHealthy(tp.validPayload, tp.bytes, tp.elapsedMs)) {
                recordProtocolProbe(vc.profile, ok = false, speedBps = 0L, delayMs = 0L, youtubeOk = ytOk)
                return null
            }
            val wireBps = HotaruHealthPolicy.bytesPerSecond(tp.bytes, tp.elapsedMs.coerceAtLeast(10L))
            val totalBps = wireBps
            val effectiveBps = wireBps
            val minSustainedBps = if (isEmergencyModeEnabled()) 8_192L else HotaruHealthPolicy.FAST_BYTES_PER_SECOND
            if (effectiveBps < minSustainedBps) {
                recordProtocolProbe(vc.profile, ok = false, speedBps = effectiveBps, delayMs = vc.delayMs, youtubeOk = ytOk)
                return null
            }
            val pingMs = vc.delayMs.coerceAtLeast(1L)
            recordLatency(appContext, vc.guid, pingMs, scanNetwork)
            recordThroughput(appContext, vc.guid, tp.bytes, tp.elapsedMs)
            recordTierOutcome(scanNetwork, vc.tier, effectiveBps, true)
            recordProtocolProbe(vc.profile, ok = true, speedBps = effectiveBps, delayMs = pingMs, youtubeOk = ytOk)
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

        fun rejectFinalist(vc: VerifiedCandidate, reason: String) {
            rejectedGuids.add(vc.guid)
            markScanRejected(vc.guid)
            Log.w(LOG_TAG, "FinalistShootout rejected $reason node: guid=${vc.guid} remarks='${vc.profile.remarks}'")
            if (hasPhysicalInternet(appContext)) {
                recordTierOutcome(scanNetwork, vc.tier, 0L, false)
                blacklistServer(vc.guid)
            }
        }

        try {
            if (multiController != null && portsByGuid.isNotEmpty()) {
                val finalistSem = Semaphore(4)
                // (guid, result, hardFailure) — hardFailure=false means local config/port was missing.
                val chan = Channel<Triple<String, VerifiedCandidate?, Boolean>>(finalists.size)
                val sup = SupervisorJob(currentCoroutineContext()[kotlinx.coroutines.Job])
                val scope = CoroutineScope(Dispatchers.IO + sup)
                for (vc in finalists) {
                    scope.launch {
                        val p = portsByGuid[vc.guid]
                        if (p == null) {
                            if (EConfigType.usesSingbox(vc.profile.configType)) {
                                finalistSem.withPermit {
                                    var executed = false
                                    val res = HotaruSingboxManager.withEphemeralProbe(appContext, vc.profile) { sbPort ->
                                        executed = true
                                        benchmarkOne(vc, sbPort)
                                    }
                                    if (!executed) {
                                        recordProtocolProbe(vc.profile, ok = false, speedBps = 0L, delayMs = 0L, youtubeOk = false)
                                    }
                                    currentCoroutineContext().ensureActive()
                                    chan.trySend(Triple(vc.guid, res, true))
                                }
                            } else {
                                chan.trySend(Triple(vc.guid, null, false))
                            }
                            return@launch
                        }
                        finalistSem.withPermit {
                            val res = benchmarkOne(vc, p)
                            currentCoroutineContext().ensureActive()
                            chan.trySend(Triple(vc.guid, res, true))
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
                            12_500L
                        }
                        val item = withTimeoutOrNull(waitMs) { chan.receive() } ?: break
                        rem--
                        val (outGuid, candidate, hardFailure) = item
                        if (candidate != null) {
                            clearScanRejected(candidate.guid)
                            verified.add(candidate)
                            if (graceAt == 0L) graceAt = android.os.SystemClock.elapsedRealtime()
                            if (verified.size >= 3) break
                        } else {
                            rejectedGuids.add(outGuid)
                            if (hardFailure) {
                                finalists.firstOrNull { it.guid == outGuid }?.let { rejectFinalist(it, "stalled/false") }
                            }
                        }
                    }
                } finally {
                    sup.cancel()
                    chan.close()
                }
            } else {
                for (vc in finalists) {
                    currentCoroutineContext().ensureActive()
                    if (EConfigType.usesSingbox(vc.profile.configType)) {
                        var executed = false
                        val res = HotaruSingboxManager.withEphemeralProbe(appContext, vc.profile) { sbPort ->
                            executed = true
                            benchmarkOne(vc, sbPort)
                        }
                        if (!executed) {
                            recordProtocolProbe(vc.profile, ok = false, speedBps = 0L, delayMs = 0L, youtubeOk = false)
                        }
                        if (res != null) {
                            clearScanRejected(res.guid)
                            verified.add(res)
                        } else {
                            rejectFinalist(vc, "singbox false/stalled")
                        }
                        if (verified.size >= 2 && verified.any { it.wireBps >= FAST_ENOUGH_FINALIST_WIRE_BPS }) {
                            break
                        }
                        continue
                    }
                    val baseCfg = CoreConfigManager.getV2rayConfig4Speedtest(appContext, vc.guid)
                    val ephemeralPort = runCatching { java.net.ServerSocket(0).use { it.localPort } }.getOrDefault(0)
                    val socksCfg = if (baseCfg.status && ephemeralPort > 0) {
                        buildGamingPersistentProbeConfig(baseCfg.content, ephemeralPort)
                    } else null
                    if (socksCfg == null) {
                        rejectFinalist(vc, "unbuildable")
                        continue
                    }

                    val controller = runCatching { CoreNativeManager.newCoreController(dummyHandler) }.getOrNull()
                    if (controller == null) continue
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
                        clearScanRejected(res.guid)
                        verified.add(res)
                    } else {
                        rejectFinalist(vc, "false/stalled")
                    }
                    if (verified.size >= 2 && verified.any { it.wireBps >= FAST_ENOUGH_FINALIST_WIRE_BPS }) {
                        break
                    }
                }
            }
        } finally {
            runCatching { multiController?.stopLoop() }
        }

        // Fail closed: never return untested/rejected candidates as if they had passed payload
        // verification (crucial for the Rescue204 wave which only proved HTTPS 204 beforehand).
        if (verified.isEmpty()) {
            return@withContext emptyList()
        }
        // Fail closed for callers too: never pass through untested candidates as if they had
        // passed the sustained payload benchmark.
        sortReserveWinnersBySpeed(verified)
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
     * Latency-only fallback. Intentionally returns 0 bytes because measureOutboundDelay does not
     * report real payload bytes or validate MIME/HTML; payload waves use a dedicated real probe.
     */
    @Suppress("unused")
    private suspend fun quickVerifyPayloadGuid(
        context: Context,
        guid: String,
        timeoutMs: Long = 4500L,
        payloadUrl: String = STAGE3_PAYLOAD_URL,
    ): Pair<Long, Int> = withContext(Dispatchers.IO) {
        val cdnDelay = quickVerifyGuid(context, guid, payloadUrl, timeoutMs = timeoutMs.coerceAtLeast(4000L))
        if (cdnDelay > 0L) cdnDelay to 0 else -1L to 0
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
        val profile = MmkvManager.decodeServerConfig(guid) ?: return@withContext -1L
        val effectiveTimeout = timeoutMs.coerceAtLeast(4000L)
        if (EConfigType.usesSingbox(profile.configType)) {
            val res = HotaruSingboxManager.probeConnectivity(
                context = context,
                profile = profile,
                urlString = testUrl,
                timeoutMs = effectiveTimeout,
            )
            return@withContext if (res != null && (res.code == 204 || (res.code in 200..399 && !res.restricted)) && res.elapsedMs > 0L) {
                res.elapsedMs
            } else {
                -1L
            }
        }
        runCatching { CoreNativeManager.initCoreEnv(context) }
        val configResult = CoreConfigManager.getV2rayConfig4Speedtest(context, guid)
        if (!configResult.status) return@withContext -1L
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
        val userList = MmkvManager.decodeServerList("")
        val raw = when {
            hotaruList.isNotEmpty() || userList.isNotEmpty() -> (userList + hotaruList).distinct()
            else -> MmkvManager.decodeAllServerList()
        }
        // Legacy WireGuard/Hysteria2/MASQUE/Outline profiles may still exist in
        // MMKV after an upgrade. Never let them reach the selector or failover.
        // Also enforce strict Emergency-Mode isolation for SOS ByeDPI per GEMINI.md Rule #1.
        val emergencyAllowed = isEmergencyModeEnabled()
        return raw.filter { guid ->
            val cfg = MmkvManager.decodeServerConfig(guid)
            isHotaruSelectableProfile(cfg, emergencyAllowed = emergencyAllowed)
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
        if (isWarpInWarpProfile(profile) || isAetherMasqueProfile(profile)) {
            return TransportTier.WARP_DEDICATED
        }
        if (profile.configType == EConfigType.CUSTOM_OUTBOUND ||
            profile.remarks.orEmpty().contains("Direct DPI", ignoreCase = true) ||
            profile.remarks.orEmpty().contains("Zapret", ignoreCase = true)
        ) {
            return TransportTier.DIRECT_DPI_SHIELD
        }
        if (profile.configType == EConfigType.HYSTERIA2 ||
            profile.configType == EConfigType.HYSTERIA ||
            profile.configType == EConfigType.TUIC
        ) {
            return TransportTier.HYSTERIA2
        }
        if (profile.configType == EConfigType.WIREGUARD || profile.configType == EConfigType.MASQUE) {
            return TransportTier.WARP_DEDICATED
        }
        if (profile.configType == EConfigType.ANYTLS || profile.configType == EConfigType.SHADOWTLS) {
            return TransportTier.REALITY_VISION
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
            "https://cdn.statically.io/gh/OneForAllHub/HotaruNet-Feed-Example/main/a/feed.dat",
            "https://rawcdn.githack.com/OneForAllHub/HotaruNet-Feed-Example/main/a/feed.dat",
            "https://ghproxy.net/https://raw.githubusercontent.com/OneForAllHub/HotaruNet-Feed-Example/main/a/feed.dat",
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
            "https://raw.githubusercontent.com/OneForAllHub/HotaruNet-Feed-Example/main/a/feed.dat"
        val hardcodedGithubRaw =
            "https://github.com/OneForAllHub/HotaruNet-Feed-Example/raw/main/a/feed.dat"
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

    internal const val FEED_RACE_GRACE_MS = 1_500L

    internal fun feedRequestDelayMs(priority: Int, authoritative: Boolean, rawProxy: Boolean): Long = when {
        authoritative -> 0L
        rawProxy -> 150L
        priority <= 1 -> 0L
        else -> 320L
    }

    /** Fetches every mirror and keeps the freshest/most complete reply. */
    private suspend fun fetchPrimaryFeed(maxWaitMs: Long = 4200L): FeedFetchResult? {
        val requests = buildFeedUrls().mapIndexed { idx, url ->
            val label = url.substringAfter("://").substringBefore("/")
            val rawProxy = label.contains("ghproxy") || label.contains("githack")
            val authoritative = label.equals("raw.githubusercontent.com", ignoreCase = true)
            FeedRequest(
                label = label,
                priority = idx,
                // Raw GitHub is the authoritative source; mirrors are only a
                // fallback when it is blocked on the current network.
                authoritative = authoritative,
                rawProxy = rawProxy,
                request = UrlContentRequest(
                    url = url,
                    timeout = (if (feedRequestDelayMs(idx, authoritative, rawProxy) == 0L) {
                        (maxWaitMs - 300L).coerceAtLeast(2500L)
                    } else {
                        (maxWaitMs - 800L).coerceAtLeast(2200L)
                    }).toInt(),
                ),
            )
        }

        class FeedFetchOutcome(val result: FeedFetchResult?)
        val ch = Channel<FeedFetchOutcome>(capacity = requests.size)
        val jobs = requests.map { req ->
            feedScope.launch {
                // Give authoritative raw GitHub a short head start, while raw proxies (150ms) and CDNs (320ms)
                // still launch well inside FEED_RACE_GRACE_MS (1500ms) so fast CDNs never cut them off.
                val startDelayMs = feedRequestDelayMs(req.priority, req.authoritative, req.rawProxy)
                if (startDelayMs > 0L) delay(startDelayMs)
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
                ch.trySend(FeedFetchOutcome(result))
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
                val outcome = withTimeoutOrNull(remaining) { ch.receive() } ?: break
                received++
                val res = outcome.result ?: continue
                results.add(res)
                // The authoritative branch tip cannot be beaten by any CDN.
                if (res.authoritative) break
                if (graceDeadline == 0L) {
                    // Allow FEED_RACE_GRACE_MS for raw_proxy/authoritative sources without stalling the full 4.2s when raw is blocked.
                    graceDeadline = System.currentTimeMillis() + FEED_RACE_GRACE_MS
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

    private val HEX_DIGITS = "0123456789abcdef".toCharArray()

    private fun sha256Hex(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        val out = CharArray(digest.size * 2)
        for (i in digest.indices) {
            val v = digest[i].toInt() and 0xFF
            out[i * 2] = HEX_DIGITS[v ushr 4]
            out[i * 2 + 1] = HEX_DIGITS[v and 0x0F]
        }
        return String(out)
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
        if (scheme !in setOf(
                "vless", "vmess", "trojan", "ss",
                "hysteria2", "hy2", "hysteria",
                "tuic", "anytls", "shadowtls",
                "wireguard", "wg", "awg", "masque",
            )
        ) {
            return false
        }
        if (lower.contains("outline=1") || lower.contains("prefix=")) {
            return false
        }
        if (lower.contains("v2raynplus") || lower.contains("127.0.0.1") || lower.contains("@[")) {
            return false
        }
        val (parsedHost, _) = extractHostAndRemarksForHarvest(uri)
        if (isExcludedSelfHostOrSubnet(parsedHost)) {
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

    internal fun isBogusOrFragileConfig(profile: ProfileItem): Boolean {
        if (isByeDpiSosProfile(profile) || isWarpInWarpProfile(profile) || isAetherMasqueProfile(profile)) return false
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
        return type == EConfigType.HYSTERIA2 ||
            type == EConfigType.HYSTERIA ||
            type == EConfigType.TUIC ||
            type == EConfigType.WIREGUARD ||
            type == EConfigType.MASQUE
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
