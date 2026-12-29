import Foundation
import Photos
import TenshuSdk

/// *Save to Device* (`photos-app.md` §45): the writer into the photo library that the shared view
/// models save through.
///
/// ⚠⚠ `creationDate` is set on every asset. The library reads a capture date out of the file when
/// it has one and otherwise dates the asset from the moment it was added, which files a
/// screenshot or a messenger image under today.
enum DeviceLibrary {
    static func install() {
        PhotosSurface.shared.installDeviceGallery { name, bytes, capturedAtMs, isVideo, done in
            save(
                name: name,
                bytes: bytes,
                // ⚠ No date is better than 1970: the library then files the item under today.
                capturedAt: capturedAtMs.int64Value > 0
                    ? Date(timeIntervalSince1970: Double(capturedAtMs.int64Value) / 1000) : nil,
                isVideo: isVideo.boolValue
            ) { done(KotlinBoolean(bool: $0)) }
        }
    }

    /// ⚠ Asks for add-only access: Save needs to read nothing. Where backup already opened the whole
    /// library the request answers at once.
    private static func save(
        name: String, bytes: Foundation.Data, capturedAt: Date?, isVideo: Bool, done: @escaping (Bool) -> Void
    ) {
        PHPhotoLibrary.requestAuthorization(for: .addOnly) { status in
            guard status == .authorized || status == .limited else { return done(false) }
            // ⚠ A video is handed over as a file: the library takes its type from the extension.
            let videoFile: URL?
            if isVideo {
                let folder = FileManager.default.temporaryDirectory
                    .appendingPathComponent("save-to-device-\(UUID().uuidString)", isDirectory: true)
                do {
                    try FileManager.default.createDirectory(at: folder, withIntermediateDirectories: true)
                    let file = folder.appendingPathComponent(name)
                    try bytes.write(to: file)
                    videoFile = file
                } catch {
                    try? FileManager.default.removeItem(at: folder)
                    return done(false)
                }
            } else {
                videoFile = nil
            }
            PHPhotoLibrary.shared().performChanges {
                let request = PHAssetCreationRequest.forAsset()
                let options = PHAssetResourceCreationOptions()
                options.originalFilename = name
                if let videoFile {
                    request.addResource(with: .video, fileURL: videoFile, options: options)
                } else {
                    request.addResource(with: .photo, data: bytes, options: options)
                }
                if let capturedAt { request.creationDate = capturedAt }
            } completionHandler: { saved, _ in
                if let videoFile { try? FileManager.default.removeItem(at: videoFile.deletingLastPathComponent()) }
                done(saved)
            }
        }
    }
}
