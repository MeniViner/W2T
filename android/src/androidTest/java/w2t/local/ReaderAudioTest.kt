package w2t.local

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.drdisagree.teledrive.R
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test

/** A real, silent eight-second PCM file. Validate the actual pointer-to-player mapping. */
class ReaderAudioTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()
    private var source: File? = null

    @After fun cleanup() { source?.delete() }

    @Test fun localWaveformReflectsSamples() {
        val file = File.createTempFile("voice-level", ".wav", ui.activity.cacheDir)
        source = file
        val size = 16000
        val pcm = ByteBuffer.allocate(44 + size).order(ByteOrder.LITTLE_ENDIAN)
            .put("RIFF".toByteArray()).putInt(36 + size).put("WAVEfmt ".toByteArray()).putInt(16)
            .putShort(1).putShort(1).putInt(8000).putInt(16000).putShort(2).putShort(16)
            .put("data".toByteArray()).putInt(size)
        repeat(8000) { pcm.putShort(if (it < 4000) 0 else 16000) }
        file.writeBytes(pcm.array())
        val waveform = checkNotNull(kotlinx.coroutines.runBlocking { decodeVoice(file) })
        check(waveform.durationMs in 990L..1010L)
        val peaks = checkNotNull(waveform.peaks)
        check(peaks.first() == 0f && peaks.last() > 0.4f)
    }

    @Test fun zeroAtRightForHebrew() = verify(LayoutDirection.Rtl)
    @Test fun zeroAtLeftForEnglish() = verify(LayoutDirection.Ltr)

    private fun verify(direction: LayoutDirection) {
        val file = File.createTempFile("reader-audio", ".wav", ui.activity.cacheDir)
        source = file
        val size = 8 * 8_000 * 2
        file.writeBytes(ByteBuffer.allocate(44 + size).order(ByteOrder.LITTLE_ENDIAN)
            .put("RIFF".toByteArray()).putInt(36 + size).put("WAVEfmt ".toByteArray()).putInt(16)
            .putShort(1).putShort(1).putInt(8_000).putInt(16_000).putShort(2).putShort(16)
            .put("data".toByteArray()).putInt(size).array())
        val failed = AtomicBoolean(false)
        val position = AtomicLong()
        ui.setContent {
            MaterialTheme {
                CompositionLocalProvider(LocalLayoutDirection provides direction) {
                    Box(Modifier.width(240.dp)) {
                        LocalPlayback(file, inline = true, autoStart = false, rememberPosition = position::set) {
                            failed.set(true)
                        }
                    }
                }
            }
        }
        val seek = ui.onNodeWithContentDescription(ui.activity.getString(R.string.reader_seek))
        ui.waitUntil(12_000) {
            val info = seek.fetchSemanticsNode().config.getOrNull(SemanticsProperties.ProgressBarRangeInfo)
            info != null && info.range.endInclusive > 7_000f
        }
        ui.onNodeWithContentDescription(ui.activity.getString(R.string.cloud_play)).assertIsDisplayed()
        val end = if (direction == LayoutDirection.Rtl) 0.2f else 0.8f
        seek.performTouchInput { click(Offset(width * end, center.y)) }
        ui.waitUntil(5_000) { position.get() >= 5_000L }
        seek.performTouchInput { click(Offset(width * (1f - end), center.y)) }
        ui.waitUntil(5_000) { position.get() in 0L..3_000L }
        assertFalse(failed.get())
    }
}
