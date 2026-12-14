package ai.antigem.data.scan

import android.content.Context
import android.content.SharedPreferences
import ai.antigem.data.agent.claude.ClaudeProviderTestResult
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import java.util.concurrent.ConcurrentHashMap

/** The tiny slice of SharedPreferences the store needs, so the store can be tested on the JVM without Android. */
interface ScanPrefs {
    fun getString(key: String): String?
    fun putString(key: String, value: String)
}

/** The production [ScanPrefs]: synchronous commit, because the process can be swiped away right after the last verdict. */
class AndroidScanPrefs(private val prefs: SharedPreferences) : ScanPrefs {
    override fun getString(key: String): String? = runCatching { prefs.getString(key, null) }.getOrNull()
    override fun putString(key: String, value: String) {
        runCatching { prefs.edit().putString(key, value).commit() }
    }
}

/**
 * The scan verdicts of every agent, persisted so a scan runs once and its answer stays.
 *
 * A verdict is written the moment it arrives and survives closing the picker, leaving the chat and restarting the
 * app. A normal scan only asks for models without a verdict ([unscanned]), so a model is never probed twice by
 * accident; Retest clears exactly one agent's provider ([clearProvider]) and leaves every other result alone.
 *
 * Keys follow [ScanKeys]: `agent|provider@model` for the row itself, `~normalizedBaseUrl|model` as a cross-agent
 * alias so the same endpoint is not scanned once per agent.
 */
class ModelScanStore(private val prefs: ScanPrefs? = null) {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val mapSerializer = MapSerializer(String.serializer(), ClaudeProviderTestResult.serializer())

    private val verdicts = ConcurrentHashMap<String, ClaudeProviderTestResult>()

    private val _revision = MutableStateFlow(0L)

    /** Bumped on every change so Compose screens observing the store recompose without copying the whole map. */
    val revision: StateFlow<Long> = _revision.asStateFlow()

    init {
        restore()
    }

    fun verdict(agent: String, providerId: String, modelId: String, baseUrl: String? = null): ClaudeProviderTestResult? =
        verdicts[ScanKeys.key(agent, providerId, modelId)]
            ?: ScanKeys.aliasKey(baseUrl, modelId)?.let { verdicts[it] }

    fun kindOf(agent: String, providerId: String, modelId: String, baseUrl: String? = null): ScanKind? =
        verdict(agent, providerId, modelId, baseUrl)?.let { scanKindOf(it) }

    /** The verdicts of one agent's provider, keyed by model id. */
    fun verdictsFor(agent: String, providerId: String): Map<String, ClaudeProviderTestResult> {
        val prefix = ScanKeys.prefix(agent, providerId)
        return verdicts.entries
            .filter { it.key.startsWith(prefix) }
            .associate { it.key.substring(prefix.length) to it.value }
    }

    /** The models of this provider that have no verdict yet — the only ones a normal scan probes. */
    fun unscanned(agent: String, providerId: String, models: List<String>, baseUrl: String? = null): List<String> =
        models.filter { verdict(agent, providerId, it, baseUrl) == null }

    fun counts(agent: String, providerId: String, models: List<String>, baseUrl: String? = null): ScanCounts {
        var working = 0
        var broken = 0
        var scanned = 0
        for (m in models) {
            val v = verdict(agent, providerId, m, baseUrl) ?: continue
            scanned++
            val kind = scanKindOf(v)
            if (kind.isWorking) working++ else if (kind.isBroken) broken++
        }
        return ScanCounts(models.size, working, broken, scanned)
    }

    /** Writes one verdict: the exact key and the endpoint alias, then persists. */
    fun recordProgress(agent: String, providerId: String, modelId: String, result: ClaudeProviderTestResult, baseUrl: String? = null) {
        verdicts[ScanKeys.key(agent, providerId, modelId)] = result
        ScanKeys.aliasKey(baseUrl, modelId)?.let { verdicts[it] = result }
        _revision.value = _revision.value + 1
        persist()
    }

    /**
     * Drops one agent's provider verdicts before a forced rescan. Other agents and providers keep theirs.
     * The endpoint alias keys of the same models are dropped too when [baseUrl] is given, so a Retest never reads
     * the old verdict back through the alias.
     */
    fun clearProvider(agent: String, providerId: String, baseUrl: String? = null) {
        val prefix = ScanKeys.prefix(agent, providerId)
        val models = verdicts.keys.filter { it.startsWith(prefix) }.map { it.removePrefix(prefix) }
        verdicts.keys.removeIf { it.startsWith(prefix) }
        if (baseUrl != null) models.forEach { m -> ScanKeys.aliasKey(baseUrl, m)?.let { verdicts.remove(it) } }
        _revision.value = _revision.value + 1
        persist()
    }

    /** Clears every stored verdict (used by settings/tests). */
    fun clearAll() {
        verdicts.clear()
        _revision.value = _revision.value + 1
        persist()
    }

    // ── persistence ───────────────────────────────────────────────────────

    private fun restore() {
        val raw = prefs?.getString(KEY_VERDICTS) ?: return
        runCatching {
            val restored = json.decodeFromString(mapSerializer, raw)
            verdicts.putAll(restored)
        }
        _revision.value = _revision.value + 1
    }

    private fun persist() {
        val target = prefs ?: return
        runCatching {
            target.putString(KEY_VERDICTS, json.encodeToString(mapSerializer, HashMap(verdicts)))
        }
    }

    companion object {
        const val PREFS_NAME = "model_scan_verdicts"
        const val KEY_VERDICTS = "verdicts"

        @Volatile
        private var singleton: ModelScanStore? = null

        /** The one store every picker and providers page reads and writes. */
        fun shared(context: Context): ModelScanStore =
            singleton ?: synchronized(this) {
                singleton ?: ModelScanStore(
                    AndroidScanPrefs(context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE))
                ).also { singleton = it }
            }
    }
}
