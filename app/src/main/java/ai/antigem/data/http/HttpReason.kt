package ai.antigem.data.http

/**
 * The reason phrase of a `WebResourceResponse`.
 *
 * `WebResourceResponse(mime, encoding, code, reasonPhrase, headers, data)` refuses a phrase with any non-ASCII
 * character: it throws `IllegalArgumentException("reasonPhrase can't contain non-ASCII characters")`
 * (`WebResourceResponse.java:159`), from inside `shouldInterceptRequest`, on the main thread. Issue #309 was exactly
 * that: the cloud preview answered with the app's *translated* strings ("Created", "Not Found" … in the user's
 * language), so the app died on the first response that was not 200 for anybody whose language is not written in ASCII
 * — Chinese on the reporting HONOR, and equally Romanian with its diacritics.
 *
 * A reason phrase is protocol text, not UI: HTTP asks for a short human-readable note and nothing in the app displays
 * it. So the app sends the standard English phrases, never a translated one, and a phrase that came from a server (the
 * mini apps proxy remote responses) is used only when it is already printable ASCII.
 */
object HttpReason {

    // i18n: off (HTTP reason phrases are ASCII protocol text; WebResourceResponse throws on non-ASCII)
    /** The standard phrase for [code], always ASCII. Unknown codes get "Status" rather than an empty phrase. */
    fun of(code: Int): String = when (code) {
        200 -> "OK"
        201 -> "Created"
        202 -> "Accepted"
        204 -> "No Content"
        206 -> "Partial Content"
        301 -> "Moved Permanently"
        302 -> "Found"
        304 -> "Not Modified"
        400 -> "Bad Request"
        401 -> "Unauthorized"
        403 -> "Forbidden"
        404 -> "Not Found"
        405 -> "Method Not Allowed"
        408 -> "Request Timeout"
        413 -> "Payload Too Large"
        415 -> "Unsupported Media Type"
        429 -> "Too Many Requests"
        500 -> "Internal Server Error"
        501 -> "Not Implemented"
        502 -> "Bad Gateway"
        503 -> "Service Unavailable"
        504 -> "Gateway Timeout"
        else -> "Status"
    }
    // i18n: on

    /**
     * [phrase] when `WebResourceResponse` can take it — printable ASCII and not blank — else [of] for [code]. A server's
     * own phrase is kept when it is plain ASCII, because it can carry a hint ("No space left"), and dropped when it is
     * not: a mangled phrase has no use for anyone.
     */
    fun safe(phrase: String?, code: Int): String {
        val p = phrase?.trim().orEmpty()
        if (p.isEmpty() || p.any { it < ' ' || it > '~' }) return of(code)
        return p
    }
}
