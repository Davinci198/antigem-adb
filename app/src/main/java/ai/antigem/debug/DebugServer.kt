package ai.antigem.debug

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.Semaphore
import kotlin.concurrent.thread

/**
 * A loopback endpoint that says what the app is doing, for `adb forward` + `curl` instead of taps and logcat.
 *
 * Why it exists: a release APK keeps its state in `/data/data/<pkg>`, which `adb shell` cannot read, `run-as` refuses
 * on a non-debuggable build, and a production device cannot `adb root`. Logcat shows what the app chooses to print,
 * never what it decided. This endpoint is the missing middle: it runs inside the app, so it can read the app's own
 * files and answer with them.
 *
 * Scope and safety:
 * - started only when the build allows it: always in a debug build, and in a release built with
 *   `-PdebugEndpointInRelease=true` (`BuildConfig.DEBUG_ENDPOINT`), so an official release never serves it;
 * - binds `127.0.0.1`. Loopback is *not* an app boundary on Android — every app shares the network namespace — so
 *   the token, not the address, is what keeps other apps out;
 * - a random token per launch, announced once to logcat and re-announced at most once a minute, required on every
 *   request. `X-Debug-Token` is the supported form; `?token=` is accepted for one-liners and is discouraged
 *   (it lands in shell history);
 * - read-only except the named actions in `/action`;
 * - every request is bounded: line length, header count, body size and concurrent connections.
 *
 * Usage:
 * ```
 * adb logcat -d | grep "DebugServer: serving"     # port + token
 * adb forward tcp:9099 tcp:9099
 * curl -s -H "X-Debug-Token: <token>" http://127.0.0.1:9099/status
 * ```
 */
object DebugServer {
    const val TAG = "DebugServer"

    private const val PORT_FIRST = 9099
    private const val PORT_LAST = 9109
    private const val MAX_CONNECTIONS = 4
    private const val MAX_TEXT_BYTES = 16 * 1024
    private const val ANNOUNCE_INTERVAL_MS = 60_000L

    /** How long an action waits for the app to settle before answering `completed:false`. */
    private const val ACTION_TIMEOUT_MS = 15_000L

    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var token: String = ""
    @Volatile private var port: Int = 0
    @Volatile private var started: Boolean = false
    @Volatile private var lastAnnounce: Long = 0L
    @Volatile private var lastStartError: String? = null

    /**
     * Set from a main-thread message posted in [start]. The provider that starts this server is created
     * *before* `Application.onCreate` runs, so for the first second of the process the app is not ready
     * to be restarted: `/action` waits for this instead of touching the server manager too early.
     */
    @Volatile private var appReady: Boolean = false

    /** Binds and serves. Returns false when no port could be bound (the caller may log it). */
    @Synchronized
    fun start(context: Context): Boolean {
        if (started) return true
        // Compiled into debug builds, and into a release build only when it was built with
        // -PdebugEndpointInRelease=true (BuildConfig.DEBUG_ENDPOINT): an official release never carries it.
        if (!ai.antigem.BuildConfig.DEBUG && !ai.antigem.BuildConfig.DEBUG_ENDPOINT) {
            lastStartError = "the debug endpoint is not compiled into this build"
            Log.w(TAG, lastStartError!!)
            return false
        }
        val bound = bind()
        if (bound == null) {
            val problem = "no free port in $PORT_FIRST..$PORT_LAST"
            lastStartError = problem
            Log.w(TAG, problem)
            return false
        }
        token = newToken()
        serverSocket = bound
        port = bound.localPort
        started = true
        lastStartError = null
        appReady = false
        Handler(Looper.getMainLooper()).post { appReady = true }
        announce(force = true)
        val app = context.applicationContext
        val permits = Semaphore(MAX_CONNECTIONS)
        thread(name = "debug-server", isDaemon = true) {
            while (true) {
                val client = try {
                    bound.accept()
                } catch (e: IOException) {
                    if (bound.isClosed) break
                    // A transient accept failure (EMFILE under load) must not end the endpoint for the process.
                    Log.w(TAG, "accept failed: ${e.message}")
                    continue
                }
                if (!permits.tryAcquire()) {
                    runCatching { send(client.getOutputStream(), 503, errorBody("too many connections")) }
                    runCatching { client.close() }
                    continue
                }
                thread(name = "debug-server-conn", isDaemon = true) {
                    try {
                        serve(app, client)
                    } catch (t: Throwable) {
                        // An uncaught exception on any thread kills the process on Android: never let one escape.
                        Log.w(TAG, "request failed", t)
                    } finally {
                        permits.release()
                        runCatching { client.close() }
                    }
                }
            }
            // Only the loop that owns the live socket may clear the state: a `restart_debug` action
            // closes this socket and starts a new one, and the old loop must not mark it stopped.
            if (serverSocket === bound) {
                started = false
                serverSocket = null
            }
        }
        return true
    }

    /** Stops serving. The process keeps running; the next [start] binds again. */
    @Synchronized
    fun stop() {
        started = false
        runCatching { serverSocket?.close() }
        serverSocket = null
    }

    fun isRunning(): Boolean = started

    fun currentPort(): Int = port

    fun currentToken(): String = token

    fun lastStartError(): String? = lastStartError

    fun isAppReady(): Boolean = appReady

    // ── request handling ─────────────────────────────────────────────────────────────────────────────

    private fun bind(): ServerSocket? {
        val loopback = InetAddress.getByName("127.0.0.1")
        for (candidate in PORT_FIRST..PORT_LAST) {
            val socket = ServerSocket()
            try {
                socket.reuseAddress = true
                socket.bind(InetSocketAddress(loopback, candidate), 32)
                return socket
            } catch (ignored: IOException) {
                runCatching { socket.close() }
            }
        }
        // Every fixed port is taken (another debug build, a stale forward): take an ephemeral one and
        // announce it, rather than leaving the build without an endpoint.
        return runCatching {
            val ephemeral = ServerSocket()
            ephemeral.reuseAddress = true
            ephemeral.bind(InetSocketAddress(loopback, 0), 32)
            ephemeral
        }.getOrNull()
    }

    private fun serve(context: Context, client: Socket) {
        client.use { socket ->
            socket.soTimeout = 10_000
            announce(force = false)
            val input = socket.getInputStream().buffered()
            val out = socket.getOutputStream()

            val requestLine = try {
                DebugHttp.readLine(input)
            } catch (e: IOException) {
                send(out, 431, errorBody(e.message ?: "request line too long"))
                return
            } ?: return
            val parts = requestLine.trim().split(WHITESPACE)
            if (parts.size < 2) {
                send(out, 400, errorBody("bad request line"))
                return
            }
            val method = parts[0].uppercase(Locale.ROOT)
            val target = parts[1]

            val headers = HashMap<String, String>()
            var headerChars = 0
            while (true) {
                val line = try {
                    DebugHttp.readLine(input)
                } catch (e: IOException) {
                    send(out, 431, errorBody("headers too large"))
                    return
                } ?: break
                if (line.isEmpty()) break
                headerChars += line.length
                if (headers.size >= DebugHttp.MAX_HEADERS || headerChars > DebugHttp.MAX_HEADER_CHARS) {
                    send(out, 431, errorBody("headers too large"))
                    return
                }
                val colon = line.indexOf(':')
                if (colon > 0) headers[line.substring(0, colon).trim().lowercase(Locale.ROOT)] = line.substring(colon + 1).trim()
            }

            val path = target.substringBefore('?')
            val query = parseQuery(target.substringAfter('?', ""))
            // Auth before the body is read: an unauthenticated peer must not be able to make the app allocate.
            // A present-but-empty header must not shadow a valid query token.
            val supplied = headers["x-debug-token"]?.takeIf { it.isNotBlank() }
                ?: query["token"].orEmpty()
            if (!DebugHttp.sameToken(supplied, token)) {
                send(out, 401, errorBody("missing or wrong X-Debug-Token"))
                return
            }

            val body = try {
                readBody(input, headers)
            } catch (e: HttpError) {
                send(out, e.code, errorBody(e.message ?: "bad request"))
                return
            }

            try {
                route(context, method, path, query, body, out)
            } catch (e: HttpError) {
                send(out, e.code, errorBody(e.message ?: "bad request"))
            } catch (t: Throwable) {
                Log.w(TAG, "handler failed for $path", t)
                send(out, 500, errorBody("${t.javaClass.simpleName}: ${t.message}"))
            }
        }
    }

    private val allowedMethods = mapOf(
        "/status" to setOf("GET"),
        "/prefs" to setOf("GET"),
        "/files" to setOf("GET"),
        "/log" to setOf("GET", "POST"),
        "/threads" to setOf("GET"),
        "/action" to setOf("POST"),
    )

    private fun route(
        context: Context,
        method: String,
        path: String,
        query: Map<String, String>,
        body: ByteArray,
        out: OutputStream,
    ) {
        val allowed = allowedMethods[path]
        if (allowed == null) {
            send(out, 404, errorBody("unknown path $path; try /status, /prefs, /files, /log, /threads, /action"))
            return
        }
        if (method !in allowed) {
            send(out, 405, errorBody("$method not allowed on $path"), mapOf("Allow" to allowed.joinToString(", ")))
            return
        }
        when (path) {
            "/status" -> send(out, 200, DebugProbes.status(context, port))
            "/prefs" -> send(out, 200, DebugProbes.prefs(context, redact = query["redact"] != "0"))
            "/files" -> send(
                out,
                200,
                DebugProbes.file(
                    context,
                    query["path"].orEmpty(),
                    query["max"]?.toIntOrNull(),
                    tail = query["tail"] == "1",
                ),
            )
            "/log" -> if (method == "GET") {
                send(out, 200, DebugProbes.log(context, query["lines"]?.toIntOrNull(), query["grep"]))
            } else {
                val text = query["text"].takeIf { !it.isNullOrBlank() } ?: String(body, Charsets.UTF_8)
                when {
                    text.isBlank() -> send(out, 400, errorBody("text is required (query ?text= or request body)"))
                    text.toByteArray(Charsets.UTF_8).size > MAX_TEXT_BYTES ->
                        send(out, 413, errorBody("text larger than $MAX_TEXT_BYTES bytes"))
                    else -> send(out, 200, json { put("bytes", DebugProbes.appendLog(context, text)) })
                }
            }
            "/threads" -> send(
                out,
                200,
                DebugProbes.threads(query["name"], query["frames"]?.toIntOrNull() ?: 40),
            )
            "/action" -> send(out, 200, action(context, query["name"].orEmpty()))
        }
    }

    /**
     * The few things worth doing without a tap. Each answer says what was requested and, where the app
     * does the work asynchronously, what the app reported afterwards — `restartServer`/`stopServer`
     * only launch on the app's own scope, so `done:true` at call time would be a lie.
     */
    private fun action(context: Context, name: String): JSONObject {
        val serverAction = name == "restart_server" || name == "stop_server"
        if (serverAction && !appReady) {
            throw HttpError(503, "the app is still starting; retry in a moment")
        }
        return when (name) {
            "restart_server" -> {
                val before = ai.antigem.data.local.LocalServerManager.status.value
                ai.antigem.data.local.LocalServerManager.restartServer(context)
                val settled = DebugProbes.awaitSettled(before, ACTION_TIMEOUT_MS) {
                    it is ai.antigem.data.local.LocalServerStatus.Running ||
                        it is ai.antigem.data.local.LocalServerStatus.Error
                }
                json {
                    put("action", name)
                    put("requested", true)
                    put("completed", settled != null)
                    put("server", DebugProbes.serverState())
                    if (settled == null) put("note", "still starting after ${ACTION_TIMEOUT_MS}ms; poll /status")
                }
            }
            "stop_server" -> {
                val before = ai.antigem.data.local.LocalServerManager.status.value
                ai.antigem.data.local.LocalServerManager.stopServer()
                val settled = DebugProbes.awaitSettled(before, ACTION_TIMEOUT_MS) {
                    it is ai.antigem.data.local.LocalServerStatus.Stopped ||
                        it is ai.antigem.data.local.LocalServerStatus.Idle
                }
                json {
                    put("action", name)
                    put("requested", true)
                    put("completed", settled != null)
                    put("server", DebugProbes.serverState())
                    if (settled == null) put("note", "still stopping after ${ACTION_TIMEOUT_MS}ms; poll /status")
                }
            }
            "clear_log" -> json { put("action", name); put("bytes", DebugProbes.clearLog(context)) }
            "rotate_token" -> {
                token = newToken()
                announce(force = true)
                json { put("action", name); put("rotated", true) }
            }
            "restart_debug" -> {
                stop()
                val restarted = start(context)
                json { put("action", name); put("running", restarted); put("port", port) }
            }
            else -> throw HttpError(404, "known actions: restart_server, stop_server, clear_log, rotate_token, restart_debug")
        }
    }

    private fun readBody(input: InputStream, headers: Map<String, String>): ByteArray {
        val encoding = headers["transfer-encoding"].orEmpty()
        if (encoding.contains("chunked", ignoreCase = true)) {
            throw HttpError(400, "chunked bodies are not supported; send Content-Length")
        }
        val length = headers["content-length"]?.trim()?.toIntOrNull() ?: 0
        if (length < 0) throw HttpError(400, "negative Content-Length")
        if (length == 0) return ByteArray(0)
        if (length > DebugHttp.MAX_BODY_BYTES) throw HttpError(413, "body larger than ${DebugHttp.MAX_BODY_BYTES} bytes")
        val buffer = ByteArray(length)
        var off = 0
        while (off < length) {
            val read = input.read(buffer, off, length - off)
            if (read < 0) break
            off += read
        }
        return if (off == buffer.size) buffer else buffer.copyOf(off)
    }

    private fun parseQuery(raw: String): Map<String, String> {
        if (raw.isBlank()) return emptyMap()
        val out = HashMap<String, String>()
        for (pair in raw.split('&')) {
            if (pair.isEmpty()) continue
            val key = DebugHttp.percentDecode(pair.substringBefore('='))
            val value = DebugHttp.percentDecode(pair.substringAfter('=', ""))
            out[key] = value
        }
        return out
    }

    private fun send(out: OutputStream, code: Int, body: JSONObject, extra: Map<String, String> = emptyMap()) {
        val bytes = body.toString().toByteArray(Charsets.UTF_8)
        val head = buildString {
            append("HTTP/1.1 $code ${DebugHttp.reason(code)}\r\n")
            append("Date: ${DebugHttp.httpDate()}\r\n")
            append("Content-Type: application/json; charset=utf-8\r\n")
            append("Content-Length: ${bytes.size}\r\n")
            append("Cache-Control: no-store\r\n")
            for ((name, value) in extra) append("$name: $value\r\n")
            append("Connection: close\r\n\r\n")
        }.toByteArray(Charsets.UTF_8)
        runCatching {
            out.write(head)
            out.write(bytes)
            out.flush()
        }
    }

    /** Prints the port and token, at most once a minute unless forced, so a lost log buffer costs a minute. */
    private fun announce(force: Boolean) {
        val now = System.currentTimeMillis()
        if (!force && now - lastAnnounce < ANNOUNCE_INTERVAL_MS) return
        lastAnnounce = now
        Log.i(TAG, "serving on http://127.0.0.1:$port token=$token")
    }

    private fun newToken(): String {
        val bytes = ByteArray(12)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(Locale.ROOT, it) }
    }

    private fun errorBody(message: String): JSONObject = json { put("error", message) }
}
