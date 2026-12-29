package org.tenshu.mail.testedge

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import java.io.File
import kotlinx.coroutines.runBlocking
import org.tenshu.core.common.security.createDefaultSyncCryptoManager
import org.tenshu.core.common.util.nextSecureRandomBytes
import org.tenshu.core.common.util.toHexLower
import org.tenshu.mail.common.InboxEnvelope
import org.tenshu.mail.common.append
import org.tenshu.mail.common.sealInboxDelivery
import org.tenshu.mail.mime.MailMime

/**
 * Delivers `.eml` files to a registered address through a mail server's inbox, as the edge would
 * (`docs/proposals/mail-private-email-service.md` §3.10, M1a). Run against a local server:
 *
 * ```
 * ./gradlew :mail-test-edge:run --args="--to ana@tenshu.example message.eml"
 * ```
 *
 * Options: `--server` (default `http://127.0.0.1:8083`), `--credential` (default `dev-edge`, what
 * a dev-mode server accepts), `--to` (required), `--from` (the SMTP `MAIL FROM`), `--dmarc`
 * (the SPF, DKIM and DMARC results alike: `pass` by default, `fail` shows a failed check),
 * `--spam` (files it as suspected spam).
 * An mbox is not split: one file, one message.
 */
fun main(args: Array<String>) {
    val options = parse(args) ?: run {
        System.err.println("usage: mail-test-edge [--server URL] [--credential C] --to ADDRESS [--from ADDRESS] [--dmarc pass|fail|none] [--spam] FILE.eml...")
        kotlin.system.exitProcess(2)
    }
    val crypto = createDefaultSyncCryptoManager()
    HttpClient(CIO).use { http ->
        val edge = RestMailEdgeClient(options.server, http, options.credential)
        runBlocking {
            val registration = edge.lookup(options.to) ?: run {
                System.err.println("No inbox is registered for ${options.to}: a real edge would answer 550.")
                kotlin.system.exitProcess(1)
            }
            for (file in options.files) {
                val raw = File(file).readBytes()
                val delivery = sealInboxDelivery(
                    crypto = crypto,
                    raw = raw,
                    inboxId = registration.inboxId,
                    keyId = registration.keyId,
                    publicKey = registration.publicKey,
                    envelope = InboxEnvelope(
                        mailFrom = options.from,
                        rcptTo = options.to,
                        spf = options.dmarc,
                        dkim = options.dmarc,
                        dmarc = options.dmarc,
                        // The domain an honest check judges, or a device shows no pass.
                        dmarcDomain = if (options.dmarc == "pass") {
                            MailMime.readHeaders(raw).from.firstOrNull()?.address.orEmpty().substringAfterLast('@', "")
                        } else {
                            ""
                        },
                        spamScore = if (options.spam) 8.0 else 0.0,
                        spam = options.spam,
                    ),
                    arrivedAt = System.currentTimeMillis(),
                )
                val seq = edge.append(registration.inboxId, nextSecureRandomBytes(16).toHexLower(), delivery)
                println("$file: queued as $seq (${delivery.chunks.size} chunks)")
            }
        }
    }
}

private class Options(
    val server: String,
    val credential: String,
    val to: String,
    val from: String,
    val dmarc: String,
    val spam: Boolean,
    val files: List<String>,
)

private fun parse(args: Array<String>): Options? {
    var server = "http://127.0.0.1:8083"
    var credential = "dev-edge"
    var to: String? = null
    var from = "sender@internet.example"
    var dmarc = "pass"
    var spam = false
    val files = ArrayList<String>()
    var i = 0
    while (i < args.size) {
        when (val a = args[i]) {
            "--server" -> server = args.getOrNull(++i) ?: return null
            "--credential" -> credential = args.getOrNull(++i) ?: return null
            "--to" -> to = args.getOrNull(++i)?.trim()?.lowercase() ?: return null
            "--from" -> from = args.getOrNull(++i) ?: return null
            "--dmarc" -> dmarc = args.getOrNull(++i) ?: return null
            "--spam" -> spam = true
            else -> if (a.startsWith("--")) return null else files += a
        }
        i++
    }
    return Options(server, credential, to ?: return null, from, dmarc, spam, files.takeIf { it.isNotEmpty() } ?: return null)
}
