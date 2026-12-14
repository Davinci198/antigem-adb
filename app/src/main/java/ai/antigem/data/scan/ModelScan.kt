package ai.antigem.data.scan

import ai.antigem.data.agent.claude.ClaudeProviderTestResult

/**
 * How one model answered a scan probe — the verdict the picker's filters and badge read.
 *
 * A boolean cannot say why a model failed, and the difference matters: a 429 is a rate limit that clears in a minute,
 * a 402 means the key has no credit, a timeout means the model is slow rather than dead. Only [FAIL] and [ERROR] mean
 * the model itself is unusable.
 */
enum class ScanKind {
    /** 2xx: the model answered. */
    OK,

    /** The probe exceeded its deadline; the model may be fine, just slow. */
    TIMEOUT,

    /** 402: the provider is reachable but this key cannot pay for the model. */
    CREDITS,

    /** 429: throttled. Says nothing about the model; retry later. */
    THROTTLED,

    /** 401/403: the provider rejected the key. A provider-level problem, not a dead model. */
    AUTH,

    /** 4xx/5xx that is not one of the above, or an answer we could not read. */
    FAIL,

    /** The request never completed (DNS, connection refused, bad URL) or the bridge could not take it. */
    ERROR,
    ;

    /** Only these two mean the model itself is unusable. */
    val isBroken: Boolean get() = this == FAIL || this == ERROR

    val isWorking: Boolean get() = this == OK
}

/** Maps an HTTP outcome onto a [ScanKind]. Kept next to the type so the bridge's answer and the UI's wording cannot drift. */
fun scanKindOf(ok: Boolean, status: Int, error: String?): ScanKind = when {
    ok -> ScanKind.OK
    status == 401 || status == 403 -> ScanKind.AUTH
    status == 429 -> ScanKind.THROTTLED
    status == 402 -> ScanKind.CREDITS
    error != null && (
        error.contains("timeout", ignoreCase = true) ||
            error.contains("timed out", ignoreCase = true) ||
            error.contains("deadline", ignoreCase = true)
        ) -> ScanKind.TIMEOUT
    status == 0 -> ScanKind.ERROR
    else -> ScanKind.FAIL
}

/** The verdict's kind for a result the bridge returned. */
fun scanKindOf(result: ClaudeProviderTestResult): ScanKind = scanKindOf(result.ok, result.status, result.error)

/** The three filters every picker shows once a scan produced verdicts. */
enum class ScanFilter { ALL, WORKING, BROKEN }

/** One provider's scan counters: how many models exist, answered, are broken, and were probed at all. */
data class ScanCounts(val total: Int, val working: Int, val broken: Int, val scanned: Int) {
    val pending: Int get() = total - scanned
}

/**
 * Key rules for the shared store, in one place so every agent writes the same keys.
 *
 * A normal key is `agent|providerId@modelId`: two agents may both have a provider called "nvidia", and those are
 * different endpoints with different keys. The alias key is `~normalizedBaseUrl|modelId`: the same endpoint reached
 * through another agent's provider record reads the same verdict instead of being probed again. "~" cannot start a
 * real provider id, so the two kinds never collide in the map.
 */
object ScanKeys {

    fun key(agent: String, providerId: String, modelId: String): String = "$agent|$providerId@$modelId"

    /** What a scan run is cleared by on Retest: every key that belongs to this agent's provider. */
    fun prefix(agent: String, providerId: String): String = "$agent|$providerId@"

    fun aliasKey(baseUrl: String?, modelId: String): String? =
        baseUrl?.takeIf { it.isNotBlank() }?.let { "~${normalizeBaseUrl(it)}|$modelId" }

    /** Two spellings of one endpoint — trailing slash, "/v1", http vs https, case — must not look like two providers. */
    fun normalizeBaseUrl(url: String): String {
        var u = url.trim().lowercase()
        if (u.endsWith("/")) u = u.dropLast(1)
        if (u.endsWith("/v1")) u = u.dropLast(3)
        if (u.endsWith("/")) u = u.dropLast(1)
        return u.removePrefix("https://").removePrefix("http://")
    }

    /** Whether a row belongs under [filter]: Working = answered, Broken = unusable, All = everything. */
    fun matches(result: ClaudeProviderTestResult?, filter: ScanFilter): Boolean {
        val kind = result?.let { scanKindOf(it) }
        return when (filter) {
            ScanFilter.ALL -> true
            ScanFilter.WORKING -> kind?.isWorking == true
            ScanFilter.BROKEN -> kind?.isBroken == true
        }
    }
}
