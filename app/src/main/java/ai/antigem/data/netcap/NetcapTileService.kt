package ai.antigem.data.netcap

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import ai.antigem.i18n.L
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * The Network Interceptor's Quick Settings tile: starts a capture of the apps chosen last, or stops it. When there is
 * nothing to start with (no apps chosen, the VPN not allowed yet) it opens the Network page instead. The tile exists
 * only while the feature is on (Settings → Network Interceptor): [setAvailable] turns the component on and off.
 */
class NetcapTileService : TileService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    override fun onStartListening() {
        super.onStartListening()
        showState()
    }

    @SuppressLint("StartActivityAndCollapseDeprecated")
    override fun onClick() {
        super.onClick()
        val c = applicationContext
        if (!NetcapFeature.isActive(c)) { showState(); return }
        if (NetcapManager.state.value.capturing) {
            NetcapVpnService.stop()
            showState()
            return
        }
        val apps = NetcapManager.Prefs.lastApps(c)
        if (apps.isEmpty() || VpnService.prepare(c) != null) {
            // pick apps / allow the VPN first: in the page
            val open = {
                val i = ai.antigem.ui.netcap.NetFloating.openIntent(c).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (Build.VERSION.SDK_INT >= 34) {
                    startActivityAndCollapse(PendingIntent.getActivity(this, 79, i, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
                } else {
                    @Suppress("DEPRECATION")
                    startActivityAndCollapse(i)
                }
            }
            if (isLocked) unlockAndRun { open() } else open()
            return
        }
        qsTile?.apply { state = Tile.STATE_ACTIVE; if (Build.VERSION.SDK_INT >= 29) subtitle = L.netcap.screen.starting; updateTile() }
        scope.launch {
            NetcapVpnService.startCapture(c, apps).exceptionOrNull()?.let {
                ai.antigem.ui.components.AppToastHelper.showToast(it.message ?: it.toString())
            }
            showState()
        }
    }

    private fun showState() {
        val c = applicationContext
        val st = NetcapManager.state.value
        qsTile?.apply {
            state = when {
                !NetcapFeature.isActive(c) -> Tile.STATE_UNAVAILABLE
                st.capturing -> Tile.STATE_ACTIVE
                else -> Tile.STATE_INACTIVE
            }
            label = L.netcap.ui.tileLabel
            if (Build.VERSION.SDK_INT >= 29) {
                val apps = if (st.capturing) st.apps else NetcapManager.Prefs.lastApps(c)
                subtitle = when {
                    st.capturing -> L.netcap.ui.requestsCount(st.flows)
                    apps.isEmpty() -> L.netcap.ui.chooseAppsShort
                    apps.size == 1 -> L.netcap.ui.oneApp
                    else -> L.netcap.ui.appsCount(apps.size)
                }
            }
            updateTile()
        }
    }

    companion object {
        private fun component(c: Context) = ComponentName(c, NetcapTileService::class.java)

        /** A capture started or stopped: the tile shows it (when Quick Settings is open). */
        fun refresh(context: Context) {
            runCatching { requestListeningState(context, component(context)) }
        }

        /** The tile is offered in Quick Settings only while the feature is on. */
        fun setAvailable(context: Context, on: Boolean) {
            val pm = context.packageManager
            val want = if (on) PackageManager.COMPONENT_ENABLED_STATE_ENABLED else PackageManager.COMPONENT_ENABLED_STATE_DISABLED
            runCatching {
                if (pm.getComponentEnabledSetting(component(context)) != want) {
                    pm.setComponentEnabledSetting(component(context), want, PackageManager.DONT_KILL_APP)
                }
            }
        }
    }
}
