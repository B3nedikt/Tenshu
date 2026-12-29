// macOS image-decode helper — ImageIO bridge for formats Skia can't read.
//
// Compose Desktop decodes images through Skia (`org.jetbrains.skia.Image
// .makeFromEncoded`), and JetBrains' Skiko builds ship *without* the HEIF/HEVC
// codec — HEIC is patent-encumbered and Skia's `SkHeifDecoder` is effectively
// Android-platform-only. So every photo straight off an iPhone fails to decode
// on the Mac, even though macOS itself decodes HEIC perfectly well through
// ImageIO (that's what Preview.app uses).
//
// This helper is that ImageIO path, reachable from the JVM: it reads the
// encoded bytes on **stdin** and writes re-encoded bytes Skia understands to
// **stdout**. Nothing ever touches the disk — the bytes arriving here are
// decrypted user plaintext, and piping them keeps the threat model's A5
// (transient plaintext) surface unchanged. Do NOT rewrite this as a
// `sips`-style file conversion.
//
// A second mode takes a frame out of a video (AVFoundation), for the poster of a video the JVM
// has no decoder for. It lives in this binary, not one of its own, because every bundled helper
// is listed for signing in each desktop app.
//   argv    --video-frame <absolute path> <offset cap, µs> <longest edge, px>
//   stdout  PNG of the upright frame at min(cap, duration / 2), never upscaled
//   exit 0  success
//   exit 1  bad arguments, or no file at the path
//   exit 2  the file is not a video: no video track, or not a container AVFoundation can parse
//   exit 4  any other failure, a decoder's included: worth another try
// ⚠⚠ Exit 2 is kept for good by whoever asked. A failed decode is not one: the decoder services
// can be out of reach (a sandbox) for a file that is perfectly fine.
// ⚠ The video is read by its path, where the store already holds it: a multi-gigabyte file is
// neither piped nor copied, and only its index and one key frame are read.
// ⚠⚠ The offset rule is `MotionClipPlan.posterOffsetUs`'s, so a clip minted later starts on this
// frame. Change one and change the other.
//
// Protocol (no arguments)
//   stdin   encoded image bytes (any format ImageIO can read)
//   stdout  PNG (source has alpha) or JPEG (it doesn't)
//   exit 0  success
//   exit 1  empty/unreadable stdin
//   exit 2  ImageIO could not decode the input
//   exit 3  re-encode failed
//   stderr  one-line diagnostic on any non-zero exit
//
// Kotlin side: `app.tenshu.ui.image.MacImageDecoder` (:ui-core desktopMain).
// Build + packaging mirror `qr-scan-helper` — see ui/ui-core/build.gradle.kts and
// docs/proposals/desktop-qr-scanning.md §7–§8 for the resolve-from-bundle,
// fall-back-to-extracted-resource convention.

import Foundation
import CoreGraphics
import ImageIO
import AVFoundation

/// Cap on the decoded image's larger dimension.
///
/// Matches the Android decoder's `TARGET_MAX_DIMENSION`: 4096×4096 is ~64 MB at
/// 32-bit colour, plenty for the pinch-zoom viewer on any desktop display, and
/// it keeps a 48 MP phone panorama from turning into a several-hundred-MB
/// bitmap on the JVM heap. ImageIO never upscales, so smaller sources come back
/// at their own resolution.
private let maxPixelSize = 4096

private func fail(_ code: Int32, _ message: String) -> Never {
    FileHandle.standardError.write(Data("image-decode-helper: \(message)\n".utf8))
    exit(code)
}

/// AVFoundation's errors that say the file is not a video it can parse, on any try.
private let notAVideoErrors: Set<Int> = [
    AVError.Code.fileFormatNotRecognized.rawValue,
    AVError.Code.fileFailedToParse.rawValue,
    AVError.Code.invalidSourceMedia.rawValue,
    AVError.Code.contentIsProtected.rawValue,
]

private func isNotAVideo(_ error: Error?) -> Bool {
    guard let nsError = error as NSError? else { return false }
    return nsError.domain == AVFoundationErrorDomain && notAVideoErrors.contains(nsError.code)
}

private func videoFrame(path: String, offsetCapUs: Int64, maxEdge: Int) -> Never {
    guard FileManager.default.isReadableFile(atPath: path) else {
        fail(1, "no readable file at the given path")
    }
    let asset = AVURLAsset(url: URL(fileURLWithPath: path))
    // ⚠ An empty list is also what a failed load answers, so the load's own status decides.
    let videoTracks = asset.tracks(withMediaType: .video)
    var loadError: NSError?
    let status = asset.statusOfValue(forKey: "tracks", error: &loadError)
    if videoTracks.isEmpty {
        if status == .loaded { fail(2, "no video track") }
        fail(isNotAVideo(loadError) ? 2 : 4, "tracks did not load: \(loadError?.domain ?? "-") \(loadError?.code ?? 0)")
    }
    let generator = AVAssetImageGenerator(asset: asset)
    // Upright, as every other still is: nothing downstream turns a poster.
    generator.appliesPreferredTrackTransform = true
    generator.maximumSize = CGSize(width: maxEdge, height: maxEdge)

    // ⚠ Not every container declares a length, and an indefinite one is not a number.
    let seconds = CMTimeGetSeconds(asset.duration)
    let durationUs = seconds.isFinite && seconds > 0 ? Int64((min(seconds, 1e9) * 1_000_000).rounded()) : 0
    let offsetUs = durationUs > 0 ? min(offsetCapUs, durationUs / 2) : 0
    let image: CGImage
    do {
        image = try generator.copyCGImage(at: CMTime(value: offsetUs, timescale: 1_000_000), actualTime: nil)
    } catch {
        let nsError = error as NSError
        fail(isNotAVideo(error) ? 2 : 4, "no frame: \(nsError.domain) \(nsError.code)")
    }

    // PNG: the JVM scales and encodes this frame itself, and a second lossy pass would show.
    let output = NSMutableData()
    guard let destination = CGImageDestinationCreateWithData(output as CFMutableData, "public.png" as CFString, 1, nil) else {
        fail(4, "CGImageDestinationCreateWithData returned nil")
    }
    CGImageDestinationAddImage(destination, image, nil)
    guard CGImageDestinationFinalize(destination) else {
        fail(4, "CGImageDestinationFinalize failed")
    }
    FileHandle.standardOutput.write(output as Data)
    exit(0)
}

let arguments = CommandLine.arguments
if arguments.count > 1 {
    guard arguments.count == 5, arguments[1] == "--video-frame",
          let offsetCapUs = Int64(arguments[3]), offsetCapUs >= 0,
          let maxEdge = Int(arguments[4]), maxEdge > 0 else {
        fail(1, "usage: --video-frame <path> <offset cap in microseconds> <longest edge in pixels>")
    }
    videoFrame(path: arguments[2], offsetCapUs: offsetCapUs, maxEdge: maxEdge)
}

let input = FileHandle.standardInput.readDataToEndOfFile()
if input.isEmpty {
    fail(1, "no input on stdin")
}

guard let source = CGImageSourceCreateWithData(input as CFData, nil) else {
    fail(2, "CGImageSourceCreateWithData returned nil")
}

// `CreateThumbnailAtIndex` with `FromImageAlways` is ImageIO's fast decode+scale
// path (it can decode straight to the target size rather than full-res-then-
// resample). `WithTransform` bakes in the EXIF orientation, which iPhone photos
// rely on and which the JVM side has no way to apply.
let options: [CFString: Any] = [
    kCGImageSourceCreateThumbnailFromImageAlways: true,
    kCGImageSourceCreateThumbnailWithTransform: true,
    kCGImageSourceThumbnailMaxPixelSize: maxPixelSize,
]

guard let image = CGImageSourceCreateThumbnailAtIndex(source, 0, options as CFDictionary) else {
    fail(2, "could not decode image (unsupported or corrupt)")
}

// Keep alpha where the source has it (screenshots, stickers); otherwise JPEG,
// which encodes an order of magnitude faster than PNG at these sizes. This is a
// display-only re-encode — the stored file is never touched.
let hasAlpha: Bool
switch image.alphaInfo {
case .first, .last, .premultipliedFirst, .premultipliedLast:
    hasAlpha = true
default:
    hasAlpha = false
}

let outputType: CFString = (hasAlpha ? "public.png" : "public.jpeg") as CFString
let output = NSMutableData()

guard let destination = CGImageDestinationCreateWithData(output as CFMutableData, outputType, 1, nil) else {
    fail(3, "CGImageDestinationCreateWithData returned nil")
}

CGImageDestinationAddImage(
    destination,
    image,
    [kCGImageDestinationLossyCompressionQuality: 0.92] as CFDictionary
)

guard CGImageDestinationFinalize(destination) else {
    fail(3, "CGImageDestinationFinalize failed")
}

FileHandle.standardOutput.write(output as Data)
exit(0)
