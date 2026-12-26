package w2t.firebase

import java.io.File
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONObject
import w2t.archive.archiveConversationId
import w2t.archive.archiveDigest
import w2t.cloud.CloudDocument
import w2t.cloud.CloudDocuments
import w2t.cloud.fullHash

internal const val CHUNK = 384 * 1024
internal data class Header(val kind: String, val bytes: Long) {
    init {
        require(kind in setOf("index-v1", "transcript-v1", "transcript-v2"))
        require(bytes in 1L..83_890_176L)
        if (kind == "index-v1") require(bytes <= 65536)
    }
    val parts get() = ((bytes - 1) / CHUNK + 1).toInt()
}
internal data class Generation(val id: String, val number: Long) {
    init { require(archiveConversationId.matches(id) && number > 0) }
}

/** All methods address one immutable Firebase UID, never the last cached user. */
internal interface TextBackend {
    suspend fun list(): Map<String, Header>
    suspend fun header(key: String): Header?
    suspend fun putPart(key: String, number: Int, content: ByteArray)
    suspend fun part(key: String, number: Int): ByteArray
    suspend fun publish(key: String, header: Header, generation: Generation?)
}

/** Only TranscriptArchive and ConversationIndex call this adapter. No attachment upload API. */
internal class GoogleDocuments(private val backend: TextBackend, private val current: () -> Boolean) : CloudDocuments {
    private suspend fun guard() {
        currentCoroutineContext().ensureActive()
        check(current()) { "Account changed" }
    }
    override suspend fun snapshot(): List<CloudDocument> {
        guard()
        val entries = backend.list()
        guard()
        return entries.map { (key, head) ->
            require(archiveDigest.matches(key))
            CloudDocument(key, head.bytes, head.kind) { download(key, it) }
        }
    }
    override suspend fun labels() = snapshot().map { it.label }
    override suspend fun upload(label: String, file: File): Unit = error("Unsupported document")
    override suspend fun uploadTranscript(label: String, file: File) = send(label, file, "transcript-v1")
    override suspend fun uploadStreamedTranscript(label: String, file: File) = send(label, file, "transcript-v2")
    override suspend fun uploadIndex(label: String, file: File) = send(label, file, "index-v1")

    private suspend fun send(key: String, file: File, kind: String) {
        guard()
        val header = Header(kind, file.length())
        require(archiveDigest.matches(key) && fullHash(file) == key)
        val generation = if (kind == "index-v1") {
            val doc = JSONObject(file.readText())
            Generation(doc.getString("conversationId"), doc.getLong("generation"))
        } else null
        val existing = backend.header(key)
        guard()
        if (existing != null) {
            check(existing == header)
            return
        }
        file.inputStream().buffered().use { input ->
            var remaining = header.bytes
            repeat(header.parts) { number ->
                guard()
                val part = ByteArray(minOf(remaining, CHUNK.toLong()).toInt())
                java.io.DataInputStream(input).readFully(part)
                backend.putPart(key, number, part)
                remaining -= part.size
            }
            check(remaining == 0L && input.read() == -1)
        }
        guard()
        backend.publish(key, header, generation)
        guard()
    }

    override suspend fun download(label: String, destination: File) {
        guard()
        require(archiveDigest.matches(label))
        val head = checkNotNull(backend.header(label))
        guard()
        check(destination.createNewFile())
        var success = false
        try {
            destination.outputStream().buffered().use { output ->
                var left = head.bytes
                repeat(head.parts) { number ->
                    guard()
                    val part = backend.part(label, number)
                    guard()
                    check(part.size.toLong() == minOf(left, CHUNK.toLong()))
                    output.write(part)
                    left -= part.size
                }
                check(left == 0L)
            }
            check(fullHash(destination) == label)
            guard()
            success = true
        } finally {
            if (!success) destination.delete()
        }
    }
}
