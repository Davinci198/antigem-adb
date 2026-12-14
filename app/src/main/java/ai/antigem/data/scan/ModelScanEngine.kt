package ai.antigem.data.scan

import ai.antigem.data.agent.claude.ClaudeProviderTestResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/**
 * Runs one probe per model, four at a time, with the canonical retry: exactly one more attempt 1.2 s later when the
 * first one came back 429. Everything else is a final verdict.
 *
 * The engine is transport-agnostic on purpose: [probe] is whatever bridge call the agent uses, so DSH, Claude and
 * Codex share the same concurrency and retry behaviour. A probe that throws becomes an ERROR verdict instead of
 * cancelling the run; a cancelled run stops at once and leaves what it already recorded in the store.
 */
class ModelScanEngine(
    concurrency: Int = DEFAULT_CONCURRENCY,
    private val retryDelayMs: Long = DEFAULT_RETRY_DELAY_MS,
) {
    private val permits = if (concurrency == DEFAULT_CONCURRENCY) sharedPermits else Semaphore(concurrency.coerceIn(1, MAX_CONCURRENCY))

    /**
     * Probes [models] and calls [onVerdict] once per model with its final verdict.
     * [probe] must not throw on a failed HTTP call; its result is classified by the caller's bridge.
     */
    suspend fun scan(
        models: List<String>,
        probe: suspend (String) -> ClaudeProviderTestResult,
        onVerdict: suspend (String, ClaudeProviderTestResult) -> Unit,
    ) {
        if (models.isEmpty()) return
        coroutineScope {
            models.map { model ->
                async {
                    permits.withPermit {
                        var result = runProbe(probe, model)
                        // A throttle says nothing about the model: one retry, then report what came back.
                        if (!result.ok && result.status == 429) {
                            delay(retryDelayMs)
                            result = runProbe(probe, model)
                        }
                        onVerdict(model, result)
                    }
                }
            }.awaitAll()
        }
    }

    private suspend fun runProbe(probe: suspend (String) -> ClaudeProviderTestResult, model: String): ClaudeProviderTestResult =
        try {
            val r = probe(model)
            if (r.model.isBlank()) r.copy(model = model) else r
        } catch (c: CancellationException) {
            throw c
        } catch (t: Throwable) {
            ClaudeProviderTestResult(model = model, error = t.message ?: t.javaClass.simpleName.orEmpty())
        }

    companion object {
        /** One budget shared by every default-concurrency engine, so four is the app-wide limit and not four per agent. */
        private val sharedPermits = Semaphore(DEFAULT_CONCURRENCY)
        const val DEFAULT_CONCURRENCY = 4
        const val MAX_CONCURRENCY = 6
        const val DEFAULT_RETRY_DELAY_MS = 1_200L
    }
}
