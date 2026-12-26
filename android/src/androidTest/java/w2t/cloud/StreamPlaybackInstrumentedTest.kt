package w2t.cloud

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.SystemClock
import android.util.Log
import android.view.SurfaceView
import android.view.ViewGroup
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.drdisagree.teledrive.core.media.PartedTelegramDataSource
import com.drdisagree.teledrive.core.telegram.RemoteDocument
import java.io.File
import java.io.RandomAccessFile
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import w2t.drive.CloudDrive
import w2t.drive.CloudWire
import w2t.drive.Discovery
import w2t.drive.DocumentThumbnail
import w2t.local.WorkspaceActivity

/**
 * Android QA only. Pass -e w2tTrip true to require the synthetic files/qa-trip.mp4 fixture.
 * Without it, generate a short AVC clip and still exercise the decoder and release path.
 * The network boundary is simulated. Measured bytes count completed logical range requests.
 */
@RunWith(AndroidJUnit4::class)
@androidx.annotation.OptIn(UnstableApi::class)
class StreamPlaybackInstrumentedTest {
    private class RangeWire(private val file: File) : CloudWire {
        private var channel: CloudDrive? = null
        private val rows = mutableListOf<RemoteDocument>()
        var uploads = 0
        var fullReads = 0
        val offsets = CopyOnWriteArrayList<Long>()
        val bytes = AtomicLong()
        val blocked = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        @Volatile var blockRange = false

        override suspend fun account() = 27L
        override suspend fun discover(account: Long) = channel?.let { Discovery.Found(it) } ?: Discovery.Missing
        override suspend fun create(account: Long, marker: String) =
            CloudDrive(account, -941L, marker).also { check(channel == null); channel = it }
        override suspend fun verify(drive: CloudDrive) { check(drive == channel) }
        override suspend fun documents(drive: CloudDrive) = rows.reversed()

        override suspend fun send(
            drive: CloudDrive, file: File, caption: String,
            onPending: suspend (Long) -> Unit, progress: (Long, Long) -> Unit
        ): RemoteDocument {
            val id = rows.size + 1L
            if (id != 1L) { // First message is the channel seal.
                check(file == this.file)
                uploads++
            }
            return RemoteDocument(drive.chatId, id, "ref-$id", "doc-$id", file.name,
                "application/octet-stream", file.length(), caption, 1).also { rows += it }
        }

        override suspend fun range(
            drive: CloudDrive, document: RemoteDocument, offset: Long, count: Int
        ): ByteArray {
            check(document == rows[1] && offset >= 0 && count in 1..2 * 1024 * 1024 && offset + count <= file.length())
            offsets += offset
            if (blockRange) {
                blocked.countDown()
                try {
                    delay(15_000)
                    error("Reader did not cancel the in-flight range")
                } catch (e: kotlinx.coroutines.CancellationException) {
                    cancelled.countDown()
                    throw e
                }
            }
            delay(80) // Synthetic latency makes draining the entire clip before decoding measurable.
            val data = RandomAccessFile(file, "r").use { source ->
                source.seek(offset)
                ByteArray(count).also(source::readFully)
            }
            bytes.addAndGet(data.size.toLong())
            return data
        }

        override suspend fun download(
            drive: CloudDrive, document: RemoteDocument, target: File, progress: (Long, Long) -> Unit
        ) {
            check(document == rows[1])
            fullReads++
            file.copyTo(target)
        }
    }

    @Test fun renderSeekCancelAndExplicitDownload() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName in setOf("com.menis10tec.w2t.qa", "com.menis10tec.w2t.qa.cloud"))
        val large = InstrumentationRegistry.getArguments().getString("w2tTrip") == "true"
        val dir = File(context.cacheDir, "range-test-${UUID.randomUUID()}").apply { check(mkdirs()) }
        try {
            val clip = if (large) File(context.filesDir, "qa-trip.mp4") else shortClip(File(dir, "small.mp4"))
            if (large) assertEquals(70_356_519L, clip.length())
            val digest = fullHash(clip)
            if (large) assertEquals("3a5a9d1aafc42654704becafd1904d89c009e2b3256e71d1cd80dac398573bc8", digest)
            val poster = checkNotNull(DocumentThumbnail.prepare(clip))
            assertTrue(poster.width in 1..320 && poster.height in 1..320)
            assertTrue(poster.jpeg.size in 1..DocumentThumbnail.MAX_BYTES)
            val info = OccurrenceDetails.read(clip)
            assertTrue(info.width > 0 && info.height > 0 && info.durationMs > 0)
            assertEquals(info.width.toDouble() / info.height, poster.width.toDouble() / poster.height, 0.03)
            assertEquals(digest, fullHash(clip))
            val wire = RangeWire(clip)
            val writes = AccountWrites(wire.account(), wire, dir, ByteArray(32) { 72 }, { true }, gapMillis = 1L)
            val drive = writes.open(charArrayOf(), create = true)
            try {
                drive.syncMedia(clip, digest, encrypted = false)
                val item = drive.inventory().single()
                assertEquals(0L, wire.bytes.get())
                assertEquals(0, wire.fullReads)
                exercisePlayback(drive, item, wire, large)
                assertEquals(0, wire.fullReads)
                val destination = File(dir, "fallback.mp4")
                drive.restoreMedia(digest, destination)
                assertEquals(digest, fullHash(destination))
                assertEquals(1, wire.fullReads)
                assertEquals(1, wire.uploads)
                Log.i(TAG, "explicitDownloadVerified=true uploads=${wire.uploads} fullReads=${wire.fullReads}")
            } finally { drive.close() }
        } finally { dir.deleteRecursively() }
        Unit
    }

    private fun exercisePlayback(drive: BoundDrive, item: BackupObject, wire: RangeWire, large: Boolean) {
        val first = CountDownLatch(1)
        val sought = CountDownLatch(1)
        val error = AtomicReference<PlaybackException>()
        val started = AtomicLong()
        val firstBytes = AtomicLong()
        val targetMs = AtomicLong(-1)
        val seekStart = AtomicLong()
        val positioned = AtomicLong(-1)
        val nearEndOffset = AtomicLong(-1)
        ActivityScenario.launch(WorkspaceActivity::class.java).use { scenario ->
            var player: ExoPlayer? = null
            fun source() = ProgressiveMediaSource.Factory {
                PartedTelegramDataSource { drive.streamMedia(item) }
            }.createMediaSource(MediaItem.fromUri("w2t://stream/${item.file.label}"))
            fun release() = scenario.onActivity { player?.release(); player = null }
            try {
                scenario.onActivity { activity ->
                    val surface = SurfaceView(activity)
                    activity.addContentView(surface, ViewGroup.LayoutParams(320, 180))
                    val decoder = ExoPlayer.Builder(activity).build()
                    player = decoder
                    decoder.volume = 0f
                    decoder.setVideoSurfaceView(surface)
                    decoder.addListener(object : Player.Listener {
                        override fun onPlayerError(failure: PlaybackException) {
                            error.set(failure)
                            first.countDown()
                            sought.countDown()
                        }
                        override fun onRenderedFirstFrame() {
                            if (first.count != 0L) {
                                firstBytes.set(wire.bytes.get())
                                val elapsed = SystemClock.elapsedRealtime() - started.get()
                                Log.i(TAG, "fakeRange size=${item.file.bytes} firstBytes=${firstBytes.get()} firstMs=$elapsed")
                                first.countDown()
                            } else if (targetMs.get() >= 0 && decoder.currentPosition >= targetMs.get() - 250) {
                                positioned.set(decoder.currentPosition)
                                nearEndOffset.set(wire.offsets.last())
                                sought.countDown()
                            }
                        }
                    })
                    decoder.setMediaSource(source())
                    started.set(SystemClock.elapsedRealtime())
                    decoder.prepare()
                    decoder.playWhenReady = true
                }
                assertTrue("No rendered video frame", first.await(25, TimeUnit.SECONDS))
                error.get()?.let { throw AssertionError("Initial frame failed", it) }
                assertTrue(firstBytes.get() > 0L)
                if (large) assertTrue("Entire clip fetched before first frame", firstBytes.get() < item.file.bytes)
                val requestsBeforeSeek = wire.offsets.size
                scenario.onActivity {
                    val decoder = checkNotNull(player)
                    check(decoder.isCurrentMediaItemSeekable && decoder.duration > 0)
                    targetMs.set(if (large) 65_000L else decoder.duration * 3 / 4)
                    seekStart.set(SystemClock.elapsedRealtime())
                    decoder.seekTo(targetMs.get())
                }
                assertTrue("No frame after seek", sought.await(25, TimeUnit.SECONDS))
                error.get()?.let { throw AssertionError("Seek failed", it) }
                val seekTime = SystemClock.elapsedRealtime() - seekStart.get()
                val ranges = wire.offsets.drop(requestsBeforeSeek)
                Log.i(TAG, "seekMs=$seekTime positionMs=${positioned.get()} offset=${nearEndOffset.get()} ranges=${ranges.size}")
                if (large) assertTrue("No remote seek near end", ranges.any { it >= item.file.bytes * 4 / 5 })
                release()

                // Reopen cold, hold a real outstanding range, then dismiss the player as StreamPlayer does.
                wire.blockRange = true
                scenario.onActivity { activity ->
                    val decoder = ExoPlayer.Builder(activity).build()
                    player = decoder
                    decoder.setMediaSource(source())
                    decoder.prepare()
                }
                assertTrue("No range in progress", wire.blocked.await(10, TimeUnit.SECONDS))
                val bytesAtClose = wire.bytes.get()
                val callsAtClose = wire.offsets.size
                release()
                assertTrue("Release left range active", wire.cancelled.await(5, TimeUnit.SECONDS))
                SystemClock.sleep(300)
                assertEquals(bytesAtClose, wire.bytes.get())
                assertEquals(callsAtClose, wire.offsets.size)
                Log.i(TAG, "cancelled=true afterCloseBytes=${wire.bytes.get() - bytesAtClose} totalBytes=${wire.bytes.get()}")
            } finally { release() }
        }
    }

    private companion object { const val TAG = "W2TPlayback" }
}

internal fun shortClip(file: File): File {
    val mime = MediaFormat.MIMETYPE_VIDEO_AVC
    val format = MediaFormat.createVideoFormat(mime, 128, 96).apply {
        setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
        setInteger(MediaFormat.KEY_BIT_RATE, 250_000)
        setInteger(MediaFormat.KEY_FRAME_RATE, 4)
        setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 0)
    }
    val encoder = MediaCodec.createEncoderByType(mime)
    val muxer = MediaMuxer(file.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
    var track = -1
    try {
        encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val input = encoder.createInputSurface()
        try {
            encoder.start()
            repeat(8) { n ->
                val canvas = input.lockCanvas(null)
                try { canvas.drawRGB(30 + 20 * n, 130, 180) } finally { input.unlockCanvasAndPost(canvas) }
            }
            encoder.signalEndOfInputStream()
            val info = MediaCodec.BufferInfo()
            val deadline = SystemClock.elapsedRealtime() + 15_000
            var frame = 0L
            while (true) {
                check(SystemClock.elapsedRealtime() < deadline) { "Encoder timeout" }
                val i = encoder.dequeueOutputBuffer(info, 10_000)
                if (i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    track = muxer.addTrack(encoder.outputFormat)
                    muxer.start()
                } else if (i >= 0) {
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && info.size > 0) {
                        info.presentationTimeUs = frame++ * 250_000L
                        muxer.writeSampleData(track, checkNotNull(encoder.getOutputBuffer(i)), info)
                    }
                    encoder.releaseOutputBuffer(i, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                }
            }
            check(frame > 1)
        } finally { input.release() }
    } finally {
        runCatching { encoder.stop() }
        encoder.release()
        if (track >= 0) muxer.stop()
        muxer.release()
    }
    return file
}
