package ai.antigem.data.agent.queue

import ai.antigem.domain.model.AgentKind
import ai.antigem.domain.model.ChatAttachment
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.IOException

class QueueFilesTest {
    @get:Rule val temp = TemporaryFolder()
    private val key = QueueKey(AgentKind.DSH, "id", "local")
    private fun files() = object : QueueFiles(temp.root) {
        var prefs = QueueSettings()
        override fun settings() = prefs
        override fun configure(settings: QueueSettings) { prefs = settings }
    }
    private fun media() = temp.root.listFiles()!!.filter { it.extension == "b64" }

    @Test fun largePayloadsStayOutOfIndexAndAreLoadedIndividually() = runTest {
        val disk = files()
        val image = ChatAttachment(name = "photo", path = "", isImage = true, base64 = "YWJj".repeat(1_000_000))
        val ref = ChatAttachment(name = "file", path = "/project/notes.md", reference = true)
        val first = PendingMessage("first", listOf(ref, image))
        val second = PendingMessage("second", listOf(image))
        val saved = disk.save(listOf(ChatQueue(key, listOf(first, second))), true)
        assertEquals(2, media().size)
        assertTrue(temp.root.resolve("index.json").length() < 2048)
        assertTrue(saved.all { m -> m.attachments.all { it.base64 == null } })
        val reopened = files()
        val queue = reopened.load().single()
        assertEquals(listOf(first.id, second.id), queue.items.map { it.id })
        assertEquals(first.attachments, reopened.read(queue.items.first()).attachments)
        reopened.save(listOf(queue.copy(items = queue.items.drop(1))), true)
        assertEquals(1, media().size)
        reopened.save(emptyList(), true)
        assertTrue(temp.root.listFiles()!!.isEmpty())
    }

    @Test fun missingAttachmentFailsWithoutPartialDelivery() = runTest {
        val disk = files()
        val item = PendingMessage("x", listOf(ChatAttachment(name = "image", path = "", base64 = "YWJj")))
        val saved = disk.save(listOf(ChatQueue(key, listOf(item))), true).single()
        media().single().delete()
        assertTrue(runCatching { disk.read(saved) }.exceptionOrNull() is IOException)
    }

    @Test fun oversizedOrMalformedIndexIsRejected() = runTest {
        val disk = files()
        val index = temp.root.resolve("index.json")
        index.writeText("[{")
        assertTrue(runCatching { disk.load() }.exceptionOrNull() is IOException)
        java.io.RandomAccessFile(index, "rw").use { it.setLength(7L * 1024 * 1024) }
        assertTrue(runCatching { disk.load() }.exceptionOrNull() is IOException)
    }

    @Test fun persistenceCanBeDisabled() = runTest {
        val disk = files()
        val queue = ChatQueue(key, listOf(PendingMessage("test", emptyList())))
        disk.save(listOf(queue), true)
        assertEquals(queue, disk.load().single())
        disk.save(listOf(queue), false)
        assertTrue(files().load().isEmpty())
    }
}
