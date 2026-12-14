package ai.antigem.ui.components

import ai.antigem.data.media.InlineMediaStore
import ai.antigem.data.remote.HubMediaResolver
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import coil.decode.DataSource
import coil.decode.ImageSource
import coil.fetch.Fetcher
import coil.fetch.SourceResult
import coil.request.ImageRequest
import okio.buffer
import okio.source
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Null while fetching, empty on failure. Never key Coil's cache by a data URI or retain decoded bytes in Compose. */
@Composable
internal fun chatImageSource(raw: String, base64: String? = null, mime: String? = null): String? {
    val context = LocalContext.current
    var uri by remember(raw, base64, mime) {
        val immediate = when {
            raw.isBlank() || raw.startsWith("data:") || !base64.isNullOrBlank() -> null
            HubMediaResolver.isLocalOrCached(context, raw) -> HubMediaResolver.getResolvedUriSync(context, raw)
            else -> null
        }
        mutableStateOf(immediate)
    }
    if (uri == null) LaunchedEffect(raw, base64, mime) {
        uri = withContext(Dispatchers.IO) {
            when {
                raw.startsWith("data:") -> InlineMediaStore.storedDataUri(raw)
                !base64.isNullOrBlank() -> InlineMediaStore.fileFor(base64, mime)?.let { "file://$it" }
                    ?: "data:${mime ?: "image/*"};base64,$base64"
                raw.isBlank() -> ""
                else -> HubMediaResolver.resolveMediaUri(context, raw)
            }
        }
    }
    return uri
}

// If the cache is unwritable, let Coil fetch the source on its IO dispatcher.
// The URI never becomes a cache key or a decoded byte array in Compose state.
private data class InlineSource(val uri: String)

private val inlineFetcher = Fetcher.Factory<InlineSource> { source, options, _ ->
    Fetcher {
        val comma = source.uri.indexOf(";base64,")
        require(comma >= 5) { "Unsupported inline image" }
        val encoded = object : java.io.InputStream() {
            var position = comma + 8
            override fun read() = if (position < source.uri.length) source.uri[position++].code else -1
            override fun read(destination: ByteArray, off: Int, len: Int): Int {
                if (len == 0) return 0
                val count = minOf(len, source.uri.length - position)
                if (count <= 0) return -1
                for (i in 0 until count) destination[off + i] = source.uri[position++].code.toByte()
                return count
            }
        }
        val decoded = android.util.Base64InputStream(encoded, android.util.Base64.DEFAULT).source().buffer()
        SourceResult(ImageSource(decoded, options.context), source.uri.substring(5, comma), DataSource.MEMORY)
    }
}

internal fun ImageRequest.Builder.chatData(uri: String?): ImageRequest.Builder =
    if (uri != null && uri.startsWith("data:")) data(InlineSource(uri)).fetcherFactory(inlineFetcher)
    else data(uri)
