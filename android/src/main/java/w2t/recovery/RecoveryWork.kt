package w2t.recovery

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import org.json.JSONObject
import w2t.archive.CloudChatVault
import w2t.cloud.CloudDocuments
import w2t.archive.Portable
import w2t.archive.Vault
import w2t.local.Library
import w2t.local.Record
import java.io.*
import java.nio.file.Files
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.UUID

internal data class Addition(val source: String, val destination: String, val title: String, val digest: String)
internal data class Preview(val additions: List<Addition>, val skipped: Int, val conflicts: Int)

/** Only the final directory moves touch the user's library. Anonymous session paths never leave app storage. */
internal class RecoveryWork(private val context: Context) {
    private val library = File(context.noBackupFilesDir, "library")
    private val base = File(context.noBackupFilesDir, "recovery")
    private val work = File(base, UUID.randomUUID().toString())
    private val encrypted = File(work, "vault")
    private val restored = File(work, "restored")
    private val resolver = context.contentResolver
    private val pending = File(work, "pending")

    private fun begin() {
        check(!pending.exists())
        check(!work.exists() || work.deleteRecursively())
        check(work.mkdirs())
    }

    fun start() = synchronized(active) {
        check(base.isDirectory || base.mkdirs())
        check(library.isDirectory || library.mkdirs())
        active.add(work.name)
        for (dir in requireNotNull(base.listFiles())) {
            if (dir.name in active || !id.matches(dir.name) || !dir.isDirectory) continue
            rollbackInterrupted(dir)
            check(dir.deleteRecursively())
        }
    }

    fun close() = synchronized(active) {
        active.remove(work.name)
        if (!pending.exists()) work.deleteRecursively()
        Unit
    }

    fun backup(uri: Uri, password: CharArray, progress: (Long) -> Unit) {
        require(uri.scheme == "content")
        begin()
        try {
            require(!library.listFiles().isNullOrEmpty())
            // Never truncate an existing provider document, even if a picker unexpectedly returns one.
            resolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use {
                check(it.moveToFirst() && !it.isNull(0) && it.getLong(0) == 0L)
            } ?: throw IOException()
            val local = Library(context)
            val records = local.records()
            val directories = records.mapTo(mutableSetOf()) { it.dir.name }
            Vault.backupSelected(encrypted, library, password, directories)
            check(local.records().mapTo(mutableSetOf()) { it.dir.name } == directories)
            val expected = MessageDigest.getInstance("SHA-256")
            requireNotNull(resolver.openOutputStream(uri, "w")).use { raw ->
                Portable.pack(encrypted, DigestOutputStream(raw.buffered(), expected), progress)
            }
            val actual = MessageDigest.getInstance("SHA-256")
            val buf = ByteArray(128 * 1024)
            requireNotNull(resolver.openInputStream(uri)).use { input ->
                while (true) {
                    if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
                    val count = input.read(buf)
                    if (count == -1) break
                    check(count > 0)
                    actual.update(buf, 0, count)
                }
            }
            check(MessageDigest.isEqual(expected.digest(), actual.digest()))
        } finally {
            work.deleteRecursively()
        }
    }

    fun preview(uri: Uri, password: CharArray, progress: (Long) -> Unit): Preview {
        require(uri.scheme == "content")
        begin()
        try {
            requireNotNull(resolver.openInputStream(uri)).buffered().use { Portable.unpack(it, encrypted, progress) }
            Vault.restore(encrypted, restored, password)
            check(encrypted.deleteRecursively())
            return validateRecords(restored)
        } catch (error: Throwable) {
            work.deleteRecursively()
            throw error
        }
    }

    suspend fun restoreCloud(documents: CloudDocuments, driveId: String, password: CharArray): Preview {
        begin()
        CloudChatVault(documents, driveId, work).restore(restored, password)
        return validateRecords(restored)
    }

    private fun validateRecords(directory: File): Preview {
        val local = Library(context)
        val existing = requireNotNull(library.listFiles()).filter { it.isDirectory }.mapTo(mutableSetOf()) { fingerprint(it) }
        val items = requireNotNull(directory.listFiles())
        require(items.size in 1..10000)
        val additions = mutableListOf<Addition>()
        var conflicts = 0
        for (dir in items) {
            require(dir.isDirectory && id.matches(dir.name))
            val metadata = File(dir, "record.json")
            require(metadata.length() in 1..(16L * 1024 * 1024))
            val data = JSONObject(metadata.readText())
            val media = data.getJSONArray("media")
            require(media.length() == data.getJSONArray("paths").length())
            val expected = mutableSetOf("record.json", data.getString("transcript"))
            repeat(media.length()) { require(expected.add(media.getString(it))) }
            val actual = payload(dir).map { it.relativeTo(dir).invariantSeparatorsPath }.toSet()
            require(actual == expected)
            val cache = File(dir, ".w2t-pages")
            check(!cache.exists() || cache.deleteRecursively())
            val snapshot = local.open(Record(dir, data))
            require(snapshot.messages.isNotEmpty() && snapshot.media.size == media.length())
            var digest = fingerprint(dir)
            if (!existing.add(digest)) continue
            // A restored copy must never reuse a live conversation identity or directory.
            var destination = dir.name
            if (File(library, destination).exists()) {
                conflicts++
                destination = UUID.randomUUID().toString()
            }
            val conversationId = data.optString("conversationId").takeIf { it.isNotBlank() } ?: dir.name
            if (conversationId != destination) {
                data.put("conversationId", destination)
                val temp = File(dir, ".record-write.tmp")
                temp.outputStream().use { it.write(data.toString().toByteArray()); it.fd.sync() }
                try {
                    Files.move(temp.toPath(), File(dir, "record.json").toPath(),
                        java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                } catch (e: java.nio.file.AtomicMoveNotSupportedException) {
                    check(temp.renameTo(File(dir, "record.json")))
                }
                digest = fingerprint(dir)
                if (!existing.add(digest)) continue
            }
            additions += Addition(dir.name, destination, snapshot.title.take(120), digest)
        }
        return Preview(additions, items.size - additions.size, conflicts)
    }

    fun merge(plan: Preview) {
        check(plan.additions.isNotEmpty() && !pending.exists())
        val temp = File(work, "preparing")
        temp.outputStream().use { file ->
            for (entry in plan.additions) {
                check(!File(library, entry.destination).exists())
                check(fingerprint(File(restored, entry.source)) == entry.digest)
                file.write("${entry.source} ${entry.destination} ${entry.digest}\n".toByteArray())
            }
            file.fd.sync()
        }
        Files.move(temp.toPath(), pending.toPath())
        try {
            for (entry in plan.additions) {
                Files.move(File(restored, entry.source).toPath(), File(library, entry.destination).toPath())
            }
            check(pending.delete())
        } catch (error: Throwable) {
            rollbackInterrupted(work)
            throw error
        }
    }

    fun undo(plan: Preview) {
        // Validate every addition before changing any. Refuse to undo modified snapshots.
        val moves = plan.additions.map {
            val from = File(library, it.destination)
            val to = File(restored, it.source)
            check(!to.exists() && from.isDirectory && fingerprint(from) == it.digest)
            from to to
        }
        val reversed = mutableListOf<Pair<File, File>>()
        try {
            for ((from, to) in moves) {
                Files.move(from.toPath(), to.toPath())
                reversed += to to from
            }
        } catch (e: Throwable) {
            for ((from, to) in reversed.asReversed()) Files.move(from.toPath(), to.toPath())
            throw e
        }
        work.deleteRecursively()
    }

    private fun rollbackInterrupted(dir: File) {
        val journal = File(dir, "pending")
        if (!journal.isFile) return
        for (line in journal.readLines().asReversed()) {
            val (source, destination, digest) = line.split(" ")
            require(id.matches(source) && id.matches(destination))
            val original = File(dir, "restored/$source")
            if (original.exists()) continue
            val added = File(library, destination)
            check(added.isDirectory && fingerprint(added) == digest)
            Files.move(added.toPath(), original.toPath())
        }
        check(journal.delete())
    }

    private fun payload(dir: File) = dir.walkTopDown().onEnter {
        require(!Files.isSymbolicLink(it.toPath()))
        it.name != ".w2t-pages"
    }.onFail { _, e -> throw e }.filter {
        require(!Files.isSymbolicLink(it.toPath()))
        it.isFile
    }

    private fun fingerprint(dir: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(128 * 1024)
        for (file in payload(dir).sortedBy { it.path }) {
            val path = file.relativeTo(dir).invariantSeparatorsPath
            md.update("${path.length}:$path:${file.length()}:".toByteArray())
            file.inputStream().use { input ->
                while (true) {
                    if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
                    val n = input.read(buf)
                    if (n < 0) break
                    md.update(buf, 0, n)
                }
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    companion object {
        private val id = Regex("[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}")
        private val active = mutableSetOf<String>()
    }
}
