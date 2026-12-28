package org.tenshu.sync.relay

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * ⚠⚠ **An IPv6 client reaches Caddy as itself** (`docs/how-to/server-logging.md` "Client addresses
 * over IPv6"). On a bridge network without IPv6, Docker publishes a port's IPv6 side through
 * docker-proxy, which connects to the container over IPv4 from the bridge gateway. Every IPv6
 * client then has the same address: one per-client rate-limit budget for all of them, and the
 * gateway in every log line. With `enable_ipv6` and an IPv6 subnet, ip6tables DNATs IPv6 like IPv4
 * and the real address arrives.
 *
 * So every network of a stack that publishes ports to the internet declares both, with a ULA
 * subnet of its own: two stacks that land on one box must not overlap.
 */
class ComposeClientAddressTest {

    private val stacks = listOf(
        "servers/sync-relay-server/docker-compose.yml",
        "servers/commerce-service/docker-compose.yml",
        "deploy/ovh-mail/stack/docker-compose.yml",
    )

    @Test
    fun everyPublicStackNetworkCarriesIpv6() {
        val subnets = mutableMapOf<String, String>()
        for (stack in stacks) {
            val text = repoFile(stack).readText()
            assertTrue(Regex("""(?m)^\s+ports:""").containsMatchIn(text), "$stack publishes no port: why is it listed here?")
            val networks = text.substringAfter("\nnetworks:\n", missingDelimiterValue = "")
                .lineSequence().takeWhile { it.isBlank() || it.startsWith(" ") }.joinToString("\n")
            val names = Regex("""(?m)^  ([A-Za-z0-9_-]+):""").findAll(networks).map { it.groupValues[1] }.toList()
            if (names.isEmpty()) fail("$stack declares no network, so its ports sit on Docker's IPv4-only default")
            for (name in names) {
                val block = networks.substringAfter("  $name:\n").lineSequence()
                    .takeWhile { it.isBlank() || it.startsWith("    ") }
                    .filterNot { it.trim().startsWith("#") }.joinToString("\n")
                assertTrue("enable_ipv6: true" in block, "$stack: network $name has no `enable_ipv6: true`")
                val subnet = Regex("""subnet:\s*(fd[0-9a-f:]+/64)""").find(block)?.groupValues?.get(1)
                    ?: fail("$stack: network $name has no ULA /64 `subnet:` (fdXX:…/64)")
                subnets.put(subnet, "$stack $name")?.let { fail("$stack $name reuses $subnet of $it") }
            }
        }
        assertEquals(stacks.size, subnets.size, "one network per stack expected: $subnets")
    }

    private fun repoFile(relative: String): File {
        var dir: File? = File(System.getProperty("user.dir")).absoluteFile
        while (dir != null) {
            val candidate = File(dir, relative)
            if (candidate.isFile) return candidate
            dir = dir.parentFile
        }
        fail("$relative not found above ${System.getProperty("user.dir")}")
    }
}
