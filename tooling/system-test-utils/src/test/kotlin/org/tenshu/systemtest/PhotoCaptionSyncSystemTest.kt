package org.tenshu.systemtest

import app.tenshu.photos.data.PhotoPageResult
import app.tenshu.photos.data.TenshuPhotosRepository
import app.tenshu.photos.model.UserCaption
import kotlinx.coroutines.runBlocking
import org.tenshu.core.TResult
import org.tenshu.core.collection.list.toList
import org.tenshu.core.file.system.uploadFile
import org.tenshu.file.client.fileService
import org.tenshu.photo.PhotoCaption
import org.tenshu.photo.client.photoService
import org.tenshu.photo.setPhotoCaption
import org.tenshu.sync.approvePairingRequest
import org.tenshu.sync.client.syncService
import org.tenshu.sync.getPairingStatus
import org.tenshu.sync.getPendingPairingRequests
import org.tenshu.sync.initiatePairing
import org.tenshu.sync.startPairing
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * CAP-5a across two devices, over the real relay (`photos-embedded-captions.md` §13): a caption the user
 * writes on one device reaches the other trimmed and capped, keyed on the photo's content id, and
 * removing it on the peer reaches the writer (the tombstone is the clear op's own duty).
 */
class PhotoCaptionSyncSystemTest {

    @Test fun aCaptionReachesThePeer_andRemovingItComesBack() = runBlocking {
        val system = TestSystem.builder().build()
        try {
            val (host, joiner) = pairedHostAndJoiner(system)
            host.tenshuClient.fileService.defaultFileSystem
                .uploadFile("/", "photo.jpg", jpegBytes(64, 48), sourceModifiedAt = CAPTURED_AT)
                .valueOrFail("host uploadFile(/photo.jpg)")
            val hostPhotos = TenshuPhotosRepository(host.tenshuClient, reachability = null /* test */)
            val joinerPhotos = TenshuPhotosRepository(joiner.tenshuClient, reachability = null /* test */)
            val photo = (hostPhotos.feedPage(Long.MAX_VALUE, pageSize = 10) as PhotoPageResult.Page).photos.single()
            assertEquals(UserCaption.None, hostPhotos.userCaption(photo.contentId))

            // Trimmed and capped by the proxy, whatever the caller sent.
            val long = "x".repeat(PhotoCaption.MAX_CHARS + 50)
            assertTrue(hostPhotos.setUserCaption(photo.contentId, "  Grandma's 80th, garden in Linz  "))
            assertEquals(UserCaption.Written("Grandma's 80th, garden in Linz"), hostPhotos.userCaption(photo.contentId))

            system.advanceUntil(timeout = 30.seconds) {
                joinerPhotos.userCaption(photo.contentId) is UserCaption.Written
            }
            assertEquals(UserCaption.Written("Grandma's 80th, garden in Linz"), joinerPhotos.userCaption(photo.contentId))

            assertTrue(hostPhotos.setUserCaption(photo.contentId, long))
            assertEquals(
                PhotoCaption.MAX_CHARS,
                (hostPhotos.userCaption(photo.contentId) as UserCaption.Written).text.length,
                "capped at the service's limit",
            )

            // ⚠ A blank caption sent to the op directly is refused: "none" is the absence of a row.
            val blank = host.tenshuClient.photoService.setPhotoCaption(photo.contentId, "   ")
            assertTrue(blank !is TResult.Success<*>, "a blank caption is a clear, not a caption")

            // Removing it on the peer reaches the writer.
            system.advanceUntil(timeout = 30.seconds) {
                (joinerPhotos.userCaption(photo.contentId) as? UserCaption.Written)?.text?.length == PhotoCaption.MAX_CHARS
            }
            assertTrue(joinerPhotos.setUserCaption(photo.contentId, ""))
            system.advanceUntil(timeout = 30.seconds) {
                hostPhotos.userCaption(photo.contentId) == UserCaption.None
            }
            assertEquals(UserCaption.None, hostPhotos.userCaption(photo.contentId))
        } finally {
            system.shutdown()
        }
    }

    private suspend fun pairedHostAndJoiner(system: TestSystem): Pair<TestClient, TestClient> {
        val host = system.client(deviceId = "host", role = TestClientRole.RealmHost, pollingIntervalMs = 1_000)
        val joiner = system.client(deviceId = "joiner", role = TestClientRole.JoiningDevice, pollingIntervalMs = 1_000)
        host.bootstrapAsHost(deviceName = "Host Desktop")
        host.tenshuClient.syncService.startPairing()
        val parsed = PairingUri.parse(host.syncManager.getPairingString()!!)
        joiner.tenshuClient.syncService.initiatePairing(
            ownerId = parsed.ownerId,
            pairingSecret = parsed.secret,
            deviceName = "Joiner Phone",
            otherDevicePublicKey = parsed.hostPairingPublicKey,
        )
        val request = host.tenshuClient.syncService.getPendingPairingRequests()
            .let { it.valueOrFail("getPendingPairingRequests")!!.toList().single() }
        host.tenshuClient.syncService.approvePairingRequest(request.deviceId.get())
        system.advanceUntil(timeout = 30.seconds) {
            val status = joiner.tenshuClient.syncService.getPairingStatus(
                pairingSecret = parsed.secret,
                otherDevicePublicKey = parsed.hostPairingPublicKey,
            )
            status is TResult.Success && status.value?.get() == true
        }
        return host to joiner
    }

    private fun jpegBytes(width: Int, height: Int): ByteArray {
        val image = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        for (x in 0 until width) for (y in 0 until height) {
            image.setRGB(x, y, (x * 255 / width shl 16) or (y * 255 / height shl 8) or 0x40)
        }
        return ByteArrayOutputStream().also { ImageIO.write(image, "jpg", it) }.toByteArray()
    }

    private companion object {
        const val CAPTURED_AT = 1_700_000_000_000L
    }
}
