package org.tenshu.sync.proxy

import kotlinx.coroutines.test.runTest
import org.tenshu.core.common.TestProxy
import org.tenshu.core.common.createSyntheticTestRegistry
import org.tenshu.core.common.parser.BinaryParser
import org.tenshu.core.common.parser.BinarySerializer
import org.tenshu.core.common.schema.VersionVector
import org.tenshu.core.common.schema.toMap
import org.tenshu.core.core.dataFactory
import org.tenshu.core.security.SyncCryptoManager
import org.tenshu.core.security.syncCryptoManager
import org.tenshu.sync.FileContentManifestPayload
import org.tenshu.sync.common.BlockPayloadEnvelope
import org.tenshu.sync.common.BlockStampScope
import org.tenshu.sync.common.RecordedVersionCap
import org.tenshu.sync.common.keyScopedManifestRefOf
import org.tenshu.sync.common.manifestKeyTag
import org.tenshu.sync.common.syncServiceCommonModule
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The copy of a manifest the shared-realm re-seal writes is stamped as every other block of its
 * runtime is: at a service's cap where the runtime has one (`core-schema-fence-relaxation.md` §8.11).
 */
class KeyScopedManifestStampTest {

    private val proxy = TestProxy(schemaRegistry = createSyntheticTestRegistry()).apply {
        schemaRegistry.registerConfig(syncServiceCommonModule)
    }
    private val crypto = proxy.tContext.syncCryptoManager()
    private val store = InMemoryContentBlobStore(proxy.tContext)
    private val parser = BinaryParser(proxy.sessionContext.schemaProvider, proxy.tContext.dataFactory())

    private val retired = SyncCryptoManager.DerivedKeys(ByteArray(32) { 0x11 }, ByteArray(32) { 0x12 })
    private val current = SyncCryptoManager.DerivedKeys(ByteArray(32) { 0x21 }, ByteArray(32) { 0x22 })

    private fun manifest() = FileContentManifestPayload.create(
        context = proxy.tContext,
        fileId = CONTENT,
        propertyId = "test/file/content",
        chunkCount = 0,
        totalSize = 0L,
        wholeFileHash = "hash",
        chunks = emptyList(),
        wrappedCek = crypto.encryptWithAad(ByteArray(32) { 7 }, retired.sharedVolumeKey, cekWrapAad(CONTENT)),
    )

    /** The realm's own manifest, sealed before the rotation. */
    private suspend fun putOriginal() {
        val uncapped = BlockStampScope(proxy.schemaRegistry, proxy.tContext, versionCaps = emptyList())
        val payload = manifest()
        store.putChunk(
            manifestContentRef(CONTENT),
            crypto.encrypt(
                BlockPayloadEnvelope.seal(BinarySerializer().serialize(payload), uncapped.stampFor(payload)),
                retired.sharedIdentityKey,
            ),
        )
    }

    private suspend fun stampOfCopy(versionCaps: List<RecordedVersionCap>): Map<String, Int> {
        putOriginal()
        val result = KeyScopedManifests(proxy.sessionContext, crypto, versionCaps)
            .ensureCopy(CONTENT, current, listOf(retired), store)
        assertEquals(KeyScopedManifests.Result.COPIED, result)
        val cipher = store.chunks.getValue(keyScopedManifestRefOf(CONTENT, manifestKeyTag(current.sharedIdentityKey)))
        val opened = BlockPayloadEnvelope.open(crypto.decrypt(cipher, current.sharedIdentityKey))!!
        return parser.parse<VersionVector>(opened.stampBytes).toMap()
    }

    /** A service the manifest names. Its cap sits one under what it declares, whatever that is. */
    private fun cappable(): Pair<String, Int> =
        BlockStampScope(proxy.schemaRegistry, proxy.tContext, versionCaps = emptyList())
            .versionsOf(manifest()).entries.first().toPair()

    @Test
    fun aCopyIsStampedAtTheCapOfItsRuntime() = runTest {
        val (serviceId, declared) = cappable()

        val stamp = stampOfCopy(listOf(RecordedVersionCap(serviceId, version = declared - 1, typesSince = emptySet())))

        assertEquals(declared - 1, stamp.getValue(serviceId))
    }

    @Test
    fun aCopyOfARuntimeWithNoCapIsStampedAtTheDeclaredVersion() = runTest {
        val (serviceId, declared) = cappable()

        assertEquals(declared, stampOfCopy(emptyList()).getValue(serviceId))
    }

    private companion object {
        const val CONTENT = "content-1"
    }
}
