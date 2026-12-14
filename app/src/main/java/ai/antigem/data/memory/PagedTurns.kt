package ai.antigem.data.memory

import ai.antigem.data.memory.MemoryBridgeClient.Turn
import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile

/** Backends deliver newest pages first. Spill text once the in-memory
 * budget is exceeded and replay chronologically directly into OkHttp. */
internal class PagedTurns(private val dir: File, private val budget: Int = 512 * 1024) :
    AbstractList<Turn>(), Closeable {
    private class Record(var turn: Turn, var offset: Long = 0, var bytes: Int = 0)
    private val records = ArrayDeque<Record>()
    private var file: RandomAccessFile? = null
    private var path: File? = null
    private var chars = 0L
    var firstAt: Long? = null
    val spilled get() = file != null
    override val size get() = records.size

    fun prepend(page: List<Turn>) {
        for (i in page.indices.reversed()) append(page[i], front = true)
    }

    fun append(turn: Turn, front: Boolean = false) {
        chars += turn.text.length
        check(chars <= 256L * 1024 * 1024 && size < 200_000) { "History upload limit exceeded" }
        if (chars > budget && file == null) {
            val temp = File.createTempFile("memory-", ".tmp", dir)
            path = temp
            file = RandomAccessFile(temp, "rw")
            // Android keeps an unlinked file only as long as its descriptor is open.
            if (temp.delete()) path = null
            records.forEach { spill(it) }
        }
        val entry = Record(turn)
        if (spilled) spill(entry)
        if (front) records.addFirst(entry) else records.addLast(entry)
    }

    private fun spill(record: Record) {
        val target = checkNotNull(file)
        val bytes = record.turn.text.toByteArray()
        record.offset = target.length()
        target.seek(record.offset)
        target.write(bytes)
        record.bytes = bytes.size
        record.turn = record.turn.copy(text = "")
    }

    override fun get(index: Int): Turn {
        val entry = records[index]
        val at = if (index == 0) firstAt ?: entry.turn.at else entry.turn.at
        val source = file ?: return if (at == entry.turn.at) entry.turn else entry.turn.copy(at = at)
        source.seek(entry.offset)
        val bytes = ByteArray(entry.bytes)
        source.readFully(bytes)
        return entry.turn.copy(text = bytes.toString(Charsets.UTF_8), at = at)
    }

    override fun close() {
        try { file?.close() } finally { path?.delete() }
    }
}
