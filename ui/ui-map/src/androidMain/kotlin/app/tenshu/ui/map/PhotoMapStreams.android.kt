@file:OptIn(org.maplibre.compose.ExperimentalMaplibreComposeApi::class)

package app.tenshu.ui.map

import android.content.Context
import java.io.File
import kotlinx.io.files.Path
import org.maplibre.compose.map.MapRuntime
import org.maplibre.compose.map.createMapRuntime
import org.maplibre.compose.network.MapResourceError
import org.maplibre.compose.network.MapResourceLoad
import org.maplibre.compose.network.MapResourceLoadRequest
import org.maplibre.compose.network.MapResourceProvider
import org.maplibre.compose.network.MapResourceRequest

/**
 * Serves a streamed region to the Android photo map one byte range at a time, through Control's proxy
 * (`photos-places-map.md` §6.4, PM-4).
 *
 * ⚠⚠ Not the heroes' sparse-file stream (`buildStreamedPartial`): that prefetches the ranges a camera
 * will read **before** the map opens, which for the photo map would be the library's extent (§5). This
 * serves only what the engine asks for, and the engine is pointed at it only after the user has moved
 * the map ([PhotoStreamGate]). Photos holds no `INTERNET`: every read here is IPC to Control.
 */
internal object PhotoMapStreams : MapResourceProvider {
    private val urls = RegionStreamUrls()

    /** The tile URL the photo map's engine reads [source] at. */
    fun urlFor(source: RegionStreamSource): String = urls.urlFor(source)

    override fun accepts(request: MapResourceRequest): Boolean = urls.accepts(request.url)

    override suspend fun load(request: MapResourceLoadRequest): MapResourceLoad {
        val bytes = urls.read(request.url, request.range?.first, request.range?.last)
            ?: return MapResourceLoad.Failed(MapResourceError.Connection, "The region range could not be read")
        return if (bytes.isEmpty()) MapResourceLoad.NoContent() else MapResourceLoad.Bytes(bytes)
    }
}

/**
 * The photo map's own engine runtime: [PhotoMapStreams] as its resource provider, its ambient cache
 * in the app's cache directory. Created on first use and kept for the process, like the desktop's.
 *
 * ⚠ Its own cache file, not the default runtime's `maplibre-cache.db`: two runtimes must not share
 * one database, and nothing else in Photos draws a map today.
 */
internal object PhotoMapRuntime {
    @Volatile private var runtime: MapRuntime? = null

    fun get(context: Context): MapRuntime = runtime ?: synchronized(this) {
        runtime ?: run {
            val cache = File(context.cacheDir, "photo-map/maplibre-cache.db")
            cache.parentFile?.mkdirs()
            createMapRuntime {
                cacheFile = Path(cache.absolutePath)
                resourceProvider = PhotoMapStreams
            }.also { runtime = it }
        }
    }
}
