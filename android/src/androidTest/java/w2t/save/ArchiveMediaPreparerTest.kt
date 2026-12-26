package w2t.save

import android.os.Bundle
import android.os.ResultReceiver
import android.content.Context
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.runBlocking
import w2t.local.ShareLeases
import w2t.local.WorkspaceActivity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import androidx.exifinterface.media.ExifInterface
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import java.io.File
import java.io.ByteArrayOutputStream
import java.time.Instant
import java.time.ZoneId
import java.util.UUID
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Exercises the real preparation pipeline with synthetic fixtures. No real conversation media and
 * no app-wide state beyond the private `archive-media` working area this service owns.
 */
@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 30)
class ArchiveMediaPreparerTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val zone = ZoneId.of("Asia/Jerusalem")
    private val messageMillis = Instant.parse("2021-08-01T10:00:00Z").toEpochMilli()
    private lateinit var workspace: File
    private lateinit var preparer: ArchiveMediaPreparer
    private lateinit var root: File

    @Before fun createWorkspace() {
        assertEquals((if (com.drdisagree.teledrive.BuildConfig.CLOUD_ENABLED) "com.menis10tec.w2t.qa.cloud" else "com.menis10tec.w2t.qa"), context.packageName)
        workspace = File(context.noBackupFilesDir, "library/archival-test-${UUID.randomUUID()}").apply { mkdirs() }
        root = File(context.noBackupFilesDir, "archive-media")
        preparer = ArchiveMediaPreparer(context)
    }

    @After fun cleanup() {
        workspace.deleteRecursively()
        root.deleteRecursively()
    }

    private fun request(
        file: File, millis: Long?, name: String = file.name, declared: String = "",
        known: List<KnownArtifact> = emptyList()
    ) = PrepareRequest(
        source = file, name = name, mime = "", sourceDigest = declared,
        messageMillis = millis,
        precision = if (millis == null) TimestampPrecision.UNKNOWN else TimestampPrecision.MINUTE,
        zone = zone.id, conversationId = "test", position = 0, occurrenceKey = "occ", known = known
    )

    private fun jpeg(name: String, color: Int = 0xff207360.toInt()): File {
        val file = File(workspace, name)
        val bitmap = Bitmap.createBitmap(8, 6, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(color)
            file.outputStream().use { assertTrue(bitmap.compress(Bitmap.CompressFormat.JPEG, 92, it)) }
        } finally {
            bitmap.recycle()
        }
        assertNull(ExifInterface(file).getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL))
        return file
    }

    private fun jpegWithCapture(name: String): File {
        val file = jpeg(name)
        ExifInterface(file).apply {
            setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, "2018:02:03 10:11:12")
            setAttribute(ExifInterface.TAG_DATETIME, "2018:02:03 10:11:12")
            setAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL, "+02:00")
            saveAttributes()
        }
        return file
    }

    private fun bytes(vararg values: Int): ByteArray = ByteArray(values.size) { values[it].toByte() }

    private fun box(type: String, payload: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        val size = 8 + payload.size
        out.write(byteArrayOf((size ushr 24).toByte(), (size ushr 16).toByte(), (size ushr 8).toByte(), size.toByte()))
        out.write(type.toByteArray(Charsets.US_ASCII))
        out.write(payload)
        return out.toByteArray()
    }

    private fun fullBox(type: String, body: ByteArray) = box(type, byteArrayOf(0, 0, 0, 0) + body)

    private fun ints(vararg values: Int): ByteArray {
        val out = ByteArrayOutputStream()
        for (value in values) {
            out.write(value ushr 24); out.write(value ushr 16); out.write(value ushr 8); out.write(value)
        }
        return out.toByteArray()
    }

    /** A container with the timestamp headers [Mp4Timestamps] reads and rewrites. */
    private fun syntheticMp4(name: String, creation: Int = 0): File {
        val mvhd = fullBox("mvhd", ints(creation, creation, 1000, 0) + ByteArray(92))
        val tkhd = fullBox("tkhd", ints(creation, creation, 0, 0, 0, 0, 0, 0) + ByteArray(8))
        val mdhd = fullBox("mdhd", ints(creation, creation, 1000, 0) + ByteArray(4))
        val trak = box("trak", tkhd + box("mdia", mdhd))
        val moov = box("moov", mvhd + trak)
        val ftyp = box("ftyp", "isom".toByteArray(Charsets.US_ASCII) + ints(0x200))
        return File(workspace, name).apply { writeBytes(ftyp + moov) }
    }

    private fun hash(file: File) = ArchiveMediaPreparer.fullHashOf(file)

    @Test fun freshDirectoryPreparesTheFirstImage() {
        root.deleteRecursively()
        val source = jpeg("fresh.jpg")
        val before = hash(source)
        val prepared = preparer.prepare(request(source, messageMillis))
        assertEquals(MetadataOutcome.CORRECTED, prepared.outcome)
        assertTrue(prepared.verified)
        assertTrue(prepared.derived)
        assertTrue(prepared.file.canonicalPath.startsWith(root.canonicalPath + File.separator))
        assertTrue(prepared.file.isFile)
        assertEquals(before, hash(source))
        assertEquals(hash(prepared.file), prepared.sha256)
        val readback = MediaTimestamps.readExif(ExifInterface(prepared.file), zone, requireOffset = true)
        assertNotNull(readback)
        assertEquals(messageMillis, readback!!.toEpochMilli())
    }

    @Test fun reliableCaptureMetadataIsPreservedWithoutRewriting() {
        val source = jpegWithCapture("capture.jpg")
        val before = hash(source)
        val prepared = preparer.prepare(request(source, messageMillis))
        assertEquals(MetadataOutcome.PRESERVED, prepared.outcome)
        assertEquals(TimestampOrigin.CAPTURE, prepared.selected.origin)
        assertEquals(source.canonicalPath, prepared.file.canonicalPath)
        assertEquals(before, prepared.sha256)
        assertEquals(before, hash(source))
        assertEquals("2018:02:03 10:11:12", ExifInterface(source).getAttribute(ExifInterface.TAG_DATETIME_ORIGINAL))
    }

    @Test fun contradictoryEmbeddedEvidenceNeverRewritesTheOriginal() {
        val source = jpegWithCapture("contradiction.jpg")
        ExifInterface(source).apply {
            // A second embedded date that disagrees by years must not replace the original capture.
            setAttribute(ExifInterface.TAG_DATETIME_DIGITIZED, "2021:08:01 10:00:00")
            setAttribute(ExifInterface.TAG_OFFSET_TIME_DIGITIZED, "+03:00")
            saveAttributes()
        }
        val before = hash(source)
        val prepared = preparer.prepare(request(source, messageMillis))
        assertEquals(TimestampOrigin.CAPTURE, prepared.selected.origin)
        assertEquals(source.canonicalPath, prepared.file.canonicalPath)
        assertEquals(before, hash(source))
        assertEquals(Instant.parse("2018-02-03T08:11:12Z").toEpochMilli(), prepared.selected.epochMillis)
    }

    @Test fun placeholderEmbeddedDateIsNotTreatedAsACapture() {
        val source = jpeg("placeholder.jpg")
        ExifInterface(source).apply {
            for (tag in listOf(ExifInterface.TAG_DATETIME, ExifInterface.TAG_DATETIME_ORIGINAL,
                ExifInterface.TAG_DATETIME_DIGITIZED)) setAttribute(tag, "1904:01:01 00:00:00")
            saveAttributes()
        }
        val prepared = preparer.prepare(request(source, messageMillis))
        assertEquals(TimestampOrigin.MESSAGE, prepared.selected.origin)
        assertEquals(MetadataOutcome.CORRECTED, prepared.outcome)
        assertEquals(messageMillis,
            MediaTimestamps.readExif(ExifInterface(prepared.file), zone, requireOffset = true)!!.toEpochMilli())
    }

    @Test fun videoContainerTimestampIsWrittenAndVerified() {
        val source = syntheticMp4("clip.mp4")
        assertNull(Mp4Timestamps.readCreation(source))
        val prepared = preparer.prepare(request(source, messageMillis, name = "clip.mp4"))
        assertEquals(MetadataOutcome.CORRECTED, prepared.outcome)
        assertTrue(prepared.verified)
        assertEquals(messageMillis, Mp4Timestamps.readCreation(prepared.file)!!.toEpochMilli())
    }

    @Test fun preparedArtifactIsReused() {
        val source = jpeg("reuse.jpg")
        val once = preparer.prepare(request(source, messageMillis))
        val twice = preparer.prepare(request(source, messageMillis))
        assertEquals(once.file.canonicalPath, twice.file.canonicalPath)
        assertEquals(once.sha256, twice.sha256)
        assertEquals(once.selected, twice.selected)
    }

    @Test fun corruptedPreparedArtifactIsRebuilt() {
        val source = jpeg("rebuild.jpg")
        val once = preparer.prepare(request(source, messageMillis))
        assertTrue(once.file.isFile)
        once.file.writeBytes(bytes(1, 2, 3))
        val again = preparer.prepare(request(source, messageMillis))
        assertEquals(MetadataOutcome.CORRECTED, again.outcome)
        assertTrue(again.verified)
        assertEquals(hash(again.file), again.sha256)
        assertEquals(messageMillis,
            MediaTimestamps.readExif(ExifInterface(again.file), zone, requireOffset = true)!!.toEpochMilli())
    }

    @Test fun insufficientStorageIsIdentifiableAndRetryable() {
        val source = jpeg("nospace.jpg")
        val before = hash(source)
        val blocked = ArchiveMediaPreparer(context, space = { 0L })
        val failed = blocked.prepare(request(source, messageMillis))
        assertEquals(MetadataOutcome.FAILED, failed.outcome)
        assertEquals("NO_SPACE", failed.failure)
        assertTrue(!failed.verified)
        assertEquals(source.canonicalPath, failed.file.canonicalPath)
        assertEquals(before, hash(source))
        val retry = preparer.prepare(request(source, messageMillis))
        assertEquals(MetadataOutcome.CORRECTED, retry.outcome)
        assertTrue(retry.verified)
    }

    @Test fun failedMetadataWriteKeepsTheOriginal() {
        val source = File(workspace, "broken.jpg").apply { writeBytes(bytes(1, 2, 3, 4)) }
        val before = hash(source)
        val prepared = preparer.prepare(request(source, messageMillis))
        assertEquals(MetadataOutcome.FAILED, prepared.outcome)
        assertNotNull(prepared.failure)
        assertTrue(!prepared.verified)
        assertEquals(source.canonicalPath, prepared.file.canonicalPath)
        assertEquals(before, hash(source))
    }

    @Test fun unsupportedFormatKeepsItsBytes() {
        val source = File(workspace, "voice.mp3").apply { writeBytes(bytes(9, 8, 7)) }
        val prepared = preparer.prepare(request(source, messageMillis, name = "voice.mp3"))
        assertEquals(MetadataOutcome.UNSUPPORTED, prepared.outcome)
        assertEquals(source.canonicalPath, prepared.file.canonicalPath)
        assertEquals(hash(source), prepared.sha256)
        assertNull(prepared.selected.epochMillis)
    }

    @Test fun sourceAndArchivalDigestsStayIndependent() {
        val source = jpeg("digest.jpg")
        val declared = hash(source)
        val prepared = preparer.prepare(request(source, messageMillis, declared = declared))
        assertEquals(declared, prepared.sourceDigest)
        assertNotEquals(declared, prepared.sha256)
        assertEquals(hash(source), prepared.sourceDigest)
        assertEquals(hash(prepared.file), prepared.sha256)
    }

    @Test fun restoredCorrectedFileKeepsMessageProvenance() {
        val source = jpeg("restore.jpg")
        val first = preparer.prepare(request(source, messageMillis))
        source.writeBytes(first.file.readBytes())
        val known = KnownArtifact(first.sha256, first.selected, first.embeddedMillis,
            first.outcome, first.verified, first.failure)
        val repeated = preparer.prepare(request(source, messageMillis, known = listOf(known)))
        assertEquals(TimestampOrigin.MESSAGE, repeated.selected.origin)
        assertEquals(MetadataOutcome.CORRECTED, repeated.outcome)
        assertEquals(source.canonicalPath, repeated.file.canonicalPath)
        assertTrue(repeated.verified)
        // Without the recorded decision the written tag would be mistaken for a camera capture.
        val naive = preparer.prepare(request(source, messageMillis))
        assertEquals(TimestampOrigin.CAPTURE, naive.selected.origin)
    }

    @Test fun modificationOnlyDateIsNeverPromotedToCaptureDate() {
        val march2018 = Instant.parse("2018-03-12T12:32:00Z").toEpochMilli()
        val source = jpeg("modified-2026.jpg")
        ExifInterface(source).apply {
            setAttribute(ExifInterface.TAG_DATETIME, "2026:12:16 14:00:00")
            setAttribute(ExifInterface.TAG_OFFSET_TIME, "+02:00")
            setAttribute(ExifInterface.TAG_MAKE, "SyntheticCam")
            saveAttributes()
        }
        val prepared = preparer.prepare(request(source, march2018))
        assertEquals(MetadataOutcome.CORRECTED, prepared.outcome)
        assertEquals(TimestampOrigin.MESSAGE, prepared.selected.origin)
        assertEquals(march2018, prepared.selected.epochMillis)
        val outExif = ExifInterface(prepared.file)
        assertEquals("SyntheticCam", outExif.getAttribute(ExifInterface.TAG_MAKE))
        assertEquals(march2018, MediaTimestamps.readExif(outExif, zone, requireOffset = true)!!.toEpochMilli())
    }

    @Test fun postMessageDigitizedDateIsRejectedConservatively() {
        val march2018 = Instant.parse("2018-03-12T12:32:00Z").toEpochMilli()
        val source = jpeg("digitized-2026.jpg")
        ExifInterface(source).apply {
            setAttribute(ExifInterface.TAG_DATETIME_DIGITIZED, "2026:12:16 14:00:00")
            setAttribute(ExifInterface.TAG_OFFSET_TIME_DIGITIZED, "+02:00")
            saveAttributes()
        }
        val prepared = preparer.prepare(request(source, march2018))
        assertEquals(MetadataOutcome.CORRECTED, prepared.outcome)
        assertEquals(TimestampOrigin.MESSAGE, prepared.selected.origin)
        assertEquals(march2018, prepared.selected.epochMillis)
    }

    @Test fun reliableFeb2018CaptureBeats2026ModificationTag() {
        val march2018 = Instant.parse("2018-03-12T12:32:00Z").toEpochMilli()
        val source = jpegWithCapture("feb-capture-2026-mod.jpg")
        ExifInterface(source).apply {
            setAttribute(ExifInterface.TAG_DATETIME, "2026:12:16 14:00:00")
            setAttribute(ExifInterface.TAG_OFFSET_TIME, "+02:00")
            saveAttributes()
        }
        val prepared = preparer.prepare(request(source, march2018))
        assertEquals(MetadataOutcome.PRESERVED, prepared.outcome)
        assertEquals(TimestampOrigin.CAPTURE, prepared.selected.origin)
        assertEquals(Instant.parse("2018-02-03T08:11:12Z").toEpochMilli(), prepared.selected.epochMillis)
    }

    private fun playableSyntheticMp4(name: String): File {
        val outFile = File(workspace, name)
        val width = 128
        val height = 96
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, 250_000)
            setInteger(MediaFormat.KEY_FRAME_RATE, 15)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
        }
        val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        val muxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
        var trackIndex = -1
        var muxerStarted = false
        try {
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val surface = encoder.createInputSurface()
            encoder.start()
            val colors = intArrayOf(0xff207360.toInt(), 0xff305090.toInt(), 0xff804040.toInt(),
                0xff408040.toInt(), 0xff606020.toInt(), 0xff202020.toInt())
            for (color in colors) {
                val canvas: Canvas = surface.lockCanvas(null)
                try { canvas.drawColor(color) } finally { surface.unlockCanvasAndPost(canvas) }
            }
            encoder.signalEndOfInputStream()
            val info = MediaCodec.BufferInfo()
            while (true) {
                val idx = encoder.dequeueOutputBuffer(info, 10_000)
                if (idx == MediaCodec.INFO_TRY_AGAIN_LATER) continue
                if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    trackIndex = muxer.addTrack(encoder.outputFormat)
                    muxer.start()
                    muxerStarted = true
                } else if (idx >= 0) {
                    val buf = encoder.getOutputBuffer(idx)!!
                    if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && info.size > 0 && muxerStarted) {
                        buf.position(info.offset)
                        buf.limit(info.offset + info.size)
                        muxer.writeSampleData(trackIndex, buf, info)
                    }
                    val eos = (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                    encoder.releaseOutputBuffer(idx, false)
                    if (eos) break
                }
            }
            surface.release()
        } finally {
            runCatching { encoder.stop() }
            runCatching { encoder.release() }
            if (muxerStarted) runCatching { muxer.stop() }
            runCatching { muxer.release() }
        }
        return outFile
    }

    private fun readTrackSummary(file: File): Pair<List<String>, Int> {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.absolutePath)
            val mimes = (0 until extractor.trackCount).map {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME).orEmpty()
            }
            if (extractor.trackCount > 0) extractor.selectTrack(0)
            var samples = 0
            while (extractor.sampleSize > 0) {
                samples++
                if (!extractor.advance()) break
            }
            return mimes to samples
        } finally {
            extractor.release()
        }
    }

    @Test fun remuxTimeAfterMessageIsNotCaptureWhileEarlierCaptureIsPreserved() {
        val source = syntheticMp4("remux.mp4")
        val february = Instant.parse("2018-02-03T08:11:12Z")
        val march = Instant.parse("2018-03-12T12:32:00Z")
        val later = Instant.parse("2024-08-01T10:00:00Z")
        Mp4Timestamps.rewrite(source, later)
        val corrected = preparer.prepare(request(source, march.toEpochMilli()))
        assertEquals(MetadataOutcome.CORRECTED, corrected.outcome)
        assertEquals(march, Mp4Timestamps.readCreation(corrected.file))
        assertEquals(later, Mp4Timestamps.readCreation(source))
        Mp4Timestamps.rewrite(source, february)
        val preserved = preparer.prepare(request(source, march.toEpochMilli()))
        assertEquals(MetadataOutcome.PRESERVED, preserved.outcome)
        assertEquals(february, Mp4Timestamps.readCreation(preserved.file))
        assertEquals(hash(source), preserved.sha256)
    }

    @Test fun delayedReceiverReadsFullDatedPhotoAndVideoUsingOnlyReadGrants() = runBlocking {
        val instant = Instant.parse("2018-03-12T12:32:00Z")
        val photo = jpeg("Family.jpg")
        ExifInterface(photo).apply {
            setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_ROTATE_90.toString())
            saveAttributes()
        }
        val video = playableSyntheticMp4("Family.mp4")
        val sources = listOf(photo, video)
        val prepared = sources.map { preparer.prepare(request(it, instant.toEpochMilli())) }
        val handoff = ShareLeases(context)
        val received = CountDownLatch(1)
        var observed: Bundle? = null
        val receiver = object : ResultReceiver(null) {
            override fun onReceiveResult(code: Int, data: Bundle?) {
                observed = data
                received.countDown()
            }
        }
        try {
            prepared.forEachIndexed { index, media ->
                assertEquals(MetadataOutcome.CORRECTED, media.outcome)
                // An independent copy removes any reliance on the application's working path.
                val restored = media.file.copyTo(File(workspace, "retrieved-${sources[index].name}"))
                assertEquals(media.sha256, hash(restored))
                if (index == 0) assertEquals(instant, MediaTimestamps.readExif(ExifInterface(restored), zone, true))
                else assertEquals(instant, Mp4Timestamps.readCreation(restored))
                handoff.add(restored, sources[index].name, media.sha256)
            }
            val share = handoff.intent()
                .setClassName(InstrumentationRegistry.getInstrumentation().context.packageName,
                    "w2t.local.DelayedShareReceiver")
                .putExtra("result", receiver)
            assertEquals("*/*", share.type)
            assertEquals(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION, share.flags)
            ActivityScenario.launch(WorkspaceActivity::class.java).use { scenario ->
                scenario.onActivity { activity -> activity.startActivity(share) }
                assertTrue("Receiver did not reply", received.await(20, TimeUnit.SECONDS))
                val result = requireNotNull(observed)
                assertNull(result.getString("error"))
                sources.forEachIndexed { index, file ->
                    assertEquals(file.name, result.getString("name$index"))
                    val bytes = prepared[index].file.readBytes()
                    org.junit.Assert.assertArrayEquals(MessageDigest.getInstance("SHA-256").digest(bytes),
                        result.getByteArray("sha$index"))
                }
                assertEquals("image/jpeg", result.getString("type0"))
                assertEquals("video/mp4", result.getString("type1"))
                assertEquals("2018:03:12 14:32:00", result.getString("date"))
                assertEquals(ExifInterface.ORIENTATION_ROTATE_90, result.getInt("orientation"))
                assertTrue(result.getString("video").orEmpty().startsWith("20180312T123200"))
            }
            handoff.discardUnsent()
            val first = share.clipData!!.getItemAt(0).uri
            assertTrue(runCatching { context.contentResolver.openInputStream(first)?.close() }.isFailure)
        } finally {
            handoff.discardUnsent()
        }
    }

    @Test fun playableVideoPreservesStreamsDimensionsDurationAndReadability() {
        val source = playableSyntheticMp4("playable.mp4")
        val beforeHash = hash(source)
        val (beforeMimes, beforeSamples) = readTrackSummary(source)
        assertTrue(beforeMimes.any { it.startsWith("video/") })
        assertTrue(beforeSamples > 0)
        val beforeMeta = MediaMetadataRetriever().run {
            try {
                setDataSource(source.absolutePath)
                val w = extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)!!.toInt()
                val h = extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)!!.toInt()
                val d = extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)!!.toLong()
                Triple(w, h, d)
            } finally { release() }
        }
        assertEquals(128, beforeMeta.first)
        assertEquals(96, beforeMeta.second)
        assertTrue(beforeMeta.third > 0L)

        val prepared = preparer.prepare(request(source, messageMillis, name = "playable.mp4"))
        assertEquals(MetadataOutcome.CORRECTED, prepared.outcome)
        assertTrue(prepared.verified)
        assertTrue(prepared.derived)
        assertEquals(beforeHash, hash(source))
        assertEquals(messageMillis, Mp4Timestamps.readCreation(prepared.file)!!.toEpochMilli())

        val (afterMimes, afterSamples) = readTrackSummary(prepared.file)
        assertEquals(beforeMimes, afterMimes)
        assertEquals(beforeSamples, afterSamples)
        MediaMetadataRetriever().run {
            try {
                setDataSource(prepared.file.absolutePath)
                assertEquals(128, extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)!!.toInt())
                assertEquals(96, extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)!!.toInt())
                assertEquals(beforeMeta.third, extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)!!.toLong())
                val frame = getFrameAtTime(0)
                assertNotNull(frame)
                frame!!.recycle()
            } finally { release() }
        }
    }
}
