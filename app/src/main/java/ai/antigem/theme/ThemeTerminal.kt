package ai.antigem.theme

import ai.antigem.data.local.LocalEnvironmentManager
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Typeface
import android.net.Uri
import android.provider.OpenableColumns
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toArgb
import com.termux.terminal.TerminalColorScheme
import com.termux.terminal.TerminalColors
import com.termux.terminal.TextStyle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Properties
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The terminal's colors and font.
 *
 * With [useAppTheme] (Settings → Terminal → Use app theme) the theme's terminal colors (terminal_bg, terminal_fg,
 * terminal_cursor, ansi_0…ansi_15) go into the terminal emulator; off (the default) it uses `~/.termux/colors.properties`
 * when present, or Termux's own black look otherwise. The custom font at `~/.termux/font.ttf` is loaded off the main
 * thread (with file-stamp caching so unchanged files cost no I/O) and exposed via [typeface].
 *
 * Running sessions are reset on color updates and [version] increments so terminal views repaint at once.
 * Terminal screens draw around the text with [bg], [isLight] and [on] (not AppColors' terminal colors, which other
 * dark boxes in the app keep using), so the whole terminal follows the switch and `colors.properties`.
 */
object ThemeTerminal {
    private const val KEY = "terminal_use_app_theme"
    private const val KEY_FONT_NAME = "terminal_custom_font_name"
    private const val KEY_FONT_STAMP = "terminal_custom_font_stamp"
    private const val MAX_FONT_BYTES = 50L * 1024 * 1024
    private const val MAX_COLORS_BYTES = 256L * 1024
    private const val TERMUX_FONT_PATH_LABEL = "~/.termux/font.ttf"

    private data class FileStamp(val mtime: Long, val size: Long) {
        fun key(): String = "$mtime:$size"
    }

    data class ReloadResult(val fontInvalid: Boolean = false)

    @Volatile private var applied: ThemeColors? = null
    @Volatile private var appliedWithTheme = false
    @Volatile private var appliedColorsGen = -1
    @Volatile private var hasAppliedOnce = false
    private var sp: SharedPreferences? = null
    private var appContext: Context? = null

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val ioMutex = Mutex()
    private val refreshInFlight = AtomicBoolean(false)

    // Guarded by ioMutex on Dispatchers.IO
    private var loadedFontStamp: FileStamp? = null
    private var loadedColorsStamp: FileStamp? = null

    // Guarded by Main thread
    private var customColorProps: Properties? = null
    private var customColorsGen: Int = 0
    private var customBg by mutableStateOf<Color?>(null)
    private var customFg by mutableStateOf<Color?>(null)
    private var customIsLight by mutableStateOf(false)

    var version by mutableIntStateOf(0)
        private set

    /** The terminal uses the app theme's colors; off: `~/.termux/colors.properties` or Termux's own black look. */
    var useAppTheme by mutableStateOf(false)
        private set

    /** The active terminal typeface (`~/.termux/font.ttf` when present and valid, else [Typeface.MONOSPACE]). */
    var typeface by mutableStateOf<Typeface>(Typeface.MONOSPACE)
        private set

    /** Whether a valid custom font is currently loaded from `~/.termux/font.ttf`. */
    var hasCustomFont by mutableStateOf(false)
        private set

    /** Human-readable name for the active custom font (imported filename or `~/.termux/font.ttf`). */
    var customFontLabel by mutableStateOf<String?>(null)
        private set

    /** Reads the saved choice before the first screen draws; loads `~/.termux/font.ttf` and `colors.properties` off-thread. */
    fun init(context: Context) {
        if (sp != null) return
        val app = context.applicationContext
        val p = app.getSharedPreferences("anti_gem_sync_prefs", Context.MODE_PRIVATE)
        sp = p
        appContext = app
        useAppTheme = p.getBoolean(KEY, false)
        refreshIfChangedAsync(app)
    }

    fun changeUseAppTheme(on: Boolean) {
        if (useAppTheme == on) return
        useAppTheme = on
        sp?.edit()?.putBoolean(KEY, on)?.apply()
        applyCurrentColors(force = true)
    }

    /** The terminal's background. */
    val bg: Color get() = if (useAppTheme) AppColors.terminalBg else customBg ?: Color.Black

    /** Whether the terminal is light: what is drawn on [bg] must be dark. */
    val isLight: Boolean get() = if (useAppTheme) AppColors.terminalIsLight else customIsLight

    /** Text or an icon drawn on [bg]: [onDark] on a dark terminal (see AppColors.onTerminal for a light one). */
    fun on(onDark: Color, lightAlpha: Float = 1f): Color =
        if (useAppTheme) AppColors.onTerminal(onDark, lightAlpha)
        else if (customIsLight) (customFg ?: Color.Black).copy(alpha = onDark.alpha * lightAlpha)
        else onDark

    private fun hex(c: Color) = "#%06X".format(c.toArgb() and 0xFFFFFF)

    private fun termuxDir(context: Context): File = File(LocalEnvironmentManager.getHomeDir(context), ".termux")
    private fun fontFile(context: Context): File = File(termuxDir(context), "font.ttf")
    private fun colorsFile(context: Context): File = File(termuxDir(context), "colors.properties")

    private fun fileStamp(f: File): FileStamp? =
        if (f.isFile) FileStamp(f.lastModified(), f.length()) else null

    /**
     * Checks `~/.termux/font.ttf` and `~/.termux/colors.properties` on `Dispatchers.IO` and reloads only if their
     * modification time or size changed. Cost when unchanged: two `stat` calls off the main thread, zero state writes.
     */
    fun refreshIfChangedAsync(context: Context) {
        val ctx = appContext ?: context.applicationContext.also { init(it) }
        if (refreshInFlight.compareAndSet(false, true)) {
            scope.launch {
                try {
                    loadFromDisk(ctx, force = false)
                } finally {
                    refreshInFlight.set(false)
                }
            }
        }
    }

    /** Explicitly reloads `~/.termux/font.ttf` and `~/.termux/colors.properties` (called by `termux-reload-settings`). */
    suspend fun reloadStyle(context: Context): ReloadResult {
        val ctx = appContext ?: context.applicationContext.also { init(it) }
        return loadFromDisk(ctx, force = true)
    }

    /**
     * Imports a user-picked `.ttf`/`.otf` document into `~/.termux/font.ttf` atomically after validating it, then
     * activates it immediately. Returns false without modifying `~/.termux/font.ttf` if the file is not a valid font.
     */
    suspend fun importFont(context: Context, uri: Uri): Boolean {
        val ctx = appContext ?: context.applicationContext.also { init(it) }
        return ioMutex.withLock {
            val imported = withContext(Dispatchers.IO) {
                val target = fontFile(ctx)
                val parent = target.parentFile ?: return@withContext null
                parent.mkdirs()
                val tmp = File(parent, "font.ttf.tmp")
                try {
                    val copied = ctx.contentResolver.openInputStream(uri)?.use { input ->
                        var total = 0L
                        val buf = ByteArray(64 * 1024)
                        tmp.outputStream().use { out ->
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                total += n
                                if (total > MAX_FONT_BYTES) return@use false
                                out.write(buf, 0, n)
                            }
                        }
                        total >= 12L
                    } ?: false
                    if (!copied || !hasValidFontHeader(tmp)) return@withContext null
                    val verified = decodeTypeface(tmp) ?: return@withContext null
                    val renamed = tmp.renameTo(target) || run { target.delete(); tmp.renameTo(target) }
                    if (!renamed) return@withContext null
                    val finalTf = decodeTypeface(target) ?: verified
                    val stamp = fileStamp(target)
                    val displayName = queryDisplayName(ctx, uri)?.takeIf { it.isNotBlank() } ?: TERMUX_FONT_PATH_LABEL
                    loadedFontStamp = stamp
                    if (stamp != null) {
                        sp?.edit()
                            ?.putString(KEY_FONT_NAME, displayName)
                            ?.putString(KEY_FONT_STAMP, stamp.key())
                            ?.apply()
                    }
                    finalTf to displayName
                } catch (_: Throwable) {
                    null
                } finally {
                    if (tmp.exists()) runCatching { tmp.delete() }
                }
            } ?: return@withLock false

            withContext(Dispatchers.Main.immediate) {
                typeface = imported.first
                hasCustomFont = true
                customFontLabel = imported.second
            }
            true
        }
    }

    /** Deletes `~/.termux/font.ttf` and immediately restores [Typeface.MONOSPACE]. */
    suspend fun resetFont(context: Context) {
        val ctx = appContext ?: context.applicationContext.also { init(it) }
        ioMutex.withLock {
            withContext(Dispatchers.IO) {
                runCatching { fontFile(ctx).delete() }
                loadedFontStamp = null
                sp?.edit()?.remove(KEY_FONT_NAME)?.remove(KEY_FONT_STAMP)?.apply()
            }
            withContext(Dispatchers.Main.immediate) {
                typeface = Typeface.MONOSPACE
                hasCustomFont = false
                customFontLabel = null
            }
        }
    }

    private data class FontUpdate(
        val typeface: Typeface,
        val hasCustom: Boolean,
        val label: String?,
        val invalid: Boolean
    )

    private data class DiskReload(
        val fontUpdate: FontUpdate?,
        val colorsChanged: Boolean,
        val colorProps: Properties?,
        val fontInvalid: Boolean
    )

    private suspend fun loadFromDisk(context: Context, force: Boolean): ReloadResult = ioMutex.withLock {
        val disk = withContext(Dispatchers.IO) {
            var fontUpdate: FontUpdate? = null
            var fontInvalid = false
            val fFile = fontFile(context)
            val fStamp = fileStamp(fFile)
            if (force || fStamp != loadedFontStamp) {
                loadedFontStamp = fStamp
                fontUpdate = if (fStamp == null) {
                    FontUpdate(Typeface.MONOSPACE, hasCustom = false, label = null, invalid = false)
                } else {
                    val tf = if (fStamp.size in 12L..MAX_FONT_BYTES && hasValidFontHeader(fFile)) {
                        decodeTypeface(fFile)
                    } else null
                    if (tf != null) {
                        val savedStamp = sp?.getString(KEY_FONT_STAMP, null)
                        val label = if (savedStamp == fStamp.key()) {
                            sp?.getString(KEY_FONT_NAME, null)?.takeIf { it.isNotBlank() } ?: TERMUX_FONT_PATH_LABEL
                        } else {
                            TERMUX_FONT_PATH_LABEL
                        }
                        FontUpdate(tf, hasCustom = true, label = label, invalid = false)
                    } else {
                        fontInvalid = true
                        FontUpdate(Typeface.MONOSPACE, hasCustom = false, label = null, invalid = true)
                    }
                }
            }

            var colorsChanged = false
            var parsedColors: Properties? = null
            val cFile = colorsFile(context)
            val cStamp = fileStamp(cFile)
            if (force || cStamp != loadedColorsStamp) {
                loadedColorsStamp = cStamp
                colorsChanged = true
                parsedColors = if (cStamp != null && cStamp.size in 1L..MAX_COLORS_BYTES) {
                    parseColorsProperties(cFile)
                } else null
            }

            DiskReload(fontUpdate, colorsChanged, parsedColors, fontInvalid)
        }

        if (disk.fontUpdate != null || disk.colorsChanged) {
            withContext(Dispatchers.Main.immediate) {
                disk.fontUpdate?.let { fu ->
                    typeface = fu.typeface
                    hasCustomFont = fu.hasCustom
                    customFontLabel = fu.label
                }
                if (disk.colorsChanged) {
                    customColorProps = disk.colorProps
                    customColorsGen++
                    if (!useAppTheme) {
                        applyCurrentColors(force = true)
                    }
                }
            }
        }
        ReloadResult(fontInvalid = disk.fontInvalid)
    }

    private fun queryDisplayName(context: Context, uri: Uri): String? = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull()

    /** Checks standard TrueType / OpenType / TTC SFNT magic headers before invoking FreeType. */
    private fun hasValidFontHeader(file: File): Boolean {
        val head = ByteArray(4)
        val n = runCatching { file.inputStream().use { it.read(head) } }.getOrDefault(0)
        if (n < 4) return false
        val b0 = head[0].toInt() and 0xFF
        val b1 = head[1].toInt() and 0xFF
        val b2 = head[2].toInt() and 0xFF
        val b3 = head[3].toInt() and 0xFF
        return (b0 == 0x00 && b1 == 0x01 && b2 == 0x00 && b3 == 0x00) || // TrueType
            (b0 == 'O'.code && b1 == 'T'.code && b2 == 'T'.code && b3 == 'O'.code) || // OpenType CFF
            (b0 == 't'.code && b1 == 'r'.code && b2 == 'u'.code && b3 == 'e'.code) || // Apple TrueType
            (b0 == 't'.code && b1 == 't'.code && b2 == 'c'.code && b3 == 'f'.code) || // TrueType Collection
            (b0 == 't'.code && b1 == 'y'.code && b2 == 'p'.code && b3 == '1'.code)    // SFNT Type1
    }

    private fun decodeTypeface(file: File): Typeface? = try {
        val tf = Typeface.createFromFile(file)
        if (tf != null && tf !== Typeface.DEFAULT) tf else null
    } catch (_: Throwable) {
        null
    }

    /** Parses `~/.termux/colors.properties` safely, keeping every valid color entry even if another line is malformed. */
    private fun parseColorsProperties(file: File): Properties? {
        val raw = Properties()
        runCatching { file.bufferedReader().use { raw.load(it) } }.onFailure { return null }
        val candidates = Properties()
        for ((k, v) in raw) {
            val key = (k as? String)?.trim() ?: continue
            val value = (v as? String)?.trim() ?: continue
            if (value.isEmpty()) continue
            if (key != "foreground" && key != "background" && key != "cursor") {
                if (!key.startsWith("color")) continue
                val idx = key.substring(5).toIntOrNull() ?: continue
                if (idx !in 0..255) continue
            }
            candidates.setProperty(key, value)
        }
        if (candidates.isEmpty) return null
        val probe = TerminalColorScheme()
        // Fast path: valid file validated in a single pass
        if (runCatching { probe.updateWith(candidates) }.isSuccess) return candidates
        // Fallback: keep all individually valid entries so one bad value doesn't discard the scheme
        val valid = Properties()
        val single = Properties()
        for ((k, v) in candidates) {
            val key = k as String
            val value = v as String
            single.clear()
            single.setProperty(key, value)
            if (runCatching { probe.updateWith(single) }.isSuccess) {
                valid.setProperty(key, value)
            }
        }
        return valid.takeIf { it.isNotEmpty() }
    }

    fun apply(c: ThemeColors) {
        val withTheme = useAppTheme
        val colorsGen = customColorsGen
        if (applied === c && appliedWithTheme == withTheme && (withTheme || appliedColorsGen == colorsGen)) return
        applied = c
        // When useAppTheme is off and Termux colors (or defaults) are already applied for this generation,
        // switching the app's UI theme does not affect the terminal — skip redundant reset & redraw.
        if (!withTheme && hasAppliedOnce && !appliedWithTheme && appliedColorsGen == colorsGen) return
        applyCurrentColors(force = true)
    }

    private fun applyCurrentColors(force: Boolean = false) {
        val withTheme = useAppTheme
        val c = applied
        if (withTheme && c == null) return
        val colorsGen = customColorsGen
        if (!force && hasAppliedOnce && appliedWithTheme == withTheme && (withTheme || appliedColorsGen == colorsGen)) return
        hasAppliedOnce = true
        appliedWithTheme = withTheme
        appliedColorsGen = colorsGen
        runCatching {
            val p = Properties()
            if (withTheme && c != null) {
                p["foreground"] = hex(c.terminalFg)
                p["background"] = hex(c.terminalBg)
                p["cursor"] = hex(c.terminalCursor)
                c.ansi.forEachIndexed { i, v -> p["color$i"] = "#%06X".format(v and 0xFFFFFF) }
            } else if (!withTheme) {
                customColorProps?.let { p.putAll(it) }
            }
            TerminalColors.COLOR_SCHEME.updateWith(p)
            if (!withTheme) {
                val scheme = TerminalColors.COLOR_SCHEME.mDefaultColors
                val bgColor = if (p.containsKey("background")) Color(scheme[TextStyle.COLOR_INDEX_BACKGROUND]) else null
                val fgColor = if (p.containsKey("foreground")) Color(scheme[TextStyle.COLOR_INDEX_FOREGROUND]) else null
                customBg = bgColor
                customFg = fgColor
                customIsLight = (bgColor?.luminance() ?: 0f) > 0.5f
            }
            ai.antigem.data.local.LocalTerminalManager.sessions.value.forEach { s ->
                runCatching { s.terminalSession.emulator?.mColors?.reset() }
            }
        }
        version++
    }
}
