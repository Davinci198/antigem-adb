package ai.antigem.ui.components

import ai.antigem.data.agent.queue.*
import ai.antigem.i18n.L
import ai.antigem.theme.AppColors
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Local follow-ups stay separate from any messages already owned by the agent. */
@Composable
internal fun AppQueueCard(manager: MessageQueueManager, view: QueueView, enabled: Boolean) {
    val q = view.queue
    val key = q.key
    var collapsed by remember(key) { mutableStateOf(false) }
    var menu by remember(key) { mutableStateOf(false) }
    var clear by remember(key) { mutableStateOf(false) }
    var edit by remember(key) { mutableStateOf<PendingMessage?>(null) }
    var drag by remember(key) { mutableStateOf<String?>(null) }
    val paused = q.paused != null
    val accent = if (paused) AppColors.warning else MaterialTheme.colorScheme.primary
    val count = q.items.size
    val talkBack = rememberTalkBackOn()
    val button = Modifier.a11yMinTouchTarget(talkBack).size(36.dp)
    DisposableEffect(manager, key, edit, clear, drag, menu) {
        manager.editing(edit?.id ?: drag ?: if (clear || menu) "options" else null)
        onDispose { manager.editing(null) }
    }
    Surface(
        Modifier.fillMaxWidth().padding(bottom = 6.dp),
        shape = RoundedCornerShape(18.dp), color = AppColors.card,
        border = BorderStroke(1.dp, accent.copy(alpha = 0.24f))
    ) {
        Column(Modifier.padding(horizontal = 8.dp, vertical = 4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Row(Modifier.weight(1f).clickable { collapsed = !collapsed }.padding(vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Icon(if (collapsed) Icons.Rounded.KeyboardArrowDown else Icons.Rounded.KeyboardArrowUp,
                        if (collapsed) L.queue.expand else L.queue.collapse, tint = accent)
                    Text(if (count == 1) L.components.queuedMessagesCard.n1QueuedMessage
                        else L.components.queuedMessagesCard.messagescountQueuedMessages(count),
                        fontSize = 13.sp, fontWeight = FontWeight.SemiBold, maxLines = 1,
                        overflow = TextOverflow.Ellipsis, modifier = Modifier.semantics { heading() })
                }
                if (enabled) {
                    Surface(onClick = { manager.mode(key, !view.automatic) },
                        shape = RoundedCornerShape(10.dp), color = accent.copy(alpha = 0.12f)) {
                        Text(if (view.automatic) L.queue.auto else L.queue.manual,
                            Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                            fontSize = 12.sp, color = accent, fontWeight = FontWeight.SemiBold)
                    }
                    if (view.automatic) IconButton({ manager.pause(key, !paused) }, button) {
                        Icon(if (paused) Icons.Rounded.PlayArrow else Icons.Rounded.Pause,
                            if (paused) L.queue.resume else L.common.pause, Modifier.size(19.dp), tint = accent)
                    }
                }
                Box {
                    IconButton({ menu = true }, button) {
                        Icon(Icons.Rounded.MoreVert, L.queue.options, Modifier.size(18.dp))
                    }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        DropdownMenuItem(text = { Text(L.queue.clear) },
                            onClick = { menu = false; clear = true }, leadingIcon = { Icon(Icons.Rounded.Delete, null) })
                    }
                }
            }
            val status = when {
                q.sending != null -> L.queue.sending
                q.paused == QueuePause.UNCONFIRMED -> L.queue.unconfirmed
                q.paused == QueuePause.STORAGE -> L.queue.storageError
                q.paused == QueuePause.RESTORED -> L.queue.restored
                q.paused == QueuePause.STOPPED -> L.queue.stopped
                q.paused == QueuePause.ERROR -> L.queue.failed
                paused && view.automatic -> L.queue.paused
                !view.available -> L.queue.offline
                !view.canSend -> L.queue.waiting
                !view.automatic -> L.queue.ready
                q.awaitingTurn -> L.queue.held
                else -> L.queue.next
            }
            Text(status, Modifier.padding(start = 6.dp, bottom = 5.dp).semantics { liveRegion = LiveRegionMode.Polite },
                color = if (paused) accent else AppColors.textSecondary, fontSize = 12.sp, lineHeight = 15.sp)
            if (!collapsed) LazyColumn(Modifier.heightIn(max = 168.dp)) {
                itemsIndexed(q.items, key = { _, item -> item.id }) { index, item ->
                    val sending = item.id == q.sending
                    val label = item.text.take(180).replace('\n', ' ').trim()
                    Row(Modifier.fillMaxWidth().heightIn(min = 46.dp), verticalAlignment = Alignment.CenterVertically) {
                        if (count > 1 && q.sending == null) {
                            Icon(Icons.Rounded.DragIndicator, L.queue.drag,
                                Modifier.width(30.dp).height(46.dp).pointerInput(item.id) {
                                    var distance = 0f
                                    val step = 46.dp.toPx()
                                    detectVerticalDragGestures(
                                        onDragStart = { drag = item.id; distance = 0f },
                                        onDragCancel = { drag = null }, onDragEnd = { drag = null }
                                    ) { change, dy ->
                                        change.consume()
                                        distance += dy
                                        if (kotlin.math.abs(distance) >= step * 0.75f) {
                                            val direction = if (distance > 0) 1 else -1
                                            manager.move(key, item.id, direction)
                                            distance -= direction * step
                                        }
                                    }
                                }.semantics {
                                    customActions = buildList {
                                        if (index > 0) add(CustomAccessibilityAction(L.queue.moveUp) { manager.move(key, item.id, -1); true })
                                        if (index < count - 1) add(CustomAccessibilityAction(L.queue.moveDown) { manager.move(key, item.id, 1); true })
                                    }
                                }.padding(4.dp), tint = if (drag == item.id) accent else AppColors.textSecondary)
                        }
                        Column(Modifier.weight(1f).clickable(enabled = !sending, onClickLabel = L.queue.edit) { edit = item }
                            .padding(horizontal = 6.dp, vertical = 4.dp)) {
                            if (label.isNotBlank()) Text(label, fontSize = 13.sp, lineHeight = 17.sp, maxLines = 2,
                                overflow = TextOverflow.Ellipsis, color = if (drag == item.id) accent else AppColors.onBackground)
                            if (item.attachments.isNotEmpty()) Text(
                                L.components.queuedMessagesCard.attachmentsCount(item.attachments.size),
                                fontSize = 12.sp, color = AppColors.textSecondary)
                        }
                        if (sending) CircularProgressIndicator(Modifier.padding(10.dp).size(16.dp), strokeWidth = 2.dp)
                        else {
                            IconButton({ edit = item }, button) {
                                Icon(Icons.Rounded.Edit, L.queue.edit, Modifier.size(16.dp), tint = AppColors.textSecondary)
                            }
                            IconButton({ manager.send(key, item.id) }, button, enabled = view.canSend) {
                                Icon(Icons.Rounded.ArrowUpward, L.components.queuedMessagesCard.sendNowValue(label.take(60)), Modifier.size(19.dp))
                            }
                            IconButton({ manager.remove(key, item.id) }, button) {
                                Icon(Icons.Rounded.Close, L.components.queuedMessagesCard.deleteValue(label.take(60)),
                                    Modifier.size(17.dp), tint = AppColors.textSecondary)
                            }
                        }
                    }
                }
            }
        }
    }
    if (clear) AlertDialog(
        onDismissRequest = { clear = false }, title = { Text(L.queue.clear) }, text = { Text(L.queue.confirmClear) },
        confirmButton = { TextButton({ manager.remove(key); clear = false }) { Text(L.common.delete) } },
        dismissButton = { TextButton({ clear = false }) { Text(L.common.cancel) } }
    )
    edit?.let { item ->
        var text by remember(item.id) { mutableStateOf(item.text) }
        AlertDialog(
            onDismissRequest = { edit = null }, title = { Text(L.queue.edit) },
            text = {
                Column {
                    OutlinedTextField(text, { text = it }, minLines = 2, maxLines = 8)
                    if (item.attachments.isNotEmpty()) Text(item.attachments.joinToString { it.name }, maxLines = 2,
                        overflow = TextOverflow.Ellipsis, fontSize = 12.sp)
                }
            },
            confirmButton = {
                TextButton({ if (manager.edit(key, item.id, text.trim())) edit = null
                    else AppToastHelper.showToast(L.queue.full, ChatToastType.ERROR) },
                    enabled = text.isNotBlank() || item.attachments.isNotEmpty()) { Text(L.common.save) }
            },
            dismissButton = { TextButton({ edit = null }) { Text(L.common.cancel) } }
        )
    }
}
