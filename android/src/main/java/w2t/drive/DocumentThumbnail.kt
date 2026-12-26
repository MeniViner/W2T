package w2t.drive

import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.media.MediaMetadataRetriever
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.roundToInt

/** An ordinary document can carry an inline Telegram thumbnail. Protected documents never enter here. */
internal data class DocumentThumbnail(val jpeg: ByteArray, val width: Int, val height: Int) {
    companion object {
        const val MAX_EDGE = 320
        const val MAX_BYTES = 192 * 1024

        private fun fit(width: Int, height: Int): Pair<Int, Int> {
            require(width > 0 && height > 0)
            val scale = minOf(1.0, MAX_EDGE.toDouble() / maxOf(width, height))
            return (width * scale).roundToInt().coerceAtLeast(1) to
                (height * scale).roundToInt().coerceAtLeast(1)
        }

        private fun video(source: File): Bitmap? {
            val reader = MediaMetadataRetriever()
            try {
                reader.setDataSource(source.path)
                return reader.getScaledFrameAtTime(-1, MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                    MAX_EDGE, MAX_EDGE)
            } finally {
                reader.release()
            }
        }

        private fun image(source: File): Bitmap =
            // ImageDecoder applies EXIF rotation and mirroring before returning the bitmap.
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(source)) { decoder, info, _ ->
                val (w, h) = fit(info.size.width, info.size.height)
                decoder.setTargetSize(w, h)
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            }

        fun prepare(source: File): DocumentThumbnail? {
            try {
                val frame = when (source.extension.lowercase()) {
                    "jpg", "jpeg", "png", "webp", "gif", "heif", "heic", "avif" -> image(source)
                    "mp4", "mov", "3gp", "m4v", "webm", "mkv" -> video(source)
                    else -> null
                } ?: return null
                try {
                    if (frame.width !in 1..MAX_EDGE || frame.height !in 1..MAX_EDGE) return null
                    val bytes = ByteArrayOutputStream()
                    if (!frame.compress(Bitmap.CompressFormat.JPEG, 80, bytes) || bytes.size() !in 1..MAX_BYTES) return null
                    return DocumentThumbnail(bytes.toByteArray(), frame.width, frame.height)
                } finally {
                    frame.recycle()
                }
            } catch (_: Exception) {
                // A codec limitation never prevents archiving intact bytes.
                return null
            }
        }
    }
}
