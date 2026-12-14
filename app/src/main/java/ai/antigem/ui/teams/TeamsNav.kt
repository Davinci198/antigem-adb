package ai.antigem.ui.teams

import ai.antigem.data.teams.Member
import ai.antigem.data.teams.TeamCore
import ai.antigem.ui.chat.ChatViewModel
import ai.antigem.ui.chat.isEmptyDraft
import ai.antigem.domain.model.AgentKind
import ai.antigem.ui.components.AppToastHelper
import ai.antigem.ui.components.ChatToastType
import ai.antigem.i18n.L
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/** Ways into the Teams page from elsewhere (a chat's member strip, the pet, notifications later). */
object TeamsNav {
    private val _pageWanted = MutableStateFlow(false)
    val pageWanted: StateFlow<Boolean> = _pageWanted.asStateFlow()
    private val _member = MutableStateFlow<String?>(null)
    /** A member page to show when the Teams page opens (consumed by the page). */
    val member: StateFlow<String?> = _member.asStateFlow()

    private val _editMember = MutableStateFlow<String?>(null)
    /** A member editor to open directly when the Teams page opens (consumed by the page). */
    val editMember: StateFlow<String?> = _editMember.asStateFlow()

    private val _mainChatId = MutableStateFlow<String?>(null)
    /** A group or team chat currently shown directly inside the main ChatScreen (null = normal chat). */
    val mainChatId: StateFlow<String?> = _mainChatId.asStateFlow()

    fun open(memberId: String? = null) {
        _member.value = memberId
        _pageWanted.value = true
    }

    fun openEdit(memberId: String) {
        _editMember.value = memberId
        _pageWanted.value = true
    }

    fun editMemberShown() { _editMember.value = null }

    fun openChatInMain(chatId: String) {
        _mainChatId.value = chatId
    }

    fun closeMainChat() { _mainChatId.value = null }

    fun pageShown() { _pageWanted.value = false }

    private val _chat = MutableStateFlow<String?>(null)
    /** A team chat to show when the Teams page opens (a notification, the pet). */
    val chat: StateFlow<String?> = _chat.asStateFlow()

    fun openChat(chatId: String) {
        _chat.value = chatId
        _pageWanted.value = true
    }

    fun chatShown() { _chat.value = null }

    private val _task = MutableStateFlow<String?>(null)
    /** A task page to show (a task card in a chat). */
    val task: StateFlow<String?> = _task.asStateFlow()

    fun openTask(taskId: String) {
        _task.value = taskId
        _pageWanted.value = true
    }

    fun taskShown() { _task.value = null }

    private val _needs = MutableStateFlow(false)
    /** Show the Needs-you list (a notification, the pet). */
    val needs: StateFlow<Boolean> = _needs.asStateFlow()

    fun openNeeds() {
        _needs.value = true
        _pageWanted.value = true
    }

    fun needsShown() { _needs.value = false }

    private val _viewing = MutableStateFlow<Set<String>>(emptySet())
    /** Team chats on screen now (no notifications for them). */
    val viewingChats: StateFlow<Set<String>> = _viewing.asStateFlow()

    fun viewing(chatId: String) { _viewing.value = _viewing.value + chatId }

    fun notViewing(chatId: String) { _viewing.value = _viewing.value - chatId }

    fun memberShown() { _member.value = null }

    fun showUnsupportedAgent() = AppToastHelper.showToast(L.teams.picker.chooseSupportedAgent, ChatToastType.INFO)

    /** Link the draft without replacing the user's agent, model or typed message. */
    suspend fun startChatWith(vm: ChatViewModel, m: Member): Boolean {
        closeMainChat()
        val cur = vm.currentConversation.value
        val agent = cur?.agent ?: vm.newChatAgent.value
        if (agent == AgentKind.LOCAL) {
            showUnsupportedAgent()
            return false
        }
        if (cur != null && cur.isEmptyDraft(vm.messages.value, vm.dmHandoff.value) && TeamCore.sessionIdOfNative(cur.id) == null) {
            TeamCore.linkEmptyChat(cur.id, m.id)
            return true
        }
        val before = cur?.id
        vm.startNewChat(agent)
        val conv = withTimeoutOrNull(4_000L) {
            vm.currentConversation.first { it != null && it.id != before && it.agent == agent }
        } ?: return false
        TeamCore.linkEmptyChat(conv.id, m.id)
        return true
    }
}
