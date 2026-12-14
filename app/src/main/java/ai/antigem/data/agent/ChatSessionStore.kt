package ai.antigem.data.agent

import ai.antigem.domain.model.ChatAttachment
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.ToolCall
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * State of the chat on screen, shared between ChatViewModel and the agent backend that owns the active conversation.
 */
class ChatSessionStore {
    /** Terminal events for the app-managed queue. Other sessions (Teams, Jarvis) have no listener. */
    var onTurnEnded: (ai.antigem.domain.model.AgentKind, String, Boolean, Boolean) -> Unit = { _, _, _, _ -> }
    var onThreadMoved: (ai.antigem.domain.model.AgentKind, String, String) -> Unit = { _, _, _ -> }

    val conversations = MutableStateFlow<List<Conversation>>(emptyList())
    val currentConversation = MutableStateFlow<Conversation?>(null)
    /** The unsent conversation using the shared New Chat draft. */
    val newChatDraftId = MutableStateFlow<String?>(null)
    val messages = MutableStateFlow<List<ChatMessage>>(emptyList())
    val conversationError = MutableStateFlow<String?>(null)
    val userEmail = MutableStateFlow<String?>(null)
    val attachments = MutableStateFlow<List<ChatAttachment>>(emptyList())
    val terminatedToolDialog = MutableStateFlow<Pair<ToolCall, String>?>(null)
}
