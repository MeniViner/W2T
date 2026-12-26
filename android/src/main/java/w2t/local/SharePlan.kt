package w2t.local

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal const val SHARE_BATCH = 100
internal const val SHARE_TTL = 24L * 60 * 60 * 1000
internal const val SHARE_RESERVE = 16L * 1024 * 1024

/** The revision fixes the meaning of the slot and row, even when two messages are identical. */
internal data class ShareRef(
    val chat: String, val revision: String, val slot: Int, val row: Int?, val estimate: Long
) {
    init { require(chat.isNotBlank() && revision.isNotBlank() && slot >= 0 && (row ?: 0) >= 0 && estimate >= 0) }
}

/**
 * Cursor is advanced only on explicit continuation. An interrupted launch is indistinguishable
 * from an external import, so the user may repeat that batch but we never replay it ourselves.
 */
internal data class SharePlan(
    val selection: List<ShareRef>, val text: String = "", val start: Int = 0,
    val offered: Boolean = false, val created: Long = System.currentTimeMillis()
) {
    init {
        require(start in selection.indices && text.length <= 60_000)
    }
    val end = minOf(start + SHARE_BATCH, selection.size)
    val hasNext = end < selection.size
    val batch get() = selection.subList(start, end)
    fun next(): SharePlan {
        check(offered && hasNext)
        return copy(start = end, offered = false)
    }

    suspend fun prepare(
        availableBytes: Long, progress: (Int) -> Unit, prepareItem: suspend (ShareRef) -> Unit
    ) {
        check(!offered) // Repeat or continue must be an explicit choice after restart.
        currentCoroutineContext().ensureActive()
        var room = availableBytes - SHARE_RESERVE
        for (ref in batch) {
            if (ref.estimate > room) throw ShareSpaceException()
            room -= ref.estimate
        }
        for ((offset, ref) in batch.withIndex()) {
            currentCoroutineContext().ensureActive()
            prepareItem(ref)
            currentCoroutineContext().ensureActive()
            progress(start + offset + 1)
        }
    }

    fun write(out: DataOutputStream) = with(out) {
        writeInt(1)
        writeLong(created)
        writeInt(start)
        writeBoolean(offered)
        val body = text.toByteArray()
        writeInt(body.size)
        write(body)
        writeInt(selection.size)
        selection.forEach {
            writeUTF(it.chat)
            writeUTF(it.revision)
            writeInt(it.slot)
            writeInt(it.row ?: -1)
            writeLong(it.estimate)
        }
    }

    companion object {
        fun read(input: DataInputStream): SharePlan = with(input) {
            require(readInt() == 1)
            val created = readLong()
            val cursor = readInt()
            val offered = readBoolean()
            val text = ByteArray(readInt().also { require(it in 0..240_000) }).also(::readFully).decodeToString()
            val count = readInt()
            require(count in 1..(available() / 20))
            val selection = List(count) {
                ShareRef(readUTF(), readUTF(), readInt(), readInt().takeUnless { it == -1 }, readLong())
            }
            require(read() == -1)
            SharePlan(selection, text, cursor, offered, created)
        }
    }
}

internal class ShareSpaceException : IOException("NO_SPACE")
