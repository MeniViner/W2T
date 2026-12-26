package w2t.cloud

import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import androidx.exifinterface.media.ExifInterface
import java.io.File
import w2t.chat.MediaKind
import w2t.chat.mediaKind

/** Original display bounds and duration go in the encrypted transcript, never in the public caption. */
internal data class OccurrenceDetails(val width: Int = 0, val height: Int = 0, val durationMs: Long = 0L) {
    companion object {
        fun read(file: File): OccurrenceDetails = try {
            when (mediaKind(file.name)) {
                MediaKind.PHOTO, MediaKind.STICKER, MediaKind.GIF -> {
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeFile(file.path, bounds)
                    val rotation = runCatching { ExifInterface(file).rotationDegrees }.getOrDefault(0)
                    oriented(bounds.outWidth, bounds.outHeight, rotation, 0L)
                }
                MediaKind.VIDEO, MediaKind.VOICE, MediaKind.AUDIO -> {
                    val reader = MediaMetadataRetriever()
                    try {
                        reader.setDataSource(file.absolutePath)
                        fun number(key: Int) = reader.extractMetadata(key)?.toIntOrNull() ?: 0
                        oriented(number(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH),
                            number(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT),
                            number(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION),
                            reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L)
                    } finally {
                        reader.release()
                    }
                }
                else -> OccurrenceDetails()
            }
        } catch (_: Exception) {
            OccurrenceDetails()
        }

        private fun oriented(w: Int, h: Int, rotation: Int, duration: Long): OccurrenceDetails {
            val width = maxOf(0, w)
            val height = maxOf(0, h)
            val length = maxOf(0L, duration)
            return if (rotation == 90 || rotation == 270) OccurrenceDetails(height, width, length)
                else OccurrenceDetails(width, height, length)
        }
    }
}
