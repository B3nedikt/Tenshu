package org.tenshu.sync.common

import org.tenshu.core.common.util.sha256
import org.tenshu.core.common.util.toHexLower
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** The address of a re-sealed manifest copy (`shared-realm-lifecycle.md` §5.6). */
class KeyScopedManifestRefTest {

    private val keyA = ByteArray(32) { it.toByte() }
    private val keyB = ByteArray(32) { (it + 1).toByte() }
    private val contentId = "c".repeat(64)

    @Test
    fun theRefIsTheRelaysShape_andTheHashOfItsPublishedPreimage() {
        val tag = manifestKeyTag(keyA)
        val ref = keyScopedManifestRefOf(contentId, tag)
        assertTrue(Regex("^blob-[0-9a-f]{64}$").matches(ref))
        assertEquals("blob-" + sha256(keyScopedManifestPreimage(contentId, tag)).toHexLower(), ref)
    }

    @Test
    fun eachKeyHasItsOwnAddress_noneOfThemTheOriginal() {
        val underA = keyScopedManifestRefOf(contentId, manifestKeyTag(keyA))
        val underB = keyScopedManifestRefOf(contentId, manifestKeyTag(keyB))
        assertNotEquals(underA, underB)
        assertNotEquals(manifestRefOf(contentId), underA)
        assertNotEquals(keyScopedManifestRefOf("d".repeat(64), manifestKeyTag(keyA)), underA)
    }

    /** ⚠⚠ The relay must see the domain as a raw prefix, or an upload of the preimage could freeze the address. */
    @Test
    fun thePreimageStartsWithADerivedDomain() {
        val preimage = keyScopedManifestPreimage(contentId, manifestKeyTag(keyA))
        assertTrue(KEY_SCOPED_MANIFEST_REF_DOMAIN in DERIVED_REF_DOMAINS)
        assertTrue(preimage.decodeToString().startsWith(KEY_SCOPED_MANIFEST_REF_DOMAIN))
    }

    /** Length prefixes keep fields apart: no other (contentId, tag) split gives the same bytes. */
    @Test
    fun theEncodingIsInjective() {
        val tag = manifestKeyTag(keyA)
        assertNotEquals(
            keyScopedManifestRefOf(contentId + "0", tag.copyOfRange(1, tag.size)),
            keyScopedManifestRefOf(contentId, tag),
        )
    }

    @Test
    fun theTagIsNotTheKey() {
        assertEquals(32, manifestKeyTag(keyA).size)
        assertTrue(!manifestKeyTag(keyA).contentEquals(keyA))
        assertTrue(!manifestKeyTag(keyA).contentEquals(sha256(keyA)), "domain-separated, not a bare hash of the key")
    }
}
