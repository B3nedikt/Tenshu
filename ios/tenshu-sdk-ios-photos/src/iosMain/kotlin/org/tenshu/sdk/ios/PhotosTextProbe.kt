@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class, kotlin.io.encoding.ExperimentalEncodingApi::class)

package org.tenshu.sdk.ios

import app.tenshu.control.di.PhotosOnDeviceAi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import org.koin.core.qualifier.named
import org.tenshu.core.TResult
import org.tenshu.core.common.delegate.InMemorySecureStorageDelegate
import org.tenshu.core.common.epc.RealmKeyMaterial
import org.tenshu.core.common.proxy.ClientRegistry
import org.tenshu.core.entity.Entity
import org.tenshu.core.file.system.uploadFile
import org.tenshu.file.client.fileService
import org.tenshu.file.proxy.ios.VisionTextRecognition
import org.tenshu.inference.InferenceCapability
import org.tenshu.inference.proxy.DocumentIndexer
import org.tenshu.inference.proxy.DocumentSource
import org.tenshu.preference.DeviceSetting
import org.tenshu.preference.Preference
import org.tenshu.preference.RealmSetting
import org.tenshu.sync.common.SyncManager
import platform.CoreGraphics.CGPointMake
import platform.CoreGraphics.CGRectMake
import platform.CoreGraphics.CGSizeMake
import platform.Foundation.NSString
import platform.Foundation.NSTemporaryDirectory
import platform.Foundation.create
import platform.UIKit.NSFontAttributeName
import platform.UIKit.UIColor
import platform.UIKit.UIFont
import platform.UIKit.UIGraphicsImageRenderer
import platform.UIKit.UIGraphicsImageRendererFormat
import platform.UIKit.UIImagePNGRepresentation
import platform.UIKit.UIRectFill
import platform.UIKit.drawAtPoint
import platform.posix.memcpy
import kotlin.io.encoding.Base64
import kotlin.random.Random

/**
 * `-photosTextProbe` (**DEV_HARNESS only**; no shipping path calls it): Photos' text search, end to
 * end, with the real Vision, in the app's own process (`photos-ios-text-search.md` §5.1).
 *
 * ⚠ Why in the app: in the simulator's test runner Vision answers no observations on a page that
 * plainly has text (`IosImageOcrTest`), so the graph's test uses a stand-in engine. Here the same
 * production graph is assembled over a throwaway replica and realm, a photo of drawn words is uploaded,
 * Photos' pass reads it with Vision, and Photos' repository is asked what the Search tab asks.
 */
object PhotosTextProbe {

    /** One line saying what was found, or why not. */
    suspend fun run(word: String = "Marmalade"): String {
        if (!VisionTextRecognition.isAvailable) return "PhotosTextProbe -> no Vision on this device"
        val dir = NSTemporaryDirectory() + "photos-text-probe-" + Random.nextLong().toString(16)
        val owner = "probe-owner"
        val photos = PhotosLocalRuntime.assemble(
            replicaDirectory = "$dir/replica",
            secureStorage = InMemorySecureStorageDelegate(),
            handedOffMaterial = material(owner),
            relayBaseUrl = "http://127.0.0.1:1",
            inferenceRoot = "$dir/photos-private",
            deviceRealmOwner = { owner },
            inferenceBackupExclusion = { null },
        )
        if (!PhotosLocalRuntime.checkInferenceStores(photos)) return "PhotosTextProbe -> the stores did not open"
        val context = photos.koin.get<ClientRegistry>().getSessionContext(photos.koin.get<String>(named("platformPackageName")))
        val device = photos.koin.get<SyncManager>().currentDeviceId
        for (capability in listOf(InferenceCapability.TEXT_IN_DOCUMENTS, InferenceCapability.TEXT_IN_IMAGES)) {
            context.saveData(Entity.create<RealmSetting>(context = context.context, composite = RealmSetting.create(context.context, capability.realmConsent.id, on(capability.realmConsent, context.context))))
            context.saveData(Entity.create<DeviceSetting>(context = context.context, composite = DeviceSetting.create(context.context, device, capability.deviceConsent.id, on(capability.deviceConsent, context.context))))
        }
        val uploaded = photos.tenshuClient.fileService.defaultFileSystem.uploadFile("/", "receipt.png", photoSaying("$word 12.50"))
        if (uploaded !is TResult.Success) return "PhotosTextProbe -> upload failed: $uploaded"
        PhotosOnDeviceAi.sceneChanged(koin = null, now = true)
        val pass = photos.koin.get<DocumentIndexer>().index(context, photos.koin.get<DocumentSource>().walk(context), manual = true)
        val (hits, status) = photos.photosRepository.searchText(word.lowercase(), 10)
        return "PhotosTextProbe -> pass: indexed=${pass.indexed} empty=${pass.empty} failed=${pass.failed}; " +
            "search \"${word.lowercase()}\": $status, ${hits.map { (photo, snippet) -> "${photo.path} «$snippet»" }}"
    }

    private fun on(preference: Preference<Boolean>, context: org.tenshu.core.core.TContext) = preference.adapter.toData(true, context)

    private fun material(ownerId: String) = RealmKeyMaterial(
        sharedIdentityKey = Random.nextBytes(32),
        sharedVolumeKey = Random.nextBytes(32),
        deviceSigningBlob = (Base64.encode(Random.nextBytes(32)) + "|" + Base64.encode(Random.nextBytes(32))).encodeToByteArray(),
        ownerId = ownerId,
        deviceId = "probe-device",
        realmEncryptionPublicKey = Random.nextBytes(32),
        realmEncryptionPrivateKey = Random.nextBytes(32),
    )

    /** Black [line] on white, 1200 × 300 at scale 1, as a PNG. */
    private fun photoSaying(line: String): ByteArray {
        val format = UIGraphicsImageRendererFormat().apply {
            scale = 1.0
            opaque = true
        }
        val image = UIGraphicsImageRenderer(size = CGSizeMake(1200.0, 300.0), format = format).imageWithActions { _ ->
            UIColor.whiteColor.setFill()
            UIRectFill(CGRectMake(0.0, 0.0, 1200.0, 300.0))
            NSString.create(string = line).drawAtPoint(
                CGPointMake(40.0, 100.0),
                withAttributes = mapOf<Any?, Any?>(NSFontAttributeName to UIFont.systemFontOfSize(64.0)),
            )
        }
        val data = UIImagePNGRepresentation(image)!!
        return ByteArray(data.length.toInt()).also { out -> out.usePinned { memcpy(it.addressOf(0), data.bytes, data.length) } }
    }
}
