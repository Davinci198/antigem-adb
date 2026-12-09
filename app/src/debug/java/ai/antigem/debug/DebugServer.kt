package ai.antigem.debug

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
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
 * - compiled into **debug builds only** (`app/src/debug`), so the shipped `ai.antigem` never carries it;
 * - binds `127.0.0.1`, so nothing on the network can reach it;
 * - a random token per launch, printed once to logcat, required on every request;
 * - read-only except for three named actions.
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
    private const val MAX_FILE_BYTES = 256 * 1024
    private const val MAX_LOG_LINES = 2000

    private var started = false
    private var token: String = ""
    private var port = 0

    @Synchronized
    fun start(context: Context) {
        if (started) return
        token = ByteArray(12).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
        val socket = bind() ?: run {
            Log.w(TAG, "no free port in $PORT_FIRST..$PORT_LAST; not serving")
            return
        }
        port = socket.localPort
        started = true
        Log.i(TAG, "serving on http://127.0.0.1:$port token=$token")
        val app = context.applicationContext
        thread(name = "debug-server", isDaemon = true) {
            while (true) {
                val client = runCatching { socket.accept() }.getOrNull() ?: break
                thread(name = "debug-server-conn", isDaemon = true) { serve(app, client) }
            }
        }
    }

    private fun bind(): ServerSocket? {
        val loopback = InetAddress.getByName("127.0.0.1")
        for (candidate in PORT_FIRST..PORT_LAST) {
            runCatching { return ServerSocket(candidate, 16, loopback) }
        }
        return null
    }

    // ── request handling ─────────────────────────────────────────────────────────────────────────────

    private fun serve(context: Context, client: Socket) {
        client.use { socket ->
            socket.soTimeout = 10_000
            val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
            val requestLine = reader.readLine() ?: return
            val parts = requestLine.split(' ')
            if (parts.size < 2) return respond(socket.getOutputStream(), 400, json { put("error", "bad request line") })
            val method = parts[0].uppercase()
            val target = parts[1]

            var length = 0
            val headers = mutableMapOf<String, String>()
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) headers[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
            }
            headers["content-length"]?.toIntOrNull()?.let { length = it }
            val body = if (length in 1..MAX_FILE_BYTES) CharArray(length).also { reader.read(it) }.concatToString() else ""

            val path = target.substringBefore('?')
            val query = target.substringAfter('?', "").split('&').filter { it.isNotBlank() }
                .associate { it.substringBefore('=') to decode(it.substringAfter('=', "")) }

            val supplied = headers["x-debug-token"] ?: query["token"].orEmpty()
            if (!sameToken(supplied)) {
                return respond(socket.getOutputStream(), 401, json { put("error", "missing or wrong X-Debug-Token") })
            }

            val out = socket.getOutputStream()
            when {
                method == "GET" && path == "/status" -> respond(out, 200, status(context))
                method == "GET" && path == "/prefs" -> respond(out, 200, prefs(context, redact = query["redact"] != "0"))
                method == "GET" && path == "/files" -> respond(out, 200, files(context, query["path"].orEmpty(), query["max"]?.toIntOrNull()))
                method == "GET" && path == "/log" -> respond(out, 200, log(context, query["lines"]?.toIntOrNull()))
                method == "POST" && path == "/log" -> respond(out, 200, appendLog(context, query["text"].orEmpty().ifBlank { body }))
                method == "POST" && path == "/action" -> respond(out, 200, action(context, query["name"].orEmpty()))
                else -> respond(out, 404, json { put("error", "unknown path $path") })
            }
        }
    }

    private fun sameToken(supplied: String): Boolean {
        if (supplied.isEmpty() || token.isEmpty() || supplied.length != token.length) return false
        var diff = 0
        for (i in supplied.indices) diff = diff or (supplied[i].code xor token[i].code)
        return diff == 0
    }

    private fun respond(out: OutputStream, code: Int, body: JSONObject) {
        val bytes = body.toString(2).toByteArray(Charsets.UTF_8)
        val head = buildString {
            append("HTTP/1.1 $code ${if (code == 200) "OK" else "Error"}\r\n")
            append("Content-Type: application/json; charset=utf-8\r\n")
            append("Content-Length: ${bytes.size}\r\n")
            append("Connection: close\r\n\r\n")
        }.toByteArray(Charsets.UTF_8)
        runCatching {
            out.write(head)
            out.write(bytes)
            out.flush()
        }
    }

    // ── endpoints ────────────────────────────────────────────────────────────────────────────────────

    /** What the app is, which process serves, what is listening, and whether the harness payload is there. */
    private fun status(context: Context): JSONObject {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        val rt = Runtime.getRuntime()
        val dshProfile = File(context.filesDir, "ubuntu/root/.dsh/profiles/sdk/cordis.patch.yml")
        return json {
            put("package", context.packageName)
            put("versionName", info.versionName.orEmpty())
            put("versionCode", if (android.os.Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong())
            put("pid", android.os.Process.myPid())
            put("uid", android.os.Process.myUid())
            put("debuggable", (context.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0)
            put("memory", json {
                put("heapUsedKb", (rt.totalMemory() - rt.freeMemory()) / 1024)
                put("heapMaxKb", rt.maxMemory() / 1024)
            })
            put("filesDir", context.filesDir.absolutePath)
            put("freeBytes", context.filesDir.usableSpace)
            put("dsh", json {
                put("profilePresent", dshProfile.isFile)
                put("profileBytes", if (dshProfile.isFile) dshProfile.length() else 0)
                put("profileModified", if (dshProfile.isFile) dshProfile.lastModified() else 0)
            })
            put("sharedPrefs", JSONArray().apply {
                File(context.filesDir.parentFile, "shared_prefs").listFiles()
                    ?.map { it.name }?.sorted()?.forEach { put(it) }
            })
            put("listeningPorts", JSONArray().apply { localPorts().forEach { put(it) } })
        }
    }

    /** Every prefs file, with values for key-looking names redacted so a pasted report never carries a key. */
    private fun prefs(context: Context, redact: Boolean): JSONObject {
        val dir = File(context.filesDir.parentFile, "shared_prefs")
        return json {
            put("dir", dir.absolutePath)
            put("files", JSONArray().apply {
                dir.listFiles()?.sortedBy { it.name }?.forEach { file ->
                    put(json {
                        put("name", file.name)
                        put("bytes", file.length())
                        val text = runCatching { file.readText() }.getOrElse { "<unreadable: ${it.message}>" }
                        put("xml", if (redact) redactPrefs(text) else text)
                    })
                }
            })
        }
    }

    private fun redactPrefs(xml: String): String =
        Regex("<string name=\"([^\"]*(?:key|token|secret|password|passwd)[^\"]*)\">([^<]*)</string>", RegexOption.IGNORE_CASE)
            .replace(xml) { m -> "<string name=\"${m.groupValues[1]}\">***redacted(${m.groupValues[2].length} chars)***</string>" }

    /** A text file under the app's `filesDir`, so the harness profile and its logs are readable without run-as. */
    private fun files(context: Context, relative: String, max: Int?): JSONObject {
        if (relative.isBlank()) {
            return json { put("error", "path is required, relative to ${context.filesDir.absolutePath}") }
        }
        val root = context.filesDir.canonicalFile
        val target = File(root, relative).canonicalFile
        if (target.path != root.path && !target.path.startsWith(root.path + File.separator)) {
            return json { put("error", "outside filesDir") }
        }
        val limit = (max ?: MAX_FILE_BYTES).coerceIn(1, MAX_FILE_BYTES)
        val text = if (target.isFile) {
            runCatching {
                target.inputStream().use { input ->
                    val buffer = ByteArray(limit)
                    val read = input.read(buffer)
                    String(buffer, 0, maxOf(read, 0), Charsets.UTF_8)
                }
            }.getOrElse { "<unreadable: ${it.message}>" }
        } else ""
        return json {
            put("path", relative)
            put("exists", target.exists())
            put("isFile", target.isFile)
            put("bytes", if (target.isFile) target.length() else 0)
            put("truncated", target.length() > limit)
            put("text", text)
        }
    }

    /** The tail of `filesDir/debug.log`: a place the app can append to without pulling in a logging framework. */
    private fun log(context: Context, lines: Int?): JSONObject {
        val file = File(context.filesDir, "debug.log")
        return json {
            put("file", file.absolutePath)
            put("exists", file.isFile)
            put("bytes", if (file.isFile) file.length() else 0)
            if (file.isFile) {
                val wanted = (lines ?: 200).coerceIn(1, MAX_LOG_LINES)
                put("lines", JSONArray().apply {
                    runCatching { file.readLines().takeLast(wanted) }.getOrElse { listOf("<unreadable: ${it.message}>") }
                        .forEach { put(it) }
                })
            }
        }
    }

    private fun appendLog(context: Context, text: String): JSONObject {
        val file = File(context.filesDir, "debug.log")
        return json {
            if (text.isBlank()) {
                put("error", "text is required")
            } else {
                runCatching {
                    if (file.length() > 1024 * 1024) file.writeText("")   // a megabyte is plenty for one session
                    file.appendText(text.trimEnd() + "\n")
                }.onFailure { put("error", it.message.orEmpty()) }
                put("bytes", file.length())
            }
        }
    }

    /** The few things worth doing without a tap: the bridge is the usual reason a build looks broken. */
    private fun action(context: Context, name: String): JSONObject = json {
        put("action", name)
        when (name) {
            "restart_server" -> {
                ai.antigem.data.local.LocalServerManager.restartServer(context)
                put("done", true)
            }
            "stop_server" -> {
                ai.antigem.data.local.LocalServerManager.stopServer()
                put("done", true)
            }
            "clear_log" -> {
                File(context.filesDir, "debug.log").writeText("")
                put("done", true)
            }
            else -> put("error", "known actions: restart_server, stop_server, clear_log")
        }
    }

    // ── helpers ──────────────────────────────────────────────────────────────────────────────────────

    private fun json(block: JSONObject.() -> Unit): JSONObject = JSONObject().apply(block)

    /** Ports this process has open, from `/proc/net/tcp` (fields are hex; `0A` is LISTEN). */
    private fun localPorts(): List<Int> {
        val ports = sortedSetOf<Int>()
        runCatching {
            File("/proc/net/tcp").readLines().drop(1).forEach { line ->
                val fields = line.trim().split(Regex("\\s+"))
                if (fields.size < 4) return@forEach
                if (fields[3] != "0A") return@forEach
                ports += fields[1].substringAfter(':').toIntOrNull(16) ?: return@forEach
            }
        }
        return ports.toList()
    }

    private fun decode(s: String): String = runCatching { java.net.URLDecoder.decode(s, "UTF-8") }.getOrDefault(s)
}
