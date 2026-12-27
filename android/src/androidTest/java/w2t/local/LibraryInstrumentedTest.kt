package w2t.local

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.SdkSuppress
import kotlinx.coroutines.runBlocking
import org.junit.*
import org.junit.Assert.*
import org.junit.runner.RunWith
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(AndroidJUnit4::class)
@SdkSuppress(minSdkVersion = 30)
class LibraryInstrumentedTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val library = Library(context)
    private val title = "Synthetic-" + UUID.randomUUID()
    private val uris = mutableListOf<Uri>()
    private val staged = mutableListOf<java.io.File>()

    private fun source(name: String, write: (java.io.OutputStream) -> Unit): Uri {
        check(context.packageName == (if (com.drdisagree.teledrive.BuildConfig.CLOUD_ENABLED) "com.menis10tec.w2t.qa.cloud" else "com.menis10tec.w2t.qa"))
        val uri = requireNotNull(context.contentResolver.insert(
            MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
            ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, "$title-$name")
                put(MediaStore.MediaColumns.MIME_TYPE, if (name.endsWith("zip")) "application/zip" else "text/plain")
                put(MediaStore.MediaColumns.IS_PENDING,1)
            }))
        uris += uri
        requireNotNull(context.contentResolver.openOutputStream(uri)).use(write)
        context.contentResolver.update(uri,ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING,0) },null,null)
        return uri
    }
    private fun rows(count: Int) = (1..count).joinToString("\n") { i ->
        "31/12/2024, 08:15 - Dana: " + when (i) {
            1, 2 -> "photo.jpg (file attached)"
            3 -> "שלום\nsecond line"
            else -> "$title $i"
        }
    }
    private fun archive(count: Int) = source("$count.zip") { stream ->
        ZipOutputStream(stream).use { zip ->
            zip.putNextEntry(ZipEntry("_chat.txt")); zip.write(rows(count).toByteArray()); zip.closeEntry()
            zip.putNextEntry(ZipEntry("photo.jpg")); zip.write(byteArrayOf(1,2,3)); zip.closeEntry()
        }
    }
    private suspend fun read(uri: Uri) = library.stage(listOf(uri),title,"Asia/Jerusalem",true,null,null) {}
        .also { staged += it.dir }
    private suspend fun readAs(uri: Uri, importTitle: String) =
        library.stage(listOf(uri),importTitle,"Asia/Jerusalem",true,null,null) {}
            .also { staged += it.dir }
    private fun zipText(name: String, transcript: String, media: Map<String, ByteArray> = emptyMap()): Uri =
        source(name) { stream ->
            ZipOutputStream(stream).use { zip ->
                zip.putNextEntry(ZipEntry("_chat.txt")); zip.write(transcript.toByteArray()); zip.closeEntry()
                for ((entry, bytes) in media) {
                    zip.putNextEntry(ZipEntry(entry)); zip.write(bytes); zip.closeEntry()
                }
            }
        }
    private fun plainText(name: String, transcript: String): Uri =
        source(name) { it.write(transcript.toByteArray()) }
    private fun line(index: Int, sender: String, text: String): String =
        "31/12/2024, 08:%02d - %s: %s".format(index, sender, text)
    // A cold ViewModel may still be restoring a pending comparison. Receive schedules
    // the import only after that read completes, so await the actual writer on Main.
    private suspend fun receiveAndAwaitImport(vm: ChatSession, uri: android.net.Uri) =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
            check(vm.job == null)
            vm.receive(listOf(uri))
            kotlinx.coroutines.withTimeout(15_000) {
                while (vm.job == null) kotlinx.coroutines.delay(10)
                checkNotNull(vm.job).join()
                check(!checkNotNull(vm.job).isCancelled)
            }
        }

    private fun textsOf(snapshot: Snapshot) = snapshot.messages.map { it.text }

    @Test fun importPersistsChatAndCopiesMediaWithoutPreview() = runBlocking {
        val uri = source("files.zip") { out ->
            ZipOutputStream(out).use { zip ->
                zip.putNextEntry(ZipEntry("WhatsApp Chat with $title.txt"))
                zip.write("31/12/2024, 08:15 - Dana: sample.pdf (file attached)".toByteArray())
                zip.closeEntry()
                zip.putNextEntry(ZipEntry("sample.pdf"))
                zip.write("synthetic test file".toByteArray())
                zip.closeEntry()
            }
        }
        val vm = ChatSession(context.applicationContext as android.app.Application)
        val options = context.getSharedPreferences("chat.import",0)
        options.edit().putBoolean("downloads",true).commit()
        receiveAndAwaitImport(vm, uri)
        options.edit().remove("downloads").commit()
        assertTrue(vm.current == null)
        kotlinx.coroutines.withTimeout(10000) {
            while (vm.records.none { it.title == title }) kotlinx.coroutines.delay(50)
        }
        val record = library.records().single { it.title == title }
        assertTrue(library.waiting(record))
        assertTrue(vm.records.any { it.conversationId == record.conversationId })
        val publication = context.getSharedPreferences("media-sync",0)
        val key = "published/${record.conversationId}"
        try {
            assertTrue(Library(context).waiting(record))
            publication.edit().putBoolean(key,true).commit()
            assertFalse(Library(context).waiting(record))
        } finally {
            publication.edit().remove(key).commit()
        }
        val chat = library.open(record)
        assertEquals(title,chat.title)
        assertTrue(chat.saved)
        assertEquals(java.time.ZoneId.systemDefault().id,chat.zone)
        assertEquals(w2t.cloud.fullHash(chat.media.single()),chat.digests.single())
        kotlinx.coroutines.withTimeout(20000) { while (Exports.active.value != null) kotlinx.coroutines.delay(100) }
        val log = Exports.history(context).listFiles()!!.single { it.useLines { lines -> lines.first().contains(title) } }
        val output = Uri.parse(org.json.JSONObject(log.readLines().last()).getString("uri"))
        try {
            assertEquals("synthetic test file",context.contentResolver.openInputStream(output)!!.bufferedReader().use { it.readText() })
            assertTrue(chat.media.single().delete())
            val reopened = library.open(library.records().single { it.title == title })
            assertEquals(chat.digests,reopened.digests)
            assertEquals(chat.links.linked,reopened.links.linked)
            assertEquals("Dana",reopened.messages.single().sender)
        } finally {
            context.contentResolver.delete(output,null,null)
            log.delete()
        }
    }

    @Test fun cacheEvictionPreservesMediaLinkAndTranscript() = runBlocking {
        val saved = library.retain(read(archive(4)))
        val record = library.records().single { it.title == title }
        val prefs = context.getSharedPreferences("media-sync",0)
        try {
            check(!prefs.contains("binding"))
            prefs.edit().putString("binding","synthetic").putString("verified/${saved.conversationId}","other").apply()
            assertTrue(runCatching { library.openForReading(record) }.exceptionOrNull() is StaleMergeException)
            prefs.edit().putString("verified/${saved.conversationId}","synthetic").apply()
            // A legacy media marker alone cannot authorize eviction.
            assertEquals(saved.media, library.openForReading(record).media)
            val revision = requireNotNull(library.currentPublicationRevision(saved.conversationId))
            assertTrue(library.publishVerified(saved.conversationId, saved.hash, "synthetic", revision,
                "synthetic-label") { true }.committed)
            assertEquals(saved.media, library.openForReading(record).media)
            val proof = "readback/synthetic/${saved.digests.single()}"
            prefs.edit().putString(proof, "raw/1/3/" + "d".repeat(64)).commit()
            val cached = library.openForReading(record)
            val file = cached.media.single()
            assertTrue(file.startsWith(context.cacheDir.canonicalFile))
            library.preserveLocal(record,saved.digests.single())
            assertArrayEquals(byteArrayOf(1,2,3),saved.media.single().readBytes())
            assertFalse(file.exists())
            assertEquals(file,library.openForReading(record).media.single())
            assertTrue(file.delete())
            val evicted = library.openForReading(record)
            assertEquals(saved.links,evicted.links)
            assertTrue(library.acceptsTarget(evicted,evicted.media.single()))
            assertFalse(library.acceptsTarget(evicted,evicted.transcript))
            assertEquals(rows(4),evicted.transcript.readText())
            val originalUri = uris.single()
            val refilled = library.retain(read(originalUri))
            assertEquals(saved.dir,refilled.dir)
            assertArrayEquals(byteArrayOf(1,2,3),refilled.media.single().readBytes())
        } finally {
            library.clearCache(saved.dir)
            prefs.edit().remove("binding").remove("readback/synthetic/${saved.digests.single()}").apply()
        }
    }

    @Test fun previewKeepReopenRepeatExtend() = runBlocking {
        val original = archive(30)
        val preview = read(original)
        assertFalse(preview.saved)
        assertEquals(30,preview.messages.size)
        assertEquals(mapOf(0 to 0,1 to 0),preview.links.linked)
        val saved = library.retain(preview)
        assertFalse(preview.dir.exists())
        assertEquals(rows(30),saved.transcript.readText())
        assertArrayEquals(byteArrayOf(1,2,3),saved.media.single().readBytes())
        assertEquals("שלום\nsecond line",saved.messages[2].text)
        assertEquals(saved.dir,library.retain(read(original)).dir)
        val extended = library.retain(read(archive(35)))
        assertEquals(30,extended.previous)
        assertEquals(35,extended.messages.size)
        val reopened = Library(context).records().filter { it.title == title }
        assertEquals(1,reopened.size)
        val merged = library.open(reopened.single())
        assertEquals(35,merged.messages.size)
        assertEquals(saved.conversationId,merged.conversationId)
        assertEquals(2,merged.links.linked.size)
    }

    @Test fun transcriptOnlyNoExport() = runBlocking {
        val file = source("chat.txt") { it.write(rows(12).toByteArray()) }
        val saved = library.commitNew(read(file), waitForCloud = true)
        assertEquals(12,saved.messages.size)
        assertTrue(saved.media.isEmpty())
        assertEquals(setOf(0,1),saved.links.missing)
        assertEquals(rows(12),saved.transcript.readText())
        val record = library.records().single { it.title == title }
        assertFalse(record.meta.optBoolean("waitForCloud"))
        assertFalse(library.waiting(record))
    }

    @Test fun identicalReimportRepairsMissingMediaButRespectsConfirmedDeletion() = runBlocking {
        val uri = archive(4)
        val saved = library.retain(read(uri))
        assertTrue(saved.media.single().delete())
        val repaired = library.retain(read(uri))
        assertEquals(saved.dir, repaired.dir)
        assertArrayEquals(byteArrayOf(1, 2, 3), repaired.media.single().readBytes())

        val prefs = context.getSharedPreferences("media-sync", 0)
        prefs.edit().remove("binding").remove("verified/${saved.conversationId}").apply()
        val row = catalog(context, library, emptyList(), null).rows
            .single { it.chat?.conversationId == saved.conversationId }
        assertTrue(isProtectedOnlyLocal(context, library, row))
        assertFalse(deleteLocal(context, library, row))
        assertTrue(row.target.exists())
        assertTrue(deleteLocal(context, library, row, confirmed = true))
        assertFalse(row.target.exists())

        val again = library.retain(read(uri))
        assertEquals(saved.dir, again.dir)
        assertFalse(again.media.single().exists())
        assertEquals(1, library.records().count { it.title == title })
    }

    @Test fun olderShorterAndRenamedImportsMergeIntoOneStableConversation() = runBlocking {
        val base = (1..5).map { "base-$it" }
        val baseLines = base.mapIndexed { index, text -> line(10 + index, "Dana", text) }
        val saved = library.retain(read(plainText("base.txt", baseLines.joinToString("\n"))))
        val older = listOf("old-1", "old-2") + base
        val olderLines = listOf(line(8, "Dana", "old-1"), line(9, "Dana", "old-2")) + baseLines
        val merged = library.retain(readAs(plainText("older.txt", olderLines.joinToString("\n")),
            title + "-renamed"))
        assertEquals(saved.conversationId, merged.conversationId)
        assertEquals(title, merged.title)
        assertEquals(older, textsOf(merged))
        val record = library.records().single { it.conversationId == saved.conversationId }
        assertTrue(record.aliases().contains(title + "-renamed"))

        val shortened = library.retain(read(plainText("shorter.txt", baseLines.take(3).joinToString("\n"))))
        assertEquals(older, textsOf(shortened))
        assertEquals(1, library.records().count { it.conversationId == saved.conversationId })
    }

    private val sevenLines get() = (0..6).map { i ->
        val day = if (i < 3) 26 else 27
        val sender = if (i % 2 == 0) "Dana" else "+1 202-555-0147"
        "$day/12/2026, 08:0$i - $sender: הודעה $i"
    }

    @Test fun sevenTextMessagesWithDifferentDateFormattingStayOneChat() = runBlocking {
        val original = library.retain(read(plainText("original.txt", sevenLines.joinToString("\n"))))
        val copy = sevenLines.joinToString("\n").replace("/12/2026", ".12.26")
        val staged = read(plainText("repeat.txt", copy))
        val plan = library.plan(staged)
        assertTrue(plan is ImportPlan.Identical)
        val result = library.commitIdentical((plan as ImportPlan.Identical).record, staged)
        assertEquals(original.conversationId, result.conversationId)
        assertEquals(7, result.messages.size)
        assertEquals(original.hash, result.hash)
        assertEquals(1, library.records().count { it.title == title })
    }

    @Test fun reimportFillsTwoEmptyRowsWithoutDuplicatingOrErasingText() = runBlocking {
        val complete = sevenLines.joinToString("\n")
        val blank = complete.replace("הודעה 5", "").replace("הודעה 6", "")
        val original = library.retain(read(plainText("empty.txt", blank)))
        val staged = read(plainText("complete.txt", complete))
        val match = (library.plan(staged) as ImportPlan.Review).candidates.single()
        val merged = library.commitMerge(match.record, staged, requireNotNull(match.alignment))
        assertEquals(original.conversationId, merged.conversationId)
        assertEquals((0..6).map { "הודעה $it" }, textsOf(merged))
        assertEquals(textsOf(merged), textsOf(library.retain(read(plainText("older.txt", blank)))))
    }

    @Test fun sevenRowReviewKeepsBothDistinctMessagesAndSurvivesRestart() = runBlocking {
        val original = library.retain(read(plainText("original.txt", sevenLines.joinToString("\n"))))
        val changed = sevenLines.joinToString("\n").replace("הודעה 3", "עוד הודעה")
        val staged = read(plainText("changed.txt", changed))
        val review = library.plan(staged) as ImportPlan.Review
        assertEquals(6, review.candidates.single().alignment?.overlap)
        library.rememberReview(staged, review.candidates)
        val restarted = Library(context)
        val (input, candidates) = requireNotNull(restarted.restorePendingReview())
        val candidate = candidates.single { it.record.conversationId == original.conversationId }
        val merged = restarted.commitMerge(candidate.record, input, requireNotNull(candidate.alignment))
        assertEquals(original.conversationId, merged.conversationId)
        assertEquals(textsOf(original).toMutableList().apply { add(4, "עוד הודעה") }, textsOf(merged))
        assertEquals(8, library.retain(read(plainText("again.txt", changed))).messages.size)
        assertEquals(1, library.records().count { it.title == title })
    }

    @Test fun sameTitleUnrelatedImportNeedsReviewAndSeparationIsRemembered() = runBlocking {
        val saved = library.retain(read(plainText("same-base.txt",
            (1..5).joinToString("\n") { line(it, "Dana", "base-$it") })))
        val uri = plainText("same-unrelated.txt",
            (1..5).joinToString("\n") { line(it, "Noa", "other-$it") })
        val pendingSnapshot = read(uri)
        val plan = library.plan(pendingSnapshot)
        assertTrue(plan is ImportPlan.Review)
        val review = plan as ImportPlan.Review
        assertEquals(1, review.candidates.size)
        assertNull(review.candidates.single().alignment)
        assertEquals(1, library.records().count { it.title == title })

        library.rememberSeparation(saved.conversationId, pendingSnapshot.hash, library.fingerprintOf(pendingSnapshot))
        val retry = read(uri)
        assertTrue(library.plan(retry) is ImportPlan.New)
        val separate = library.commitNew(retry, waitForCloud = true)
        staged += separate.dir
        val kept = library.records().filter { it.title == title }
        assertEquals(2, kept.size)
        assertEquals(setOf(saved.conversationId, separate.conversationId), kept.map { it.conversationId }.toSet())
    }

    @Test fun partialOverlapReviewCanMergeWithoutDiscardingHistory() = runBlocking {
        val history = listOf(
            line(10, "Dana", "dana-1"), line(11, "Noa", "noa-1"), line(12, "Noa", "noa-2"),
            line(13, "Dana", "dana-2"), line(14, "Dana", "dana-3"))
        val saved = library.retain(read(plainText("partial-base.txt", history.joinToString("\n"))))
        val staged = read(plainText("partial-incoming.txt", history.takeLast(2).joinToString("\n")))
        val plan = library.plan(staged)
        assertTrue(plan is ImportPlan.Review)
        val candidate = (plan as ImportPlan.Review).candidates.single()
        val alignment = requireNotNull(candidate.alignment)
        assertEquals(2, alignment.overlap)
        val merged = library.commitMerge(candidate.record, staged, alignment)
        assertEquals(saved.conversationId, merged.conversationId)
        assertEquals(listOf("dana-1", "noa-1", "noa-2", "dana-2", "dana-3"), textsOf(merged))
    }

    @Test fun ambiguousReviewCancelMutatesNothing() = runBlocking {
        val ok = line(1, "Dana", "OK")
        val saved = library.retain(read(plainText("periodic-base.txt", List(5) { ok }.joinToString("\n"))))
        val before = library.records().single { it.conversationId == saved.conversationId }
        val uri = source("ambiguous.zip") { stream ->
            ZipOutputStream(stream).use { zip ->
                zip.putNextEntry(ZipEntry("WhatsApp Chat with $title.txt"))
                zip.write((List(3) { ok } + line(2, "Dana", "new")).joinToString("\n").toByteArray())
                zip.closeEntry()
            }
        }
        val vm = ChatSession(context.applicationContext as android.app.Application)
        receiveAndAwaitImport(vm, uri)
        val review = requireNotNull(vm.review)
        assertNull(vm.current)
        assertTrue(review.staged.dir.exists())
        assertNull(review.candidates.single().alignment)

        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { vm.cancelReview() }
        kotlinx.coroutines.withTimeout(10000) {
            while (review.staged.dir.exists()) kotlinx.coroutines.delay(50)
        }
        val after = library.records().single { it.conversationId == saved.conversationId }
        assertEquals(before.dir, after.dir)
        assertEquals(before.meta.getString("hash"), after.meta.getString("hash"))
        assertTrue(library.records().none { it.exportHashes().contains(review.staged.hash) })
    }

    @Test fun pendingIdentityReviewSurvivesProcessDeathAndCancellation() = runBlocking {
        val history = listOf(
            line(10, "Dana", "dana-1"), line(11, "Noa", "noa-1"), line(12, "Noa", "noa-2"),
            line(13, "Dana", "dana-2"), line(14, "Dana", "dana-3"))
        val saved = library.retain(read(plainText("pending-base.txt", history.joinToString("\n"))))
        val pending = read(plainText("pending-incoming.txt", history.takeLast(2).joinToString("\n")))
        val plan = library.plan(pending)
        assertTrue(plan is ImportPlan.Review)
        val candidates = (plan as ImportPlan.Review).candidates
        library.rememberReview(pending, candidates)
        assertTrue(java.io.File(pending.dir, ".review.json").isFile)

        val restarted = Library(context)
        restarted.cleanInterruptedImports()
        val restored = requireNotNull(restarted.restorePendingReview())
        assertEquals(pending.hash, restored.first.hash)
        assertEquals(pending.title, restored.first.title)
        assertEquals(candidates.map { it.record.conversationId },
            restored.second.map { it.record.conversationId })
        assertEquals(history.takeLast(2).joinToString("\n"), restored.first.transcript.readText())
        assertEquals(listOf("dana-2", "dana-3"), textsOf(restored.first))
        assertEquals(listOf("Dana", "Dana"), restored.first.messages.map { it.sender })

        // Cancellation is a decision and must not be resurrected by a later restart.
        restarted.forgetReview(restored.first)
        restarted.cleanInterruptedImports()
        assertNull(restarted.restorePendingReview())
        assertEquals(saved.conversationId, library.records().single { it.title == title }.conversationId)
    }

    @Test fun laterExportFillsMissingAttachmentOnExistingMessage() = runBlocking {
        val tail = (2..4).map { line(it, "Dana", "tail-$it") }
        val saved = library.retain(read(plainText("missing-media.txt",
            (listOf(line(1, "Dana", "<Media omitted>")) + tail).joinToString("\n"))))
        val incoming = (listOf(line(1, "Dana", "photo.jpg (file attached)")) + tail).joinToString("\n")
        val merged = library.retain(read(zipText("fills.zip", incoming, mapOf("photo.jpg" to byteArrayOf(7, 8, 9)))))
        assertEquals(saved.conversationId, merged.conversationId)
        assertEquals("photo.jpg", merged.messages[0].attachment)
        assertEquals(1, merged.media.size)
        assertEquals(0, merged.links.linked[0])
    }

    @Test fun mergeWithNewMediaKeepsPendingAndDropsStaleVerified() = runBlocking {
        val prefs = context.getSharedPreferences("media-sync", 0)
        val photo = byteArrayOf(1, 2, 3)
        val base = (listOf(line(1, "Dana", "photo.jpg (file attached)")) +
            (2..5).map { line(it, "Dana", "base-$it") }).joinToString("\n")
        val saved = library.retain(read(zipText("media-base.zip", base, mapOf("photo.jpg" to photo))))
        val scope = "synthetic-scope"
        prefs.edit().putString("binding", scope)
            .putString("verified/${saved.conversationId}", scope)
            .putBoolean("published/${saved.conversationId}", true)
            .putBoolean("pending/$scope/${saved.conversationId}", true).commit()
        try {
            val incoming = base + "\n" + line(6, "Dana", "second.jpg (file attached)")
            val merged = library.retain(read(zipText("media-extended.zip", incoming,
                mapOf("photo.jpg" to photo, "second.jpg" to byteArrayOf(9)))))
            assertEquals(saved.conversationId, merged.conversationId)
            assertEquals(2, merged.media.size)
            assertFalse(prefs.contains("verified/${saved.conversationId}"))
            assertFalse(prefs.contains("published/${saved.conversationId}"))
            assertTrue(prefs.contains("pending/$scope/${saved.conversationId}"))
            val record = library.records().single { it.conversationId == saved.conversationId }
            assertTrue(library.waiting(record))
        } finally {
            prefs.edit().remove("binding").remove("verified/${saved.conversationId}")
                .remove("published/${saved.conversationId}")
                .remove("pending/$scope/${saved.conversationId}").commit()
        }
    }

    @Test fun legacyRecordMigrationPreservesFilesAndCloudState() {
        val dirName = UUID.randomUUID().toString()
        val dir = java.io.File(context.noBackupFilesDir, "library/$dirName")
        check(dir.mkdirs())
        val transcript = listOf(
            line(1, "Dana", "photo.jpg (file attached)"),
            line(2, "Dana", "hello")
        ).joinToString("\n")
        val mediaBytes = byteArrayOf(4, 5, 6)
        java.io.File(dir, "_chat.txt").writeText(transcript)
        java.io.File(dir, "photo.jpg").writeBytes(mediaBytes)
        java.io.File(dir, "orphan.tmp").writeText("interrupted merge debris")
        val meta = org.json.JSONObject().apply {
            put("title", title); put("zone", "Asia/Jerusalem"); put("dayFirst", true)
            put("transcript", "_chat.txt"); put("hash", "legacyhash"); put("created", 1L)
            put("previous", 0); put("paths", org.json.JSONArray(listOf("photo.jpg")))
            put("skipped", org.json.JSONArray()); put("digests", org.json.JSONArray(listOf(w2t.cloud.fullHash(java.io.File(dir, "photo.jpg")))))
            put("mediaTimes", org.json.JSONArray(listOf(1L, 0L).take(1)))
            put("media", org.json.JSONArray(listOf("photo.jpg")))
            put("last", 2L); put("snippet", "hello"); put("uncertain", false)
        }
        java.io.File(dir, "record.json").writeText(meta.toString())
        val prefs = context.getSharedPreferences("media-sync", 0)
        prefs.edit().putString("verified/$dirName", "scope")
            .putBoolean("pending/scope/$dirName", true).commit()
        try {
            assertFalse(Library(context).records().any { it.dir == dir.canonicalFile })
            prefs.edit().putString("binding", "scope").commit()
            val record = Library(context).records().single { it.dir == dir.canonicalFile }
            assertEquals(dirName, record.conversationId)
            assertEquals(listOf(title), record.aliases())
            assertTrue(record.participants().contains("Dana"))
            assertTrue(record.exportHashes().contains("legacyhash"))
            assertArrayEquals(mediaBytes, java.io.File(dir, "photo.jpg").readBytes())
            assertEquals(transcript, java.io.File(dir, "_chat.txt").readText())
            assertFalse(java.io.File(dir, "orphan.tmp").exists())
            assertEquals("scope", prefs.getString("verified/$dirName", null))
            assertTrue(prefs.contains("pending/scope/$dirName"))
            val again = Library(context).records().single { it.dir == dir.canonicalFile }
            assertEquals(record.conversationId, again.conversationId)
        } finally {
            dir.deleteRecursively()
            prefs.edit().remove("binding").remove("verified/$dirName").remove("pending/scope/$dirName").commit()
        }
    }

    @Test fun failedImportLeavesPreviousConversationIntact() = runBlocking {
        val saved = library.retain(read(archive(4)))
        val before = saved.transcript.readText()
        val bad = source("broken.zip") { it.write("not a zip".toByteArray()) }
        assertTrue(runCatching { read(bad) }.isFailure)
        val after = library.open(library.records().single { it.conversationId == saved.conversationId })
        assertEquals(before, after.transcript.readText())
        assertEquals(4, after.messages.size)
    }

    @Test fun selfPreferenceUsesStableIdWithLegacyFallback() = runBlocking {
        val saved = library.retain(read(archive(4)))
        val prefs = context.getSharedPreferences("w2t.self", 0)
        val participants = participantsOf(library.open(
            library.records().single { it.conversationId == saved.conversationId }).messages)
        prefs.edit().remove(saved.conversationId).remove("legacy/$title").putString(title, "Dana").commit()
        try {
            // The legacy title key is claimed once and then owned by the stable conversation id.
            assertEquals("Dana", library.selfName(saved.conversationId, title, participants))
            assertEquals("Dana", library.selfName(saved.conversationId, title + "-renamed", participants))
            // An explicit reset is never resurrected by the old title key.
            library.setSelfName(saved.conversationId, null)
            assertNull(library.selfName(saved.conversationId, title + "-renamed", participants))
        } finally {
            prefs.edit().remove(saved.conversationId).remove(title).remove("legacy/$title").commit()
        }
    }

    @Test fun portableRoundTripRejectsWrongKeyAndSupportsUndo() = runBlocking {
        // Never include unrelated library contents in a test export.
        check(library.records().isEmpty())
        val saved = library.retain(read(archive(30)))
        val hidden = library.commitNew(readAs(plainText("hidden.txt", line(3, "Dana", "private")),
            "$title-other"), waitForCloud = false)
        context.getSharedPreferences("media-sync", 0).edit()
            .putString("owner/${hidden.conversationId}", "other-account").commit()
        assertFalse(library.records().any { it.conversationId == hidden.conversationId })
        val backup = source("portable.zip") { }
        val worker = w2t.recovery.RecoveryWork(context)
        val pass = UUID.randomUUID().toString().toCharArray()
        worker.start()
        try {
            worker.backup(backup,pass) {}
            val archive = context.contentResolver.openInputStream(backup)!!.use { it.readBytes() }
            assertFalse(archive.decodeToString().contains(title))
            assertTrue(runCatching { worker.preview(backup,UUID.randomUUID().toString().toCharArray()) {} }.isFailure)
            assertEquals(1,worker.preview(backup,pass) {}.skipped)
            check(saved.dir.deleteRecursively())
            val preview = worker.preview(backup,pass) {}
            assertEquals(1,preview.additions.size)
            assertTrue(library.records().isEmpty())
            worker.merge(preview)
            val result = library.open(library.records().single())
            assertEquals(rows(30),result.transcript.readText())
            assertEquals(30,result.messages.size)
            assertArrayEquals(byteArrayOf(1,2,3),result.media.single().readBytes())
            worker.undo(preview)
            assertTrue(library.records().isEmpty())
        } finally {
            pass.fill('\u0000')
            worker.close()
        }
    }

    @Test fun encryptedCloudLibraryRoundTrip() = runBlocking {
        check(library.records().isEmpty())
        val original = library.retain(read(archive(30)))
        val objects = mutableMapOf<String, ByteArray>()
        val docs = object : w2t.cloud.CloudDocuments {
            override suspend fun labels() = objects.keys.toList()
            override suspend fun upload(label: String, file: java.io.File) {
                check(objects.put(label, file.readBytes()) == null)
            }
            override suspend fun download(label: String, destination: java.io.File) {
                check(!destination.exists())
                destination.writeBytes(objects.getValue(label))
            }
        }
        val key = UUID.randomUUID().toString().toCharArray()
        val chats = w2t.recovery.CloudChats(context, docs, title)
        try {
            assertTrue(chats.backup(key) > 0)
            assertTrue(objects.values.none { it.decodeToString().contains(title) })
            check(original.dir.deleteRecursively())
            assertEquals(1, w2t.recovery.CloudChats(context, docs, title).restore(key))
            val result = library.open(library.records().single())
            assertEquals(rows(30),result.transcript.readText())
            assertArrayEquals(byteArrayOf(1,2,3),result.media.single().readBytes())
            assertEquals(mapOf(0 to 0,1 to 0),result.links.linked)
        } finally { key.fill('0') }
    }

    @After fun cleanup() {
        staged.forEach { it.deleteRecursively() }
        // Titles may be derived from the file name, so match the unique run prefix as well.
        val prefs = context.getSharedPreferences("media-sync", 0)
        for (record in library.allRecords()) {
            if (!record.title.startsWith(title) && record.aliases().none { it.startsWith(title) }) continue
            val id = record.conversationId
            record.dir.deleteRecursively()
            prefs.edit().remove("verified/$id").remove("published/$id").remove("before-setup/$id").apply()
            for (key in prefs.all.keys.filter { it.endsWith("/$id") || it.startsWith("local-removed/$id/") }) {
                prefs.edit().remove(key).apply()
            }
        }
        uris.forEach { context.contentResolver.delete(it,null,null) }
    }
}
