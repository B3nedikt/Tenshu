package org.tenshu.core.common.security

import org.tenshu.core.security.SyncCryptoManager
import kotlin.test.Test
import kotlin.test.assertFailsWith

/**
 * A low-order X25519 peer key is refused with the same exception type on every platform.
 *
 * ⚠⚠ The type is the point. Callers that open untrusted blobs (mail, invitation responses,
 * grants) turn a failed open into a refusal with `catch (e: Exception)`. On JS, `@noble`'s raw
 * `Error` is not a Kotlin `Exception`, so it got past that catch on JS alone.
 *
 * ⚠ This module's JS tests are disabled (`compileTestKotlinJs` off in its build), so this suite
 * covers JVM and iOS only. The JS twin is `NobleX25519BackendTest` in `:tenshu-sdk-js`, and
 * `MailWireTest.anyChangedByteIsNotGenuine_andNothingThrows` covers the whole JS open path.
 */
class X25519LowOrderKeyTest {

    private val crypto: SyncCryptoManager = createDefaultSyncCryptoManager()
    private val me = crypto.generateKeyPair()

    /** u = 0 and u = 1: both multiply to the all-zero secret under any clamped scalar. */
    private val lowOrderKeys = listOf(
        ByteArray(32),
        ByteArray(32).also { it[0] = 1 },
    )

    @Test
    fun calculateSharedSecret_rejectsALowOrderPeerKey_withIllegalArgument() {
        for (key in lowOrderKeys) {
            assertFailsWith<IllegalArgumentException>("u = ${key[0]}") {
                crypto.calculateSharedSecret(me.privateKey, key)
            }
        }
    }

    @Test
    fun unsealFromIdentity_withALowOrderEphemeralKey_throwsAnException() {
        for (key in lowOrderKeys) {
            val sealed = key + ByteArray(48) { it.toByte() }
            assertFailsWith<Exception>("u = ${key[0]}") {
                crypto.unsealFromIdentity(sealed, me.privateKey, info = "tenshu/test/v1".encodeToByteArray())
            }
        }
    }
}
