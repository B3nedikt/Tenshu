package org.tenshu.sync.common

import org.tenshu.core.common.util.sha256
import org.tenshu.core.common.util.toByteArray
import org.tenshu.core.common.util.toHexLower

/**
 * The relay key of a content's **manifest** blob, derived from the `contentId` alone — no key, no fetch.
 *
 * Shared, not copied: the client uploads and fetches the manifest under it, and the relay's operator
 * reclamation derives it to **protect** the manifest of every content it knows about (a manifest is
 * the one blob of a content the relay can name without a description). Two spellings of this function
 * would let them disagree silently, and the relay would then free live manifests.
 *
 * ⚠⚠ Changing the derivation strands every stored manifest: nothing could find them again.
 */
fun manifestRefOf(contentId: String): String =
    "blob-" + sha256("$MANIFEST_REF_DOMAIN$contentId".encodeToByteArray()).toHexLower()

/** What a manifest ref's hash input starts with. ⚠⚠ Changing it re-addresses every stored manifest. */
internal const val MANIFEST_REF_DOMAIN: String = "manifest:"

/**
 * The relay key of a shared realm's **key-scoped** copy of a content's manifest (`shared-realm-lifecycle.md`
 * §5.6): the same manifest, re-sealed under a newer realm key after a rotation, so a member who holds only that
 * key can open what was written before it.
 *
 * `blob-sha256(DOMAIN ‖ LP(contentId) ‖ LP(keyTag))`, with [keyTag] = [manifestKeyTag] of the key it is sealed
 * under. ⚠⚠ Scoped by the **key**, not by its generation number: a member's device records no generation for the
 * keys it has retired, so a generation-scoped reader could not name an older copy it holds the key for (§5.6).
 * A reader tries the tag of every key it holds, newest first, then [manifestRefOf].
 *
 * Reveals nothing to the relay: it cannot compute [keyTag], so it cannot tell which content a ref belongs to,
 * link it to that content's original or to its copies under other keys, or tell which key it was sealed under.
 */
fun keyScopedManifestRefOf(contentId: String, keyTag: ByteArray): String =
    "blob-" + sha256(keyScopedManifestPreimage(contentId, keyTag)).toHexLower()

/** The public hash input of [keyScopedManifestRefOf]. Raw [KEY_SCOPED_MANIFEST_REF_DOMAIN] first, so the relay's prefix check sees it. */
fun keyScopedManifestPreimage(contentId: String, keyTag: ByteArray): ByteArray {
    val id = contentId.encodeToByteArray()
    return KEY_SCOPED_MANIFEST_REF_DOMAIN.encodeToByteArray() +
        id.size.toByteArray() + id +
        keyTag.size.toByteArray() + keyTag
}

/**
 * A realm key's public-safe tag for [keyScopedManifestRefOf]: a domain-separated hash of the key's
 * `sharedIdentityKey`. ⚠ Never sent anywhere: it only ever enters [keyScopedManifestPreimage]'s hash.
 */
fun manifestKeyTag(sharedIdentityKey: ByteArray): ByteArray =
    sha256(lengthPrefixedSignedMessage(MANIFEST_KEY_TAG_DOMAIN, sharedIdentityKey))

/** What a key-scoped manifest ref's hash input starts with. ⚠⚠ Changing it re-addresses every key-scoped manifest. */
const val KEY_SCOPED_MANIFEST_REF_DOMAIN: String = "tenshu/share/manifest/v1"

/** Domain of [manifestKeyTag]. */
internal const val MANIFEST_KEY_TAG_DOMAIN: String = "tenshu/share/manifest-key/v1"

/** What a relation slice ref's hash input starts with. ⚠⚠ Changing it re-addresses every stored slice. */
internal const val SLICE_REF_DOMAIN: String = "snapshot:"

/**
 * The prefix of every **derived** content ref's public hash input.
 *
 * ⚠⚠ The relay keeps a blob immutable when its bytes hash to its ref, and those inputs hash to their
 * refs too. So it must not count them as chunks, or one upload of `manifest:<contentId>` would freeze
 * that address against every real manifest. **A new derived address must add its prefix here.** Real
 * ciphertext starts with a random nonce, so it does not collide with these.
 */
val DERIVED_REF_DOMAINS: List<String> = listOf(MANIFEST_REF_DOMAIN, SLICE_REF_DOMAIN, KEY_SCOPED_MANIFEST_REF_DOMAIN)
