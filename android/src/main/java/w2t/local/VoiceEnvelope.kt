package w2t.local

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.util.LruCache
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import java.io.File
import java.nio.ByteOrder
import kotlin.math.abs
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

internal data class VoiceEnvelope(val durationMs: Long, val peaks: FloatArray?)
private val decoding = Semaphore(1)
private val envelopes = LruCache<String, VoiceEnvelope>(48)

@Composable
internal fun rememberVoice(file: File): VoiceEnvelope? {
    return key(file) {
        produceState<VoiceEnvelope?>(null) {
            value = withContext(Dispatchers.IO) {
                decoding.withPermit {
                    val key = "${file.path}:${file.length()}:${file.lastModified()}"
                    envelopes.get(key) ?: try {
                        decodeVoice(file)?.also { envelopes.put(key, it) }
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { null }
                }
            }
        }.value
    }
}

// Meter decoded PCM only. No network reads or second media file.
internal suspend fun decodeVoice(file: File): VoiceEnvelope? {
    val extractor = MediaExtractor()
    try {
        extractor.setDataSource(file.path)
        val track = (0 until extractor.trackCount).firstOrNull {
            extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
        } ?: return null
        extractor.selectTrack(track)
        val format = extractor.getTrackFormat(track)
        val duration = format.getLong(MediaFormat.KEY_DURATION)
        if (duration <= 0) return null
        val fallback = VoiceEnvelope(duration / 1000, null)
        if (duration > 180_000_000L) return fallback
        val decoder = MediaCodec.createDecoderByType(checkNotNull(format.getString(MediaFormat.KEY_MIME)))
        try {
            decoder.configure(format, null, null, 0)
            decoder.start()
            val peaks = FloatArray(40)
            val info = MediaCodec.BufferInfo()
            var sentEnd = false
            var samplesPerSecond = 0L
            val deadline = android.os.SystemClock.elapsedRealtime() + 2500
            while (android.os.SystemClock.elapsedRealtime() < deadline) {
                currentCoroutineContext().ensureActive()
                if (!sentEnd) {
                    val slot = decoder.dequeueInputBuffer(2000)
                    if (slot >= 0) {
                        val count = extractor.readSampleData(checkNotNull(decoder.getInputBuffer(slot)), 0)
                        sentEnd = count < 0
                        if (sentEnd) decoder.queueInputBuffer(slot, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        else {
                            decoder.queueInputBuffer(slot, 0, count, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                    }
                }
                val out = decoder.dequeueOutputBuffer(info, 2000)
                if (out < 0) continue
                try {
                    if (info.size > 0) {
                        if (samplesPerSecond == 0L) {
                            val pcm = decoder.outputFormat
                            if (pcm.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                                pcm.getInteger(MediaFormat.KEY_PCM_ENCODING) != AudioFormat.ENCODING_PCM_16BIT) return fallback
                            samplesPerSecond = pcm.getInteger(MediaFormat.KEY_SAMPLE_RATE).toLong() *
                                pcm.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                            if (samplesPerSecond <= 0) return fallback
                        }
                        val samples = checkNotNull(decoder.getOutputBuffer(out)).order(ByteOrder.nativeOrder()).asShortBuffer()
                        for (i in 0 until samples.remaining()) {
                            val us = info.presentationTimeUs + i * 1_000_000L / samplesPerSecond
                            val bucket = (us.coerceIn(0, duration - 1) * peaks.size / duration).toInt()
                            peaks[bucket] = maxOf(peaks[bucket], abs(samples[i].toInt()) / 32768f)
                        }
                    }
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0)
                        return VoiceEnvelope(duration / 1000, peaks)
                } finally { decoder.releaseOutputBuffer(out, false) }
            }
            return fallback
        } finally { decoder.release() }
    } finally { extractor.release() }
}

@Composable
internal fun VoiceWaveform(peaks: FloatArray, progress: Float) {
    val colors = MaterialTheme.colorScheme
    Canvas(Modifier.fillMaxWidth().height(24.dp)) {
        val step = size.width / peaks.size
        val max = peaks.maxOrNull()?.coerceAtLeast(0.01f) ?: return@Canvas
        peaks.forEachIndexed { i, peak ->
            val x = (i + 0.5f) * step
            val logicalX = if (layoutDirection == LayoutDirection.Rtl) size.width - x else x
            val half = peak / max * size.height * 0.42f
            drawLine(if (i < progress * peaks.size) colors.primary else colors.onSurfaceVariant,
                Offset(logicalX, center.y - half), Offset(logicalX, center.y + half),
                strokeWidth = step * 0.55f, cap = StrokeCap.Round)
        }
    }
}
