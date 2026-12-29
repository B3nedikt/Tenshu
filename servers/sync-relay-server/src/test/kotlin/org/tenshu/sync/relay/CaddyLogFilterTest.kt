package org.tenshu.sync.relay

import io.ktor.server.application.Application
import io.ktor.server.application.plugin
import io.ktor.server.routing.RoutingRoot
import io.ktor.server.routing.getAllRoutes
import io.ktor.server.routing.path
import io.ktor.server.testing.testApplication
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * ⚠⚠ **No Caddy access log names a capability** (relay-metadata-minimisation F4;
 * `docs/how-to/server-logging.md`). The `request>uri` filters in the repo's Caddyfiles are a
 * hand-kept rule list; this test is what keeps them honest.
 *
 * It walks the relay's **real** Ktor route tree (and the apex SPA's routes in `RuntimeApp.tsx`),
 * builds a concrete request path for every route that takes a path parameter, runs it through every
 * `format filter` block of every Caddyfile that fronts the relay or the apex — the rules applied in
 * order with `java.util.regex`, which treats the RE2 subset used there the same way — and asserts
 * that no capability survives. Also for the variants Ktor still routes but an anchored rule cannot
 * see (`//share/<id>`, `/%73hare/<id>`, a percent-encoded id) and with a query string. And the
 * other direction: a route with no parameter must come out of the filter unchanged, so a rule
 * cannot quietly eat a constant route (`/sync/content/declare` read as a content ref).
 *
 * A new path parameter fails here until it is given an example in [relayParams] / [apexParams] —
 * which is the moment to decide whether it is a capability.
 */
class CaddyLogFilterTest {

    private class Param(val example: String, val secret: Boolean)

    // Realistic values: the shapes clients mint, at their real lengths. The capability ones are what
    // the backstop's `{20,}` bound is measured against.
    private val relayParams = mapOf(
        "shareId" to Param("aB3_-xYz09QwErTyUiOpAs", secret = true), // 16 random bytes, base64url (22)
        "ref" to Param("blob-" + "0123456789abcdef".repeat(4), secret = true), // REF_PATTERN (69)
        "inviteId" to Param("1a2b3c4d5e6f708192a3b4c5d6e7f801", secret = true), // 32 hex
        "address" to Param("fedcba98765432100123456789abcdef", secret = true), // 32 hex
        "sessionId" to Param("00112233445566778899aabbccddeeff", secret = true), // 32 hex
        "chunkIndex" to Param("7", secret = false),
        "direction" to Param("up", secret = false),
    )

    private val apexParams = mapOf(
        "shareId" to Param("Zz9_-QwErTyUiOpAsDfGhJ", secret = true),
        "deviceId" to Param("3f2b8c1e-9a4d-4e6f-8b21-7c5d0e9a1f34", secret = true),
        "appId" to Param("drive", secret = false),
        "productId" to Param("storage-100", secret = false),
    )

    /**
     * The Caddyfiles in front of the relay or the apex. `servers/commerce-service/Caddyfile` is not one: no
     * production commerce route takes a path parameter (only the dev-only fake Stripe checkout).
     */
    private val caddyfiles = listOf(
        "servers/sync-relay-server/Caddyfile",
        "web/apex/Caddyfile",
        "deploy/scaleway-dev/stack/Caddyfile",
    )

    @Test
    fun noCaddyAccessLogKeepsACapabilityFromAnyRoute() {
        val relay = relayRouteTemplates()
        assertTrue(relay.any { it.startsWith("/share/{shareId}") }, "the route walk found no share route: $relay")
        val apex = apexRouteTemplates()
        assertTrue("/s/{shareId}" in apex, "RuntimeApp.tsx parse found no share route: $apex")

        val concrete = relay.filter { '{' in it }.map { concretise(it, relayParams) } +
            apex.filter { '{' in it }.map { concretise(it, apexParams) }
        val constant = relay.filterNot { '{' in it } + apex.filterNot { '{' in it }

        for (caddyfile in caddyfiles) {
            val filters = uriFilters(repoFile(caddyfile))
            for ((index, filter) in filters.withIndex()) {
                val where = "$caddyfile, filter #${index + 1}"
                for ((path, secrets) in concrete) {
                    for (variant in variants(path, secrets)) {
                        val logged = filter.apply(variant)
                        for (secret in secrets) {
                            // Not even a fragment: drop the first char (the encoded variants change it).
                            val probe = secret.drop(1).take(LOG_ID_PREFIX)
                            assertTrue(probe !in logged, "$where logs `$logged` for `$variant` — the id survives")
                        }
                    }
                }
                for (path in constant) {
                    assertEquals(path, filter.apply(path), "$where rewrites the constant route $path")
                }
            }
        }
    }

    /**
     * ⚠⚠ **Every log Caddy writes is filtered**, the default logger (stdout, so `docker logs`)
     * included: `reverse_proxy` logs a WARN carrying the whole request object, URI and headers,
     * whenever a client drops a response half-way. A `log` with no `format filter` would write that
     * object raw, which the route check above never sees, because it reads only the filters that exist.
     * So: every `log` block holds a filter, and each filter deletes both addresses (behind the
     * incident switch, whose default must stay `delete`), drops the source port and every request and
     * response header, rewrites the URI, and rewrites the `error` field, whose Go text names the
     * connection (`write tcp 172.18.0.3:443->203.0.113.4:51234: …`) outside the request object.
     * ⚠ Response headers count in the default log too: the plain-HTTP redirect's access line lands
     * there, and its `Location` repeats the whole URI with its query.
     */
    @Test
    fun everyCaddyLogIsFiltered() {
        val errors = listOf(
            "writing: write tcp 172.18.0.3:443->203.0.113.4:51234: write: broken pipe",
            "readfrom tcp [fdd0:d9b4:ef32:1::3]:443->[2001:db8:1:2::5]:40001: write: connection reset by peer",
        )
        for (caddyfile in caddyfiles + "servers/commerce-service/Caddyfile" + "deploy/ovh-mail/stack/Caddyfile") {
            val text = repoFile(caddyfile).readLines().filterNot { it.trim().startsWith("#") }.joinToString("\n")
            // A bare `log` (or `log <name>` with no block) turns on an access log with Caddy's default
            // encoder, every address in it, and the block search below would never see it.
            for (line in text.lines().filter { tokens(it.trim()).firstOrNull() == "log" }) {
                assertTrue(line.trimEnd().endsWith("{"), "$caddyfile: `${line.trim()}` opens a log with no filter block")
            }
            val logs = blocks(text, Regex("""(?m)^\s*log(\s[^{\n]*)?\{"""))
            assertTrue(logs.size >= 3, "$caddyfile: expected the default, error and access logs, found ${logs.size}")
            assertTrue(Regex("""(?m)^\s*log default \{""").containsMatchIn(text), "$caddyfile: no `log default` block")
            for ((index, log) in logs.withIndex()) {
                val where = "$caddyfile, log #${index + 1}"
                val filter = blocks(log, Regex("""format filter \{""")).singleOrNull() ?: fail("$where has no `format filter`")
                for (rule in listOf(
                    "request>headers delete", "request>remote_port delete", "resp_headers delete",
                    "request>remote_ip {\$INCIDENT_IP_FILTER:delete}", "request>client_ip {\$INCIDENT_IP_FILTER:delete}",
                    "request>uri ",
                )) {
                    assertTrue(rule in filter, "$where lacks `$rule`")
                }
                // The only `ip_mask` is the one the incident switch passes in; none is written down.
                assertTrue("ip_mask" !in filter, "$where masks an address instead of deleting it")
                val errorRule = filter.lineSequence().map { tokens(it.trim()) }
                    .singleOrNull { it.firstOrNull() == "error" } ?: fail("$where does not rewrite the `error` field")
                assertEquals("regexp", errorRule.getOrNull(1), "$where: `error` needs a regexp rule")
                val (regex, replacement) = rule(repoFile(caddyfile), errorRule.drop(2))
                for (error in errors) {
                    val logged = regex.replace(error, replacement)
                    for (address in listOf("203.0.113.4", "2001:db8:1:2::5", "51234", "40001")) {
                        assertTrue(address !in logged, "$where logs `$logged`: the client's address survives")
                    }
                }
            }
        }
    }

    /**
     * ⚠⚠ **The incident switch is off unless an operator turns it on for one recreate.** Each compose
     * file hands Caddy `INCIDENT_IP_FILTER` with `delete` as its default, so an unset or empty value
     * logs no address; a different default here would log one on every box after the next deploy.
     */
    @Test
    fun theIncidentSwitchDefaultsToDelete() {
        for (compose in listOf(
            "servers/sync-relay-server/docker-compose.yml",
            "servers/commerce-service/docker-compose.yml",
            "web/apex/docker-compose.yml",
            "deploy/ovh-mail/stack/docker-compose.yml",
            "deploy/scaleway-dev/stack/dev-overlay.yml",
        )) {
            val lines = repoFile(compose).readLines().filter { "INCIDENT_IP_FILTER" in it && !it.trim().startsWith("#") }
            assertTrue(lines.isNotEmpty(), "$compose does not pass INCIDENT_IP_FILTER to Caddy")
            for (line in lines) {
                assertEquals("""INCIDENT_IP_FILTER: "${'$'}{INCIDENT_IP_FILTER:-delete}"""", line.trim(), compose)
            }
        }
    }

    /** Each brace-balanced block opened by [start], its body only. */
    private fun blocks(text: String, start: Regex): List<String> = start.findAll(text).map { match ->
        var depth = 1
        var i = match.range.last + 1
        while (depth > 0) {
            if (i >= text.length) fail("unbalanced braces after `${match.value}`")
            when (text[i]) { '{' -> depth++; '}' -> depth-- }
            i++
        }
        text.substring(match.range.last + 1, i - 1)
    }.toList()

    // --- the routes -------------------------------------------------------------------------

    private fun relayRouteTemplates(): Set<String> {
        lateinit var app: Application
        var templates = emptySet<String>()
        testApplication {
            application {
                testModule()
                app = this
            }
            startApplication()
            // While it runs: a stopped application has uninstalled its plugins.
            templates = app.plugin(RoutingRoot).getAllRoutes().map { it.path.ifEmpty { "/" } }.toSet()
        }
        return templates
    }

    /** `<Route path="s/:shareId" …>` → `/s/{shareId}`. Wildcards are not served paths. */
    private fun apexRouteTemplates(): Set<String> =
        Regex("""\bpath="([^"]*)"""").findAll(repoFile("web/apex/src/RuntimeApp.tsx").readText())
            .map { it.groupValues[1] }
            .filterNot { '*' in it }
            .map { "/" + it.trimStart('/').replace(Regex(""":([A-Za-z0-9_]+)"""), "{$1}") }
            .toSet()

    /** The template with every parameter filled in, and the values that must not reach a log. */
    private fun concretise(template: String, params: Map<String, Param>): Pair<String, List<String>> {
        val secrets = mutableListOf<String>()
        val path = Regex("""\{([A-Za-z0-9_]+)(?:\?|\.\.\.)?}""").replace(template) { match ->
            val name = match.groupValues[1]
            val param = params[name] ?: fail(
                "`$template` takes a path parameter `{$name}` this test has no example for. Add one to " +
                    "CaddyLogFilterTest — and if it is a capability, make sure the Caddyfiles hide it.",
            )
            if (param.secret) secrets += param.example
            param.example
        }
        return path to secrets
    }

    /** Every spelling of [path] that a client could send and Ktor would still route the same way. */
    private fun variants(path: String, secrets: List<String>): List<String> {
        val firstSegment = path.drop(1).substringBefore('/')
        val encodedPrefix = "/%" + firstSegment.first().code.toString(16) + path.drop(2) // /%73hare/<id>
        val encodedIds = secrets.fold(path) { p, id -> p.replace(id, "%" + id.first().code.toString(16) + id.drop(1)) }
        return listOf(path, "/$path", encodedPrefix, encodedIds, "$path?token=x&email=a@b.c")
    }

    // --- the Caddyfiles ---------------------------------------------------------------------

    /** One `format filter { … request>uri … }` block: its regexp rules, applied in order. */
    private class UriFilter(val rules: List<Pair<Regex, String>>) {
        fun apply(uri: String): String = rules.fold(uri) { acc, (regex, replacement) -> regex.replace(acc, replacement) }
    }

    private fun uriFilters(file: File): List<UriFilter> {
        val lines = file.readLines().map { it.trim() }.filterNot { it.startsWith("#") }
        val filterBlocks = lines.count { it.startsWith("format filter") }
        val filters = mutableListOf<UriFilter>()
        var i = 0
        while (i < lines.size) {
            val tokens = tokens(lines[i])
            if (tokens.firstOrNull() == "request>uri") {
                when (tokens.getOrNull(1)) {
                    "regexp" -> filters += UriFilter(listOf(rule(file, tokens.drop(2))))
                    "multi_regexp" -> {
                        val rules = mutableListOf<Pair<Regex, String>>()
                        while (lines[++i] != "}") {
                            val rule = tokens(lines[i])
                            assertEquals("regexp", rule.first(), "${file.path}: unexpected `${lines[i]}` in multi_regexp")
                            rules += rule(file, rule.drop(1))
                        }
                        filters += UriFilter(rules)
                    }
                    else -> fail("${file.path}: `${lines[i]}` — this test knows regexp and multi_regexp only")
                }
            }
            i++
        }
        assertTrue(filterBlocks > 0, "${file.path} has no `format filter` block")
        assertEquals(filterBlocks, filters.size, "${file.path}: every `format filter` block needs its own request>uri filter")
        return filters
    }

    /** Caddy's regexp replacement is Go's `Regexp.ReplaceAllString`; translate it to Java's. */
    private fun rule(file: File, args: List<String>): Pair<Regex, String> {
        assertEquals(2, args.size, "${file.path}: a uri regexp takes a pattern and a replacement: $args")
        val (pattern, replacement) = args
        // Go reads `$1x` as the group NAMED `1x` (empty); Java as group 1 then `x`. Ban the ambiguity.
        assertTrue(!Regex("""\$\d+\w""").containsMatchIn(replacement), "${file.path}: write `\${1}x`, not `\$1x`: $replacement")
        val java = replacement.replace("\\", "\\\\").replace(Regex("""\$\{(\d+)}"""), "\\$$1")
        return Regex(pattern) to java
    }

    /** Caddyfile tokens: whitespace-separated, `"…"` quoted with `\"` escapes. */
    private fun tokens(line: String): List<String> =
        Regex(""""((?:[^"\\]|\\.)*)"|(\S+)""").findAll(line).map { m ->
            m.groups[1]?.value?.replace("\\\"", "\"") ?: m.groupValues[2]
        }.toList()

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
