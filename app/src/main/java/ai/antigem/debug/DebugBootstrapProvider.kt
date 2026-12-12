package ai.antigem.debug

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.util.Log
import java.io.File

/**
 * Starts [DebugServer] before the app's own code runs.
 *
 * A `ContentProvider` is created by the system ahead of `Application.onCreate`, which is when the failures worth
 * inspecting happen. It is declared in the main manifest so a release compiled with
 * `-PdebugEndpointInRelease=true` can be inspected on the phone too; [DebugServer.start] refuses to serve in any
 * build that did not ask for it, so an official release carries the class but never opens a port.
 */
class DebugBootstrapProvider : ContentProvider() {
    override fun onCreate(): Boolean {
        val ctx = context?.applicationContext ?: return true
        if (!isMainProcess(ctx)) return true
        val started = runCatching { DebugServer.start(ctx) }.getOrElse {
            // The stack trace is the only thing worth having when the endpoint does not come up.
            Log.w(DebugServer.TAG, "could not start the debug endpoint", it)
            false
        }
        if (!started) {
            Log.w(DebugServer.TAG, "debug endpoint is not serving: ${DebugServer.lastStartError() ?: "unknown reason"}")
        }
        // The provider has no data contract; reporting `false` would only mark it failed for the process.
        return true
    }

    /**
     * Only the main process serves. `/proc/self/cmdline` is readable on every API level, unlike
     * `Application.getProcessName()` (28+), so the `:crash` process is skipped on 24–27 too.
     */
    private fun isMainProcess(ctx: Context): Boolean {
        val name = runCatching { File("/proc/self/cmdline").readText().trimEnd('\u0000') }.getOrNull()
        return name.isNullOrEmpty() || name == ctx.packageName
    }

    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}
