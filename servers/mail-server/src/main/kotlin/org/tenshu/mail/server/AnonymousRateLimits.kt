package org.tenshu.mail.server

import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.plugins.origin
import io.ktor.server.response.header
import io.ktor.server.response.respond
import java.net.Inet6Address
import java.net.InetAddress
import kotlin.math.ceil

/**
 * Per-client budgets on the routes that carry no credential (`docs/proposals/mail-private-email-service.md`
 * §3.10 *M1b-1 as built*): reading a mailbox or inbox, fetching a chunk, and acking.
 *
 * Those routes are anonymous by design: the address or inbox id is the capability, and this server
 * never learns who reads. An id cannot be guessed (128 random bits), so the budgets are not there to
 * stop enumeration. They bound what one source can make this box do: a 1 MiB chunk read per request,
 * a SQLite write per ack.
 *
 * [read] covers `GET /mail/{address}`, `GET /inbox/{inboxId}` and `GET /inbox/{inboxId}/{seq}/{index}`;
 * [ack] covers `POST /mail/{address}/ack` and `POST /inbox/{inboxId}/ack`. One budget per family, so
 * a client cannot spread its load over the M0 and M1 routes to double it.
 *
 * ⚠ Keyed on the forwarded client address, so it needs `XForwardedHeaders`, which the module installs
 * whenever either budget is on. Caddy is the only ingress in the deployment and replaces any
 * `X-Forwarded-For` a client sends; a dev bind with no proxy keys on the socket peer.
 */
class AnonymousRateLimits(
    val read: ClientRateLimiter?,
    val ack: ClientRateLimiter?,
) {
    val enabled: Boolean get() = read != null || ack != null

    companion object {
        /** No budgets: the routing functions' default, so a test that mounts them alone is unbudgeted. */
        val OFF = AnonymousRateLimits(read = null, ack = null)

        fun fromConfig(config: MailServerConfig, nowMs: () -> Long = System::currentTimeMillis) = AnonymousRateLimits(
            read = config.readRateLimitPerMinute.takeIf { it > 0 }
                ?.let { ClientRateLimiter(limit = it, periodMs = 60_000L, nowMs = nowMs) },
            ack = config.ackRateLimitPerMinute.takeIf { it > 0 }
                ?.let { ClientRateLimiter(limit = it, periodMs = 60_000L, nowMs = nowMs) },
        )
    }
}

/**
 * Per-client token bucket: [limit] requests, refilled continuously over [periodMs]. The same class as
 * the relay's `ClientRateLimiter` (this module depends on nothing of the relay's, so it is a copy).
 *
 * ⚠⚠ Not Ktor's `RateLimit` plugin: its registry is not bounded by size, so a caller rotating source
 * addresses grows it at the request rate. This map is access-ordered and capped at [maxTrackedKeys].
 * The eviction fails open for the evicted key, which only a caller holding more sources than that can
 * exploit, and they already get `limit × sources`.
 *
 * ⚠⚠ The key is a client address (or /64) and **must never be logged** (`docs/how-to/server-logging.md`).
 * Nothing here logs, and [Decision.Limited] carries no key.
 */
class ClientRateLimiter(
    private val limit: Int,
    private val periodMs: Long,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val maxTrackedKeys: Int = DEFAULT_MAX_TRACKED_KEYS,
) {
    init {
        require(limit > 0) { "limit must be positive; disable the limiter by not constructing it" }
        require(periodMs > 0) { "periodMs must be positive" }
        require(maxTrackedKeys > 0) { "maxTrackedKeys must be positive" }
    }

    sealed interface Decision {
        data object Allowed : Decision

        /** Over budget: answer `429` with `Retry-After: [retryAfterSeconds]`. */
        data class Limited(val retryAfterSeconds: Long) : Decision
    }

    private class Bucket(var tokens: Double, var lastRefillMs: Long)

    private val tokensPerMs: Double = limit.toDouble() / periodMs

    private val buckets = object : LinkedHashMap<String, Bucket>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Bucket>): Boolean =
            size > maxTrackedKeys
    }

    /** Spend one token for [key] if it has one. */
    fun tryAcquire(key: String): Decision = synchronized(buckets) {
        val now = nowMs()
        val bucket = buckets.getOrPut(key) { Bucket(tokens = limit.toDouble(), lastRefillMs = now) }
        val elapsedMs = now - bucket.lastRefillMs
        if (elapsedMs > 0) {
            bucket.tokens = minOf(limit.toDouble(), bucket.tokens + elapsedMs * tokensPerMs)
            bucket.lastRefillMs = now
        }
        if (bucket.tokens >= 1.0) {
            bucket.tokens -= 1.0
            Decision.Allowed
        } else {
            val waitMs = (1.0 - bucket.tokens) / tokensPerMs
            Decision.Limited(retryAfterSeconds = maxOf(1L, ceil(waitMs / 1_000.0).toLong()))
        }
    }

    /** How many sources the map holds; for the bound's test only. */
    internal val trackedKeyCount: Int get() = synchronized(buckets) { buckets.size }

    companion object {
        const val DEFAULT_MAX_TRACKED_KEYS: Int = 10_000
    }
}

/**
 * Spend one token for this call's client network and, when over budget, answer `429` with
 * `Retry-After` and return true; the caller then returns. A null limiter (the budget is off) never refuses.
 */
suspend fun ClientRateLimiter?.refuseIfLimited(call: ApplicationCall): Boolean {
    val limited = this?.tryAcquire(clientNetworkKey(call.request.origin.remoteAddress))
        as? ClientRateLimiter.Decision.Limited ?: return false
    call.response.header(HttpHeaders.RetryAfter, limited.retryAfterSeconds.toString())
    call.respond(HttpStatusCode.TooManyRequests, "rate limited")
    return true
}

/**
 * The bucket key for a client address: an IPv4 address as is, an IPv6 address by its /64, the
 * smallest block an ISP hands one customer (a per-address key would give one host 2^64 budgets).
 *
 * ⚠ Never resolves a name: only a string containing `:` is parsed, and it is parsed bracketed, so
 * `InetAddress` reads it as an IPv6 literal and throws on a bad one instead of asking DNS. Anything
 * unparseable is returned unchanged.
 */
fun clientNetworkKey(address: String): String {
    if (':' !in address) return address
    val literal = address.removePrefix("[").substringBefore(']').substringBefore('%')
    val parsed = try {
        InetAddress.getByName("[$literal]")
    } catch (_: Exception) {
        return address
    }
    if (parsed !is Inet6Address) return parsed.hostAddress
    return parsed.address.copyOfRange(0, 8).joinToString(separator = "", postfix = "/64") { "%02x".format(it) }
}
