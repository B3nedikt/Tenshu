package org.tenshu.mail.server

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The deployment in `deploy/ovh-mail/stack/` against the server it deploys
 * (`mail-private-email-service.md` §3.10 *M1b-1 as built*).
 */
class MailDeploymentFilesTest {

    private val compose by lazy { repoFile("deploy/ovh-mail/stack/docker-compose.yml").readText() }
    private val caddyfile by lazy { repoFile("deploy/ovh-mail/stack/Caddyfile").readText() }

    /**
     * ⚠⚠ A variable [MailServerConfig] reads but compose does not pass is inert in production:
     * `--env-file` feeds substitution only, and the container gets exactly its `environment:` block.
     * The twin of the relay's and commerce's `ComposeEnvPassthroughTest`.
     */
    @Test
    fun everyVariableTheServerReadsIsPassedByCompose() {
        val read = Regex("""getenv\("([A-Z0-9_]+)"\)""")
            .findAll(repoFile("servers/mail-server/src/main/kotlin/org/tenshu/mail/server/MailServerConfig.kt").readText())
            .map { it.groupValues[1] }
            .toSortedSet() +
            Regex("""text\("([A-Z0-9_]+)"\)""")
                .findAll(repoFile("servers/mail-server/src/main/kotlin/org/tenshu/mail/server/MailServerConfig.kt").readText())
                .map { it.groupValues[1] }
        assertTrue("DATABASE_URL" in read && "EDGE_CREDENTIAL_SHA256" in read, "the getenv regex has rotted: $read")
        val declared = serviceEnvKeys("mail")
        val missing = read - declared
        assertTrue(
            missing.isEmpty(),
            "MailServerConfig reads $missing but the compose `mail` service never passes them, so deploy.env " +
                "cannot set them. Add each as `VAR: \"\${VAR:-}\"`.",
        )
    }

    /** ⚠⚠ Unset is the in-memory store, which loses the registry and every queued message on a restart. */
    @Test
    fun theDatabaseIsAFileOnTheDataVolume() {
        assertTrue("""DATABASE_URL: "jdbc:sqlite:/data/mail.db"""" in compose, "DATABASE_URL must name /data/mail.db")
        assertTrue(":/data\n" in compose, "/data must be a bind mount of the data volume")
        assertTrue("""DEV_MODE: "${'$'}{MAIL_DEV_MODE:-false}"""" in compose, "DEV_MODE must default to false")
        val mailService = compose.substringAfter("\n  mail:\n").substringBefore("\n  caddy:\n")
        assertTrue("ports:" !in mailService, "the mail container must publish no port: only Caddy may reach it")
    }

    /**
     * ⚠⚠ Every path on this server carries an address or an inbox id, and both are capabilities. So
     * every log Caddy writes must drop the URI outright, and its headers (bearer credentials), and
     * like every Caddy log of ours it writes no client address.
     */
    @Test
    fun everyCaddyLogDropsTheUriAndTheHeaders() {
        // Each filter, up to the end of the top-level block it sits in (the filters nest `{ }` of their own).
        val filters = caddyfile.split("format filter {").drop(1).map { it.substringBefore("\n}\n").substringBefore("\n\tlog ") }
        assertEquals(3, filters.size, "expected the default log's, the error log's and the access log's filter")
        for (filter in filters) {
            assertTrue(Regex("""request>uri delete""").containsMatchIn(filter), "a log keeps the URI:\n$filter")
            assertTrue(Regex("""request>headers delete""").containsMatchIn(filter), "a log keeps the headers:\n$filter")
            assertTrue("request>remote_port delete" in filter, "a log keeps the source port:\n$filter")
            // No client address, full or masked, unless the incident switch is set (server-logging.md).
            for (field in listOf("remote_ip", "client_ip")) {
                assertTrue("request>$field {\$INCIDENT_IP_FILTER:delete}" in filter, "a log keeps $field:\n$filter")
            }
            assertTrue("ip_mask" !in filter, "a log masks an address instead of deleting it:\n$filter")
            // The redirect's access line lands in the default log; its `Location` repeats the URI.
            assertTrue("resp_headers delete" in filter, "a log keeps the response headers:\n$filter")
            // The `error` field of an aborted response names the connection, client address and port
            // included, outside the request object: `write tcp 172.18.0.3:443->203.0.113.4:51234: …`.
            val rule = Regex("""(?m)^\s*error regexp "([^"]+)" "([^"]*)"""").find(filter)
                ?: error("a log keeps the connection in its `error` field:\n$filter")
            for (error in listOf(
                "writing: write tcp 172.18.0.3:443->203.0.113.4:51234: write: broken pipe",
                "readfrom tcp [fdd0:d9b4:ef32:3::3]:443->[2001:db8:1:2::5]:40001: write: connection reset by peer",
            )) {
                val logged = Regex(rule.groupValues[1]).replace(error, rule.groupValues[2])
                assertTrue("203.0.113.4" !in logged && "2001:db8" !in logged, "the client's address survives: $logged")
            }
        }
        assertTrue("multi_regexp" !in caddyfile && "request>uri regexp" !in caddyfile, "the URI is deleted, never rewritten")
        // Every log Caddy writes goes through one of those three filters. ⚠ The default logger is one:
        // reverse_proxy's WARN on an aborted response carries the whole request.
        val logs = Regex("""(?m)^\s*log\b""").findAll(caddyfile).count()
        assertEquals(3, logs, "a `log` directive was added: give it the same filter (default, errors, access)")
        assertTrue("exclude http.log.error" in caddyfile, "the error log must leave the default logger")
        assertTrue("import access_log mail" in caddyfile)
    }

    @Test
    fun caddyTakesTheLargestBodyTheServerTakes() {
        val size = Regex("""max_size (\d+)MiB""").find(caddyfile)?.groupValues?.get(1)?.toLong()
            ?: fail("no `max_size <n>MiB` in the Caddyfile")
        val largest = RequestBodyLimits.LARGE_ROUTES.maxBy { it.value }
        assertTrue(size * 1024 * 1024 >= largest.value, "Caddy's ${size}MiB would refuse what `${largest.key}` takes")
    }

    /** Keys of the `environment:` mapping inside a compose service, by indentation. */
    private fun serviceEnvKeys(service: String): Set<String> {
        val lines = compose.lines()
        val serviceAt = lines.indexOfFirst { it == "  $service:" }
        require(serviceAt >= 0) { "no `  $service:` service in the compose file" }
        val envAt = lines.drop(serviceAt).indexOfFirst { it == "    environment:" }
        require(envAt >= 0) { "the $service service declares no `environment:` block" }
        return lines.drop(serviceAt + envAt + 1)
            .takeWhile { it.isBlank() || it.startsWith("      ") }
            .mapNotNull { Regex("""^ {6}([A-Z0-9_]+):""").find(it)?.groupValues?.get(1) }
            .toSortedSet()
    }

    private fun repoFile(relative: String): File {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null) {
            val candidate = File(dir, relative)
            if (candidate.isFile) return candidate
            dir = dir.parentFile
        }
        fail("could not find $relative walking up from ${System.getProperty("user.dir")}")
    }
}
