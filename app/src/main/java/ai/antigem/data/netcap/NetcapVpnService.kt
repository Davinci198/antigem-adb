package ai.antigem.data.netcap

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import ai.antigem.MainActivity
import ai.antigem.R
import ai.antigem.i18n.L
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The capture VPN: only the chosen apps go through it (addAllowedApplication), so the rest of the phone and AntiGem
 * itself (agents, the engine's own connections) stay outside. The tunnel goes to the engine ([NetcapManager.sendTun]).
 * In root mode ([NetcapRootCapture], "Root (no VPN)") it runs as a plain foreground service without a tunnel: it keeps
 * the app alive and shows the notification, while iptables sends the apps to the engine.
 */
class NetcapVpnService : VpnService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var tunnel: ParcelFileDescriptor? = null
    private var apps: List<String> = emptyList()
    private var statsJob: Job? = null
    private var netCallback: ConnectivityManager.NetworkCallback? = null
    /** This capture is root mode (no tunnel). */
    private var rootMode = false
    /** Root capture rules are in place (they must be removed when the capture ends). */
    private var rootActive = false

    /**
     * The promise of startForegroundService() is kept here, before any intent is looked at.
     *
     * It used to be kept in the ACTION_START branch only: the notification's Stop and Pause buttons arrive as
     * ACTION_STOP / ACTION_PAUSE, and a service started with startForegroundService() that handles one of those first
     * never called startForeground() at all. Android waits a few seconds, then kills the whole app with
     * ForegroundServiceDidNotStartInTimeException, which is what the crash screen showed.
     */
    override fun onCreate() {
        super.onCreate()
        startForeground(NOTIF_ID, notification(apps, 0))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                shutdown()
                return START_NOT_STICKY
            }
            ACTION_PAUSE -> {
                // the notification's Pause / Resume: the engine keeps the tunnel and passes traffic without recording
                scope.launch {
                    runCatching {
                        val paused = runCatching { NetcapApi.get("/v1/status").optJSONObject("capture")?.optBoolean("paused") }.getOrNull()
                            ?: NetStore.state.value.capture.paused
                        NetStore.pauseCapture(!paused)
                    }
                }
                return START_NOT_STICKY
            }
            ACTION_START -> {
                val list = intent.getStringArrayListExtra(EXTRA_APPS).orEmpty()
                val root = intent.getBooleanExtra(EXTRA_ROOT, false)
                rootMode = root
                startForeground(NOTIF_ID, notification(list, 0))
                scope.launch { begin(list, root) }
            }
        }
        return START_NOT_STICKY
    }

    private suspend fun begin(list: List<String>, root: Boolean) {
        NetcapManager.init(applicationContext)
        val result = if (root) runCatching {
            // no tunnel: a VPN capture that still runs ends first; then iptables sends the apps to the engine
            if (tunnel != null) {
                closeTunnel()
                NetcapManager.tunStopped()
            }
            NetcapRootCapture.start(applicationContext, list).getOrThrow()
            rootActive = true
            apps = list
            NetcapManager.rootStarted(list)
        } else runCatching {
            if (rootActive) { // a root capture that still runs ends first
                rootActive = false
                NetcapRootCapture.stop(applicationContext)
                NetcapManager.rootStopped()
            }
            closeTunnel()
            val b = Builder()
                .setSession(L.netcap.service.channel)
                .setMtu(MTU)
                .addAddress("10.111.222.1", 24)
                .addRoute("0.0.0.0", 0)
                .addDnsServer("10.111.222.53")
            // IPv6 too, so apps can't get around the capture over it (an unreachable IPv6 server gets a reset and the
            // app falls back to IPv4)
            runCatching {
                b.addAddress("fd00:a9e:c0de::1", 64)
                b.addRoute("::", 0)
                b.addDnsServer("fd00:a9e:c0de::53")
            }
            list.forEach { b.addAllowedApplication(it) }
            if (Build.VERSION.SDK_INT >= 29) b.setMetered(false)
            b.setBlocking(false)
            b.setConfigureIntent(PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), pendingFlags()))
            val pfd = b.establish() ?: throw IllegalStateException(L.netcap.service.vpnDenied)
            tunnel = pfd
            apps = list
            NetcapManager.sendTun(pfd.fileDescriptor, list, MTU)
            waitForVpnNetwork(5_000)
        }
        pendingStart?.complete(result)
        pendingStart = null
        if (result.isFailure) {
            Log.w(TAG, "capture did not start", result.exceptionOrNull())
            shutdown()
            return
        }
        watchNetwork()
        // the capture bubble over other apps (Network page → ⋮ → Floating bubble)
        ai.antigem.ui.netcap.NetFloating.attach(applicationContext)
        statsJob?.cancel()
        statsJob = scope.launch {
            // the live count while the page or the bubble keeps the stream open, else the engine's stats (also a count)
            combine(NetcapManager.state, NetStore.state, NetStore.connected) { m, s, live -> (if (live) s.sessionFlows else m.flows) to s.capture.paused }
                .distinctUntilChanged()
                .collectLatest { (flows, paused) ->
                    getSystemService(NotificationManager::class.java)?.notify(NOTIF_ID, notification(apps, flows, paused))
                }
        }
    }

    /**
     * Android brings the VPN network up a moment after establish(): until then the captured apps' lookups and first
     * connections fail. The capture counts as started once the network is there (at most [timeoutMs]).
     */
    private suspend fun waitForVpnNetwork(timeoutMs: Long) {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            @Suppress("DEPRECATION")
            val up = cm.allNetworks.any { n ->
                cm.getNetworkCapabilities(n)?.let {
                    it.hasTransport(NetworkCapabilities.TRANSPORT_VPN) && it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                } == true && cm.getLinkProperties(n)?.dnsServers?.isNotEmpty() == true
            }
            if (up) {
                kotlinx.coroutines.delay(500) // routes and DNS settle right after
                return
            }
            kotlinx.coroutines.delay(100)
        }
    }

    /** The phone's DNS servers change with the network: tell the engine. */
    private fun watchNetwork() {
        if (netCallback != null) return
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) = NetcapManager.sendDnsServers()
            override fun onAvailable(network: Network) = NetcapManager.sendDnsServers()
        }
        runCatching { cm.registerDefaultNetworkCallback(cb); netCallback = cb }
    }

    override fun onRevoke() {
        // the user turned the VPN off, or another VPN started
        shutdown()
    }

    override fun onDestroy() {
        closeTunnel()
        if (rootActive) { // ended without shutdown(): the rules must still go
            rootActive = false
            NetcapRootCapture.stopAsync(applicationContext) { NetcapManager.rootStopped() }
        }
        netCallback?.let { cb -> runCatching { getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(cb) } }
        netCallback = null
        scope.cancel()
        running = false
        super.onDestroy()
    }

    private fun closeTunnel() {
        tunnel?.let { runCatching { it.close() } }
        tunnel = null
    }

    private fun shutdown() {
        statsJob?.cancel()
        closeTunnel()
        NetcapManager.tunStopped()
        if (rootActive) {
            // the rules go first; the engine's ports stay open (passing traffic unrecorded) until they are gone
            rootActive = false
            NetcapRootCapture.stopAsync(applicationContext) { NetcapManager.rootStopped() }
        }
        running = false
        pendingStart?.complete(Result.failure(IllegalStateException(L.netcap.service.vpnDenied)))
        pendingStart = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun pendingFlags() = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 23) PendingIntent.FLAG_IMMUTABLE else 0)

    private fun notification(list: List<String>, flows: Int, paused: Boolean = false): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26 && nm?.getNotificationChannel(CHANNEL) == null) {
            nm?.createNotificationChannel(NotificationChannel(CHANNEL, L.netcap.service.channel, NotificationManager.IMPORTANCE_LOW))
        }
        val stop = PendingIntent.getService(this, 1, Intent(this, NetcapVpnService::class.java).setAction(ACTION_STOP), pendingFlags())
        val pause = PendingIntent.getService(this, 2, Intent(this, NetcapVpnService::class.java).setAction(ACTION_PAUSE), pendingFlags())
        // a tap opens the Network page (in the main app, or the Interceptor window when that was used last)
        val open = PendingIntent.getActivity(this, 0, ai.antigem.ui.netcap.NetFloating.openIntent(this), pendingFlags())
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_notif_antigem)
            .setContentTitle(if (paused) L.netcap.ui.notifPaused else if (rootMode) L.netcap.service.capturingRoot else L.netcap.service.capturing)
            .setContentText(L.netcap.service.status(list.joinToString(", ").ifEmpty { "…" }, flows))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .addAction(0, if (paused) L.netcap.ui.resume else L.common.pause, pause)
            .addAction(0, L.common.stop, stop)
            .build()
    }

    companion object {
        private const val TAG = "NetcapVpn"
        private const val CHANNEL = "netcap_capture"
        private const val NOTIF_ID = 7310
        // the tunnel never leaves the phone, so a big MTU is safe: fewer, larger packets between the apps and the
        // engine (every packet written to the tunnel costs a pass through the kernel's network stack)
        private const val MTU = 9000
        const val ACTION_START = "ai.antigem.netcap.START"
        const val ACTION_STOP = "ai.antigem.netcap.STOP"
        const val ACTION_PAUSE = "ai.antigem.netcap.PAUSE"
        const val EXTRA_APPS = "apps"
        const val EXTRA_ROOT = "root"

        @Volatile var running = false
            private set

        @Volatile private var pendingStart: CompletableDeferred<Result<Unit>>? = null

        /** Starts capturing [apps]: asks for the VPN permission when needed, then waits until the engine has the tunnel. */
        suspend fun startCapture(context: Context, apps: List<String>): Result<Unit> {
            // the engine first (it may have to be downloaded): the VPN waits for it only 30 s
            if (!NetcapManager.ensureStarted(context)) {
                return Result.failure(IllegalStateException(NetcapManager.state.value.error ?: "the engine did not start"))
            }
            // the root certificate is gone after a reboot: put it back first when the user asked for that (a failure
            // doesn't stop the capture; HTTPS then shows as not decrypted)
            if (NetcapManager.Prefs.certAuto(context) && NetcapCert.trust(context) in
                setOf(NetcapCert.Trust.NONE, NetcapCert.Trust.USER)) {
                NetcapCert.install(context).onFailure { Log.w(TAG, "automatic certificate install failed: ${it.message}") }
            }
            // root mode (Settings → Network Interceptor → Capture method): no VPN, so no VPN permission
            val root = NetcapRootCapture.mode(context) == NetcapRootCapture.Mode.ROOT
            if (root) runCatching { NetcapRootCapture.groups(context, apps) }.onFailure { return Result.failure(it) }
            if (!root && VpnService.prepare(context) != null && !NetcapConsentActivity.ask(context)) {
                return Result.failure(IllegalStateException(L.netcap.service.vpnDenied))
            }
            val d = CompletableDeferred<Result<Unit>>()
            pendingStart?.complete(Result.failure(IllegalStateException("replaced by a new capture")))
            pendingStart = d
            running = true
            ContextCompat.startForegroundService(context,
                Intent(context, NetcapVpnService::class.java).setAction(ACTION_START).putStringArrayListExtra(EXTRA_APPS, ArrayList(apps))
                    .putExtra(EXTRA_ROOT, root))
            // root: the root prompt may wait for the user (30 s), then the script runs
            val r = withTimeoutOrNull(if (root) 150_000 else 30_000) { d.await() }
                ?: Result.failure(IllegalStateException(if (root) "the root capture did not start in 150 s" else "the VPN did not start in 30 s"))
            if (r.isSuccess) NetcapManager.Prefs.setLastApps(context, apps)
            return r
        }

        private val restartScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

        /** The app picker was left with other apps while capturing: one restart with [apps], a toast says how it went. */
        fun restartWith(context: Context, apps: List<String>) {
            restartScope.launch {
                val r = startCapture(context, apps)
                ai.antigem.ui.components.AppToastHelper.showToast(
                    r.exceptionOrNull()?.let { it.message ?: it.toString() } ?: L.netcap.ui.captureRestarted(apps.size)
                )
            }
        }

        /** Stops the capture; when the VPN already stopped, makes sure nothing still says it runs. */
        fun stop(context: Context) {
            if (!running) {
                NetcapManager.tunStopped()
                return
            }
            runCatching { context.startService(Intent(context, NetcapVpnService::class.java).setAction(ACTION_STOP)) }
                .onFailure { NetcapManager.tunStopped() }
        }
    }
}
