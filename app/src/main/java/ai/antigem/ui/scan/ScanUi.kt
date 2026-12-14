package ai.antigem.ui.scan

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.antigem.data.agent.claude.ClaudeProviderTestResult
import ai.antigem.data.scan.ScanCounts
import ai.antigem.data.scan.ScanFilter
import ai.antigem.data.scan.ScanKind
import ai.antigem.data.scan.scanKindOf
import ai.antigem.i18n.L
import java.util.Locale

/**
 * The All / Working / Broken chips with their counts, shown above a picker once at least one verdict exists.
 * Working and Broken count only what was probed; a throttled or unpaid model counts in neither.
 */
@Composable
fun ScanFilterRow(
    counts: ScanCounts,
    filter: ScanFilter,
    accent: Color,
    onFilterChange: (ScanFilter) -> Unit,
    modifier: Modifier = Modifier,
) {
    val entries = listOf(
        Triple(ScanFilter.ALL, L.modelscan.all, counts.total),
        Triple(ScanFilter.WORKING, L.modelscan.working, counts.working),
        Triple(ScanFilter.BROKEN, L.modelscan.broken, counts.broken),
    )
    Row(
        modifier = modifier.fillMaxWidth().selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        entries.forEach { (f, label, n) ->
            val on = f == filter
            Surface(
                shape = RoundedCornerShape(50),
                color = if (on) accent.copy(alpha = 0.14f) else MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, if (on) accent.copy(alpha = 0.6f) else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.1f)),
                modifier = Modifier
                    .clip(RoundedCornerShape(50))
                    .selectable(selected = on, role = Role.Tab) { onFilterChange(f) }
            ) {
                Row(
                    Modifier.padding(horizontal = 11.dp, vertical = 6.dp).clearAndSetSemantics { contentDescription = "$label $n" },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        label,
                        fontSize = 12.sp,
                        fontWeight = if (on) FontWeight.Bold else FontWeight.Medium,
                        color = if (on) accent else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.75f),
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(
                        n.toString(),
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = if (on) accent else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.5f),
                    )
                }
            }
        }
    }
}

/** The short text a verdict shows: the latency when it worked, otherwise why there is none. */
fun scanBadgeText(result: ClaudeProviderTestResult): String = when (scanKindOf(result)) {
    ScanKind.OK -> String.format(Locale.US, "%.1fs", result.latency_ms / 1000.0)
    ScanKind.TIMEOUT -> L.modelscan.timeout
    ScanKind.CREDITS -> L.modelscan.noCredits
    ScanKind.AUTH -> L.modelscan.auth
    ScanKind.THROTTLED -> L.modelscan.throttled
    ScanKind.FAIL -> if (result.status > 0) "HTTP ${result.status}" else L.modelscan.failed
    ScanKind.ERROR -> L.modelscan.unreachable
}

/** The dot + text badge a scanned model row shows. */
@Composable
fun ScanVerdictBadge(result: ClaudeProviderTestResult, modifier: Modifier = Modifier) {
    val kind = scanKindOf(result)
    val color = when (kind) {
        ScanKind.OK -> Color(0xFF22C55E)
        ScanKind.THROTTLED, ScanKind.CREDITS, ScanKind.TIMEOUT, ScanKind.AUTH -> Color(0xFFF59E0B)
        else -> Color(0xFFEF4444)
    }
    val text = scanBadgeText(result)
    Row(
        modifier = modifier.clearAndSetSemantics { contentDescription = text },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(7.dp).clip(CircleShape).background(color))
        Spacer(Modifier.width(5.dp))
        Text(text, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f))
    }
}
