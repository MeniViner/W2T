package w2t.local

import android.content.Context
import coil3.ImageLoader
import coil3.decode.DataSource
import coil3.decode.ImageSource
import coil3.fetch.Fetcher
import coil3.fetch.SourceFetchResult
import coil3.key.Keyer
import coil3.request.crossfade
import coil3.video.VideoFrameDecoder
import com.drdisagree.teledrive.core.media.ThumbnailModel
import com.drdisagree.teledrive.domain.repository.FileRepository
import okio.FileSystem
import okio.Path.Companion.toPath

// Keep the upstream ThumbnailModel and let Coil downsample the local payload at the requested size.
internal fun localImages(context: Context, files: FileRepository) = ImageLoader.Builder(context)
    .diskCache {
        coil3.disk.DiskCache.Builder()
            .directory(java.io.File(context.cacheDir, "image_cache").absolutePath.toPath())
            .maxSizeBytes(imageCacheLimit(context))
            .build()
    }
    .components {
        add(VideoFrameDecoder.Factory())
        add(Keyer<ThumbnailModel> { model, _ -> "device:" + model.fileId })
        add(Fetcher.Factory<ThumbnailModel> { model, _, _ ->
            Fetcher {
                val item = files.getFile(model.fileId) ?: return@Fetcher null
                val path = item.localPath ?: return@Fetcher null
                SourceFetchResult(ImageSource(path.toPath(), FileSystem.SYSTEM), item.mimeType, DataSource.DISK)
            }
        })
    }
    .crossfade(true)
    .build()
