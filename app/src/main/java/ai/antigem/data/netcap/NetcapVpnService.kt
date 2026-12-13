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
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import ai.antigem.MainActivity
import ai.antigem.R
import ai.antigem.data.netcap.NetcapCaptureRequests.Request
import ai.antigem.i18n.L
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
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
    private var activeCapture: Request? = null
    @Volatile private var vpnCapture: Request? = null
    private var lastStartId = 0
    private var stopJob: Job? = null
    private var destroyed = false
    /** Root capture rules are in place (they must be removed when the capture ends). */
    private var rootActive = false

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        val id = intent?.getStringExtra(EXTRA_CAPTURE_ID)
        when (intent?.action) {
            ACTION_START -> {
                val list = intent.getStringArrayListExtra(EXTRA_APPS).orEmpty()
                val root = intent.getBooleanExtra(EXTRA_ROOT, false)
                val initial = IntentCompat.getParcelableExtra(intent, EXTRA_NOTIFICATION, Notification::class.java)
                    ?: notification(this, list, 0, root, id)
                // Even a cancelled request must acknowledge an accepted foreground start.
                try {
                    startForeground(NOTIF_ID, initial)
                } catch (e: RuntimeException) {
                    Log.w(TAG, "capture service could not go foreground", e)
                    captureRequests.current?.takeIf { it.id == id }?.let { cancelCapture(it, e) }
                    if (captureRequests.current == null) stopWhenClean()
                    return START_NOT_STICKY
                }
                val request = captureRequests.attach(id, ::stopWhenClean)
                if (request != null) {
                    activeCapture = request
                    statsJob?.cancel()
                    captureScope.launch { begin(request, list, root) }
                }
            }
            ACTION_STOP -> activeCapture?.takeIf { id == null || it.id == id }?.let { cancelCapture(it) }
            ACTION_PAUSE -> activeCapture?.takeIf { id == null || it.id == id }?.let { pauseCapture(it) }
        }
        // An ordinary control intent may have created the service while idle or advanced the Android start ID.
        if (captureRequests.current == null) stopWhenClean()
        return START_NOT_STICKY
    }

    private fun pauseCapture(request: Request) {
        if (captureRequests.current !== request) return
        scope.launch {
            runCatching {
                val paused = runCatching { NetcapApi.get("/v1/status").optJSONObject("capture")?.optBoolean("paused") }.getOrNull()
                    ?: NetStore.state.value.capture.paused
                if (captureRequests.current === request) NetStore.pauseCapture(!paused)
            }
        }
    }

    private suspend fun begin(request: Request, list: List<String>, root: Boolean) = captureOperations.withLock {
        if (captureRequests.current !== request) return@withLock
        resourceOwner?.takeIf { it !== this }?.releaseCapture()
        if (captureRequests.current !== request) return@withLock
        resourceOwner = this
        val result = runCatching { establishCapture(request, list, root) }
        if (captureRequests.current !== request) {
            releaseCapture()
            return@withLock
        }
        val error = result.exceptionOrNull()
        if (error != null) {
            Log.w(TAG, "capture did not start", error)
            cancelCapture(request, error)
            releaseCapture()
            return@withLock
        }
        request.result.complete(result)
        watchNetwork()
        ai.antigem.ui.netcap.NetFloating.attach(applicationContext)
        statsJob = scope.launch {
            // The live count is available while the page or bubble has the stream open.
            combine(NetcapManager.state, NetStore.state, NetStore.connected) { m, s, live -> (if (live) s.sessionFlows else m.flows) to s.capture.paused }
                .distinctUntilChanged()
                .collectLatest { (flows, paused) ->
                    if (captureRequests.current === request) {
                        runCatching {
                            val updated = notification(this@NetcapVpnService, apps, flows, root, request.id, paused)
                            getSystemService(NotificationManager::class.java)?.notify(NOTIF_ID, updated)
                        }.onFailure { Log.w(TAG, "capture notification update failed", it) }
                    }
                }
        }
    }

    private suspend fun establishCapture(request: Request, list: List<String>, root: Boolean) {
        NetcapManager.init(applicationContext)
        if (root) {
            // no tunnel: a VPN capture that still runs ends first; then iptables sends the apps to the engine
            if (tunnel != null) {
                closeTunnel()
                NetcapManager.tunStopped()
            }
            NetcapRootCapture.start(applicationContext, list).getOrThrow()
            rootActive = true
            apps = list
            NetcapManager.rootStarted(list)
        } else {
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
            vpnCapture = request
            val pfd = b.establish() ?: throw IllegalStateException(L.netcap.service.vpnDenied)
            tunnel = pfd
            apps = list
            NetcapManager.sendTun(pfd.fileDescriptor, list, MTU)
            waitForVpnNetwork(5_000)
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
        val revoked = vpnCapture ?: return
        scope.launch { cancelCapture(revoked) }
    }

    private fun stopWhenClean() {
        if (activeCapture == null) {
            stopSelfResult(lastStartId)
            return
        }
        if (stopJob?.isActive == true) return
        statsJob?.cancel()
        // Keep the process foreground while any in-flight setup finishes and its root rules are removed.
        stopJob = captureScope.launch {
            captureOperations.withLock {
                if (captureRequests.current != null) return@withLock
                releaseCapture()
                if (!destroyed && captureRequests.current == null) stopSelfResult(lastStartId)
            }
        }
    }

    override fun onDestroy() {
        destroyed = true
        activeCapture?.let {
            captureRequests.cancel(it, IllegalStateException(L.netcap.service.vpnDenied), stopService = false)
        }
        netCallback?.let { cb -> runCatching { getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(cb) } }
        netCallback = null
        scope.cancel()
        closeTunnel()
        // Root setup can still be returning from IO. Wait for it to record ownership before cleaning up.
        captureScope.launch { captureOperations.withLock { releaseCapture() } }
        super.onDestroy()
    }

    private fun closeTunnel() {
        vpnCapture = null
        tunnel?.let { runCatching { it.close() } }
        tunnel = null
    }

    private suspend fun releaseCapture() {
        if (resourceOwner !== this) return
        try {
            closeTunnel()
            NetcapManager.tunStopped()
            if (rootActive) {
                // The engine keeps its ports open while the root rules are being removed.
                rootActive = false
                NetcapRootCapture.stopAfterCapture(applicationContext)
                NetcapManager.rootStopped()
            }
        } finally {
            resourceOwner = null
        }
    }

    companion object {
        private fun pendingFlags() = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE

        private fun notification(context: Context, list: List<String>, flows: Int, root: Boolean,
                                 id: String?, paused: Boolean = false): Notification {
            val nm = context.getSystemService(NotificationManager::class.java)
            if (Build.VERSION.SDK_INT >= 26 && nm?.getNotificationChannel(CHANNEL) == null) {
                nm?.createNotificationChannel(NotificationChannel(CHANNEL, L.netcap.service.channel, NotificationManager.IMPORTANCE_LOW))
            }
            fun action(action: String, code: Int): PendingIntent {
                val intent = Intent(context, NetcapVpnService::class.java).setAction(action)
                if (id != null) intent.setData(Uri.fromParts("antigem-netcap", id, null)).putExtra(EXTRA_CAPTURE_ID, id)
                return PendingIntent.getService(context, code, intent, pendingFlags())
            }
            // a tap opens the Network page (in the main app, or the Interceptor window when that was used last)
            val open = PendingIntent.getActivity(context, 0, ai.antigem.ui.netcap.NetFloating.openIntent(context), pendingFlags())
            return NotificationCompat.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ic_notif_antigem)
                .setContentTitle(if (paused) L.netcap.ui.notifPaused else if (root) L.netcap.service.capturingRoot else L.netcap.service.capturing)
                .setContentText(L.netcap.service.status(list.joinToString(", ").ifEmpty { "…" }, flows))
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(open)
                .addAction(0, if (paused) L.netcap.ui.resume else L.common.pause, action(ACTION_PAUSE, 2))
                .addAction(0, L.common.stop, action(ACTION_STOP, 1))
                .build()
        }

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
        private const val EXTRA_CAPTURE_ID = "capture_id"
        private const val EXTRA_NOTIFICATION = "notification"

        private val captureRequests = NetcapCaptureRequests()
        val running: Boolean get() = captureRequests.current != null || resourceOwner != null

        // Cleanup must outlive the service when root is still installing rules. A replacement waits its turn.
        private val captureScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        private val captureOperations = Mutex()
        @Volatile private var resourceOwner: NetcapVpnService? = null

        private fun cancelCapture(request: Request, error: Throwable = IllegalStateException(L.netcap.service.vpnDenied)) =
            captureRequests.cancel(request, error)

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
            val request = Request()
            withContext(Dispatchers.Main.immediate) {
                try {
                    val intent = Intent(context, NetcapVpnService::class.java).setAction(ACTION_START)
                        .putStringArrayListExtra(EXTRA_APPS, ArrayList(apps)).putExtra(EXTRA_ROOT, root)
                        .putExtra(EXTRA_CAPTURE_ID, request.id)
                        .putExtra(EXTRA_NOTIFICATION, notification(context, apps, 0, root, request.id))
                    ContextCompat.startForegroundService(context, intent)
                    captureRequests.replace(request)
                } catch (e: RuntimeException) {
                    Log.w(TAG, "capture service could not start", e)
                    request.result.complete(Result.failure(e))
                }
            }
            // root: the root prompt may wait for the user (30 s), then the script runs
            val r = withTimeoutOrNull(if (root) 150_000 else 30_000) { request.result.await() }
                ?: withContext(Dispatchers.Main.immediate) {
                    if (!request.result.isCompleted) {
                        cancelCapture(request, IllegalStateException(if (root) "the root capture did not start in 150 s" else "the VPN did not start in 30 s"))
                    }
                    request.result.await()
                }
            if (r.isSuccess) withContext(Dispatchers.Main.immediate) {
                if (captureRequests.current === request) NetcapManager.Prefs.setLastApps(context, apps)
            }
            return r
        }

        /** The app picker was left with other apps while capturing: one restart with [apps], a toast says how it went. */
        fun restartWith(context: Context, apps: List<String>) {
            captureScope.launch {
                val r = startCapture(context, apps)
                ai.antigem.ui.components.AppToastHelper.showToast(
                    r.exceptionOrNull()?.let { it.message ?: it.toString() } ?: L.netcap.ui.captureRestarted(apps.size)
                )
            }
        }

        /** Stops the capture; when the VPN already stopped, makes sure nothing still says it runs. */
        fun stop() {
            val request = captureRequests.current
            captureScope.launch(Dispatchers.Main.immediate) {
                if (request != null) cancelCapture(request)
                else if (captureRequests.current == null) NetcapManager.tunStopped()
            }
        }
    }
}
