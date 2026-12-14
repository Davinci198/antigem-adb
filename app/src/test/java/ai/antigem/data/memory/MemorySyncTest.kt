package ai.antigem.data.memory

import ai.antigem.data.agent.codex.CodexTranscript
import ai.antigem.data.memory.MemoryBridgeClient.SyncResult
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import ai.antigem.data.memory.MemoryBridgeClient.Turn
import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.ChatMessage
import ai.antigem.domain.model.Conversation
import ai.antigem.domain.model.MessageRole
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class MemorySyncTest {
    private val chat = Conversation(id = "one", createdAt = 1234L)
    private val prompt = ChatMessage(id = "b", conversationId = chat.id, role = MessageRole.USER, content = "question")
    private val reply = ChatMessage(id = "r", conversationId = chat.id, role = MessageRole.ASSISTANT, content = "answer")
    private val page = listOf(prompt, reply)

    @Test fun disabledHistoryNeverReadsOpenChatOrSendsOrdinaryText() = runBlocking {
        for (kind in AgentKind.entries.filterNot { it == AgentKind.LOCAL }) {
            val c = chat.copy(agent = kind)
            MemorySync.syncWindow(c, false, page, true, { _, _ -> error("read $kind") }, { _, _ -> error("sent $kind") })
            var reads = 0
            MemorySync.syncWindow(c, false, null, true, { tail, _ ->
                assertTrue(tail)
                reads++
                mutableListOf()
            }, { _, _ -> error("sent $kind") })
            assertEquals(1, reads)
        }
    }

    @Test fun memoryBlocksStillWorkAndDoNotIncludePromptsOrThoughts() = runBlocking {
        val block = "```antigem-memory\nfile: note.md\n---\nRemember\n```"
        val msg = reply.copy(content = "<thinking>private</thinking>\n$block")
        var sent = emptyList<Turn>()
        MemorySync.syncWindow(chat, false, page + msg + msg.copy(isStreaming = true), true,
            { _, _ -> error("read") }, { turns, _ -> sent = turns; SyncResult() })
        assertEquals(listOf(Turn("assistant", block)), sent)
    }

    @Test fun savedPageDoesNotReadOlderTurns() = runBlocking {
        val long = (1..100).flatMap { listOf(prompt.copy(id = "u$it"), reply) }
        var sent = emptyList<Turn>()
        MemorySync.syncWindow(chat, true, long, true, { _, _ -> error("read") }, { turns, tail ->
            assertTrue(tail)
            sent = turns
            SyncResult()
        })
        assertEquals(8, sent.size)
        assertEquals("u97", sent.first().id)
    }

    @Test fun largeTurnReadsOnlyToAnchor() = runBlocking {
        var calls = 0
        MemorySync.syncWindow(chat, true, page, true, { tail, anchor ->
            assertFalse(tail)
            assertEquals("a", anchor)
            mutableListOf(Turn("user", "previous", id = "a"), Turn("user", "question", id = "b"))
        }, { _, tail ->
            assertTrue(tail)
            if (++calls == 1) SyncResult(true, "a") else SyncResult()
        })
        assertEquals(2, calls)
    }

    @Test fun codexSummaryRetainsStablePromptAndFinalReply() = runBlocking {
        val turn = Json.parseToJsonElement("""{
            "id":"turn1","status":"completed","items":[
                {"type":"userMessage","id":"prompt1","content":[{"type":"text","text":"Hello"}]},
                {"type":"agentMessage","id":"answer1","text":"Hi"}
            ]}""").jsonObject
        val transcript = CodexTranscript(chat.id)
        transcript.loadHistory(listOf(turn), active = false)
        var saved = emptyList<Turn>()
        MemorySync.syncWindow(chat.copy(agent = AgentKind.CODEX), true,
            transcript.toChatMessages(chat.id, emptySet(), null), true,
            { _, _ -> error("unnecessary read") },
            { turns, _ -> saved = turns; SyncResult() })
        assertEquals(listOf(Turn("user", "Hello", id = "prompt1"), Turn("assistant", "Hi")), saved)
    }

    @Test fun firstSaveDoesNotOverwriteWithPartialScreen() = runBlocking {
        val sent = mutableListOf<List<Turn>>()
        MemorySync.syncWindow(chat, true, page, true, { tail, anchor ->
            assertFalse(tail)
            assertNull(anchor)
            mutableListOf(Turn("user", "older", id = "a"), Turn("user", "question", id = "b"))
        }, { turns, tail ->
            sent += turns
            SyncResult(needFull = tail)
        })
        assertEquals(2, sent.size)
        assertEquals(Turn("user", "older", at = 1234L, id = "a"), sent.last().first())
    }

    @Test fun mixedCaseMemoryFenceSurvivesHistoryOff() = runBlocking {
        val text = "~~~Antigem-Memory\nfile: note.md\n---\nRemember\n~~~"
        var sent = emptyList<Turn>()
        MemorySync.syncWindow(chat, false, listOf(
            reply.copy(content = "before\n$text\nafter"),
            reply.copy(content = "~~~~example\n$text\n~~~~"),
            reply.copy(content = "antigem-memory in ordinary prose")
        ), true,
            { _, _ -> error("read") }, { turns, _ -> sent = turns; SyncResult() })
        assertEquals(listOf(Turn("assistant", text)), sent)
    }

    @Test fun spillReplaysPagesInOrderAndCleansUp() {
        val dir = java.nio.file.Files.createTempDirectory("memory-test").toFile()
        try {
            PagedTurns(dir, 4).use { turns ->
                turns.prepend(listOf(Turn("assistant", "end")))
                turns.prepend(listOf(Turn("user", "שלום", id = "u"), Turn("assistant", "雪")))
                turns.firstAt = 12
                assertTrue(turns.spilled)
                repeat(2) {
                    assertEquals(listOf("שלום", "雪", "end"), turns.map { it.text })
                    assertEquals(Turn("user", "שלום", 12, "u"), turns.first())
                }
            }
            assertTrue(dir.listFiles()!!.isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun transferLimitRejectsOversizeAndAllowsExactSize() {
        assertEquals("abc", MemoryPageInput("abc".byteInputStream(), 3).reader().readText())
        assertThrows(MemoryPageTooLarge::class.java) {
            MemoryPageInput("abcd".byteInputStream(), 3).readBytes()
        }
    }
}
