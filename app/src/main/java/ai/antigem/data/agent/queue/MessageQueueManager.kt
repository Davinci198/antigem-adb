package ai.antigem.data.agent.queue

import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.ChatAttachment
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.*
import kotlinx.serialization.Serializable
import java.util.UUID

@Serializable
data class QueueSettings(
    val enabled: Boolean = true,
    val automatic: Boolean = true,
    val delaySeconds: Int = 1,
    val persist: Boolean = true,
    val pauseOnStop: Boolean = true,
    val pauseOnError: Boolean = true
)

@Serializable
data class QueueKey(val agent: AgentKind, val chat: String, val server: String)

@Serializable
data class PendingMessage(
    val text: String,
    val attachments: List<ChatAttachment>,
    val id: String = UUID.randomUUID().toString(),
    val media: Map<Int, Int> = emptyMap()
)

enum class QueueDecision { SEND, QUEUED, FULL }

enum class QueuePause { USER, STOPPED, ERROR, RESTORED, UNCONFIRMED, STORAGE }

@Serializable
data class ChatQueue(
    val key: QueueKey,
    val items: List<PendingMessage> = emptyList(),
    val automatic: Boolean? = null,
    val paused: QueuePause? = null,
    val sending: String? = null,
    val awaitingTurn: Boolean = true
)

data class QueueTarget(
    val key: QueueKey,
    val busy: Boolean,
    val available: Boolean,
    val failed: Boolean = false,
    val completedHistory: Boolean = false
)

data class QueueView(
    val queue: ChatQueue,
    val automatic: Boolean,
    val canSend: Boolean,
    val available: Boolean
) {
    val autoReady get() = automatic && canSend && queue.paused == null && !queue.awaitingTurn
}

/** Only a positive response from the backend retires the item. A timeout needs human review. */
class QueueDelivery(val message: PendingMessage) {
    internal val result = CompletableDeferred<Boolean>()
    fun accepted() { result.complete(true) }
    fun rejected() { result.complete(false) }
}

interface QueueStorage {
    fun settings(): QueueSettings
    fun configure(settings: QueueSettings)
    suspend fun load(): List<ChatQueue>
    suspend fun save(queues: List<ChatQueue>, persist: Boolean): List<PendingMessage>
    suspend fun read(item: PendingMessage): PendingMessage = item
}

/**
 * Owned by the app's chat VM. All mutations are on its main scope. A send reserves one immutable
 * item before any asynchronous work. The backend gets its own attachments, never the editor's.
 */
class MessageQueueManager(
    private val scope: CoroutineScope,
    private val storage: QueueStorage,
    private val target: () -> QueueTarget?,
    private val deliver: (QueueKey, QueueDelivery) -> Unit,
    private val storageError: () -> Unit
) {
    private val prefs = MutableStateFlow(storage.settings())
    val settings = prefs.asStateFlow()
    private val queues = mutableMapOf<QueueKey, ChatQueue>()
    private val visible = MutableStateFlow<QueueView?>(null)
    val view = visible.asStateFlow()
    private var open: QueueKey? = null
    private var returning = false
    private var editing: String? = null
    private var loaded = false
    private val forgotten = mutableSetOf<QueueKey>()
    private val writes = Channel<Unit>(Channel.CONFLATED)
    private var timer: Job? = null
    private val mediaRead = Mutex()

    init {
        scope.launch {
            val restored = try {
                storage.load()
            } catch (e: java.io.IOException) {
                storageError()
                emptyList()
            }
            if (prefs.value.persist) for (q in restored) {
                if (q.key in forgotten || q.items.isEmpty()) continue
                val added = queues[q.key]?.items.orEmpty()
                queues[q.key] = q.copy(
                    items = q.items + added, sending = null, awaitingTurn = false,
                    paused = if (q.sending != null) QueuePause.UNCONFIRMED else QueuePause.RESTORED
                )
            }
            forgotten.clear()
            loaded = true
            refresh()
            for (signal in writes) {
                val snapshot = queues.values.toList()
                try {
                    val staged = storage.save(snapshot, prefs.value.persist).associateBy { it.id }
                    // Edits may have happened while writing. Only swap the immutable attachment payloads.
                    if (staged.isNotEmpty()) {
                        queues.entries.forEach { entry ->
                            val q = entry.value
                            entry.setValue(q.copy(items = q.items.map { item ->
                                staged[item.id]?.copy(text = item.text) ?: item
                            }))
                        }
                        refresh()
                    }
                } catch (e: java.io.IOException) {
                    storageError()
                    queues.keys.toList().forEach { key ->
                        queues[key]?.let { queues[key] = it.copy(paused = QueuePause.STORAGE) }
                    }
                    refresh()
                }
            }
        }
    }

    fun configure(value: QueueSettings) {
        val old = prefs.value
        prefs.value = value.copy(delaySeconds = value.delaySeconds.coerceIn(0, 10))
        storage.configure(prefs.value)
        if (value.automatic != old.automatic || !value.enabled) {
            queues.keys.toList().forEach { key -> queues[key] = queues.getValue(key).copy(automatic = null) }
        }
        timer?.cancel()
        changed()
    }

    /** Called by the composer before expansion, uploads have already finished. */
    fun enqueueIfNeeded(text: String, attachments: List<ChatAttachment>): QueueDecision {
        if (!prefs.value.enabled || (text.isBlank() && attachments.isEmpty())) return QueueDecision.SEND
        val t = target() ?: return QueueDecision.SEND
        val q = queues[t.key]
        if (q == null && !t.busy) return QueueDecision.SEND
        if (!loaded || attachments.size > 32) return QueueDecision.FULL
        val item = PendingMessage(text, attachments.toList())
        val current = q ?: ChatQueue(t.key)
        val next = current.copy(items = current.items + item)
        if (!fits(next)) return QueueDecision.FULL
        queues[t.key] = next
        changed()
        return QueueDecision.QUEUED
    }

    private fun fits(q: ChatQueue) = QueueLimits.valid(queues.values.filter { it.key != q.key } + q)

    private fun changed() {
        writes.trySend(Unit)
        refresh()
    }

    /** Re-read the selected backend, including on the last instruction before dispatch. */
    fun refresh() {
        if (queues.isEmpty()) {
            visible.value = null
            timer?.cancel()
            return
        }
        val t = target()
        if (open != t?.key) {
            open = t?.key
            editing = null
            returning = t?.busy != true
        }
        var q = queues[t?.key]
        if (t == null || q == null) {
            returning = false
            visible.value = null
            timer?.cancel()
            return
        }
        // Detached chats can miss the terminal event. Only a loaded, finished reply is evidence.
        if (returning && t.available && !t.busy) {
            returning = false
            if ((t.completedHistory || t.failed) && q.awaitingTurn && q.sending == null) {
                q = q.copy(awaitingTurn = false, paused = if (t.failed && prefs.value.pauseOnError) QueuePause.ERROR else q.paused)
                queues[t.key] = q
            }
        }
        val v = QueueView(q, prefs.value.enabled && (q.automatic ?: prefs.value.automatic),
            loaded && t.available && !t.busy && q.sending == null && editing == null, t.available)
        val previous = visible.value
        visible.value = v
        if (!v.autoReady) {
            timer?.cancel()
        } else if (timer?.isActive != true || previous?.queue?.items?.firstOrNull() != q.items.first()) {
            timer?.cancel()
            val item = q.items.first()
            timer = scope.launch {
                // Always allow the backend's terminal event and the last transcript frame to settle.
                delay(maxOf(250L, prefs.value.delaySeconds * 1000L))
                if (visible.value?.autoReady == true && queues[t.key]?.items?.firstOrNull() == item)
                    send(t.key, item.id, auto = true)
            }
        }
    }

    fun finished(agent: AgentKind, chat: String, failed: Boolean = false, stopped: Boolean = false) {
        val key = queues.keys.singleOrNull { it.agent == agent && it.chat == chat } ?: return
        val q = queues.getValue(key)
        val reason = when {
            stopped && prefs.value.pauseOnStop -> QueuePause.STOPPED
            !stopped && failed && prefs.value.pauseOnError -> QueuePause.ERROR
            else -> null
        }
        queues[key] = q.copy(awaitingTurn = false, paused = q.paused ?: reason)
        changed()
    }

    fun rekey(agent: AgentKind, old: String, new: String) {
        val key = queues.keys.singleOrNull { it.chat == old && it.agent == agent } ?: return
        val moved = key.copy(chat = new)
        val q = queues.remove(key) ?: return
        queues[moved] = q.copy(key = moved, items = q.items + queues[moved]?.items.orEmpty())
        changed()
    }

    fun forget(key: QueueKey) {
        if (!loaded) forgotten += key
        queues.remove(key)
        changed()
    }

    private fun update(key: QueueKey, action: (ChatQueue) -> ChatQueue) {
        val q = queues[key] ?: return
        val next = action(q)
        if (next.items.isEmpty()) queues.remove(key) else queues[key] = next
        changed()
    }

    fun mode(key: QueueKey, automatic: Boolean) = update(key) { it.copy(automatic = automatic) }
    fun pause(key: QueueKey, pause: Boolean) = update(key) {
        if (pause) it.copy(paused = QueuePause.USER)
        else it.copy(paused = null, awaitingTurn = target()?.busy == true)
    }

    fun editing(id: String?) {
        editing = id
        refresh()
    }

    fun edit(key: QueueKey, id: String, text: String): Boolean {
        val q = queues[key] ?: return false
        val next = q.copy(items = q.items.map {
            if (it.id == id && id != q.sending && (text.isNotBlank() || it.attachments.isNotEmpty())) it.copy(text = text)
            else it
        })
        if (!fits(next)) return false
        update(key) { next }
        return true
    }

    fun remove(key: QueueKey, id: String? = null) = update(key) { q ->
        q.copy(items = q.items.filter { it.id == q.sending || (id != null && it.id != id) })
    }

    fun move(key: QueueKey, id: String, delta: Int) = update(key) { q ->
        val from = q.items.indexOfFirst { it.id == id }
        val to = from + delta
        if (from < 0 || to !in q.items.indices || q.sending != null) q
        else q.copy(items = q.items.toMutableList().apply { add(to, removeAt(from)) })
    }

    fun send(key: QueueKey, id: String, auto: Boolean = false) {
        val t = target() ?: return
        val q = queues[key] ?: return
        if (!loaded || key != t.key || t.busy || !t.available || q.sending != null || editing != null) return
        if (auto && (visible.value?.autoReady != true || q.items.first().id != id)) return
        val item = q.items.firstOrNull { it.id == id } ?: return
        queues[key] = q.copy(sending = id, awaitingTurn = true)
        changed()
        scope.launch {
            val message = try {
                mediaRead.withLock { storage.read(item) }
            } catch (e: java.io.IOException) {
                storageError()
                update(key) { it.copy(sending = null, paused = QueuePause.STORAGE) }
                return@launch
            }
            val current = queues[key] ?: return@launch
            val now = target()
            if (now?.key != key || now.busy || !now.available ||
                (auto && (current.paused != null || !prefs.value.enabled || !(current.automatic ?: prefs.value.automatic)))) {
                update(key) { it.copy(sending = null, awaitingTurn = now?.busy == true) }
                return@launch
            }
            val delivery = QueueDelivery(message)
            try {
                deliver(key, delivery)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                delivery.rejected()
            }
            val accepted = withTimeoutOrNull(120_000) { delivery.result.await() }
            // Codex may have replaced the temporary chat id while starting a thread.
            val actual = queues.values.firstOrNull { it.sending == id }?.key ?: return@launch
            update(actual) {
                if (accepted == true) it.copy(sending = null, items = it.items.filterNot { m -> m.id == id })
                else it.copy(sending = null, paused = QueuePause.UNCONFIRMED, awaitingTurn = false)
            }
        }
    }
}
