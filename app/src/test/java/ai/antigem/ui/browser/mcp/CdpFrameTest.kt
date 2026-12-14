package ai.antigem.ui.browser.mcp

import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Test

class CdpFrameTest {
    @Test fun pingAndNewMessageBetweenFragments() {
        val bytes = byteArrayOf(1, 1, 65, -119, 1, 66, 1, 1, 67, -128, 1, 68)
        var pong = ""
        val result = Ws.read(bytes.inputStream(), 2) { pong = String(it) }
        assertEquals("B", pong)
        assertEquals("CD", result?.data?.decodeToString())
    }

    @Test(expected = IOException::class)
    fun rejectsCumulativeOverflowBeforeReadingPayload() {
        val bytes = byteArrayOf(1, 2, 65, 66, -128, 1)
        Ws.read(bytes.inputStream(), 2) {}
    }

    @Test(expected = IOException::class)
    fun rejectsNegativeLength() {
        val bytes = byteArrayOf(-127, 127, -128, 0, 0, 0, 0, 0, 0, 0)
        Ws.read(bytes.inputStream(), 16) {}
    }

    @Test fun commandByteBudgetCoversRunningAndQueuedCommands() {
        val budget = CommandBudget(10)
        assertEquals(true, budget.reserve(7))
        assertEquals(false, budget.reserve(4))
        assertEquals(true, budget.reserve(3))
        assertEquals(false, budget.reserve(Int.MAX_VALUE))
        budget.release(7)
        assertEquals(true, budget.reserve(7))
    }
}
