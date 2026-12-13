package ai.antigem.ui.netcap

import android.app.Activity
import android.app.AppOpsManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.PixelFormat
import android.os.Build
import android.os.Process
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowManager
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.outlined.DeleteSweep
import androidx.compose.material.icons.outlined.OpenInNew
import androidx.compose.material.icons.outlined.SwapVert
import androidx.compose.material.icons.outlined.VisibilityOff
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.pointerInteropFilter
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import ai.antigem.InterceptorActivity
import ai.antigem.MainActivity
import ai.antigem.data.netcap.NetRow
import ai.antigem.data.netcap.NetStore
import ai.antigem.data.netcap.NetcapFeature
import ai.antigem.data.netcap.NetcapManager
import ai.antigem.data.netcap.NetcapVpnService
import ai.antigem.data.voice.VoiceCallLauncher
import ai.antigem.i18n.L
import ai.antigem.theme.AppColors
import ai.antigem.theme.GeminiTheme
import ai.antigem.ui.components.AppToastHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/** Which window shows the Network page: the main app's page, or the separate "Interceptor" window. */
enum class NetHostKind { MAIN, INTERCEPTOR }

/** The Interceptor window: shrinks itself into Android's picture-in-picture window. */
interface NetPipHost {
    /** False when the phone or the user doesn't allow picture-in-picture for AntiGem. */
    fun enterPip(): Boolean
}

/**
 * The small capture window when you leave the app, while a capture runs:
 * - with "Display over other apps": a bubble over the other apps with the request count (and paused breakpoints);
 *   tapped, a panel (move it by its top, resize it by its corner): pause, stop, clear, the latest requests, the paused
 *   ones (continue / drop), and a way back to the app.
 * - without it: Android's picture-in-picture window of the Interceptor window ([InterceptorActivity]).
 * "Floating window when I leave" (the page's ⋮ menu, Settings) only says whether to show one; on by default.
 */
object NetFloating : LifecycleOwner, SavedStateRegistryOwner {
    private const val TAG = "NetFloating"
    private const val PREFS = "netcap_prefs"
    private const val KEY_ON = "floating_bubble"

    private val lifecycleRegistry = LifecycleRegistry(this)
    private val savedStateController = SavedStateRegistryController.create(this)
    override val lifecycle: Lifecycle get() = lifecycleRegistry
    override val savedStateRegistry: SavedStateRegistry get() = savedStateController.savedStateRegistry

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var app: Context? = null
    private var watchJob: Job? = null
    private var wm: WindowManager? = null
    private var view: ComposeView? = null
    private var params: WindowManager.LayoutParams? = null
    private var watching = false

    private val _expanded = MutableStateFlow(false)
    private val enabled = MutableStateFlow(true)
    private val enabledCompose = mutableStateOf(true)
    /** The page's small-window button: show it this time even when "Floating window when I leave" is off. */
    private val forced = MutableStateFlow(false)
    private var hiddenByUser = false
    private var leftApp = false
    private var lastVisible: Boolean? = null
    private var lastCapturing: Boolean? = null
    private var circleSize = IntSize.Zero
    private var dockRight = true
    private var lastY: Int? = null

    /** The Interceptor window is on screen (or in picture-in-picture): no bubble then. */
    private val interceptorVisible = MutableStateFlow(false)

    @Volatile var lastHost: NetHostKind = NetHostKind.MAIN
        private set

    /** A place to open in the Network page of [host] (from the bubble or the notification); that page takes it. */
    internal data class Pending(val host: NetHostKind, val dest: NetDest)

    private val _pending = MutableStateFlow<Pending?>(null)
    internal val pending: StateFlow<Pending?> = _pending.asStateFlow()

    internal fun consumePending() { _pending.value = null }

    private val _pageWanted = MutableStateFlow(false)
    /** The bubble or the notification opened the main app: MainActivity shows the Network page, then calls [pageShown]. */
    val pageWanted: StateFlow<Boolean> = _pageWanted.asStateFlow()

    fun pageShown() { _pageWanted.value = false }

    /** A Network page came to the front in [host]: the bubble and the notification go back there. */
    fun hostShown(host: NetHostKind) { lastHost = host }

    fun setInterceptorVisible(visible: Boolean) { interceptorVisible.value = visible }

    /** The main app or the Interceptor window is on screen. */
    fun anyWindowVisible(): Boolean = VoiceCallLauncher.appVisible.value || interceptorVisible.value

    /** Opens the Network page (at [dest]) in the window used last, the next time it is on screen. */
    internal fun requestPage(dest: NetDest = NetDest.Home) {
        _pending.value = Pending(lastHost, dest)
        if (lastHost == NetHostKind.MAIN) _pageWanted.value = true
    }

    const val EXTRA_OPEN = "ai.antigem.netcap.OPEN_PAGE"
    /** With [EXTRA_OPEN]: open this paused item (the breakpoint notification's Open). */
    const val EXTRA_PAUSED = "ai.antigem.netcap.PAUSED_ID"

    /**
     * For MainActivity and the Interceptor window: true when [intent] is a notification's tap (the Network page should
     * show, at the paused item when it names one).
     */
    fun handleIntent(intent: Intent?, host: NetHostKind = NetHostKind.MAIN): Boolean {
        if (intent?.getBooleanExtra(EXTRA_OPEN, false) != true) return false
        val paused = intent.getStringExtra(EXTRA_PAUSED)
        intent.removeExtra(EXTRA_OPEN) // once: not again when the activity is recreated
        intent.removeExtra(EXTRA_PAUSED)
        val a = app
        if (a != null && !NetcapFeature.isActive(a)) return false
        _pending.value = Pending(host, if (paused.isNullOrEmpty()) NetDest.Home else NetDest.PausedEdit(paused))
        return true
    }

    /** A notification's tap: the window that showed the Network page last ([pausedId]: at that paused item). */
    fun openIntent(context: Context, pausedId: String? = null): Intent {
        val i = if (lastHost == NetHostKind.INTERCEPTOR) {
            Intent(context, InterceptorActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        } else {
            Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        i.putExtra(EXTRA_OPEN, true)
        if (pausedId != null) i.putExtra(EXTRA_PAUSED, pausedId)
        return i
    }

    /** Starts following the capture (once per process). Main thread. */
    fun attach(context: Context) {
        if (watchJob != null) return
        val a = context.applicationContext
        app = a
        wm = a.getSystemService(WindowManager::class.java)
        val on = a.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ON, true)
        enabled.value = on
        enabledCompose.value = on
        NetcapFeature.init(a)
        savedStateController.performRestore(null)
        lifecycleRegistry.currentState = Lifecycle.State.CREATED
        watchJob = scope.launch {
            combine(
                combine(NetcapManager.state, NetcapFeature.active, enabled, forced) { m, active, en, force ->
                    // the VPN service's own state (the engine's can lag behind)
                    (active && m.capturing) to (en || force)
                },
                VoiceCallLauncher.appVisible, interceptorVisible
            ) { (capturing, wanted), mainVisible, icVisible -> Triple(capturing, wanted, mainVisible || icVisible) }
                .collect { (capturing, wanted, visible) ->
                    if (capturing != lastCapturing) { lastCapturing = capturing; ai.antigem.data.netcap.NetcapTileService.refresh(a) }
                    if (!capturing) { hiddenByUser = false; forced.value = false }
                    // the button's "show it this time" lasts until the user is back in the app
                    if (!visible) leftApp = true
                    else if (leftApp) { leftApp = false; forced.value = false }
                    if (capturing && wanted && !visible && !hiddenByUser) show() else hide()
                    // a breakpoint's notification: only while no AntiGem window shows the page (on a change of that only,
                    // not on every count update)
                    if (visible != lastVisible) {
                        lastVisible = visible
                        if (visible) ai.antigem.data.netcap.NetcapPausedNotice.cancel(a) else ai.antigem.data.netcap.NetcapPausedNotice.update(a)
                    }
                }
        }
    }

    /** In the page: makes sure the bubble follows captures. */
    @Composable
    internal fun Attach() {
        val context = LocalContext.current
        LaunchedEffect(Unit) { attach(context) }
    }

    @Composable
    internal fun enabledState(): Boolean = enabledCompose.value

    fun isEnabled(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ON, true)

    /** "Floating window when I leave": only whether to show one (the kind depends on the permission). */
    fun setEnabled(context: Context, on: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean(KEY_ON, on).apply()
        enabled.value = on
        enabledCompose.value = on
    }

    internal fun toggleEnabled() {
        val a = app ?: return
        setEnabled(a, !enabled.value)
    }

    fun canOverlay(context: Context): Boolean = Settings.canDrawOverlays(context)

    /** Android's own small window: the phone has it and the user hasn't turned it off for AntiGem. */
    fun pipAllowed(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < 26) return false
        if (!context.packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)) return false
        val ops = context.getSystemService(AppOpsManager::class.java) ?: return true
        val mode = runCatching {
            if (Build.VERSION.SDK_INT >= 29) ops.unsafeCheckOpNoThrow("android:picture_in_picture", Process.myUid(), context.packageName)
            else @Suppress("DEPRECATION") ops.checkOpNoThrow("android:picture_in_picture", Process.myUid(), context.packageName)
        }.getOrDefault(AppOpsManager.MODE_ALLOWED)
        return mode == AppOpsManager.MODE_ALLOWED
    }

    /** The phone's "Display over other apps" page for AntiGem. */
    fun openOverlaySettings(context: Context) {
        runCatching {
            context.startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, android.net.Uri.parse("package:${context.packageName}"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }.onFailure {
            runCatching { context.startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
        }
    }

    /**
     * Leaves the Network page for a small window: Back while capturing ([explicit] false: only when "Floating window
     * when I leave" is on) or the page's small-window button ([explicit] true). The bubble when allowed over other apps,
     * else the Interceptor window in picture-in-picture, else just into the background.
     */
    fun minimize(activity: Activity, host: NetHostKind, explicit: Boolean) {
        val a = activity.applicationContext
        attach(a)
        val wanted = explicit || enabled.value
        if (wanted && canOverlay(a)) {
            hiddenByUser = false
            if (explicit) forced.value = true
            activity.moveTaskToBack(true)
            return
        }
        if (wanted && pipAllowed(a)) {
            if (host == NetHostKind.INTERCEPTOR && activity is NetPipHost) {
                if (activity.enterPip()) return
            } else {
                val ok = runCatching {
                    activity.startActivity(Intent(activity, InterceptorActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        .putExtra(InterceptorActivity.EXTRA_PIP, true))
                }.isSuccess
                if (ok) {
                    activity.moveTaskToBack(true)
                    return
                }
            }
        }
        activity.moveTaskToBack(true)
        if (wanted) AppToastHelper.showToast(L.netcap.ui.floatingNotAllowed)
    }

    private fun prefs() = app?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun setExpanded(open: Boolean) {
        if (_expanded.value == open) return
        _expanded.value = open
        val v = view ?: return
        val p = params ?: return
        layout(p)
        runCatching { wm?.updateViewLayout(v, p) }
    }

    private fun layout(p: WindowManager.LayoutParams) {
        val screen = (app ?: return).resources.displayMetrics
        val dp = screen.density
        p.gravity = Gravity.TOP or Gravity.START
        p.flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
        if (_expanded.value) {
            // the panel's own size and place (moved / resized by the user), kept on the screen
            val pr = prefs()
            val defW = (screen.widthPixels - (24 * dp).toInt()).coerceAtMost((360 * dp).toInt())
            val defH = (screen.heightPixels * 0.5f).toInt().coerceAtLeast((340 * dp).toInt())
            p.width = (pr?.getInt("panel_w", defW) ?: defW).coerceIn(minPanelW(), screen.widthPixels)
            p.height = (pr?.getInt("panel_h", defH) ?: defH).coerceIn(minPanelH(), screen.heightPixels)
            val defX = if (dockRight) screen.widthPixels - p.width - (12 * dp).toInt() else (12 * dp).toInt()
            val defY = lastY ?: (screen.heightPixels / 4)
            p.x = (pr?.getInt("panel_x", defX) ?: defX).coerceIn(0, maxOf(0, screen.widthPixels - p.width))
            p.y = (pr?.getInt("panel_y", defY) ?: defY).coerceIn(0, maxOf(0, screen.heightPixels - p.height))
        } else {
            p.width = WindowManager.LayoutParams.WRAP_CONTENT
            p.height = WindowManager.LayoutParams.WRAP_CONTENT
            p.x = if (dockRight) maxOf(0, screen.widthPixels - circleSize.width) else 0
            p.y = (lastY ?: (screen.heightPixels / 3)).coerceIn(0, maxOf(0, screen.heightPixels - circleSize.height))
        }
    }

    private fun minPanelW() = ((app?.resources?.displayMetrics?.density ?: 3f) * 240).toInt()
    private fun minPanelH() = ((app?.resources?.displayMetrics?.density ?: 3f) * 220).toInt()

    private fun show() {
        val a = app ?: return
        val w = wm ?: return
        if (view != null || !Settings.canDrawOverlays(a)) return
        val p = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
            if (Build.VERSION.SDK_INT >= 26) WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            else @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT
        )
        _expanded.value = false
        layout(p)
        val v = ComposeView(a).apply {
            setViewTreeLifecycleOwner(this@NetFloating)
            setViewTreeSavedStateRegistryOwner(this@NetFloating)
            setContent {
                GeminiTheme {
                    val open by _expanded.collectAsState()
                    if (open) Panel() else Circle()
                }
            }
        }
        lifecycleRegistry.currentState = Lifecycle.State.RESUMED
        if (runCatching { w.addView(v, p) }.isFailure) {
            Log.w(TAG, "could not show the capture bubble")
            lifecycleRegistry.currentState = Lifecycle.State.CREATED
            return
        }
        view = v
        params = p
        if (!watching) { watching = true; NetStore.watch() }
    }

    private fun hide() {
        val v = view ?: return
        view = null
        params = null
        runCatching { wm?.removeView(v) }
        lifecycleRegistry.currentState = Lifecycle.State.CREATED
        if (watching) { watching = false; NetStore.unwatch() }
    }

    private fun moveBy(dx: Float, dy: Float) {
        if (_expanded.value) return
        val v = view ?: return
        val p = params ?: return
        val screen = (app ?: return).resources.displayMetrics
        p.x = (p.x + dx.toInt()).coerceIn(0, maxOf(0, screen.widthPixels - circleSize.width))
        p.y = (p.y + dy.toInt()).coerceIn(0, maxOf(0, screen.heightPixels - circleSize.height))
        lastY = p.y
        runCatching { wm?.updateViewLayout(v, p) }
    }

    /** The panel dragged by its top ([resize] false) or its corner ([resize] true), in screen pixels. */
    private fun panelBy(dx: Float, dy: Float, resize: Boolean) {
        if (!_expanded.value) return
        val v = view ?: return
        val p = params ?: return
        val screen = (app ?: return).resources.displayMetrics
        if (resize) {
            p.width = (p.width + dx.toInt()).coerceIn(minPanelW(), screen.widthPixels - p.x)
            p.height = (p.height + dy.toInt()).coerceIn(minPanelH(), screen.heightPixels - p.y)
        } else {
            p.x = (p.x + dx.toInt()).coerceIn(0, maxOf(0, screen.widthPixels - p.width))
            p.y = (p.y + dy.toInt()).coerceIn(0, maxOf(0, screen.heightPixels - p.height))
        }
        runCatching { wm?.updateViewLayout(v, p) }
    }

    private fun savePanel() {
        val p = params ?: return
        prefs()?.edit()?.putInt("panel_x", p.x)?.putInt("panel_y", p.y)?.putInt("panel_w", p.width)?.putInt("panel_h", p.height)?.apply()
    }

    private fun dock() {
        val v = view ?: return
        val p = params ?: return
        val screen = (app ?: return).resources.displayMetrics
        dockRight = p.x + circleSize.width / 2 > screen.widthPixels / 2
        lastY = p.y
        layout(p)
        runCatching { wm?.updateViewLayout(v, p) }
    }

    /** Back to the app, at [dest] in the Network page (of the window used last). */
    private fun openApp(dest: NetDest) {
        val a = app ?: return
        setExpanded(false)
        requestPage(dest)
        runCatching {
            val i = if (lastHost == NetHostKind.INTERCEPTOR) Intent(a, InterceptorActivity::class.java)
            else Intent(a, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
            a.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }

    @Composable
    private fun Circle() {
        val st by NetStore.state.collectAsState()
        val paused by NetStore.paused.collectAsState()
        val count = st.sessionFlows // the live count (the bubble keeps the stream open)
        val ring = when {
            paused.isNotEmpty() -> AppColors.danger
            st.capture.paused -> AppColors.warning
            else -> AppColors.success
        }
        Box(
            Modifier.padding(6.dp)
                .onSizeChanged { circleSize = IntSize(it.width + 0, it.height + 0); layoutLater() }
                .pointerInput(Unit) {
                    detectDragGestures(onDragEnd = { dock() }) { change, drag -> change.consume(); moveBy(drag.x, drag.y) }
                }
                .pointerInput(Unit) {
                    detectTapGestures(onTap = { setExpanded(true) }, onLongPress = { hiddenByUser = true; hide() })
                }
        ) {
            Box(
                Modifier.size(52.dp).shadow(6.dp, CircleShape).clip(CircleShape).background(AppColors.card).border(2.5.dp, ring, CircleShape),
                contentAlignment = Alignment.Center
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(Icons.Outlined.SwapVert, null, tint = ring, modifier = Modifier.size(18.dp))
                    Text(if (count > 9999) "${count / 1000}k" else "$count", color = AppColors.onBackground, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                }
            }
            if (paused.isNotEmpty()) {
                Box(
                    Modifier.align(Alignment.TopEnd).size(18.dp).clip(CircleShape).background(AppColors.danger),
                    contentAlignment = Alignment.Center
                ) { Text("${paused.size}", color = Color.White, fontSize = 10.sp, fontWeight = FontWeight.Bold) }
            }
        }
    }

    private fun layoutLater() {
        scope.launch {
            val v = view ?: return@launch
            val p = params ?: return@launch
            if (_expanded.value) return@launch
            layout(p)
            runCatching { wm?.updateViewLayout(v, p) }
        }
    }

    /** Drags in screen pixels (the window moves under the finger, so the view's own coordinates can't be used). */
    @OptIn(ExperimentalComposeUiApi::class)
    private fun Modifier.windowDrag(resize: Boolean): Modifier = this.then(Modifier.pointerInteropFilter(onTouchEvent = object : (MotionEvent) -> Boolean {
        var lx = 0f
        var ly = 0f
        override fun invoke(ev: MotionEvent): Boolean {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> { lx = ev.rawX; ly = ev.rawY }
                MotionEvent.ACTION_MOVE -> { panelBy(ev.rawX - lx, ev.rawY - ly, resize); lx = ev.rawX; ly = ev.rawY }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> savePanel()
            }
            return true
        }
    }))

    @Composable
    private fun Panel() {
        val context = LocalContext.current
        val st by NetStore.state.collectAsState()
        val rows by NetStore.rows.collectAsState()
        val paused by NetStore.paused.collectAsState()
        val count = st.sessionFlows // the live count (the bubble keeps the stream open)
        val statusColor = if (st.capture.paused) AppColors.warning else AppColors.success
        Box(Modifier.fillMaxSize().padding(4.dp)) {
            Column(
                Modifier.fillMaxSize().shadow(12.dp, RoundedCornerShape(20.dp)).clip(RoundedCornerShape(20.dp))
                    .background(AppColors.surface).border(1.dp, AppColors.border, RoundedCornerShape(20.dp))
            ) {
                // the top: drag it to move the panel
                Row(Modifier.fillMaxWidth().padding(end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(
                        Modifier.weight(1f).windowDrag(resize = false).padding(start = 14.dp, top = 6.dp, bottom = 6.dp)
                            .semantics { contentDescription = L.netcap.ui.dragToMove }
                    ) {
                        Box(Modifier.align(Alignment.CenterHorizontally).padding(bottom = 6.dp).size(width = 36.dp, height = 4.dp)
                            .clip(RoundedCornerShape(2.dp)).background(AppColors.textSecondary.copy(alpha = 0.35f)))
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.size(10.dp).clip(CircleShape).background(statusColor))
                            Spacer(Modifier.width(8.dp))
                            Text(
                                if (st.capture.paused) L.netcap.ui.paused else L.netcap.screen.capturing,
                                color = AppColors.onBackground, fontWeight = FontWeight.SemiBold, fontSize = 15.sp
                            )
                        }
                        Text(
                            L.netcap.ui.requestsCount(count) + when (st.capture.apps.size) {
                                0 -> ""
                                1 -> " · " + L.netcap.ui.oneApp
                                else -> " · " + L.netcap.ui.appsCount(st.capture.apps.size)
                            },
                            color = AppColors.textSecondary, fontSize = 12.sp, maxLines = 1
                        )
                    }
                    // minimize: back to the dot (not closing anything)
                    IconButton(onClick = { setExpanded(false) }) {
                        Icon(Icons.Filled.Remove, L.netcap.ui.minimize, tint = AppColors.onBackground)
                    }
                }
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 10.dp, vertical = 2.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    PanelAction(
                        if (st.capture.paused) Icons.Filled.PlayArrow else Icons.Filled.Pause,
                        if (st.capture.paused) L.netcap.ui.resume else L.common.pause, AppColors.primary
                    ) { scope.launch { netTry { NetStore.pauseCapture(!st.capture.paused) } } }
                    PanelAction(Icons.Filled.Stop, L.common.stop, AppColors.danger) { NetcapVpnService.stop() }
                    PanelAction(Icons.Outlined.DeleteSweep, L.common.clear, AppColors.textSecondary) {
                        scope.launch {
                            netTry { NetStore.clearAll() }?.let { android.widget.Toast.makeText(context, L.netcap.ui.cleared, android.widget.Toast.LENGTH_SHORT).show() }
                        }
                    }
                    PanelAction(Icons.Outlined.OpenInNew, L.netcap.ui.openApp, AppColors.primary) { openApp(NetDest.Home) }
                    PanelAction(Icons.Outlined.VisibilityOff, L.netcap.ui.hideShort, AppColors.textSecondary) { hiddenByUser = true; hide() }
                }
                Spacer(Modifier.height(4.dp))
                HorizontalDivider(color = AppColors.border)
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    if (rows.isEmpty() && paused.isEmpty()) {
                        Text(
                            L.netcap.ui.waitingForRequests, color = AppColors.textSecondary, fontSize = 13.sp,
                            modifier = Modifier.align(Alignment.Center).padding(16.dp)
                        )
                    }
                    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 22.dp)) {
                        items(paused, key = { "p" + it.id }) { p ->
                            Column(
                                Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp).clip(RoundedCornerShape(12.dp))
                                    .background(AppColors.warningContainer.copy(alpha = 0.55f)).clickable { openApp(NetDest.PausedEdit(p.id)) }
                                    .padding(horizontal = 10.dp, vertical = 6.dp)
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Tag(if (p.isResponse) L.netcap.ui.phaseResponse else L.netcap.ui.phaseRequest, AppColors.warning, filled = true)
                                    Spacer(Modifier.width(6.dp))
                                    Text(p.url, color = AppColors.onBackground, fontFamily = Mono, fontSize = 11.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                                    Text(L.netcap.ui.secondsLeft(rememberSecondsLeft(p)), color = AppColors.textSecondary, fontSize = 11.sp)
                                }
                                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                    TextButton(onClick = { scope.launch { netTry { resolvePaused(p.id, "drop") } } }) { Text(L.netcap.ui.drop, color = AppColors.danger, fontSize = 13.sp) }
                                    TextButton(onClick = { openApp(NetDest.PausedEdit(p.id)) }) { Text(L.common.edit, fontSize = 13.sp) }
                                    TextButton(onClick = { scope.launch { netTry { resolvePaused(p.id, "continue") } } }) { Text(L.netcap.ui.continueButton, fontSize = 13.sp) }
                                }
                            }
                        }
                        items(rows.take(80), key = { it.id }) { r -> PanelRow(r) { openApp(NetDest.Detail(r.id)) } }
                    }
                }
            }
            // the corner: drag it to resize the panel
            Box(
                Modifier.align(Alignment.BottomEnd).size(30.dp).windowDrag(resize = true)
                    .semantics { contentDescription = L.netcap.ui.dragToResize },
                contentAlignment = Alignment.Center
            ) {
                val c = AppColors.textSecondary.copy(alpha = 0.6f)
                Canvas(Modifier.size(14.dp)) {
                    val w = size.width
                    for (i in 1..3) {
                        val o = w * i / 3f
                        drawLine(c, Offset(w, w - o), Offset(w - o, w), strokeWidth = 1.6.dp.toPx(), cap = StrokeCap.Round)
                    }
                }
            }
        }
    }

    @Composable
    private fun PanelAction(icon: ImageVector, label: String, tint: Color, onClick: () -> Unit) {
        Row(
            Modifier.clip(RoundedCornerShape(50)).background(tint.copy(alpha = 0.12f)).clickable(onClick = onClick)
                .padding(start = 9.dp, end = 11.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(icon, null, tint = if (tint == AppColors.textSecondary) AppColors.onBackground else tint, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(4.dp))
            Text(label, color = AppColors.onBackground, fontSize = 12.5.sp, maxLines = 1)
        }
    }

    @Composable
    private fun PanelRow(r: NetRow, onClick: () -> Unit) {
        Row(
            Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            AppIcon(r.app, 22.dp)
            Spacer(Modifier.width(8.dp))
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Tag(if (r.kind == "http") r.method.ifEmpty { "?" } else r.kind.uppercase(), methodColor(r.method, r.kind))
                    Spacer(Modifier.width(4.dp))
                    val live = r.liveness()
                    if (r.status > 0) Tag("${r.status}", statusColor(r.status, r.error))
                    else if (live == Liveness.WAITING) CircularProgressIndicator(Modifier.size(10.dp), strokeWidth = 1.5.dp)
                    else if (live == Liveness.OPEN) OpenTag()
                    else if (r.error.isNotEmpty()) Tag("✗", AppColors.danger)
                    Spacer(Modifier.weight(1f))
                    Text(fmtTime(r.start), color = AppColors.textSecondary, fontSize = 10.5.sp)
                }
                Text(
                    buildAnnotatedString {
                        withStyle(SpanStyle(color = AppColors.onBackground, fontWeight = FontWeight.SemiBold)) { append(r.host) }
                        withStyle(SpanStyle(color = AppColors.textSecondary)) { append(r.pathAndQuery) }
                    },
                    fontFamily = Mono, fontSize = 11.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}
