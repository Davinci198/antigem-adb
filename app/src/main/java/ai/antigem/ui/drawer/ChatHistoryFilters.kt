package ai.antigem.ui.drawer

import ai.antigem.domain.model.AgentKind
import ai.antigem.i18n.L
import ai.antigem.theme.ClaudeTerracotta
import ai.antigem.ui.components.AgentLogo
import ai.antigem.ui.components.LocalTalkBackOn
import ai.antigem.ui.components.a11yMinTouchTarget
import ai.antigem.ui.components.accent
import ai.antigem.ui.components.label
import ai.antigem.ui.jarvis.Cyan
import ai.antigem.ui.jarvis.JarvisBotIcon
import ai.antigem.ui.teams.TeamsAccent
import ai.antigem.ui.teams.TeamsEmblemIcon
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Forum
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ChatHistoryFilters(
    agents: List<AgentKind>,
    selectedAgent: AgentKind?,
    jarvisEnabled: Boolean,
    jarvisSelected: Boolean,
    onSelectAgent: (AgentKind?) -> Unit,
    onSelectJarvis: () -> Unit,
    teamsEnabled: Boolean = false,
    teamsSelected: Boolean = false,
    teamsHasUnread: Boolean = false,
    onSelectTeams: () -> Unit = {}
) {
    FlowRow(
        modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp).selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(3.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp)
    ) {
        ChatFilterIcon(
            label = L.drawer.chatHistoryDrawer.allChats,
            selected = !jarvisSelected && !teamsSelected && selectedAgent == null,
            accent = ClaudeTerracotta,
            onClick = { onSelectAgent(null) }
        ) {
            Icon(Icons.Outlined.Forum, null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(19.dp))
        }
        agents.forEach { agent ->
            ChatFilterIcon(
                label = agent.label(),
                selected = !jarvisSelected && !teamsSelected && selectedAgent == agent,
                accent = agent.accent(),
                onClick = { onSelectAgent(agent) }
            ) { background ->
                AgentLogo(agent, Modifier.size(19.dp), background = background)
            }
        }
        if (jarvisEnabled) {
            ChatFilterIcon(
                label = L.common.jarvis,
                selected = jarvisSelected,
                accent = Cyan,
                onClick = onSelectJarvis
            ) {
                JarvisBotIcon(19.dp)
            }
        }
        if (teamsEnabled) {
            ChatFilterIcon(
                label = L.common.teams,
                selected = teamsSelected,
                accent = TeamsAccent,
                badgeDot = teamsHasUnread && !teamsSelected,
                onClick = onSelectTeams
            ) {
                TeamsEmblemIcon(19.dp, TeamsAccent)
            }
        }
    }
}

@Composable
private fun ChatFilterIcon(
    label: String,
    selected: Boolean,
    accent: Color,
    badgeDot: Boolean = false,
    onClick: () -> Unit,
    icon: @Composable (background: Color) -> Unit
) {
    val shape = RoundedCornerShape(10.dp)
    val fill = if (selected) accent.copy(alpha = 0.16f) else Color.Transparent
    Box(
        modifier = Modifier
            .a11yMinTouchTarget(LocalTalkBackOn.current)
            .size(34.dp)
            .clip(shape)
            .background(fill)
            .then(if (selected) Modifier.border(1.dp, accent, shape) else Modifier)
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center
    ) {
        icon(fill.compositeOver(MaterialTheme.colorScheme.surface))
        if (badgeDot) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .offset(x = (-4).dp, y = 4.dp)
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(accent)
            )
        }
    }
}
