package com.denvion.splitseal

import android.content.Context
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Discovers WCAHT RPC validators from the chain's gossip-backed validator view.
 *
 * The bootstrap URLs are recovery roots, not the permanent validator set. Every refresh asks
 * one reachable member for `/api/cluster/validators`, verifies each advertised RPC against its
 * own `/health`, and atomically replaces the active read pool. Learned URLs are cached so the
 * app can still find the network after an original bootstrap validator is retired.
 *
 * This intentionally discovers RPC only. A permissionless validator is not automatically a
 * Skyreach gateway: gateways hold key shares and require a separately authenticated/staked
 * service registry.
 */
object ValidatorDiscovery {
    private const val CHAIN_ID = 7789L
    private const val PREFS = "wcaht_validator_discovery"
    private const val CACHED_RPCS = "cached_rpc_urls"
    private const val REFRESH_SECONDS = 30L
    private const val CONNECT_TIMEOUT_MS = 2_500
    private const val READ_TIMEOUT_MS = 2_500
    private const val MAX_ACTIVE_RPCS = 16

    private val bootstrapUrls = listOf(
        "http://139.99.150.23:8901",
        "http://51.79.176.134:8901",
        "http://51.79.162.80:8901",
    )
    private val executor = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "wcaht-validator-discovery").apply { isDaemon = true }
    }
    private val probeExecutor = Executors.newFixedThreadPool(8) { task ->
        Thread(task, "wcaht-validator-probe").apply { isDaemon = true }
    }
    @Volatile private var started = false
    @Volatile private var activeUrls: List<String> = bootstrapUrls
    private lateinit var context: Context

    val rpcUrls: List<String> get() = activeUrls

    @Synchronized
    fun start(ctx: Context) {
        if (started) return
        context = ctx.applicationContext
        val cached = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(CACHED_RPCS, "")
            .orEmpty()
            .split(',')
            .mapNotNull(::normaliseRpcUrl)
        activeUrls = (cached + bootstrapUrls).distinct()
        started = true
        executor.scheduleWithFixedDelay(::refreshSafely, 0, REFRESH_SECONDS, TimeUnit.SECONDS)
    }

    /** Visible for deterministic tests and an explicit foreground refresh. */
    internal fun discoverOnce(): List<String> {
        val known = (activeUrls + bootstrapUrls).distinct()
        val advertised = LinkedHashSet<String>()
        var receivedMembership = false

        // One healthy node carries the gossip-derived view of the whole validator set. Try
        // learned nodes as well as bootstrap nodes so bootstrap retirement is non-disruptive.
        for (base in known) {
            val body = get200("$base/api/cluster/validators") ?: continue
            val root = runCatching { JSONObject(body) }.getOrNull() ?: continue
            val validators = root.optJSONArray("validators") ?: continue
            advertised += base // the source omits its own http_url by design
            for (i in 0 until validators.length()) {
                val validator = validators.optJSONObject(i) ?: continue
                if (!validator.optBoolean("is_online", false)) continue
                normaliseRpcUrl(validator.optString("http_url"))?.let(advertised::add)
            }
            receivedMembership = true
            break
        }

        // Keep cached/bootstrap candidates in the probe set. An endpoint is routed only after
        // it proves it is a voting WCAHT node on chain 7789; stale/offline nodes disappear from
        // the active snapshot automatically and are reconsidered on the next refresh.
        val candidates = (if (receivedMembership) advertised.toList() else known).take(MAX_ACTIVE_RPCS)
        val probes = candidates.associateWith { base ->
            probeExecutor.submit<Boolean> { isHealthyWcahtValidator(base) }
        }
        val healthy = candidates.filter { base ->
            runCatching { probes.getValue(base).get(4, TimeUnit.SECONDS) }.getOrDefault(false)
        }
        return if (healthy.isNotEmpty()) healthy else activeUrls
    }

    private fun refreshSafely() {
        runCatching {
            val refreshed = discoverOnce()
            if (refreshed.isNotEmpty()) {
                activeUrls = refreshed
                context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit()
                    .putString(CACHED_RPCS, refreshed.joinToString(","))
                    .apply()
            }
        }
    }

    private fun isHealthyWcahtValidator(base: String): Boolean {
        val body = get200("$base/health") ?: return false
        val health = runCatching { JSONObject(body) }.getOrNull() ?: return false
        val chainId = health.optJSONObject("consensus_clock")?.optLong("evm_chain_id", -1L) ?: -1L
        val node = health.optJSONObject("node")
        return health.optString("status") == "ok" &&
            chainId == CHAIN_ID &&
            node?.optBoolean("is_voting_validator", false) == true &&
            health.optLong("finalized_slot", 0L) > 0L
    }

    private fun get200(url: String): String? = try {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            useCaches = false
        }
        if (connection.responseCode == 200) {
            connection.inputStream.bufferedReader().use { it.readText() }
        } else null
    } catch (_: Exception) {
        null
    }

    private fun normaliseRpcUrl(raw: String): String? {
        return try {
            if (raw.isBlank()) return null
            val uri = URI(raw.trim().trimEnd('/'))
            if (uri.scheme !in setOf("http", "https") || uri.userInfo != null || uri.host.isNullOrBlank()) return null
            if (uri.port !in 1024..65535) return null
            "${uri.scheme}://${formatHost(uri.host)}:${uri.port}"
        } catch (_: Exception) {
            null
        }
    }

    private fun formatHost(host: String): String = if (':' in host && !host.startsWith("[")) "[$host]" else host
}
