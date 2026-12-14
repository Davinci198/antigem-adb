package ai.antigem.data.teams

import ai.antigem.data.remote.PromptExpansion
import ai.antigem.data.teams.mcp.TeamHistory
import ai.antigem.data.teams.mcp.TeamHistory.Entry
import ai.antigem.data.teams.mcp.TeamHistory.Query
import ai.antigem.data.teams.run.Persona
import ai.antigem.data.teams.run.TurnNotes
import ai.antigem.data.teams.store.TeamsDb
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.MessageRole
import ai.antigem.ui.teams.insertMention
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class TeamHistoryTest {
    private val alice = Member("alice", "Alice", agent = "CLAUDE", talk = ModelChoice("sonnet"), backupModels = listOf("backup"))
    private val bob = Member("bob", "Bob", agent = "CODEX")
    private val room = TeamChat("group", ChatKind.GROUP, "Design", listOf(alice.id))
    private val privateRoom = TeamChat("side", ChatKind.SIDE, "Private", listOf(bob.id))
    private val dm = TeamSession("old", alice.id, AgentKind.CODEX, "old-native", Place.DM, archived = true, title = "Earlier DM")
    private val sessions = listOf(dm, dm.copy(id = "new", nativeChatId = "new-native", archived = false, freshFrom = dm.id, title = "Current DM"),
        dm.copy(id = "b", memberId = bob.id, nativeChatId = "private"), dm.copy(id = "task", place = Place.TASK),
        dm.copy(id = "helper", place = Place.HELPER))
    private val day = TeamHistory.date("2026-11-10", false)
    private val events = (1..90).map { TeamsDb.LifeLine(it.toLong(), day + it, "Design", "event #$it.", null) }
    private val loaded = mutableListOf<String>()
    private val store = object : TeamHistory.Store {
        override fun title(session: TeamSession) = session.title
        override fun lines(chat: TeamChat, accept: (Entry) -> Boolean) {
            loaded += chat.id
            for (n in 1100 downTo 1) {
                val text = if (n == 5) "Keep the original index" else "message $n"
                if (accept(Entry(n.toString(), day + n, "user", text))) return
            }
        }
        override fun life(memberId: String, accept: (Entry) -> Boolean) {
            loaded += "life:$memberId"
            events.asReversed().any { accept(Entry(it.seq.toString(), it.at, "life", it.text, it.place)) }
        }
        override suspend fun dm(session: TeamSession, accept: (List<ChatMessage>) -> Boolean) {
            loaded += session.id
            fun msg(id: String, text: String, role: MessageRole = MessageRole.USER) =
                ChatMessage(id, session.nativeChatId, role, text, createdAt = day)
            if (session.id != dm.id) {
                accept(listOf(msg("x", "other text")))
                return
            }
            if (accept(listOf(msg("3", "Thanks"), msg("4", "hidden", MessageRole.SUMMARY)))) return
            accept(listOf(msg("1", PromptExpansion.hidden("member token") + "Which database?"),
                msg("2", "<thinking>hidden</thinking><!-- tool_call:1 -->Use SQLite.", MessageRole.ASSISTANT)))
        }
    }
    private fun reader(member: Member = alice, chats: List<TeamChat> = listOf(room, privateRoom)) =
        TeamHistory(member, chats, sessions, store)

    @Test fun oldMatchHasStableRefAndChronologicalContext() = runTest {
        val q = Query(query = "ORIGINAL index", chat = "design", from = day, until = TeamHistory.date("2026-11-10", true))
        val hit = reader().page(q).hits.single()
        assertEquals("user", hit.entry.speaker)
        assertEquals("Design", hit.title)
        assertEquals(day + 5, hit.entry.at)
        val around = reader().page(Query(action = "read", ref = hit.ref, radius = 1))
        assertEquals(listOf("message 4", "Keep the original index", "message 6"), around.hits.map { it.entry.text })
        assertTrue(reader().page(q.copy(from = day + 6)).hits.isEmpty())
    }

    @Test fun recapStillShortAndEarlierLifeIsSearchable() = runTest {
        assertFalse(TurnNotes.sinceLastHere(events, day + 100)!!.contains("event #1."))
        val page = reader().page(Query(action = "life", query = "event #1."))
        assertEquals("event #1.", page.hits.single().entry.text)
        assertEquals(listOf("life:alice"), loaded)
    }

    @Test fun archiveAndCrossPageContextUseOnlyVisibleMessages() = runTest {
        val hit = reader().page(Query(query = "SQLite")).hits.single()
        assertEquals("Earlier DM", hit.title)
        assertEquals("Alice", hit.entry.speaker)
        val around = reader().page(Query(action = "read", ref = hit.ref))
        assertEquals(listOf("Which database?", "Use SQLite.", "Thanks"), around.hits.map { it.entry.text })
        assertEquals(setOf("old", "new", "group"), loaded.toSet())
        assertFalse(TeamHistory.render(around, Query()).contains("native"))
    }

    @Test fun accessIsRecheckedEvenForKnownReferences() = runTest {
        val hit = reader().page(Query(query = "SQLite")).hits.single()
        loaded.clear()
        assertTrue(reader(bob).page(Query(action = "read", ref = hit.ref)).hits.isEmpty())
        assertTrue(reader(bob).page(Query(action = "browse", chat = room.id)).hits.isEmpty())
        assertTrue(reader(chats = emptyList()).page(Query(action = "read", ref = "group:5")).hits.isEmpty())
        assertTrue(reader().page(Query(action = "read", ref = "side:1")).hits.isEmpty())
        assertTrue(loaded.isEmpty())
    }

    @Test fun pagesRespectBoundsAndContinueWithoutRepeats() = runTest {
        val q = Query(action = "browse", chat = room.id, limit = 2)
        val first = reader().page(q)
        val second = reader().page(q.copy(cursor = first.next!!))
        assertEquals(listOf("1100", "1099", "1098", "1097"), (first.hits + second.hits).map { it.entry.key })
        assertTrue(runCatching { reader(bob).page(q.copy(cursor = first.next)) }.isFailure)
        assertTrue(runCatching { reader().page(q.copy(limit = 1000)) }.isFailure)
    }

    @Test fun removedMembershipAndTransferredSessionsInvalidateResults() = runTest {
        val r = reader()
        val chatPage = r.page(Query(query = "original index"))
        assertTrue(r.stillVisible(chatPage, { room }, { null }))
        assertFalse(r.stillVisible(chatPage, { room.copy(memberIds = listOf(bob.id)) }, { null }))
        val dmPage = r.page(Query(query = "SQLite"))
        assertTrue(r.stillVisible(dmPage, { null }, { dm }))
        assertFalse(r.stillVisible(dmPage, { null }, { dm.copy(memberId = bob.id) }))
    }

    @Test fun longMessagesCanBeReadBeyondThePreview() {
        val text = "a".repeat(5999) + "😀 end"
        val hit = TeamHistory.Hit("group:5", "group", "Design", Entry("5", day, "user", text))
        val page = TeamHistory.Page(listOf(hit))
        val q = Query(action = "read", ref = hit.ref)
        assertTrue(TeamHistory.render(page, q).contains("offset=5999"))
        assertTrue(TeamHistory.render(page, q.copy(offset = 5999)).endsWith("😀 end"))
    }

    @Test fun nativeSearchContinuesToOlderSessionsWithoutScanningOtherMembers() = runTest {
        val many = (1..12).map { dm.copy(id = "dm$it", nativeChatId = "chat$it", createdAt = day + it) }
        val r = TeamHistory(alice, emptyList(), many + sessions, store)
        val q = Query(query = "missing")
        var page = r.page(q)
        assertEquals(6, loaded.size)
        while (page.next != null) page = r.page(q.copy(cursor = page.next))
        assertEquals(14, loaded.size)
        assertEquals(14, loaded.distinct().size)
        assertFalse("b" in loaded)
    }

    @Test fun personaAdvertisesHistoryOnlyWithTools() {
        val input = Persona.Input(alice, "", "", "", "", "", emptyList(), emptyMap(), listOf(alice), hasTools = true)
        assertTrue(Persona.build(input).contains("call `team_history`"))
        assertFalse(Persona.build(input.copy(hasTools = false)).contains("team_history"))
    }

    @Test fun dmChoiceIsIndependentOfGroupAndSurvivesProfileChanges() {
        val choice = ModelChoice("selected", "high")
        val session = dm.copy(dmChoice = choice)
        val participant = session.participant(alice.copy(agent = "DSH"))
        assertEquals(AgentKind.CODEX, participant.agentKind)
        assertEquals(choice, participant.talk)
        assertEquals(alice.id, participant.id)
        assertTrue(participant.backupModels.isEmpty())
        assertEquals(alice, session.copy(place = Place.CHAT).participant(alice))
        assertEquals("sonnet", alice.talk.model)
    }

    @Test fun mentionsPlaceCaretAfterOneSpace() {
        for ((before, name, expected) in listOf(Triple("@a", "Alice", "@Alice "), Triple("", "all", "@all "),
                Triple("hello", "Alice", "hello @Alice "))) {
            val value = insertMention(TextFieldValue(before, TextRange(before.length)), name)
            assertEquals(expected, value.text)
            assertEquals(TextRange(expected.length), value.selection)
        }
        val mid = insertMention(TextFieldValue("Hi @al  there", TextRange(5)), "Alice")
        assertEquals("Hi @Alice there", mid.text)
        assertEquals(TextRange(10), mid.selection)
    }
}
