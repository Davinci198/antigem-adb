package ai.antigem.ui.components

import ai.antigem.i18n.L
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.provider.MediaStore
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext

private val pickerResultContract = ActivityResultContracts.StartActivityForResult()

@Composable
internal fun <I, O> rememberFilePickerLauncher(
    contract: ActivityResultContract<I, O>,
    onResult: (O) -> Unit
): FilePickerLauncher<I, O> {
    val launcher = rememberLauncherForActivityResult(pickerResultContract) { result ->
        onResult(contract.parseResult(result.resultCode, result.data))
    }
    return FilePickerLauncher(LocalContext.current, contract, launcher, onResult)
}

internal fun <I, O> ComponentActivity.registerFilePickerLauncher(
    contract: ActivityResultContract<I, O>,
    onResult: (O) -> Unit
): FilePickerLauncher<I, O> {
    val launcher = registerForActivityResult(pickerResultContract) { result ->
        onResult(contract.parseResult(result.resultCode, result.data))
    }
    return FilePickerLauncher(this, contract, launcher, onResult)
}

internal class FilePickerLauncher<I, O> internal constructor(
    private val context: Context,
    private val contract: ActivityResultContract<I, O>,
    private val launcher: ActivityResultLauncher<Intent>,
    private val onResult: (O) -> Unit
) {
    fun launch(input: I) {
        if (launcher.tryLaunchFilePicker(contract.createIntent(context, input))) return
        showFilePickerUnavailable(context)
        // The picker never opened. Let callers release pending state as they do on cancellation.
        onResult(contract.parseResult(Activity.RESULT_CANCELED, null))
    }
}

internal fun showFilePickerUnavailable(context: Context) {
    Toast.makeText(context, L.common.noFilePickerAvailable, Toast.LENGTH_LONG).show()
}

/** Alternate intents apply to file reads. Creating a document and opening a folder require their own actions. */
internal fun ActivityResultLauncher<Intent>.tryLaunchFilePicker(intent: Intent): Boolean {
    if (launchIfAvailable(intent)) return true

    val fallback = when (intent.action) {
        Intent.ACTION_GET_CONTENT -> Intent(intent).setAction(Intent.ACTION_OPEN_DOCUMENT)
        Intent.ACTION_OPEN_DOCUMENT -> Intent(intent).apply {
            action = Intent.ACTION_GET_CONTENT
            addCategory(Intent.CATEGORY_OPENABLE)
            getStringArrayExtra(Intent.EXTRA_MIME_TYPES)?.singleOrNull()?.let { type = it }
        }
        MediaStore.ACTION_PICK_IMAGES, ActivityResultContracts.PickVisualMedia.ACTION_SYSTEM_FALLBACK_PICK_IMAGES ->
            intent.type?.let { Intent(Intent.ACTION_GET_CONTENT).addCategory(Intent.CATEGORY_OPENABLE).setType(it) }
        else -> null
    }
    return fallback != null && launchIfAvailable(fallback)
}

private fun ActivityResultLauncher<Intent>.launchIfAvailable(intent: Intent): Boolean = try {
    launch(intent)
    true
} catch (_: ActivityNotFoundException) {
    false
}
