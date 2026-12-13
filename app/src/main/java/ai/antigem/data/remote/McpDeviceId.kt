package ai.antigem.data.remote

import java.net.URI

internal object McpDeviceId {
    const val HEADER = "X-Device-Id"

    private val bridgePaths = setOf(
        "/android", "/browser", "/extension_developer", "/google_flow", "/jarvis", "/language",
        "/mini_app_developer", "/network", "/notes", "/pet", "/team", "/terminal", "/theme"
    )

    /** Match the app's MCP endpoints by URL, since a preset can be saved under a different name. */
    fun isAppEndpoint(url: String?): Boolean {
        val endpoint = url?.let { runCatching { URI(it.trim()) }.getOrNull() } ?: return false
        if (endpoint.scheme != "http" || endpoint.rawUserInfo != null || endpoint.rawFragment != null) return false
        if (endpoint.host != "127.0.0.1" && !endpoint.host.equals("localhost", ignoreCase = true)) return false
        return when (endpoint.port) {
            AndroidLocalBridgeServer.DEFAULT_PORT -> endpoint.rawPath in bridgePaths
            AndroidLocalBridgeServer.EXTENSION_HOST_PORT -> endpoint.rawPath == "/mcp" &&
                endpoint.rawQuery?.split('&')?.any { it.startsWith("extension=") && it.substringAfter('=').isNotEmpty() } == true
            else -> false
        }
    }

    fun isHeader(name: String): Boolean = name.equals(HEADER, ignoreCase = true)

    fun <T> needsUpdate(url: String?, headers: Map<String, T>, currentId: T): Boolean =
        isAppEndpoint(url) && headers.filterKeys(::isHeader).values.singleOrNull() != currentId

    fun <T> withCurrentHeader(headers: Map<String, T>, currentId: T): Map<String, T> =
        headers.filterKeys { !isHeader(it) } + (HEADER to currentId)

    /** If the editor filled the device ID, keep it only when saving to an AntiGem endpoint. */
    fun editedHeaders(url: String, headers: Map<String, String>, currentId: String): Map<String, String> =
        if (isAppEndpoint(url)) withCurrentHeader(headers, currentId) else headers.filterKeys { !isHeader(it) }
}
