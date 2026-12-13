package ai.antigem.data.service

import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.ui.components.pet.PetFloating
import ai.antigem.ui.components.pet.PetSettings
import ai.antigem.ui.components.pet.outsidePetSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** A process kill can look the same to Android whether it ran out of memory or the user chose Exit. */
internal object BackgroundRecovery {
    private const val TAG = "BackgroundRecovery"
    private const val EXITED = "user_exited"
    private const val SERVICE_STARTED = "foreground_service_started"

    private fun prefs(context: Context) = context.getSharedPreferences("background_recovery", Context.MODE_PRIVATE)

    fun hasExited(context: Context): Boolean = prefs(context).getBoolean(EXITED, false)

    fun onUserOpened(context: Context) {
        if (hasExited(context)) prefs(context).edit().remove(EXITED).apply()
    }

    fun onUserExit(context: Context) {
        if (hasExited(context)) return
        // The process is about to be killed. Finish writing before an accessibility rebind can read this.
        if (!prefs(context).edit().putBoolean(EXITED, true).remove(SERVICE_STARTED).commit()) {
            Log.w(TAG, "Could not save app exit")
        }
    }

    fun rememberServiceStarted(context: Context) {
        val prefs = prefs(context)
        if (!prefs.getBoolean(SERVICE_STARTED, false)) {
            prefs.edit().putBoolean(SERVICE_STARTED, true).apply()
        }
    }

    fun wasServiceStarted(context: Context): Boolean = prefs(context).getBoolean(SERVICE_STARTED, false)
}

/** The normal boot broadcast arrives after unlock, when the pet's settings can be read. */
class BackgroundRecoveryReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED || BackgroundRecovery.hasExited(context)) return
        val app = context.applicationContext
        val pending = goAsync()
        CoroutineScope(Dispatchers.Main).launch {
            try {
                if (!Settings.canDrawOverlays(app)) return@launch
                val pet = withTimeoutOrNull(4000) { outsidePetSettings(AuthPreferences(app)).first() }
                // After a reboot there is no local agent turn to bring back for "While an agent works".
                if (pet?.outsideWhen != PetSettings.OUTSIDE_ALWAYS || BackgroundRecovery.hasExited(app)) return@launch
                AntiGemService.restoreAfterBoot(app)
                PetFloating.attach(app)
            } catch (e: Exception) {
                Log.w("BackgroundRecovery", "Could not restore AntiGem after boot", e)
            } finally {
                pending.finish()
            }
        }
    }
}
