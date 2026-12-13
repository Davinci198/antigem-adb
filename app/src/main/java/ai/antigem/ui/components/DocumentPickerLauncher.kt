package ai.antigem.ui.components

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.activity.result.ActivityResultLauncher
import ai.antigem.i18n.L

/**
 * The storage pickers (`ACTION_OPEN_DOCUMENT`, `ACTION_OPEN_DOCUMENT_TREE`, `ACTION_GET_CONTENT`) are implicit
 * intents: the phone picks whichever app answers them. On a phone where nothing answers, the launch itself throws
 * `ActivityNotFoundException` out of `Activity.startActivityForResult`, before any result callback exists, so no
 * picker code can catch it at the point where the uri would arrive. Issue #298 is exactly that: `OPEN_DOCUMENT`,
 * any type, on an Android 10 phone with no document picker, the moment the user tapped a control that opens one.
 *
 * So every picker launch goes through here: the intent the contract would send is built first, the phone is asked
 * whether anything answers it, and the launcher is started only then. When nothing does, the user gets one line that
 * says so instead of a crash.
 *
 * The action is deliberately never swapped for another one (GET_CONTENT instead of OPEN_DOCUMENT, or the other way
 * round): the two return different things — a lasting read grant versus one that ends with the screen, and "save as"
 * behaviour that only `CREATE_DOCUMENT` has. Swapping would silently break the screens that keep a uri for later
 * (installing a chroot from a picked file, restoring a space backup). A phone without the real picker is told the
 * truth instead.
 */
object DocumentPicker {

    /**
     * Whether some app on the phone answers [intent]. Swappable so a JVM test can answer without a device
     * (`packageManager.queryIntentActivities` needs one; the unit-test default returns an empty list).
     */
    @Volatile
    var canHandle: (Context, Intent) -> Boolean = { context, intent ->
        runCatching { context.packageManager.queryIntentActivities(intent, 0).isNotEmpty() }.getOrDefault(false)
    }

    /** Starts [launcher] only when [intent] has a handler. Returns whether it was started. Never throws. */
    fun <I> launch(context: Context, launcher: ActivityResultLauncher<I>, intent: Intent, input: I): Boolean {
        if (!canHandle(context, intent)) return complain(context, intent)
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
     * The intent `ActivityResultContracts.OpenDocument` sends for [mimeTypes], exactly: any type plus the types in
     * `EXTRA_MIME_TYPES`, and **no** `CATEGORY_OPENABLE` (the contract does not add one — checking with it would ask a
     * stricter question than the launch, and a picker that answers the launch would be reported as missing).
     */
    fun openDocumentIntent(mimeTypes: Array<String>): Intent =
        Intent(Intent.ACTION_OPEN_DOCUMENT)
            .setType("*/*")
            .putExtra(Intent.EXTRA_MIME_TYPES, mimeTypes)

    /** The intent `ActivityResultContracts.OpenDocumentTree` sends. */
    fun openDocumentTreeIntent(): Intent =
        Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)

    /** The intent `ActivityResultContracts.GetContent` / `GetMultipleContents` send for [mimeType]. */
    fun getContentIntent(mimeType: String, multiple: Boolean): Intent =
        Intent(Intent.ACTION_GET_CONTENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType(mimeType)
            .apply { if (multiple) putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true) }

    /**
     * One line, then no crash. A picker that is installed but turned off (Android's own Files app, disabled by the user
     * or by a "debloat" tool) is worth saying out loud: it can be turned back on in the Settings app, and then the
     * button works. Nothing installed at all is a different sentence, and there is nothing to turn on.
     */
    private fun complain(context: Context, intent: Intent): Boolean {
        val turnedOff = runCatching {
            context.packageManager
                .queryIntentActivities(intent, android.content.pm.PackageManager.MATCH_DISABLED_COMPONENTS)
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
    return DocumentPicker.launch(context, this, DocumentPicker.openDocumentIntent(types), types)
}

/** `rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree())`, guarded. */
fun ActivityResultLauncher<android.net.Uri?>.launchOpenDocumentTree(context: Context): Boolean =
    DocumentPicker.launch(context, this, DocumentPicker.openDocumentTreeIntent(), null)

/** `rememberLauncherForActivityResult(ActivityResultContracts.GetContent())`, guarded. */
fun ActivityResultLauncher<String>.launchGetContent(context: Context, mimeType: String): Boolean =
    DocumentPicker.launch(context, this, DocumentPicker.getContentIntent(mimeType, multiple = false), mimeType)

/** `rememberLauncherForActivityResult(ActivityResultContracts.GetMultipleContents())`, guarded. */
fun ActivityResultLauncher<String>.launchGetMultipleContents(context: Context, mimeType: String): Boolean =
    DocumentPicker.launch(context, this, DocumentPicker.getContentIntent(mimeType, multiple = true), mimeType)
