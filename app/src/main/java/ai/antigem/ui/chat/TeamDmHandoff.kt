package ai.antigem.ui.chat

import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.MessageRole

/** Conversation and transcript changes reach Compose independently. Backends emit one chat per list. */
internal fun List<ChatMessage>.forConversation(id: String?): List<ChatMessage> =
    if (isEmpty() || (first().conversationId == id && last().conversationId == id)) this else emptyList()

/** The native feed is still empty while the first message is being sent by Teams. */
internal fun Conversation.isEmptyDraft(messages: List<ChatMessage>, pending: TeamDmHandoff?): Boolean =
    title == "New Chat" && pending?.owns(this) != true && messages.forConversation(id).isEmpty()

/**
 * The first DM turn runs on a private backend. Keep its user bubble on screen while the
 * backend starts and while the native transcript loads. Never put it in history or ChatTails.
 */
internal data class TeamDmHandoff(
    val agent: AgentKind,
    val prompt: ChatMessage,
    val previousUserId: String?,
    val fromComposer: Boolean = true,
    val nativeId: String? = null,
    val finished: Boolean = false
) {
    val originId get() = prompt.conversationId

    fun owns(chat: Conversation?): Boolean =
        chat?.agent == agent && (chat.id == originId || chat.id == nativeId)

    fun canOpen(chat: Conversation?, requestId: String): Boolean =
        prompt.id == requestId && nativeId == null && !finished && owns(chat)

    private fun nativeUser(id: String, messages: List<ChatMessage>): ChatMessage? {
        if (id != nativeId) return null
        return messages.lastOrNull { it.role == MessageRole.USER }
            ?.takeIf { it.conversationId == id && (id != originId || it.id != previousUserId) }
    }

    private fun ChatMessage.hasBody() = content.isNotBlank() || attachments.isNotEmpty()

    fun confirmed(id: String, messages: List<ChatMessage>) = nativeUser(id, messages)?.hasBody() == true

    fun display(id: String, messages: List<ChatMessage>): List<ChatMessage> {
        val rows = messages.forConversation(id)
        if (id != originId && id != nativeId) return rows
        val user = nativeUser(id, rows)
        if (user != null) {
            // An inbox event can precede its text. Fill that row until the stored message arrives.
            if (user.hasBody()) return rows
            return rows.map { if (it === user) user.copy(content = prompt.content, attachments = prompt.attachments) else it }
        }
        // In a fresh start the old chat can stay visible until the new topic is ready.
        return if (id == originId) rows + prompt else listOf(prompt.copy(conversationId = id)) + rows
    }
}
