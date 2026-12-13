package ai.antigem.ui.components

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import ai.antigem.i18n.L

/**
 * The storage pickers (`ACTION_OPEN_DOCUMENT`, `ACTION_OPEN_DOCUMENT_TREE`, `ACTION_GET_CONTENT`, and the system photo
 * picker behind `PickVisualMedia`) are implicit intents: the phone picks whichever app answers them. On a phone where
 * nothing answers, the launch itself throws `ActivityNotFoundException` out of `Activity.startActivityForResult`,
 * before any result callback exists, so no picker code can catch it at the point where the uri would arrive. Issue #298
 * is exactly that: an `OPEN_DOCUMENT` picker with the catch-all type, on an Android 10 phone with no document picker,
 * from a tap that opens one.
 *
 * So every picker launch goes through here: the intent is built by the launcher's **own contract**, the phone is asked
 * whether anything answers it, and the launcher is started only then. When nothing does, the user gets one line that
 * says so instead of a crash.
 *
 * Building the check with `contract.createIntent` and not by hand is deliberate. These intents are not stable across
 * androidx versions: `OpenDocument` sets the catch-all type only for multi-element arrays and the single type otherwise,
 * and `PickVisualMedia` asks the system photo picker, then Google's, then falls back to `OPEN_DOCUMENT`. A hand-built
 * check would ask a different question than the launch after any of those changes, and would report a working picker as
 * missing.
 *
 * The action is never swapped for another one (`GET_CONTENT` instead of `OPEN_DOCUMENT`, or the other way round): the
 * two return different grants — one lasting, one ending with the screen — and several screens here keep a uri for
 * later (installing Ubuntu from a picked backup, restoring a private space). A phone without the real picker is told
 * the truth instead.
 */
object DocumentPicker {

    /**
     * Whether some app on the phone answers [intent]. Swappable so a JVM test can answer without a device
     * (`packageManager.queryIntentActivities` needs one; the unit-test default returns an empty list).
     */
    @Volatile
    var canHandle: (Context, Intent) -> Boolean = { context, intent ->
        // MATCH_DEFAULT_ONLY is what makes this the same question startActivity asks: a filter without CATEGORY_DEFAULT
        // matches the intent but cannot be started, and counting it would turn the message into the crash we avoid.
        runCatching {
            context.packageManager
                .queryIntentActivities(intent, android.content.pm.PackageManager.MATCH_DEFAULT_ONLY)
                .isNotEmpty()
        }.getOrDefault(false)
    }

    /**
     * Starts [launcher] only when the intent its own contract would send has a handler. Returns whether it was
     * started. Never throws: a picker that is missing, turned off, or vanishes between the check and the launch becomes
     * one line on screen instead of the end of the process.
     */
    fun <I, O> launch(
        context: Context,
        launcher: ActivityResultLauncher<I>,
        contract: ActivityResultContract<I, O>,
        input: I
    ): Boolean {
        // what `ActivityResultRegistry.onLaunch` will build a moment later, from the same contract
        val intent = try {
            contract.createIntent(context, input)
        } catch (_: Exception) {
            null
        }
        if (intent == null || !canHandle(context, intent)) return complain(context, intent)
        return try {
            launcher.launch(input)
            true
        } catch (_: ActivityNotFoundException) {
            // a picker that vanished between the check and the launch (its app being disabled right then)
            complain(context, intent)
        } catch (_: SecurityException) {
            complain(context, intent)
        }
    }

    /**
     * One line, then no crash. A picker that is installed but turned off (Android's own Files app, disabled by the user
     * or by a debloat tool) is worth saying out loud: it can be turned back on in the Settings app, and then the button
     * works. Nothing installed at all is a different sentence, and there is nothing to turn on.
     */
    private fun complain(context: Context, intent: Intent?): Boolean {
        val turnedOff = intent != null && runCatching {
            context.packageManager
                .queryIntentActivities(
                    intent,
                    android.content.pm.PackageManager.MATCH_DISABLED_COMPONENTS or
                        android.content.pm.PackageManager.MATCH_DEFAULT_ONLY
                )
                .isNotEmpty()
        }.getOrDefault(false)
        val text = if (turnedOff) L.common.theFilesAppIsTurnedOff else L.common.noAppOnThisPhoneCan
        Toast.makeText(context.applicationContext, text, Toast.LENGTH_LONG).show()
        return false
    }
}

/**
 * `rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument())` + a launch that cannot crash:
 * `picker.launchOpenDocument(context, "application/pdf")` instead of `picker.launch(arrayOf("application/pdf"))`.
 */
fun ActivityResultLauncher<Array<String>>.launchOpenDocument(context: Context, vararg mimeTypes: String): Boolean {
    val types: Array<String> = mimeTypes.toList().toTypedArray()
    return DocumentPicker.launch(context, this, ActivityResultContracts.OpenDocument(), types)
}

/** `rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree())`, guarded. */
fun ActivityResultLauncher<android.net.Uri?>.launchOpenDocumentTree(context: Context): Boolean =
    DocumentPicker.launch(context, this, ActivityResultContracts.OpenDocumentTree(), null)

/** `rememberLauncherForActivityResult(ActivityResultContracts.GetContent())`, guarded. */
fun ActivityResultLauncher<String>.launchGetContent(context: Context, mimeType: String): Boolean =
    DocumentPicker.launch(context, this, ActivityResultContracts.GetContent(), mimeType)

/** `rememberLauncherForActivityResult(ActivityResultContracts.GetMultipleContents())`, guarded. */
fun ActivityResultLauncher<String>.launchGetMultipleContents(context: Context, mimeType: String): Boolean =
    DocumentPicker.launch(context, this, ActivityResultContracts.GetMultipleContents(), mimeType)

/**
 * `rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia())`, guarded. On a phone with no system
 * photo picker this contract falls back to an `OPEN_DOCUMENT` picker of its own, which is why the check has to come
 * from the contract rather than from a type guess.
 */
fun ActivityResultLauncher<PickVisualMediaRequest>.launchPickVisualMedia(
    context: Context,
    request: PickVisualMediaRequest
): Boolean = DocumentPicker.launch(context, this, ActivityResultContracts.PickVisualMedia(), request)
