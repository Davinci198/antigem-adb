package ai.antigem.data.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class McpDeviceIdTest {
    private val port = AndroidLocalBridgeServer.DEFAULT_PORT
    private val browser = "http://127.0.0.1:$port/browser"

    @Test
    fun detectsMissingAndStaleHeadersOnTheAppEndpoints() {
        assertTrue(McpDeviceId.needsUpdate(browser, emptyMap(), "current"))
        assertTrue(McpDeviceId.needsUpdate(browser, mapOf("x-device-id" to "old"), "current"))
        assertFalse(McpDeviceId.needsUpdate(browser, mapOf("x-device-id" to "current"), "current"))
        val extension = "http://127.0.0.1:${AndroidLocalBridgeServer.EXTENSION_HOST_PORT}/mcp?extension=test-plugin"
        assertTrue(McpDeviceId.needsUpdate(extension, emptyMap(), "current"))
    }

    @Test
    fun replacementKeepsOtherHeadersAndRemovesCaseInsensitiveDuplicates() {
        val headers = mapOf("X-Device-ID" to "old", "x-device-id" to "older", "X-Other" to "keep")
        assertEquals(
            mapOf("X-Device-Id" to "current", "X-Other" to "keep"),
            McpDeviceId.editedHeaders(browser, headers, "current")
        )
    }

    @Test
    fun neverPrefillsTheKeyForAnotherService() {
        val otherUrls = listOf(
            "http://example.test:$port/browser",
            "http://127.0.0.1:$port@other.test/browser",
            "http://127.0.0.1:80/browser",
            "http://127.0.0.1:$port/api/health",
            "https://stitch.googleapis.com/mcp"
        )
        val headers = mapOf("X-Device-Id" to "prefilled", "X-Other" to "keep")
        for (url in otherUrls) {
            assertFalse(url, McpDeviceId.needsUpdate(url, headers, "current"))
            assertEquals(url, mapOf("X-Other" to "keep"), McpDeviceId.editedHeaders(url, headers, "current"))
        }
    }
}
