package ai.antigem.data.teams.run

import ai.antigem.data.teams.engine.EngineSession
import kotlinx.coroutines.delay

/**
 * Runs one turn on a member session and waits for it to settle (docs/teams/02-runtime.md § Ends of a turn): sent →
 * seen working → idle for a moment, or never started within the grace time, or no progress for too long.
 */
object TurnRunner {

    data class Outcome(
        /** done | failed | timeout | stopped */
        val status: String,
        val text: String,
        val error: String?,
        val needsApproval: Boolean,
        val startedAt: Long,
        val endedAt: Long
    )

    data class Timing(
        val pollMs: Long = 700,
        /** A turn that never shows as running within this time is taken as finished (or failed when nothing came). */
        val startGraceMs: Long = 25_000,
        /** Idle this long after running = settled. */
        val settleMs: Long = 1_500,
        /** No visible progress for this long = stopped as timed out. */
        val noProgressMs: Long = 20 * 60_000L,
        /** Hard cap for one turn. */
        val maxMs: Long = 60 * 60_000L
    )

    suspend fun run(
        s: EngineSession, text: String, timing: Timing = Timing(),
        onSent: (() -> Unit)? = null, onProgress: (EngineSession.Snapshot) -> Unit = {}
    ): Outcome {
        val startedAt = System.currentTimeMillis()
        val before = runCatching { s.messages().size }.getOrDefault(s.snapshot().messageCount)
        if (onSent == null) s.send(text) else {
            s.sendForDisplay(text)
            onSent()
        }
        var seenRunning = false
        var lastSig = ""
        var progressAt = startedAt
        var idleSince = 0L
        var needsApproval = false
        while (true) {
            delay(timing.pollMs)
            val now = System.currentTimeMillis()
            val snap = s.snapshot()
            onProgress(snap)
            if (snap.sig != lastSig) { lastSig = snap.sig; progressAt = now }
            needsApproval = snap.needsApproval
            // the member's own team tools never wait for the user
            if (snap.needsApproval && s.approveTeamTools()) continue
            if (snap.running || snap.needsApproval) {
                seenRunning = true
                idleSince = 0L
                // waiting for an approval is not "no progress" (the user decides)
                if (snap.needsApproval) progressAt = now
                if (now - progressAt > timing.noProgressMs || now - startedAt > timing.maxMs) {
                    runCatching { s.stop() }
                    return finish(s, before, "timeout", startedAt, needsApproval, "No progress for ${(now - progressAt) / 60_000} min")
                }
                continue
            }
            if (seenRunning) {
                if (idleSince == 0L) idleSince = now
                if (now - idleSince >= timing.settleMs) return finish(s, before, "done", startedAt, false, snap.error)
            } else if (now - startedAt > timing.startGraceMs) {
                // some agents finish before the watcher ever sees them running: a reply after the message counts
                val r = finish(s, before, "done", startedAt, false, snap.error)
                return if (r.text.isBlank() && r.error == null) r.copy(status = "failed", error = "The agent never started the turn") else r
            }
        }
    }

    private suspend fun finish(s: EngineSession, before: Int, status: String, startedAt: Long, needsApproval: Boolean, error: String?): Outcome {
        val msgs = runCatching { s.messages() }.getOrDefault(emptyList())
        val ft = FinalText.of(msgs, before)
        val err = error ?: ft.error
        val st = if (status == "done" && err != null && ft.text.isBlank()) "failed" else status
        return Outcome(st, ft.text, err, needsApproval, startedAt, System.currentTimeMillis())
    }
}
