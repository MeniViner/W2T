package w2t.archive

import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import w2t.cloud.CloudDocuments

/**
 * One authenticated document namespace per W2T drive. No local index is authoritative.
 * The header and blobs are immutable, and the generation document is sent last. A failed
 * attempt can leave unreferenced ciphertext, never a partially committed generation.
 * The transport owns all rate limits, pending acknowledgements and account/drive verification.
 */
class CloudChatVault(
    private val documents: CloudDocuments,
    private val driveId: String,
    private val scratch: File
) {
    init { require(driveId.isNotBlank()) }

    private fun digest(value: String) = MessageDigest.getInstance("SHA-256")
        .digest(value.toByteArray()).joinToString("") { "%02x".format(it) }

    private val scope = digest("w2t-chat-v1/$driveId")
    private fun label(kind: String, key: String) =
        digest("$scope/$kind").take(16) + digest("$scope/$kind/$key").take(48)
    private val header = label("key", "")
    private val generationPrefix = label("generation", "").take(16)
    private val blobPrefix = label("blob", "").take(16)
    private fun generation(number: Int) = label("generation", number.toString())

    private suspend fun <T> session(
        passphrase: CharArray,
        operation: suspend (File, CharArray, Set<String>, Int, Set<String>) -> T
    ): T = withContext(Dispatchers.IO) {
        writer.withLock {
            require(passphrase.size >= 12 && passphrase.any { !it.isWhitespace() })
            val available = inventory()
            val count = available.count { it.startsWith(generationPrefix) }
            require(count <= 10_000)
            check(available.isEmpty() || header in available)
            check((1..count).all { generation(it) in available })
            check(scratch.isDirectory || scratch.mkdirs())
            val vault = Files.createTempDirectory(scratch.toPath(), "chat-vault-").toFile()
            // Scope PBKDF2 to the verified drive without creating a password String.
            val scoped = passphrase + ('\u0000' + scope).toCharArray()
            try {
                val existing = mutableSetOf<String>()
                if (header in available) {
                    val key = File(vault, "w2t-v1.key")
                    documents.download(header, key)
                    require(key.length() == 80L)
                    val manifests = (1..count).map { n ->
                        val pending = File(vault, ".pending-$n.part")
                        documents.download(generation(n), pending)
                        require(pending.length() in 1..(8L * 1024 * 1024 + 28))
                        pending
                    }
                    val required = runInterruptible { Vault.rebuild(vault, scoped, manifests) }
                    for (id in required) {
                        currentCoroutineContext().ensureActive()
                        val name = label("blob", id)
                        check(name in available)
                        documents.download(name, File(vault, id))
                        existing.add(id)
                    }
                }
                operation(vault, scoped, available, count, existing)
            } finally {
                scoped.fill('\u0000')
                vault.deleteRecursively()
            }
        }
    }

    private suspend fun inventory(): Set<String> {
        val all = documents.labels()
        require(all.all { it.matches(opaque) && (it == header ||
            it.startsWith(blobPrefix) || it.startsWith(generationPrefix)) })
        return all.toSet().also { check(it.size == all.size) }
    }

    /**
     * [roots] maps retained snapshot directories to stable conversation identifiers.
     * Existing records absent from this device remain recoverable. Caller clears the passphrase.
     */
    suspend fun backup(source: File, roots: Map<String, String>, passphrase: CharArray): Int {
        require(roots.isNotEmpty())
        return session(passphrase) { vault, password, initial, count, existing ->
            runInterruptible { Vault.commit(vault, source, password, roots) }
            val current = initial.toMutableSet()
            suspend fun publish(id: String, file: File) {
                currentCoroutineContext().ensureActive()
                check(id !in current)
                // Never pass a private archive filename to the transport.
                val outbound = File(vault, id)
                val received = File(vault, ".pending-received.part")
                try {
                    Files.move(file.toPath(), outbound.toPath())
                    documents.upload(id, outbound)
                    documents.download(id, received)
                    check(outbound.length() == received.length())
                    runInterruptible { check(sha256(outbound).contentEquals(sha256(received))) }
                    Files.move(outbound.toPath(), file.toPath())
                    current.add(id)
                } finally {
                    received.delete()
                }
            }
            if (header !in current) publish(header, File(vault, "w2t-v1.key"))
            val files = requireNotNull(vault.listFiles())
            for (file in files.filter { it.name.startsWith("b-") }) {
                val id = label("blob", file.name)
                if (id !in current) publish(id, file)
                else if (file.name !in existing) {
                    // Include any uncommitted blob from an interrupted prior attempt. The
                    // ciphertext's salt may differ, so verify its full keyed plaintext digest.
                    check(file.delete())
                    documents.download(id, file)
                }
            }
            runInterruptible { Vault.verifyCurrent(vault, password) }
            check(inventory() == current)
            val next = "v-" + (count + 1).toString().padStart(8, '0') + "-"
            files.singleOrNull { it.name.startsWith(next) }?.let { publish(generation(count + 1), it) }
            check(inventory() == current)
            current.size - initial.size
        }
    }

    suspend fun restore(target: File, passphrase: CharArray) {
        session(passphrase) { vault, password, _, count, _ ->
            check(count > 0)
            runInterruptible { Vault.restore(vault, target, password) }
        }
    }

    private fun sha256(file: File): ByteArray {
        val hash = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(128 * 1024)
        file.inputStream().use { input ->
            while (true) {
                if (Thread.currentThread().isInterrupted) throw InterruptedException()
                val n = input.read(buffer)
                if (n < 0) break
                hash.update(buffer, 0, n)
            }
        }
        return hash.digest()
    }

    private companion object {
        val writer = Mutex()
        val opaque = Regex("[0-9a-f]{64}")
    }
}
