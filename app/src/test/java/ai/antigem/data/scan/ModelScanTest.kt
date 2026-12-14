package ai.antigem.data.scan

import ai.antigem.data.agent.claude.ClaudeProviderTestResult
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

class ModelScanTest {

    private class FakePrefs : ScanPrefs {
        val data = HashMap<String, String>()
        override fun getString(key: String): String? = data[key]
        override fun putString(key: String, value: String) { data[key] = value }
    }

    private fun ok(model: String, ms: Long = 320) = ClaudeProviderTestResult(ok = true, status = 200, latency_ms = ms, model = model)
    private fun http(model: String, status: Int, error: String = "") = ClaudeProviderTestResult(ok = false, status = status, model = model, error = error)

    @Test
    fun kindMappingSeparatesThrottleCreditsTimeoutAndBreakage() {
        assertEquals(ScanKind.OK, scanKindOf(ok("m")))
        assertEquals(ScanKind.THROTTLED, scanKindOf(http("m", 429)))
        assertEquals(ScanKind.CREDITS, scanKindOf(http("m", 402)))
        assertEquals(ScanKind.AUTH, scanKindOf(http("m", 401)))
        assertEquals(ScanKind.AUTH, scanKindOf(http("m", 403)))
        assertEquals(ScanKind.FAIL, scanKindOf(http("m", 500)))
        assertEquals(ScanKind.TIMEOUT, scanKindOf(http("m", 0, "request timed out")))
        assertEquals(ScanKind.ERROR, scanKindOf(http("m", 0, "connect failed")))
        // only FAIL and ERROR mean the model itself is unusable
        assertTrue(ScanKind.FAIL.isBroken)
        assertTrue(ScanKind.ERROR.isBroken)
        assertFalse(ScanKind.THROTTLED.isBroken)
        assertFalse(ScanKind.CREDITS.isBroken)
        assertFalse(ScanKind.TIMEOUT.isBroken)
        assertFalse(ScanKind.AUTH.isBroken)
    }

    @Test
    fun keysNameTheAgentAndAliasByNormalizedUrl() {
        assertEquals("dsh|nvidia@m1", ScanKeys.key("dsh", "nvidia", "m1"))
        // two agents with the same provider id do not share a normal key
        assertTrue(ScanKeys.key("claude", "nvidia", "m1") != ScanKeys.key("codex", "nvidia", "m1"))
        assertEquals("~api.example.com|m1", ScanKeys.aliasKey("https://API.example.com/v1/", "m1"))
        assertEquals("~api.example.com|m1", ScanKeys.aliasKey("http://api.example.com/", "m1"))
        assertNull(ScanKeys.aliasKey(" ", "m1"))
        assertNull(ScanKeys.aliasKey(null, "m1"))
    }

    @Test
    fun scanOnceAndVerdictsSurviveARestart() {
        val prefs = FakePrefs()
        val store = ModelScanStore(prefs)
        store.recordProgress("claude", "p1", "m1", ok("m1"), "https://api.example.com/v1")
        store.recordProgress("claude", "p1", "m2", http("m2", 500), "https://api.example.com/v1")

        // a normal scan asks only for models without a verdict: everything recorded is skipped
        assertEquals(listOf("m3"), store.unscanned("claude", "p1", listOf("m1", "m2", "m3"), "https://api.example.com/v1"))

        // the persisted payload is what a fresh store reads back
        val restarted = ModelScanStore(prefs)
        assertEquals(true, restarted.verdict("claude", "p1", "m1")?.ok)
        assertEquals(500, restarted.verdict("claude", "p1", "m2")?.status)
        assertEquals(ScanCounts(total = 3, working = 1, broken = 1, scanned = 2), restarted.counts("claude", "p1", listOf("m1", "m2", "m3"), "https://api.example.com/v1"))
    }

    @Test
    fun sameEndpointUnderAnotherAgentReadsTheAliasInsteadOfProbingAgain() {
        val store = ModelScanStore(FakePrefs())
        store.recordProgress("dsh", "nvidia", "m1", ok("m1"), "https://integrate.api.nvidia.com/v1")
        // codex has another provider id for the same endpoint: the verdict is already there
        assertEquals(true, store.verdict("codex", "custom-1", "m1", "https://integrate.api.nvidia.com/v1")?.ok)
        assertEquals(emptyList<String>(), store.unscanned("codex", "custom-1", listOf("m1"), "https://integrate.api.nvidia.com/v1"))
    }

    @Test
    fun retestClearsOnlyThatAgentsProvider() {
        val store = ModelScanStore(FakePrefs())
        store.recordProgress("dsh", "nvidia", "m1", ok("m1"), "https://nvidia.example/v1")
        store.recordProgress("claude", "p1", "m2", ok("m2"), "https://other.example/v1")
        store.clearProvider("dsh", "nvidia")
        assertNull(store.verdict("dsh", "nvidia", "m1"))
        assertEquals(true, store.verdict("claude", "p1", "m2")?.ok)
        assertTrue(store.revision.value >= 3L)
    }

    @Test
    fun engineRunsAtMostFourProbesAtOnceAndReportsEachModel() = runTest {
        val inFlight = AtomicInteger(0)
        val peak = AtomicInteger(0)
        val seen = ConcurrentHashMap<String, Boolean>()
        val engine = ModelScanEngine()
        val models = (1..12).map { "m$it" }
        engine.scan(
            models,
            probe = { m ->
                val now = inFlight.incrementAndGet()
                if (now > peak.get()) peak.set(now)
                kotlinx.coroutines.delay(50)
                inFlight.decrementAndGet()
                ok(m)
            },
            onVerdict = { m, _ -> seen[m] = true },
        )
        assertEquals(4, peak.get())
        assertEquals(models.toSet(), seen.keys)
    }

    @Test
    fun engineRetriesAThrottleOnceAfterThePause() = runTest {
        val calls = AtomicInteger(0)
        val engine = ModelScanEngine()
        val out = ArrayList<ClaudeProviderTestResult>()
        engine.scan(
            listOf("m1"),
            probe = { m ->
                if (calls.incrementAndGet() == 1) http(m, 429) else ok(m)
            },
            onVerdict = { _, r -> out += r },
        )
        assertEquals(2, calls.get())
        assertEquals(1, out.size)
        assertTrue(out[0].ok)
        assertTrue("the retry waits before the second attempt", testScheduler.currentTime >= 1_200)
    }

    @Test
    fun engineDoesNotRetryAnythingBut429() = runTest {
        val calls = AtomicInteger(0)
        val engine = ModelScanEngine()
        val out = ArrayList<ClaudeProviderTestResult>()
        engine.scan(
            listOf("m1"),
            probe = { m -> calls.incrementAndGet(); http(m, 500) },
            onVerdict = { _, r -> out += r },
        )
        assertEquals(1, calls.get())
        assertEquals(500, out[0].status)
    }
}
