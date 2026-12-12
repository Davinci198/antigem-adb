package ai.antigem.debug

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import org.json.JSONObject

/** Collapses runs of whitespace in a request line or in a procfs net table row. */
internal val WHITESPACE = Regex("\\s+")

/** Small builder for the endpoint's JSON answers. */
internal fun json(block: JSONObject.() -> Unit): JSONObject = JSONObject().apply(block)

/**
 * The rules behind [DebugServer], kept free of Android types so they can be unit-tested off-device:
 * request-line/header reading, percent-decoding, prefs redaction, the `filesDir` jail, and the
 * token compare.
 *
 * Everything here is small on purpose. The endpoint is a debugging tool, but the two places it can
 * hurt are the ones that touch a request the app did not write: unbounded reads (a peer can send an
 * endless line) and the path jail (a `..` or a symlink must not escape `filesDir`).
 */
internal object DebugHttp {
    /** Longest single request line or header line accepted, in characters. */
    const val MAX_LINE_CHARS = 8 * 1024

    /** Most header lines accepted before the connection is refused. */
    const val MAX_HEADERS = 64

    /** Total header bytes accepted (a peer can send many small lines). */
    const val MAX_HEADER_CHARS = 32 * 1024

    /** Largest request body accepted, in bytes. */
    const val MAX_BODY_BYTES = 64 * 1024

    /**
     * A name that looks like a credential. Wider than the original key/token/secret/password list:
     * prefs in this app also hold session ids, cookies and pins, and the point of `?redact=1` is that
     * a pasted report cannot carry one.
     */
    private val SECRET_NAME = Regex(
        "key|token|secret|pass|auth|session|cookie|credential|bearer|private|pin|header|profile|ssh",
        RegexOption.IGNORE_CASE,
    )

    /** `<set name="…">…</set>` — a StringSet's children carry no `name`, so the block is replaced whole. */
    private val SET_BLOCK = Regex("""<set\s+name="([^"]*)"[^>]*>.*?</set>""", RegexOption.DOT_MATCHES_ALL)

    /** `<string … name="…">value</string>` — `name` may not be the first attribute. */
    private val SCALAR = Regex("""<(string|int|long|float|boolean)\s+[^>]*name="([^"]*)"[^>]*>[^<]*</\1>""")

    /** `<int … name="…" value="1234" />` — this is how SharedPreferences writes every non-string value. */
    private val TYPED_VALUE = Regex("""<(int|long|float|boolean)\s+[^>]*name="([^"]*)"[^>]*value="[^"]*"[^>]*/>""")

    fun isSecretName(name: String): Boolean = SECRET_NAME.containsMatchIn(name)

    /**
     * Masks the value of every credential-looking pref, whatever type it is stored as, with a fixed
     * marker. The marker carries no length: the length of a secret is itself information.
     */
    fun redactPrefs(xml: String): String {
        var out = SET_BLOCK.replace(xml) { match ->
            val name = match.groupValues[1]
            if (isSecretName(name)) """<set name="$name">***redacted***</set>""" else match.value
        }
        out = SCALAR.replace(out) { match ->
            val tag = match.groupValues[1]
            val name = match.groupValues[2]
            if (isSecretName(name)) """<$tag name="$name">***redacted***</$tag>""" else match.value
        }
        out = TYPED_VALUE.replace(out) { match ->
            val tag = match.groupValues[1]
            val name = match.groupValues[2]
            if (isSecretName(name)) """<$tag name="$name" value="***redacted***" />""" else match.value
        }
        return out
    }

    /**
     * Percent-decoding, not form-decoding: `+` stays `+`. `URLDecoder` turns it into a space, which
     * silently renames a file (`a+b.txt` became `a b.txt`) and mangles `?text=1+2`.
     */
    fun percentDecode(raw: String): String {
        if (raw.indexOf('%') < 0) return raw
        val out = ByteArrayOutputStream(raw.length)
        var i = 0
        while (i < raw.length) {
            val c = raw[i]
            if (c == '%' && i + 2 < raw.length) {
                val hi = hex(raw[i + 1])
                val lo = hex(raw[i + 2])
                if (hi >= 0 && lo >= 0) {
                    out.write((hi shl 4) or lo)
                    i += 3
                    continue
                }
            }
            val encoded = c.toString().toByteArray(Charsets.UTF_8)
            out.write(encoded, 0, encoded.size)
            i++
        }
        return String(out.toByteArray(), Charsets.UTF_8)
    }

    private fun hex(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        in 'A'..'F' -> c - 'A' + 10
        else -> -1
    }

    /**
     * Constant-time token compare. `MessageDigest.isEqual` runs over the full array regardless of
     * where the first difference is, so the response time does not depend on the matched prefix.
     */
    fun sameToken(supplied: String, expected: String): Boolean {
        if (supplied.isEmpty() || expected.isEmpty()) return false
        return MessageDigest.isEqual(supplied.toByteArray(Charsets.UTF_8), expected.toByteArray(Charsets.UTF_8))
    }

    /**
     * One CRLF/LF-terminated line, bounded. `BufferedReader.readLine()` has no cap: a peer that sends
     * an endless line makes the app allocate until it dies, before the token is ever checked.
     * Returns null at end of stream.
     */
    fun readLine(input: InputStream, max: Int = MAX_LINE_CHARS): String? {
        val sb = StringBuilder(minOf(max, 256))
        while (true) {
            val b = input.read()
            if (b < 0) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) return sb.toString().trimEnd('\r')
            if (sb.length >= max) throw IOException("line longer than $max characters")
            sb.append(b.toChar())
        }
    }

    /**
     * Resolves a request path inside [root], or null when it escapes. `canonicalFile` resolves `..`
     * and symlinks, so a link planted inside `filesDir` cannot be used to read another app's data.
     */
    fun jail(root: File, relative: String): File? {
        // An absolute path is a caller mistake, not a file inside the app: refuse it instead of
        // silently re-rooting it to filesDir/etc/passwd.
        if (relative.startsWith("/") || relative.startsWith("\\")) return null
        val base = root.canonicalFile
        val target = File(base, relative).canonicalFile
        if (target != base && !target.path.startsWith(base.path + File.separator)) return null
        return target
    }

    private val HTTP_DATE = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("GMT")
    }

    /** RFC 1123 date for the `Date` header; `SimpleDateFormat` is not thread-safe, so it is locked. */
    fun httpDate(): String = synchronized(HTTP_DATE) { HTTP_DATE.format(Date()) }

    /** HTTP reason phrase for a status code. `HTTP/1.1 401 Error` reads like a bug in a capture. */
    fun reason(code: Int): String = when (code) {
        200 -> "OK"
        400 -> "Bad Request"
        401 -> "Unauthorized"
        403 -> "Forbidden"
        404 -> "Not Found"
        405 -> "Method Not Allowed"
        413 -> "Payload Too Large"
        431 -> "Request Header Fields Too Large"
        500 -> "Internal Server Error"
        503 -> "Service Unavailable"
        else -> "Error"
    }
}

/** A request that must be answered with a specific status code. */
internal class HttpError(val code: Int, message: String) : Exception(message)
