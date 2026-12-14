package ai.antigem.data.memory

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromStream
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream

internal class MemoryPageTooLarge : IOException("Memory page exceeds the transfer budget")

/** A turn count cannot bound a single tool result. Enforce the byte
 * ceiling on the decompressed stream, including chunked responses. */
internal class MemoryPageInput(input: InputStream, private var remaining: Long) : FilterInputStream(input) {
    private val limit = remaining
    val consumed get() = limit - remaining

    override fun read(): Int {
        val value = super.read()
        if (value >= 0 && --remaining < 0) throw MemoryPageTooLarge()
        return value
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        val n = super.read(b, off, minOf(len.toLong(), remaining + 1).toInt())
        if (n > 0) {
            remaining -= n
            if (remaining < 0) throw MemoryPageTooLarge()
        }
        return n
    }
}

@OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
internal suspend inline fun <reified T> OkHttpClient.memoryPage(
    request: Request,
    json: Json,
    crossinline onRead: (Long) -> Unit = {}
): T =
    withContext(Dispatchers.IO) {
        newCall(request).execute().use { response ->
            check(response.isSuccessful) { "Memory page HTTP ${response.code}" }
            val body = checkNotNull(response.body)
            val limit = 12L shl 20
            if (body.contentLength() > limit) throw MemoryPageTooLarge()
            val input = MemoryPageInput(body.byteStream(), limit)
            input.buffered(64 * 1024).use { json.decodeFromStream<T>(it) }.also { onRead(input.consumed) }
        }
    }
