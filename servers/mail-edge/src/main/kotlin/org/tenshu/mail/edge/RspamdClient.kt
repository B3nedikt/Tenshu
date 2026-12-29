package org.tenshu.mail.edge

import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.future.await
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.tenshu.mail.common.MAX_DMARC_DOMAIN_LENGTH

/**
 * rspamd's `/checkv2`, over loopback (§3.10 *How a message passes the edge*, step 4). The message
 * goes in the request body, from memory; the session's facts go in rspamd's request headers
 * (`IP`, `Helo`, `Hostname`, `From`, one `Rcpt` per recipient), so SPF is checked against the real
 * client Postfix named in `XFORWARD`, not against Postfix itself.
 *
 * What the edge takes from the answer:
 *  - the `action`: `reject` refuses the message, `soft reject` defers it, `add header` and
 *    `rewrite subject` file it as suspected spam (D14), anything else accepts it;
 *  - the score;
 *  - SPF, DKIM, DMARC and ARC, read from rspamd's own symbols ([verdictsOf]), and the domain a DMARC pass is for.
 *
 * ⚠ The JDK's client, not ktor's: ktor joins repeated request headers into one comma-separated
 * value, and rspamd reads each `Rcpt` header as one address. ⚠⚠ Over HTTP/1.1 ([http]).
 * ⚠⚠ rspamd is configured to keep nothing (§3.10 *rspamd, configured to keep nothing*); that
 * configuration is M1b-4's, on the box.
 */
class RspamdClient(
    baseUrl: String,
    private val timeout: Duration = Duration.ofSeconds(60),
    private val http: HttpClient = HttpClient.newBuilder()
        // ⚠⚠ HTTP/1.1: the JDK's default asks a plain-HTTP server to upgrade to h2c, and rspamd 3.8 then
        // reads an empty body and answers `reject` (COMPLETELY_EMPTY) for every message. Found by
        // PostfixContainerTest against real rspamd; FakeRspamd now refuses an empty body too.
        .version(HttpClient.Version.HTTP_1_1)
        .connectTimeout(Duration.ofSeconds(5))
        // rspamd is on loopback: never through a proxy the environment names.
        .proxy(java.net.ProxySelector.of(null))
        .build(),
) : SpamFilter {

    private val uri = URI.create(baseUrl.trimEnd('/') + "/checkv2")

    override suspend fun check(raw: ByteArray, facts: SessionFacts): SpamVerdict {
        val request = HttpRequest.newBuilder(uri)
            .timeout(timeout)
            .header("Content-Type", "application/octet-stream")
            .header("From", facts.mailFrom)
            .apply {
                facts.clientAddress?.let { header("IP", it) }
                // The client's own words: one that no header can carry is left out, not a message deferred for days.
                facts.helo?.takeIf(::isHeaderText)?.let { header("Helo", it) }
                facts.clientName?.takeIf(::isHeaderText)?.let { header("Hostname", it) }
                facts.recipients.forEach { header("Rcpt", it) }
            }
            .POST(HttpRequest.BodyPublishers.ofByteArray(raw))
            .build()
        val response = try {
            http.sendAsync(request, HttpResponse.BodyHandlers.ofString()).await()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw EdgeUnavailable(e)
        }
        if (response.statusCode() != 200) throw EdgeUnavailable()
        return try {
            parseRspamdReply(response.body())
        } catch (e: Exception) {
            throw EdgeUnavailable(e)
        }
    }
}

private fun isHeaderText(value: String): Boolean = value.all { it.code in 0x20..0x7E }

/** Reads rspamd's `/checkv2` JSON. Throws on a reply with no action or score. */
internal fun parseRspamdReply(text: String): SpamVerdict {
    val root = Json.parseToJsonElement(text).jsonObject
    val action = when (root["action"]?.jsonPrimitive?.contentOrNull) {
        "reject" -> SpamVerdict.Action.REJECT
        "soft reject" -> SpamVerdict.Action.SOFT_REJECT
        "add header", "rewrite subject" -> SpamVerdict.Action.SUSPECT
        // `greylist` is off on this edge (it would delay every first message); if it ever comes back
        // it is not a reason to refuse or to file as spam.
        "no action", "greylist" -> SpamVerdict.Action.ACCEPT
        else -> error("rspamd gave no action")
    }
    val score = root["score"]?.jsonPrimitive?.doubleOrNull ?: error("rspamd gave no score")
    val symbols = root["symbols"] as? JsonObject ?: JsonObject(emptyMap())
    val v = verdictsOf(symbols.keys)
    return SpamVerdict(action, score, spf = v.spf, dkim = v.dkim, dmarc = v.dmarc, dmarcDomain = if (v.dmarc == "pass") dmarcDomainOf(symbols) else "", arc = v.arc)
}

/**
 * The domain of a DMARC pass: the first option of rspamd's symbol, the domain whose policy it applied (the `From`
 * domain, or its organisational domain when only that one has a policy). Empty when rspamd named none, and then no
 * device shows the sender as verified.
 */
private fun dmarcDomainOf(symbols: JsonObject): String =
    DMARC_PASSES.firstNotNullOfOrNull { symbols[it] as? JsonObject }
        ?.let { (it["options"] as? JsonArray)?.firstOrNull() as? JsonPrimitive }
        ?.contentOrNull?.trim()?.lowercase()?.takeIf { it.length <= MAX_DMARC_DOMAIN_LENGTH }.orEmpty()

private val DMARC_PASSES = listOf("DMARC_POLICY_ALLOW", "DMARC_POLICY_ALLOW_WITH_FAILURES")

internal class AuthVerdicts(val spf: String, val dkim: String, val dmarc: String, val arc: String)

/**
 * SPF, DKIM, DMARC and ARC from rspamd's symbol names, in the words the sealed header uses (`pass`,
 * `fail`, `softfail`, `neutral`, `none`, `temperror`, `permerror`).
 *
 * ⚠⚠ DMARC `pass` comes from `DMARC_POLICY_ALLOW` alone (and its `_WITH_FAILURES` form, which
 * still passed): a DMARC pass is what shows a sender as verified on every device (§3.10 *Spam and
 * sender trust*), so a symbol this code does not know is never a pass.
 */
internal fun verdictsOf(symbols: Set<String>): AuthVerdicts {
    fun first(vararg pairs: Pair<String, String>): String = pairs.firstOrNull { it.first in symbols }?.second ?: "none"
    val spf = first(
        "R_SPF_FAIL" to "fail",
        "R_SPF_SOFTFAIL" to "softfail",
        "R_SPF_PERMFAIL" to "permerror",
        "R_SPF_DNSFAIL" to "temperror",
        "R_SPF_NEUTRAL" to "neutral",
        "R_SPF_ALLOW" to "pass",
    )
    val dkim = first(
        "R_DKIM_REJECT" to "fail",
        "R_DKIM_PERMFAIL" to "permerror",
        "R_DKIM_TEMPFAIL" to "temperror",
        "R_DKIM_ALLOW" to "pass",
    )
    val dmarc = first(
        "DMARC_POLICY_REJECT" to "fail",
        "DMARC_POLICY_QUARANTINE" to "fail",
        "DMARC_POLICY_SOFTFAIL" to "fail",
        "DMARC_BAD_POLICY" to "permerror",
        "DMARC_DNSFAIL" to "temperror",
        "DMARC_POLICY_ALLOW_WITH_FAILURES" to "pass",
        "DMARC_POLICY_ALLOW" to "pass",
    )
    val arc = first(
        "ARC_REJECT" to "fail",
        "ARC_INVALID" to "fail",
        "ARC_DNSFAIL" to "temperror",
        "ARC_ALLOW" to "pass",
    )
    return AuthVerdicts(spf, dkim, dmarc, arc)
}
