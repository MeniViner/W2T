package w2t.archive

import com.drdisagree.teledrive.core.crypto.PassphraseKdf
import com.drdisagree.teledrive.core.crypto.StreamCrypto
import java.io.*
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

private const val HEADER = "w2t-v1.key"
private const val MAX_FILES = 100_000
private const val MAX_MANIFEST = 8 * 1024 * 1024
private const val MAX_FILE = 32L shl 30
private const val MAX_TOTAL = 128L shl 30
private const val RESERVE = 8L shl 20
private const val MAX_GENERATIONS = 10000
private val MAGIC = "W2T1".toByteArray()
private val objectName = Regex("b-[a-f0-9]{64}")
private val versionName = Regex("v-[0-9]{8}-[a-f0-9]{64}")
private val crypto = StreamCrypto()
private val rng = SecureRandom()

internal fun requireVaultPath(path: String) {
    require(path.length in 1..4096 && path.toByteArray().size <= 4096)
    require(path.none { it == '\\' || it == ':' || it.isISOControl() })
    val parts = path.split('/')
    require(parts.size <= 64 && parts.all {
        it.isNotEmpty() && it != "." && it != ".." && it != ".w2t-pages" &&
            it.toByteArray().size <= 255 && !it.endsWith('.') && !it.endsWith(' ')
    })
}

private data class Entry(val path: String, val id: String, val size: Long)
private data class Generation(val parent: String, val entries: List<Entry>)
private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }
private fun sign(key: ByteArray, label: String, bytes: ByteArray = byteArrayOf()): ByteArray =
    Mac.getInstance("HmacSHA256").run {
        init(SecretKeySpec(key, "HmacSHA256"))
        update(label.toByteArray())
        update(0.toByte())
        doFinal(bytes)
    }

private fun checkInterrupted() {
    if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
}

private fun requireSpace(directory: File, bytes: Long) {
    if (directory.usableSpace < bytes + RESERVE) throw IOException("Insufficient space")
}

private fun File.plainFile() = Files.isRegularFile(toPath(), NOFOLLOW_LINKS)
private fun File.absent() = Files.notExists(toPath(), NOFOLLOW_LINKS)

private fun disjoint(first: File, second: File) {
    require(!Files.isSymbolicLink(first.toPath()) && !Files.isSymbolicLink(second.toPath()))
    val a = first.canonicalFile.toPath()
    val b = second.canonicalFile.toPath()
    require(!a.startsWith(b) && !b.startsWith(a))
}

private fun File.publish(write: (OutputStream) -> Unit, verify: (File) -> Unit) {
    val temp = File.createTempFile(".pending-", ".part", parentFile)
    try {
        FileOutputStream(temp).use { write(it); it.fd.sync() }
        verify(temp)
        checkInterrupted()
        check(absent())
        Files.move(temp.toPath(), toPath(), ATOMIC_MOVE)
    } finally {
        temp.delete()
    }
}

private fun File.bounded(limit: Int): ByteArray {
    require(plainFile() && length() in 1..limit.toLong())
    return DataInputStream(inputStream()).use {
        val data = ByteArray(length().toInt())
        it.readFully(data)
        require(it.read() == -1)
        data
    }
}

private fun headerKey(passphrase: CharArray, salt: ByteArray) =
    PassphraseKdf().deriveKey(passphrase, MAGIC + salt, 600_000)

private fun initialize(header: File, passphrase: CharArray) {
    val salt = PassphraseKdf().newSalt()
    val secret = ByteArray(32).also(rng::nextBytes)
    val kek = headerKey(passphrase, salt)
    try {
        val data = MAGIC + salt + crypto.encryptBytes(kek, secret)
        header.publish({ it.write(data) }, { check(data.contentEquals(it.bounded(80))) })
    } finally {
        secret.fill(0)
        kek.fill(0)
    }
}

private fun unlock(header: File, passphrase: CharArray): ByteArray {
    val data = header.bounded(80)
    require(data.size == 80 && data.copyOfRange(0,4).contentEquals(MAGIC))
    val kek = headerKey(passphrase, data.copyOfRange(4,20))
    return try {
        crypto.decryptBytes(kek, data.copyOfRange(20,80))
    } finally {
        kek.fill(0)
    }
}

private fun encode(version: Generation): ByteArray {
    val buffer = ByteArrayOutputStream()
    DataOutputStream(buffer).use { out ->
        out.writeUTF(version.parent)
        out.writeInt(version.entries.size)
        for (e in version.entries) {
            out.writeUTF(e.path)
            out.writeUTF(e.id)
            out.writeLong(e.size)
            require(out.size() <= MAX_MANIFEST)
        }
    }
    return buffer.toByteArray()
}

private fun decode(data: ByteArray): Generation = DataInputStream(ByteArrayInputStream(data)).use { input ->
    val parent = input.readUTF()
    val count = input.readInt()
    require(count in 1..MAX_FILES)
    var total = 0L
    var previous = ""
    val entries = List(count) {
        val path = input.readUTF()
        requireVaultPath(path)
        require(path > previous)
        previous = path
        val id = input.readUTF()
        val size = input.readLong()
        require(objectName.matches(id) && size in 0..MAX_FILE)
        total += size
        require(total <= MAX_TOTAL)
        Entry(path, id, size)
    }
    require(input.read() == -1)
    Generation(parent, entries)
}

private fun input(file: File) = object : FilterInputStream(file.inputStream()) {
    override fun read(b: ByteArray, off: Int, len: Int): Int {
        checkInterrupted()
        return super.read(b,off,len)
    }
}

private fun enumerate(source: File, secret: ByteArray, roots: Map<String, String>?): List<Entry> {
    require(source.isDirectory)
    val entries = arrayListOf<Entry>()
    var total = 0L
    val buffer = ByteArray(128 * 1024)
    fun visit(dir: File) {
        val children = dir.listFiles() ?: throw IOException("Unreadable library")
        for (file in children) {
            checkInterrupted()
            require(!Files.isSymbolicLink(file.toPath()))
            if (dir == source && roots != null && file.name !in roots) continue
            if (file.name == ".w2t-pages" && file.isDirectory) continue
            val path = file.relativeTo(source).invariantSeparatorsPath
            requireVaultPath(path)
            if (file.isDirectory) {
                visit(file)
                continue
            }
            val size = file.length()
            require(file.plainFile() && size in 0..MAX_FILE && entries.size < MAX_FILES)
            total += size
            require(total <= MAX_TOTAL)
            val digest = MessageDigest.getInstance("SHA-256")
            input(file).use { stream ->
                var read = 0L
                while (true) {
                    val n = stream.read(buffer)
                    if (n == -1) break
                    read += n
                    check(read <= size)
                    digest.update(buffer,0,n)
                }
                check(read == size)
            }
            entries.add(Entry(path, "b-" + sign(secret, "content", digest.digest()).hex(), size))
        }
    }
    visit(source)
    require(entries.isNotEmpty())
    return entries.sortedBy { it.path }
}

private val discard = object : OutputStream() {
    override fun write(b: Int) {}
    override fun write(b: ByteArray, off: Int, len: Int) {}
}

private fun verifyBlob(file: File, e: Entry, secret: ByteArray, sink: OutputStream = discard) {
    require(file.plainFile() && file.length() == 16L + crypto.storedSize(e.size))
    val digest = MessageDigest.getInstance("SHA-256")
    DataInputStream(input(file)).use { stream ->
        val salt = ByteArray(16).also { stream.readFully(it) }
        val key = sign(secret, "blob/" + e.id, salt)
        try {
            crypto.decryptStream(key, stream, DigestOutputStream(sink,digest))
        } finally {
            key.fill(0)
        }
    }
    check("b-" + sign(secret, "content", digest.digest()).hex() == e.id)
}

private fun writeBlob(file: File, e: Entry, source: File, secret: ByteArray) {
    if (!file.absent()) {
        verifyBlob(file, e, secret)
        return
    }
    requireSpace(file.parentFile!!, 16L + crypto.storedSize(e.size))
    file.publish({ out ->
        val salt = ByteArray(16).also(rng::nextBytes)
        out.write(salt)
        val key = sign(secret, "blob/" + e.id, salt)
        try {
            val original = File(source, e.path)
            require(original.plainFile() && original.length() == e.size)
            input(original).use { crypto.encryptStream(key, it, out) }
        } finally {
            key.fill(0)
        }
    }, { verifyBlob(it,e,secret) })
}

private fun List<File>.generation(number: Int, secret: ByteArray): Generation {
    val file = get(number - 1)
    val encrypted = file.bounded(MAX_MANIFEST + 28)
    check(file.name.endsWith(sign(secret,"version-id",encrypted).hex()))
    val key = sign(secret,"version/$number")
    return try {
        decode(crypto.decryptBytes(key,encrypted)).also {
            check(it.parent == getOrNull(number - 2)?.name.orEmpty())
        }
    } finally {
        key.fill(0)
    }
}

/**
 * Local, single-writer portable archive. The random archive key is only stored under the recovery
 * passphrase. Names and relationships are encrypted. Object counts, sizes, equality within this
 * archive and write times remain visible. External rollback of an entire directory is undetectable
 * without a separate trusted checkpoint. Callers own and clear their passphrase after the operation.
 */
object Vault {
    private fun access(root: File, passphrase: CharArray, create: Boolean,
                       action: (ByteArray, List<File>) -> Unit) {
        require(passphrase.size >= 12 && passphrase.any { !it.isWhitespace() })
        if (create && root.absent()) check(root.mkdirs())
        require(root.isDirectory && !Files.isSymbolicLink(root.toPath()))
        val header = File(root, HEADER)
        if (create && header.absent()) {
            require(root.list()?.isEmpty() == true)
            requireSpace(root, 80)
            initialize(header, passphrase)
        }
        require(header.plainFile())
        RandomAccessFile(header, if (create) "rw" else "r").use { handle ->
            checkNotNull(handle.channel.tryLock(0,Long.MAX_VALUE,!create)).use {
                val files = root.listFiles() ?: throw IOException("Unreadable archive")
                require(files.all { file -> file.plainFile() && (file.name == HEADER ||
                    objectName.matches(file.name) || versionName.matches(file.name) ||
                    (file.name.startsWith(".pending-") && file.name.endsWith(".part"))) })
                val versions = files.filter { versionName.matches(it.name) }.sortedBy { it.name }
                require(versions.size <= MAX_GENERATIONS)
                versions.forEachIndexed { i, f -> require(f.name.substring(2,10).toInt() == i+1) }
                val secret = unlock(header,passphrase)
                try {
                    action(secret, versions)
                } finally {
                    secret.fill(0)
                }
            }
        }
    }

    fun backup(root: File, source: File, passphrase: CharArray) =
        commit(root, source, passphrase, null)

    /** A portable export must never enumerate another account's hidden conversations. */
    fun backupSelected(root: File, source: File, passphrase: CharArray, directories: Set<String>) {
        require(directories.isNotEmpty())
        commit(root, source, passphrase, directories.associateWith { it })
    }

    /**
     * Rebuild the authenticated chain from ordered opaque documents. Validate the entire chain
     * before trusting the current manifest, including its generation number and parent links.
     */
    @Synchronized
    internal fun rebuild(root: File, passphrase: CharArray, manifests: List<File>): Set<String> {
        require(manifests.size <= MAX_GENERATIONS)
        var blobs = emptySet<String>()
        access(root, passphrase, false) { key, existing ->
            check(existing.isEmpty())
            val chain = mutableListOf<File>()
            manifests.forEachIndexed { index, staged ->
                checkInterrupted()
                val data = staged.bounded(MAX_MANIFEST + 28)
                val id = sign(key, "version-id", data).hex()
                val version = File(root, "v-" + (index + 1).toString().padStart(8, '0') + "-" + id)
                check(version.absent())
                Files.move(staged.toPath(), version.toPath(), ATOMIC_MOVE)
                chain.add(version)
                blobs = chain.generation(index + 1, key).entries.mapTo(hashSetOf()) { it.id }
            }
        }
        return blobs
    }

    @Synchronized
    internal fun commit(root: File, source: File, passphrase: CharArray, roots: Map<String, String>?) {
        disjoint(root, source)
        require(source.isDirectory)
        access(root,passphrase,true) { key, versions ->
            val previous = if (versions.isEmpty()) null else versions.generation(versions.size,key)
            val local = enumerate(source, key, roots)
            // A partial local library must not evict other conversations in the cloud.
            val entries = if (roots == null) local else {
                val destinations = roots.values.toSet()
                require(destinations.size == roots.size)
                require(local.mapTo(mutableSetOf()) { it.path.substringBefore('/') } == roots.keys)
                val unchanged = previous?.entries.orEmpty().filter { it.path.substringBefore('/') !in destinations }
                val current = local.map { entry ->
                    val name = roots.getValue(entry.path.substringBefore('/'))
                    require('/' !in name && '/' in entry.path)
                    val path = name + "/" + entry.path.substringAfter('/')
                    requireVaultPath(path)
                    entry.copy(path = path)
                }
                (unchanged + current).sortedBy { it.path }.also { all ->
                    require(all.size <= MAX_FILES && all.sumOf { it.size } <= MAX_TOTAL)
                }
            }
            val manifest = encode(Generation(versions.lastOrNull()?.name.orEmpty(), entries))
            val number = versions.size + 1
            require(entries == previous?.entries || number <= MAX_GENERATIONS)
            for (e in local.distinctBy { it.id }) writeBlob(File(root,e.id),e,source,key)
            if (entries == previous?.entries) return@access
            requireSpace(root,manifest.size + 28L)
            val generationKey = sign(key,"version/$number")
            val encrypted = try { crypto.encryptBytes(generationKey,manifest) } finally { generationKey.fill(0) }
            val name = "v-" + number.toString().padStart(8,'0') + "-" + sign(key,"version-id",encrypted).hex()
            File(root,name).publish({ it.write(encrypted) }, {
                check(it.bounded(MAX_MANIFEST + 28).contentEquals(encrypted))
            })
        }
    }

    @Synchronized
    internal fun verifyCurrent(root: File, passphrase: CharArray) {
        access(root, passphrase, false) { key, versions ->
            val generation = versions.generation(versions.size, key)
            for (e in generation.entries.distinctBy { it.id }) {
                checkInterrupted()
                verifyBlob(File(root, e.id), e, key)
            }
        }
    }

    fun restore(root: File, target: File, passphrase: CharArray) =
        recover(root,target,passphrase,null)

    fun restoreVersion(root: File, target: File, passphrase: CharArray, generation: Long) {
        require(generation in 1..MAX_GENERATIONS.toLong())
        recover(root,target,passphrase,generation.toInt())
    }

    @Synchronized
    private fun recover(root: File, target: File, passphrase: CharArray, number: Int?) {
        disjoint(root,target)
        require(target.absent())
        val parent = requireNotNull(target.absoluteFile.parentFile)
        require(parent.isDirectory)
        access(root,passphrase,false) { key, versions ->
            val generation = number ?: versions.size
            require(generation in 1..versions.size)
            val entries = versions.generation(generation,key).entries
            requireSpace(parent,entries.sumOf { it.size })
            for (e in entries) {
                val file = File(root,e.id)
                require(file.plainFile() && file.length() == 16L + crypto.storedSize(e.size))
            }
            val temp = Files.createTempDirectory(parent.toPath(), ".w2t-recover-").toFile()
            try {
                for (e in entries) {
                    checkInterrupted()
                    val output = File(temp,e.path)
                    require(output.canonicalFile.toPath().startsWith(temp.canonicalFile.toPath()))
                    val dir = requireNotNull(output.parentFile)
                    check(dir.isDirectory || dir.mkdirs())
                    check(output.createNewFile())
                    FileOutputStream(output).use {
                        verifyBlob(File(root,e.id),e,key,it)
                        check(output.length() == e.size)
                        it.fd.sync()
                    }
                }
                checkInterrupted()
                check(target.absent())
                Files.move(temp.toPath(),target.toPath(),ATOMIC_MOVE)
            } finally {
                if (temp.exists()) temp.deleteRecursively()
            }
        }
    }
}
