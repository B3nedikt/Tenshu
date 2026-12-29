package app.tenshu.ui.video

/**
 * Whether this platform can stream a preview through a seekable, on-demand-decrypting source
 * (D2b, `docs/proposals/drive-streaming-preview.md` §3.5) rather than decrypting the whole file
 * to a temp file first (D2a). Android API 26+ has `StorageManager.openProxyFileDescriptor`, and
 * macOS has AVFoundation's resource loader. Elsewhere this is `false`: below that API and on
 * Windows (whose player takes a local file) the caller falls back to the D2a temp-file path, and
 * Linux and the Compose iOS target have no player here at all.
 */
expect fun isStreamingPreviewSupported(): Boolean
