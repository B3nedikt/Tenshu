package org.tenshu.mail.proxy

import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.util.Hashtable
import javax.naming.directory.InitialDirContext
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible

/**
 * [MailServerLookup] on the desktop: DNS through the JDK's DNS provider (the system's resolvers),
 * HTTPS through `HttpsURLConnection`, with the JDK's own certificate checks.
 *
 * ⚠ The DNS provider is the `jdk.naming.dns` module, which a packaged app has only if its runtime
 * lists it (`control-desktop`'s `modules(…)`). Without it every DNS answer is empty, which reads as
 * "nothing found", not as a failure.
 */
class JvmMailServerLookup(
    private val timeoutMs: Int = 3_000,
) : MailServerLookup {

    override suspend fun mx(domain: String): List<String> = runInterruptible(Dispatchers.IO) {
        records(domain, "MX").mapNotNull { record ->
            // "10 aspmx.l.google.com."
            val parts = record.trim().split(Regex("\\s+"))
            val preference = parts.getOrNull(0)?.toIntOrNull() ?: return@mapNotNull null
            val host = parts.getOrNull(1)?.trimEnd('.')?.lowercase()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            preference to host
        }.sortedBy { it.first }.map { it.second }
    }

    override suspend fun srv(name: String): List<SrvRecord> = runInterruptible(Dispatchers.IO) {
        records(name, "SRV").mapNotNull { record ->
            // "0 1 993 imap.example.org."
            val parts = record.trim().split(Regex("\\s+"))
            if (parts.size < 4) return@mapNotNull null
            val priority = parts[0].toIntOrNull() ?: return@mapNotNull null
            val port = parts[2].toIntOrNull() ?: return@mapNotNull null
            priority to SrvRecord(parts[3].trimEnd('.').lowercase(), port)
        }.sortedBy { it.first }.map { it.second }
    }

    override suspend fun fetch(httpsUrl: String, maxBytes: Int): String? = runInterruptible(Dispatchers.IO) {
        runCatching {
            var url = URI(httpsUrl).toURL()
            repeat(MAX_REDIRECTS + 1) {
                if (url.protocol != "https") return@runCatching null
                val connection = url.openConnection() as HttpsURLConnection
                connection.instanceFollowRedirects = false
                connection.connectTimeout = timeoutMs
                connection.readTimeout = timeoutMs
                connection.setRequestProperty("Accept", "application/xml, text/xml")
                try {
                    when (connection.responseCode) {
                        HttpURLConnection.HTTP_OK -> return@runCatching connection.inputStream.use { input ->
                            // A read timeout is per read: a server trickling bytes is held to this instead.
                            val deadline = System.nanoTime() + timeoutMs * 2_000_000L
                            val out = ByteArrayOutputStream()
                            val buffer = ByteArray(8 * 1024)
                            while (true) {
                                val n = input.read(buffer)
                                if (n < 0) break
                                if (out.size() + n > maxBytes || System.nanoTime() > deadline) return@runCatching null
                                out.write(buffer, 0, n)
                            }
                            out.toString(Charsets.UTF_8)
                        }
                        in 301..308 -> {
                            val location = connection.getHeaderField("Location") ?: return@runCatching null
                            url = url.toURI().resolve(location).toURL()
                        }
                        else -> return@runCatching null
                    }
                } finally {
                    connection.disconnect()
                }
            }
            null
        }.getOrNull()
    }

    private fun records(name: String, type: String): List<String> = try {
        val env = Hashtable<String, String>().apply {
            put("java.naming.factory.initial", "com.sun.jndi.dns.DnsContextFactory")
            put("com.sun.jndi.dns.timeout.initial", timeoutMs.toString())
            // One try per resolver: the whole search has its own deadline (`MailServerDiscovery`).
            put("com.sun.jndi.dns.timeout.retries", "0")
        }
        val context = InitialDirContext(env)
        try {
            val attribute = context.getAttributes("dns:/$name", arrayOf(type)).get(type) ?: return emptyList()
            (0 until attribute.size()).mapNotNull { attribute.get(it)?.toString() }
        } finally {
            context.close()
        }
    } catch (_: Exception) {
        emptyList()
    } catch (_: LinkageError) {
        // The DNS provider's module is not in this runtime.
        emptyList()
    }

    private companion object {
        const val MAX_REDIRECTS = 3
    }
}
