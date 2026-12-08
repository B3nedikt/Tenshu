package app.tenshu.control.data

import java.io.File
import java.math.BigInteger
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The parts of the session-bus Secret Service client that need no bus: where the bus is, and the key
 * agreement that keeps the wrapping key out of a bus capture.
 */
class SecretServiceTransferTest {

    private fun env(vararg pairs: Pair<String, String>): (String) -> String? = mapOf(*pairs)::get

    @Test
    fun theConfiguredSessionBusIsUsed() {
        assertEquals(
            "unix:path=/run/user/1000/bus",
            SessionBusSecretService.sessionBusAddress(env("DBUS_SESSION_BUS_ADDRESS" to "unix:path=/run/user/1000/bus")),
        )
        assertEquals(
            "unix:path=/tmp/dbus-abc,guid=0123",
            SessionBusSecretService.sessionBusAddress(env("DBUS_SESSION_BUS_ADDRESS" to "unix:path=/tmp/dbus-abc,guid=0123")),
        )
    }

    @Test
    fun ofSeveralAddressesTheFirstReachableOneIsUsed() {
        assertEquals(
            "unix:path=/run/user/1000/bus",
            SessionBusSecretService.sessionBusAddress(
                env("DBUS_SESSION_BUS_ADDRESS" to "unix:abstract=/tmp/dbus-xyz;unix:path=/run/user/1000/bus"),
            ),
        )
    }

    /** An address list this transport cannot reach is not the end of the search: the user bus is tried next. */
    @Test
    fun anAbstractOnlyAddressFallsBackToTheUserBusSocket() {
        val runtimeDir = Files.createTempDirectory("xdg-runtime").toFile()
        try {
            File(runtimeDir, "bus").writeText("")
            assertEquals(
                "unix:path=${File(runtimeDir, "bus").path}",
                SessionBusSecretService.sessionBusAddress(
                    env("DBUS_SESSION_BUS_ADDRESS" to "unix:abstract=/tmp/dbus-xyz", "XDG_RUNTIME_DIR" to runtimeDir.path),
                ),
            )
        } finally {
            runtimeDir.deleteRecursively()
        }
    }

    /** The JDK cannot open an abstract socket, so such a bus is no bus: in-memory, not a crash. */
    @Test
    fun anAbstractOrNonUnixBusIsNoBus() {
        assertNull(SessionBusSecretService.sessionBusAddress(env("DBUS_SESSION_BUS_ADDRESS" to "unix:abstract=/tmp/dbus-xyz")))
        assertNull(SessionBusSecretService.sessionBusAddress(env("DBUS_SESSION_BUS_ADDRESS" to "tcp:host=localhost,port=1234")))
    }

    @Test
    fun withoutAnAddressTheUserBusSocketIsUsed_andWithoutThatThereIsNoBus() {
        val runtimeDir = Files.createTempDirectory("xdg-runtime").toFile()
        try {
            assertNull(SessionBusSecretService.sessionBusAddress(env("XDG_RUNTIME_DIR" to runtimeDir.path)))
            File(runtimeDir, "bus").writeText("")
            assertEquals(
                "unix:path=${File(runtimeDir, "bus").path}",
                SessionBusSecretService.sessionBusAddress(env("XDG_RUNTIME_DIR" to runtimeDir.path)),
            )
        } finally {
            runtimeDir.deleteRecursively()
        }
        assertNull(SessionBusSecretService.sessionBusAddress(env()))
    }

    @Test
    fun noSessionBusMeansNoService() {
        assertNull(SessionBusSecretService(environment = env()).connect())
    }

    /** RFC 5869 test case 3 (SHA-256, zero-length salt and info), first 16 bytes of its output. */
    @Test
    fun hkdfMatchesTheRfcVector() {
        val derived = SecretServiceDh.hkdfSha256(ByteArray(22) { 0x0b }, 16)
        assertEquals("8da4e775a563c18f715f802a063c5a31", derived.joinToString("") { "%02x".format(it) })
    }

    /** The RFC 2409 §6.2 group: a 1024-bit safe prime. A mistyped digit would not be one. */
    @Test
    fun theGroupIsTheOakleyGroupTwoPrime() {
        val prime = SecretServiceDh.PRIME
        assertEquals(1024, prime.bitLength())
        assertTrue(prime.isProbablePrime(64))
        assertTrue(((prime - BigInteger.ONE) / BigInteger.TWO).isProbablePrime(64))
        assertTrue(prime.toString(16).startsWith("ffffffffffffffffc90fdaa22168c234"))
    }

    @Test
    fun bothSidesOfAnExchangeDeriveTheSameAesKey() {
        var agreed = 0
        repeat(40) {
            val ours = SecretServiceDh.KeyPair.generate()
            val theirs = SecretServiceDh.KeyPair.generate()
            val a = ours.aesKeyWith(theirs.publicBytes())
            val b = theirs.aesKeyWith(ours.publicBytes())
            // Null on both sides or on neither: the ambiguous shared secret is the same secret.
            assertEquals(a == null, b == null)
            if (a != null) {
                assertEquals(16, a.size)
                assertContentEquals(a, b)
                agreed++
            }
        }
        assertTrue(agreed >= 30, "an exchange is ambiguous about once in 256 times, not most of the time")
    }

    /**
     * About one shared secret in 256 begins with a zero byte, and providers disagree on padding it
     * before deriving the key. Such an exchange must give no key, so the session is opened again.
     */
    @Test
    fun anExchangeWhoseSharedSecretIsAmbiguousGivesNoKey() {
        val ours = SecretServiceDh.KeyPair.generate()
        val refused = (1..5000).any { ours.aesKeyWith(SecretServiceDh.KeyPair.generate().publicBytes()) == null }
        assertTrue(refused, "5000 exchanges and none was refused: the leading-zero case is being used")
    }

    @Test
    fun aDegenerateKeyFromTheServiceIsRefused() {
        val ours = SecretServiceDh.KeyPair.generate()
        assertFailsWith<IllegalArgumentException> { ours.aesKeyWith(byteArrayOf(1)) }
        assertFailsWith<IllegalArgumentException> { ours.aesKeyWith(byteArrayOf(0)) }
        assertFailsWith<IllegalArgumentException> {
            ours.aesKeyWith((SecretServiceDh.PRIME - BigInteger.ONE).toByteArray())
        }
    }
}
