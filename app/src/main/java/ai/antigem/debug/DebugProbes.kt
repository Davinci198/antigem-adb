package ai.antigem.debug

import android.content.Context
import android.os.Build
import android.os.Process
import android.system.Os
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking

/**
 * What [DebugServer] answers with: the app's own state, its files, its log and its threads.
 *
 * Every probe is read-only except [appendLog] and [clearLog], and every one is bounded: the endpoint
 * exists to explain a build that misbehaves, so it must not become the thing that misbehaves.
 */
internal object DebugProbes {
    const val MAX_FILE_BYTES = 256 * 1024
    private const val MAX_LOG_BYTES = 1024 * 1024
    private const val MAX_LOG_WINDOW = 256 * 1024
    private const val MAX_LOG_LINES = 2000
    private const val MAX_LIST_ENTRIES = 200

    private val LOG_LOCK = Any()
    private val STAMP = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)

    /** Package, process, memory, the harness payload, prefs, listening ports — and what the app decided. */
    @Suppress("DEPRECATION") // getPackageInfo(String, Int) is deprecated on 33+, still the widest-compatible form
    fun status(context: Context, debugPort: Int): JSONObject {
        val runtime = Runtime.getRuntime()
        val info = runCatching { context.packageManager.getPackageInfo(context.packageName, 0) }.getOrNull()
        val profile = File(context.filesDir, "ubuntu/root/.dsh/profiles/sdk/cordis.patch.yml")
        val profileExists = profile.isFile
        return json {
            put("package", context.packageName)
            put("process", processName(context))
            put("versionName", info?.versionName.orEmpty())
            put("versionCode", if (Build.VERSION.SDK_INT >= 28) info?.longVersionCode ?: -1L else (info?.versionCode ?: -1).toLong())
            put("pid", Process.myPid())
            put("uid", Process.myUid())
            put("debuggable", (context.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0)
            put("build", json {
                put("sdk", Build.VERSION.SDK_INT)
                put("release", Build.VERSION.RELEASE.orEmpty())
                put("type", Build.TYPE.orEmpty())
                put("abis", Build.SUPPORTED_ABIS.joinToString(","))
            })
            put("memory", json {
                put("heapUsedKb", (runtime.totalMemory() - runtime.freeMemory()) / 1024)
                put("heapMaxKb", runtime.maxMemory() / 1024)
                put("threads", Thread.activeCount())
            })
            put("filesDir", context.filesDir.absolutePath)
            put("freeBytes", context.filesDir.usableSpace)
            put("debugServer", json {
                put("port", debugPort)
                put("running", DebugServer.isRunning())
                put("appReady", DebugServer.isAppReady())
            })
            // What the app thinks is happening — the answer to "the bridge doesn't start".
            put("server", serverState())
            put("bridgeUrl", runCatching { ai.antigem.data.preferences.AuthPreferences.currentBridgeHttpUrl }.getOrDefault(""))
            put("dsh", json {
                put("profilePresent", profileExists)
                put("profileBytes", if (profileExists) profile.length() else 0L)
                put("profileModified", if (profileExists) profile.lastModified() else 0L)
                put("profiles", profiles(context))
            })
            put("sharedPrefs", JSONArray().apply {
                prefsDir(context).listFiles()?.sortedBy { it.name }?.forEach { put(it.name) }
            })
            put("ports", listeningPorts())
        }
    }

    /** Every prefs file, with credential-looking values masked unless `?redact=0`. */
    fun prefs(context: Context, redact: Boolean): JSONObject {
        val dir = prefsDir(context)
        return json {
            put("dir", dir.absolutePath)
            put("redacted", redact)
            put("files", JSONArray().apply {
                dir.listFiles()?.sortedBy { it.name }?.forEach { file ->
                    put(json {
                        put("name", file.name)
                        put("bytes", file.length())
                        val raw = runCatching { readHead(file, MAX_FILE_BYTES) }.getOrNull()
                        if (raw == null) {
                            put("error", "<unreadable>")
                        } else {
                            put("truncated", file.length() > raw.size)
                            put("xml", if (redact) DebugHttp.redactPrefs(decodeUtf8(raw)) else decodeUtf8(raw))
                        }
                    })
                }
            })
        }
    }

    /**
     * One path under `filesDir`: a file's text (head or tail), or a directory's entries. The jail is
     * [DebugHttp.jail]; anything outside it is a 403 at the call site.
     */
    fun file(context: Context, relative: String, max: Int?, tail: Boolean): JSONObject {
        if (relative.isBlank()) throw HttpError(400, "path is required, relative to ${context.filesDir.absolutePath}")
        val target = DebugHttp.jail(context.filesDir, relative) ?: throw HttpError(403, "outside filesDir")
        val limit = (max ?: MAX_FILE_BYTES).coerceIn(1, MAX_FILE_BYTES)
        return json {
            put("path", relative)
            put("exists", target.exists())
            put("isFile", target.isFile)
            put("isDirectory", target.isDirectory)
            put("bytes", if (target.isFile) target.length() else 0L)
            put("modified", if (target.exists()) target.lastModified() else 0L)
            when {
                target.isDirectory -> put("entries", entries(target))
                target.isFile -> {
                    val bytes = runCatching { if (tail) readTail(target, limit) else readHead(target, limit) }.getOrNull()
                    if (bytes == null) {
                        put("error", "<unreadable>")
                    } else {
                        val binary = bytes.any { it.toInt() == 0 }
                        put("truncated", target.length() > bytes.size)
                        put("binary", binary)
                        put("text", if (binary) "" else decodeUtf8(bytes))
                    }
                }
                else -> put("text", "")
            }
        }
    }

    /** Tail of `filesDir/debug.log`, optionally filtered, without loading the whole file. */
    fun log(context: Context, lines: Int?, grep: String?): JSONObject {
        val file = File(context.filesDir, "debug.log")
        val wanted = (lines ?: 200).coerceIn(1, MAX_LOG_LINES)
        val pattern = grep?.takeIf { it.isNotBlank() }?.let { runCatching { Regex(it) }.getOrNull() }
        return json {
            put("file", file.absolutePath)
            put("exists", file.isFile)
            put("bytes", if (file.isFile) file.length() else 0L)
            if (file.isFile) {
                val window = runCatching { decodeUtf8(readTail(file, MAX_LOG_WINDOW)) }.getOrDefault("")
                val all = window.split('\n')
                // A window cut mid-file starts with a partial line; drop it.
                val usable = if (file.length() > MAX_LOG_WINDOW) all.drop(1) else all
                val matched = if (pattern == null) usable else usable.filter { pattern.containsMatchIn(it) }
                put("matched", matched.size)
                put("lines", JSONArray().apply {
                    matched.takeLast(wanted).forEach { if (it.isNotEmpty()) put(it) }
                })
            }
        }
    }

    /** Appends one timestamped line, rotating at 1 MB so the file the reader is holding does not vanish. */
    fun appendLog(context: Context, text: String): Long = synchronized(LOG_LOCK) {
        val file = File(context.filesDir, "debug.log")
        if (file.length() > MAX_LOG_BYTES) {
            val rotated = File(context.filesDir, "debug.log.1")
            runCatching { rotated.delete() }
            runCatching { file.renameTo(rotated) }
        }
        val stamp = STAMP.format(Date())
        file.appendText("$stamp $text\n")
        file.length()
    }

    fun clearLog(context: Context): Long = synchronized(LOG_LOCK) {
        val file = File(context.filesDir, "debug.log")
        runCatching { file.writeText("") }
        file.length()
    }

    /**
     * Every live thread with its stack. `/status` is a snapshot of values; when a build "hangs", the
     * values are fine and the stack is the answer.
     */
    fun threads(filter: String?, frames: Int): JSONObject {
        val maxFrames = frames.coerceIn(1, 200)
        val stacks = Thread.getAllStackTraces().entries
            .filter { filter.isNullOrBlank() || it.key.name.contains(filter, ignoreCase = true) }
            .sortedBy { it.key.name }
        return json {
            put("count", stacks.size)
            put("threads", JSONArray().apply {
                stacks.take(MAX_LIST_ENTRIES).forEach { (thread, stack) ->
                    put(json {
                        put("name", thread.name)
                        put("state", thread.state.name)
                        put("daemon", thread.isDaemon)
                        put("stack", JSONArray().apply {
                            stack.take(maxFrames).forEach { put(it.toString()) }
                        })
                    })
                }
            })
        }
    }

    /** What the app's bridge is doing, as the app itself reports it. */
    fun serverState(): JSONObject = serverStateOf(ai.antigem.data.local.LocalServerManager.status.value)

    /** One [LocalServerStatus] as JSON. Shared by `/status` and by the answer to an action. */
    fun serverStateOf(state: ai.antigem.data.local.LocalServerStatus): JSONObject = json {
        put("state", when (state) {
            is ai.antigem.data.local.LocalServerStatus.Running -> "running"
            is ai.antigem.data.local.LocalServerStatus.Stopped -> "stopped"
            is ai.antigem.data.local.LocalServerStatus.Error -> "error"
            is ai.antigem.data.local.LocalServerStatus.Starting -> "starting"
            is ai.antigem.data.local.LocalServerStatus.Stopping -> "stopping"
            else -> "idle"
        })
        when (state) {
            is ai.antigem.data.local.LocalServerStatus.Running -> put("sinceMs", state.startTimeMs)
            is ai.antigem.data.local.LocalServerStatus.Stopped -> put("exitCode", state.exitCode ?: -1)
            is ai.antigem.data.local.LocalServerStatus.Error -> put("message", state.message)
            else -> {}
        }
    }

    /**
     * Polls the app's own status until [settled] accepts it, and only once it has moved away from
     * [before]: `restartServer`/`stopServer` launch on the app's scope, so the first read after the
     * call is still the old state. Polling — never `runBlocking { restartServerAndWait() }` — because
     * a timeout must not cancel a half-finished start inside the app.
     */
    fun awaitSettled(
        before: ai.antigem.data.local.LocalServerStatus?,
        timeoutMs: Long,
        settled: (ai.antigem.data.local.LocalServerStatus) -> Boolean,
    ): ai.antigem.data.local.LocalServerStatus? = runBlocking {
        val deadline = System.currentTimeMillis() + timeoutMs
        var moved = before == null
        while (System.currentTimeMillis() < deadline) {
            val now = ai.antigem.data.local.LocalServerManager.status.value
            if (!moved && now !== before) moved = true
            if (moved && settled(now)) return@runBlocking now
            delay(150)
        }
        ai.antigem.data.local.LocalServerManager.status.value.takeIf(settled)
    }

    /**
     * Ports this process is listening on. the procfs net tables are namespace-wide (every app's sockets), so the
     * rows are filtered by the socket inodes this process holds open; `tcp6` matters because a dual-stack
     * listener on `:port` appears only there.
     */
    fun listeningPorts(): JSONObject = json {
        val inodes = socketInodes()
        val ports = JSONArray()
        var unavailable: String? = null
        for (proto in listOf("tcp", "tcp6", "udp", "udp6")) {
            val table = runCatching { File("/proc/net/$proto").readText() }.getOrElse {
                unavailable = it.javaClass.simpleName
                continue
            }
            table.lineSequence().drop(1).forEach { line ->
                val fields = line.trim().split(WHITESPACE)
                if (fields.size < 10) return@forEach
                val state = fields[3]
                if (proto.startsWith("tcp") && state != "0A") return@forEach
                if (fields[9] !in inodes) return@forEach
                val port = fields[1].substringAfterLast(':').toIntOrNull(16) ?: return@forEach
                ports.put(json { put("proto", proto); put("port", port); put("state", state) })
            }
        }
        put("scope", "this process")
        put("listening", ports)
        if (unavailable != null) put("unavailable", unavailable)
    }

    private fun socketInodes(): Set<String> {
        val fds = File("/proc/self/fd").listFiles() ?: return emptySet()
        val inodes = HashSet<String>(fds.size)
        for (fd in fds) {
            val link = runCatching { Os.readlink(fd.path) }.getOrNull() ?: continue
            if (link.startsWith("socket:[")) inodes += link.removePrefix("socket:[").removeSuffix("]")
        }
        return inodes
    }

    private fun entries(dir: File): JSONArray = JSONArray().apply {
        dir.listFiles()
            ?.sortedWith(compareBy({ !it.isDirectory }, { it.name }))
            ?.take(MAX_LIST_ENTRIES)
            ?.forEach { entry ->
                put(json {
                    put("name", entry.name)
                    put("isFile", entry.isFile)
                    put("isDirectory", entry.isDirectory)
                    put("bytes", if (entry.isFile) entry.length() else 0L)
                    put("modified", entry.lastModified())
                })
            }
    }

    private fun profiles(context: Context): JSONArray {
        val dir = File(context.filesDir, "ubuntu/root/.dsh/profiles")
        return JSONArray().apply {
            dir.listFiles()?.filter { it.isDirectory }?.sortedBy { it.name }?.take(20)?.forEach { profile ->
                put(json {
                    put("name", profile.name)
                    put("files", JSONArray().apply {
                        profile.listFiles()?.filter { it.isFile }?.sortedBy { it.name }?.take(20)?.forEach { f ->
                            put(json { put("name", f.name); put("bytes", f.length()); put("modified", f.lastModified()) })
                        }
                    })
                })
            }
        }
    }

    private fun prefsDir(context: Context): File = File(context.filesDir.parentFile, "shared_prefs")

    private fun processName(context: Context): String =
        if (Build.VERSION.SDK_INT >= 28) runCatching { android.app.Application.getProcessName() }.getOrDefault(context.packageName)
        else context.packageName

    /** Up to [limit] bytes from the start. A single `read` may return short, so loop until full or EOF. */
    private fun readHead(file: File, limit: Int): ByteArray = file.inputStream().use { input ->
        val buffer = ByteArray(limit)
        var off = 0
        while (off < limit) {
            val read = input.read(buffer, off, limit - off)
            if (read < 0) break
            off += read
        }
        if (off == buffer.size) buffer else buffer.copyOf(off)
    }

    private fun readTail(file: File, limit: Int): ByteArray = RandomAccessFile(file, "r").use { raf ->
        val length = raf.length()
        val start = maxOf(0L, length - limit)
        val buffer = ByteArray((length - start).toInt())
        raf.seek(start)
        raf.readFully(buffer)
        buffer
    }

    /**
     * UTF-8 decode that drops a partial sequence at the cut instead of turning it into U+FFFD: a
     * truncated read must look truncated, not corrupted.
     */
    private fun decodeUtf8(bytes: ByteArray): String {
        var end = bytes.size
        var i = bytes.size - 1
        var continuation = 0
        while (i >= 0 && (bytes[i].toInt() and 0xC0) == 0x80 && continuation < 3) {
            i--
            continuation++
        }
        if (i >= 0) {
            val lead = bytes[i].toInt() and 0xFF
            val needed = when {
                (lead and 0x80) == 0 -> 1
                (lead and 0xE0) == 0xC0 -> 2
                (lead and 0xF0) == 0xE0 -> 3
                (lead and 0xF8) == 0xF0 -> 4
                else -> 1
            }
            if (needed > 1 && i + needed > bytes.size) end = i
        }
        return String(bytes, 0, end, Charsets.UTF_8)
    }
}
