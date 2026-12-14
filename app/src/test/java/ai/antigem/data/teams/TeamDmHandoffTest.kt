package ai.antigem.data.teams

import ai.antigem.data.agent.opencode.OpenCodeTranscript
import ai.antigem.data.teams.engine.EngineSession
import ai.antigem.data.teams.run.TurnRunner
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.MessageRole
import ai.antigem.ui.chat.TeamDmHandoff
import ai.antigem.ui.chat.forConversation
import ai.antigem.ui.chat.isEmptyDraft
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class TeamDmHandoffTest {
    private val draft = Conversation(id = "draft", agent = AgentKind.OPENCODE)
    private val prompt = ChatMessage("request", draft.id, MessageRole.USER, "Hello")
    private val pending = TeamDmHandoff(draft.agent, prompt, previousUserId = null)
    private val reply = ChatMessage("reply", "native", MessageRole.ASSISTANT, "Hi")

    @Test fun promptIsVisibleDuringSetupAndBeforeNativeUserEvent() {
        assertEquals(listOf(prompt), pending.display(draft.id, emptyList()))
        val opened = pending.copy(nativeId = "native")
        val preview = prompt.copy(conversationId = "native")
        assertEquals(listOf(preview), opened.display("native", emptyList()))
        val early = listOf(reply)
        assertEquals(listOf(preview, reply), opened.display("native", early))
        assertEquals(listOf(reply), early)
        val complete = listOf(preview.copy(id = "server"), reply)
        assertSame(complete, opened.display("native", complete))
        assertTrue(opened.confirmed("native", complete))
    }

    @Test fun openCodeReplacesAnEmptyInboxEventWithTheStoredPrompt() {
        val transcript = OpenCodeTranscript("native")
        val opened = pending.copy(nativeId = "native")
        fun item(json: String) = Json.parseToJsonElement(json).jsonObject
        transcript.apply("session.inbox.enqueued", item("""{"inboxID":"u","item":{"type":"user"}}"""))
        val inbox = transcript.toChatMessages("native")
        assertFalse(opened.confirmed("native", inbox))
        assertEquals("Hello", opened.display("native", inbox).single().content)
        assertEquals("", inbox.single().content)

        val answer = item("""{"id":"a","type":"assistant","content":[{"type":"text","text":"Hi"}],"time":{"created":2,"completed":3}}""")
        val user = item("""{"id":"u","type":"user","text":"Hello","time":{"created":1}}""")
        transcript.loadHistory(listOf(answer), active = true)
        assertEquals(listOf("Hello", "Hi"), opened.display("native", transcript.toChatMessages("native")).map { it.content })
        transcript.loadHistory(listOf(answer, user), active = false)
        val stored = transcript.toChatMessages("native")
        assertTrue(opened.confirmed("native", stored))
        assertSame(stored, opened.display("native", stored))
        assertEquals(listOf("Hello", "Hi"), stored.map { it.content })
    }

    @Test fun delayedAcceptanceCannotOpenAfterNavigationOrReplacement() {
        assertTrue(pending.canOpen(draft, prompt.id))
        assertFalse(pending.canOpen(draft.copy(id = "other"), prompt.id))
        assertFalse(pending.canOpen(draft.copy(agent = AgentKind.CODEX), prompt.id))
        assertFalse(pending.canOpen(draft, "older request"))
        assertFalse(pending.copy(nativeId = "native").canOpen(draft, prompt.id))
        assertFalse(pending.copy(finished = true).canOpen(draft, prompt.id))
    }

    @Test fun anotherMemberCannotReuseAnInFlightDraft() {
        assertTrue(draft.isEmptyDraft(emptyList(), null))
        assertFalse(draft.isEmptyDraft(emptyList(), pending))
        assertFalse(draft.isEmptyDraft(listOf(prompt), null))
        assertTrue(draft.copy(id = "next").isEmptyDraft(listOf(prompt), pending))
    }

    @Test fun newChatDropsPreviousFeedBeforeBuildingRows() {
        val previous = listOf(prompt, reply.copy(conversationId = draft.id))
        assertTrue(previous.forConversation("next").isEmpty())
        assertTrue(previous.forConversation(null).isEmpty())
        assertTrue(pending.display("next", previous).isEmpty())
        val sent = listOf(prompt.copy(conversationId = "next"))
        assertSame(sent, sent.forConversation("next"))
    }

    @Test fun freshStartThatReusesTheChatRequiresANewUserMessage() {
        val old = prompt.copy(id = "old")
        val same = pending.copy(previousUserId = old.id, nativeId = draft.id)
        assertEquals(listOf(old, prompt), same.display(draft.id, listOf(old)))
        val native = listOf(old, prompt.copy(id = "server"))
        assertSame(native, same.display(draft.id, native))
    }

    private class DelayedSession : EngineSession(AgentKind.OPENCODE, "native") {
        val started = CompletableDeferred<Unit>()
        val accepted = CompletableDeferred<Unit>()
        var sent = false
        override suspend fun sendForDisplay(text: String) {
            started.complete(Unit)
            accepted.await()
            send(text)
        }
        override suspend fun send(text: String) { sent = true }
        override fun snapshot() = Snapshot(false, false, null, "", 0)
        override suspend fun messages() = if (sent) listOf(ChatMessage("a", nativeId, MessageRole.ASSISTANT, "Hi")) else emptyList()
        override suspend fun stop() = Unit
        override fun release() = Unit
    }

    private val timing = TurnRunner.Timing(pollMs = 1, startGraceMs = -1)

    @Test fun screenOpensOnlyAfterAcceptance() = runTest {
        val session = DelayedSession()
        var opened = false
        val result = async { TurnRunner.run(session, "Hello", timing, onSent = { opened = true }) }
        session.started.await()
        assertFalse(opened)
        session.accepted.complete(Unit)
        assertEquals("Hi", result.await().text)
        assertTrue(opened)
    }

    @Test fun rejectionNeverOpensTheChat() = runTest {
        val session = DelayedSession()
        session.accepted.completeExceptionally(IllegalStateException("refused"))
        var opened = false
        val error = runCatching { TurnRunner.run(session, "Hello", timing, onSent = { opened = true }) }.exceptionOrNull()
        assertEquals("refused", error?.message)
        assertFalse(opened)
    }

    @Test fun backgroundTurnUsesOrdinarySend() = runTest {
        val session = DelayedSession()
        assertEquals("Hi", TurnRunner.run(session, "Hello", timing).text)
        assertFalse(session.started.isCompleted)
    }
}
