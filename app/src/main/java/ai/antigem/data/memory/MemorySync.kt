package ai.antigem.data.memory

import ai.antigem.data.agent.ChatCompletionMonitor
import ai.antigem.data.checkpoint.ProjectCheckpoints
import ai.antigem.data.files.AttachedFiles
import ai.antigem.data.jarvis.JarvisPreferences
import ai.antigem.data.memory.MemoryBridgeClient.SyncResult
import ai.antigem.data.memory.MemoryBridgeClient.Turn
import ai.antigem.data.remote.PromptExpansion
import ai.antigem.data.remote.services.AgyConversationService
import ai.antigem.domain.chat.TrajectoryEngine
import ai.antigem.domain.chat.VoiceTurn
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.MessageRole
import ai.antigem.ui.chat.ChatViewModel
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.combine

/** Apply memory blocks after a turn or on open. History is opt-in. Serialize reads as well as
 * uploads so several background completions cannot hold multiple transcripts at once. */
object MemorySync {
    private const val TAG = "AgentMemory"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Mutex()
    private var started = false
    private lateinit var vm: ChatViewModel
    private val rewinds = java.util.Collections.synchronizedMap(object : LinkedHashMap<String, Boolean>() {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Boolean>?) = size > 64
    })

    fun onRewind(id: String) {
        if (AgentMemory.saveHistory.value && id.isNotBlank()) rewinds[id] = true
    }
    private val thought = Regex("<!--\\s*thought[^>]*-->[\\s\\S]*?(<!--\\s*/thought\\s*-->|$)")
    private val thoughtTag = Regex("<thought>[\\s\\S]*?</thought>", RegexOption.IGNORE_CASE)
    private val thinkingTag = Regex("<thinking>[\\s\\S]*?</thinking>", RegexOption.IGNORE_CASE)
    private val errorCard = Regex("<!--\\s*error[^>]*-->[\\s\\S]*?<!--\\s*/error\\s*-->")
    private val trailingSpace = Regex("[ \t]+\n")
    private val extraLines = Regex("\n{3,}")
    private val comment = Regex("<!--[\\s\\S]*?-->")

    @Synchronized
    fun start(viewModel: ChatViewModel) {
        if (started) return
        started = true
        vm = viewModel
        // a turn finished (any agent, on screen or not); the agents reload their messages right after, so wait a bit
        scope.launch {
            ChatCompletionMonitor.events.collect { c ->
                scope.launch {
                    delay(1_500)
                    sync(c)
                }
            }
        }
        // a chat opened on screen: catch up on turns that finished while the app was closed
        scope.launch {
            vm.currentConversation.map { it?.id }.distinctUntilChanged().collectLatest { id ->
                if (id.isNullOrBlank()) return@collectLatest
                delay(2_500) // its messages load first
                vm.currentConversation.value?.takeIf { it.id == id }?.let { sync(it) }
            }
        }
    }

    suspend fun sync(c: Conversation) {
        if (c.agent == AgentKind.LOCAL || c.id.isBlank() || JarvisPreferences.isJarvisChat(c.id)) return
        if (!AgentMemory.isOnFor(c.agent)) return
        // Await the actual final screen, even on a slow connection. A chat
        // switch cancels the open observer and releases background completions.
        if (vm.currentConversation.value?.id == c.id) {
            combine(vm.currentConversation, vm.screenFeed) { current, feed ->
                current?.id != c.id || (!feed.loading && feed.messages.isNotEmpty() &&
                    feed.messages.asReversed().all { it.conversationId == c.id && !it.isStreaming })
            }.first { it }
        }
        try {
            lock.withLock { syncLocked(c) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "chat ${c.id} not sent to the bridge: ${e.message}")
        }
    }

    private suspend fun syncLocked(c: Conversation) {
        if (!AgentMemory.isOnFor(c.agent)) return
        val history = AgentMemory.saveHistory.value
        val open = vm.currentConversation.value?.let { it.id == c.id && it.agent == c.agent } == true
        val feed = vm.screenFeed.value
        val shown = if (open) feed.messages else null
        // Never use an interim disk tail or the previous conversation as a snapshot.
        if (shown != null && (feed.loading || shown.isEmpty() || shown.any { it.conversationId != c.id })) return
        val project = ProjectCheckpoints.pathOf(c.workspaceUri)
        val title = PromptExpansion.cleanTitle(c.title)
        var revision: String? = null
        val bridge = ai.antigem.data.preferences.AuthPreferences.currentBridgeHttpUrl
        val rewind = rewinds.containsKey(c.id)
        suspend fun send(turns: List<Turn>, tail: Boolean): SyncResult {
            fun enabled() = AgentMemory.isOnFor(c.agent) && history == AgentMemory.saveHistory.value &&
                bridge == ai.antigem.data.preferences.AuthPreferences.currentBridgeHttpUrl
            if (turns.isEmpty() || !enabled()) return SyncResult()
            var result = MemoryBridgeClient.sync(project, c.agent, c.id, title, history, turns, tail, revision, rewind)
            revision = result.revision
            if (result.replace && revision != null && enabled()) {
                // A stream or chat switch may have superseded the screen
                // while the bridge was checking the last saved exchange.
                if (open && (vm.currentConversation.value?.id != c.id ||
                        vm.screenFeed.value.messages !== shown)) return SyncResult()
                result = MemoryBridgeClient.sync(project, c.agent, c.id, title, history, turns, tail, revision, rewind)
            }
            if (rewind && history && !result.needFull) rewinds.remove(c.id)
            return result
        }

        val pages = mutableListOf<PagedTurns>()
        try {
            syncWindow(c, history, shown, history && open && vm.hasOlderMessages(c.id),
                read = { tail, anchor -> read(c, tail, blocksOnly = !history, anchor = anchor, pages = pages) },
                send = ::send,
                spool = { PagedTurns(vm.getApplication<android.app.Application>().cacheDir).also { pages.add(it) } })
        } finally {
            pages.forEach { it.close() }
        }
    }

    /** A null screen means a background chat. A partial screen can only go to the overlap endpoint. */
    internal suspend fun syncWindow(
        c: Conversation,
        history: Boolean,
        shown: List<ChatMessage>?,
        hasOlder: Boolean,
        read: suspend (tailOnly: Boolean, anchor: String?) -> List<Turn>,
        send: suspend (turns: List<Turn>, tail: Boolean) -> SyncResult,
        spool: (() -> PagedTurns)? = null
    ) {
        fun screen(messages: List<ChatMessage>): List<Turn> {
            if (spool == null || messages.sumOf { it.content.length.toLong() } <= 512 * 1024) return turnsOf(messages)
            val stored = spool()
            for (message in messages) turnsOf(listOf(message)).forEach { stored.append(it) }
            return stored
        }
        if (!history) {
            // Don't even clean prompts, tool markers or thoughts unless a reply might contain a block.
            val candidates = shown?.let { turnsOf(it, blocksOnly = true) } ?: read(true, null)
            if (candidates.isNotEmpty()) send(candidates, false)
            return
        }

        if (shown?.any { it.isStreaming } == true) return
        val complete = shown != null && !hasOlder
        // Keep a few complete exchanges for the bridge to match, even if the screen has hundreds.
        var prompts = 0
        val start = shown?.indexOfLast { it.role == MessageRole.USER && ++prompts == 4 }?.coerceAtLeast(0) ?: 0
        var snapshot: List<Turn>? = null
        if (!complete || start > 0) {
            val recent = if (shown != null) screen(shown.subList(start, shown.size)) else read(true, null)
            if (recent.isNotEmpty()) {
                val result = send(recent, true)
                if (!result.needFull) return
                // The newest page can be just one large turn. Stop paging as soon as the
                // saved prompt is found. The bridge still verifies its entire exchange.
                val anchor = result.anchorId
                if (!complete && anchor != null) {
                    val overlap = read(false, anchor)
                    if (overlap.firstOrNull()?.id == anchor || (c.agent == AgentKind.AGY && overlap.any { it.id == anchor })) {
                        if (!send(overlap, true).needFull) return
                    } else if (c.agent != AgentKind.AGY) {
                        snapshot = overlap // exhausted every page without finding it (rewind)
                    }
                }
            }
        }
        // First save, rewind, undo, or pre-incremental bridge.
        val all = snapshot ?: if (complete) screen(checkNotNull(shown)) else read(false, null)
        if (all.isNotEmpty()) {
            if (all is PagedTurns) {
                all.firstAt = c.createdAt
                send(all, false)
            } else {
                val dated = all.toMutableList()
                dated[0] = all.first().copy(at = c.createdAt)
                send(dated, false)
            }
        }
    }

    /** Undo invalidates the saved digest so the history note will be rendered again. */
    fun refreshOpenChat() {
        if (!started) return
        val c = vm.currentConversation.value ?: return
        scope.launch { sync(c) }
    }

    /** A deleted chat's history file goes too (also with memory off: it must not come back when memory is turned on). */
    fun onChatDeleted(chatId: String) {
        rewinds.remove(chatId)
        if (chatId.isBlank()) return
        scope.launch { MemoryBridgeClient.deleteHistory(chatId).onFailure { Log.w(TAG, "history of $chatId not deleted: ${it.message}") } }
    }

    private suspend fun read(c: Conversation, tailOnly: Boolean, blocksOnly: Boolean = false, anchor: String? = null, pages: MutableList<PagedTurns>): List<Turn> {
        if (c.agent == AgentKind.AGY) {
            val count = vm.allConversations.value.firstOrNull { it.id == c.id }?.stepCount?.takeIf { it > 0 } ?: c.stepCount
            val offset = if (tailOnly) (count - 60).coerceAtLeast(0)
                else anchor?.removePrefix("user_${c.id}_")?.toIntOrNull()?.takeIf { it in 1 until count } ?: 0
            val turns = PagedTurns(vm.getApplication<android.app.Application>().cacheDir)
            pages += turns
            val reply = StringBuilder()
            fun flush() {
                if (reply.isNotEmpty() && (!blocksOnly || reply.contains("antigem-memory", ignoreCase = true))) {
                    visibleReply(reply.toString(), blocksOnly).takeIf { it.isNotBlank() }?.let { turns.append(Turn("assistant", it)) }
                }
                reply.clear()
            }
            AgyConversationService.instance.memorySteps(c.id, offset, tailOnly, count) { i, step ->
                step.user_input?.let { input ->
                    flush()
                    if (!blocksOnly) {
                        val raw = TrajectoryEngine.extractUserText(input)
                        val text = userText(VoiceTurn.displayText(raw, input.tags))
                        if (text.isNotBlank()) turns.append(Turn("user", text, id = "user_${c.id}_$i"))
                    }
                }
                step.planner_response?.response?.takeIf { it.isNotBlank() }?.let {
                    check(reply.length.toLong() + it.length <= 8L * 1024 * 1024) { "Memory reply exceeds 8 Mi characters" }
                    reply.append(it.trim()).append("\n\n")
                }
            }
            flush()
            return turns
        }
        val result = PagedTurns(vm.getApplication<android.app.Application>().cacheDir)
        pages += result
        vm.memoryPages(c, tailOnly) { messages ->
            val page = turnsOf(messages, blocksOnly)
            val index = if (anchor == null) -1 else page.indexOfLast { it.id == anchor }
            result.prepend(if (index > 0) page.drop(index) else page)
            index >= 0
        }
        return result
    }

    /** The user's messages as typed and the replies as shown (no thinking, tool calls, error cards or hidden blocks). */
    private fun turnsOf(messages: List<ChatMessage>, blocksOnly: Boolean = false): MutableList<Turn> {
        val out = mutableListOf<Turn>()
        for (m in messages) {
            if (m.isStreaming) continue
            if (blocksOnly && (m.role != MessageRole.ASSISTANT || !m.content.contains("antigem-memory", ignoreCase = true))) continue
            val turn = when (m.role) {
                MessageRole.USER -> userText(m.content).takeIf { it.isNotBlank() }?.let { Turn("user", it, id = m.id) }
                MessageRole.ASSISTANT -> visibleReply(m.content, blocksOnly).takeIf { it.isNotBlank() }?.let { Turn("assistant", it) }
                MessageRole.SUMMARY -> (m.contextSummary ?: m.content).trim().takeIf { it.isNotBlank() }?.let { Turn("summary", it) }
                else -> null
            }
            if (turn != null) out += turn
        }
        return out
    }

    private fun userText(raw: String): String =
        PromptExpansion.collapse(AttachedFiles.extract(raw, "memory").first).trim()

    // Match the bridge's top-level fence rules. When history is off, the
    // rest of the reply (including examples inside larger fences) stays local.
    private fun visibleReply(raw: String, blocksOnly: Boolean): String {
        val text = replyText(raw)
        if (!blocksOnly) return text
        val blocks = StringBuilder()
        var marker = ' '
        var width = 0
        var start = -1
        var offset = 0
        for (line in text.splitToSequence('\n')) {
            val trimmed = line.trimStart(' ')
            val ch = trimmed.firstOrNull()
            if (line.length - trimmed.length <= 3 && (ch == '`' || ch == '~')) {
                var n = 1
                while (n < trimmed.length && trimmed[n] == ch) n++
                if (width == 0 && n >= 3) {
                    val info = trimmed.substring(n).trim()
                    if (ch != '`' || '`' !in info) {
                        marker = ch
                        width = n
                        val language = info.takeWhile { !it.isWhitespace() }
                        start = if (language.equals("antigem-memory", ignoreCase = true)) offset else -1
                    }
                } else if (width > 0 && ch == marker && n >= width && trimmed.substring(n).isBlank()) {
                    if (start >= 0) {
                        if (blocks.isNotEmpty()) blocks.append('\n')
                        blocks.append(text, start, offset + line.length)
                    }
                    width = 0
                }
            }
            offset += line.length + 1
        }
        return blocks.toString()
    }

    private fun replyText(raw: String): String {
        var s = PromptExpansion.collapse(raw)
        s = errorCard.replace(s, "")
        s = thought.replace(s, "")
        s = thoughtTag.replace(s, "")
        s = thinkingTag.replace(s, "")
        s = comment.replace(s, "")
        return s.replace(trailingSpace, "\n").replace(extraLines, "\n\n").trim()
    }
}
