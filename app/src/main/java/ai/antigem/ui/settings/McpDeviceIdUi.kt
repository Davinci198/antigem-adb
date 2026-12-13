package ai.antigem.ui.settings

import ai.antigem.data.remote.LocalServerAuth
import ai.antigem.i18n.L
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext

@Composable
internal fun currentMcpDeviceId(): String {
    val context = LocalContext.current
    val initialKey = remember(context) { LocalServerAuth.key(context) }
    val currentKey by LocalServerAuth.currentKey.collectAsState()
    return currentKey ?: initialKey
}

@Composable
internal fun McpDeviceIdWarning(modifier: Modifier = Modifier) {
    Text(
        L.settings.mcpDeviceId.editAndSave,
        modifier = modifier,
        color = MaterialTheme.colorScheme.error,
        style = MaterialTheme.typography.bodySmall
    )
}
