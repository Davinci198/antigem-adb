package ai.antigem.debug

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files

/**
 * The rules that can be wrong without a device: percent-decoding, prefs redaction, the `filesDir`
 * jail, bounded line reading and the token compare. Everything else in the debug endpoint needs a
 * running process, but these are the parts that decide whether a pasted report is safe and whether
 * a request can escape the app's own directory.
 */
class DebugHttpTest {
    @Test
    fun `percent-decoding keeps a literal plus and decodes escapes`() {
        assertEquals("a+b c", DebugHttp.percentDecode("a+b%20c"))
        assertEquals("/status", DebugHttp.percentDecode("%2Fstatus"))
        assertEquals("100%", DebugHttp.percentDecode("100%"))
        assertEquals("ü", DebugHttp.percentDecode("%C3%BC"))
        assertEquals("plain", DebugHttp.percentDecode("plain"))
    }

    @Test
    fun `redaction covers every pref type and set blocks`() {
        val xml = """
            <map>
              <string name="api_key">sk-secret</string>
              <string name="user_name">ada</string>
              <int name="pin_code" value="1234" />
              <boolean name="remember_token" value="true" />
              <string name="label" translatable="false">keep me</string>
              <set name="api_keys"><string>sk-one</string><string>sk-two</string></set>
              <set name="recent_files"><string>/sdcard/a.txt</string></set>
            </map>
        """.trimIndent()

        val out = DebugHttp.redactPrefs(xml)
        assertFalse("a string secret must be masked", out.contains("sk-secret"))
        assertFalse("a set secret must be masked", out.contains("sk-one"))
        assertFalse("a numeric secret must be masked", out.contains("1234"))
        assertFalse("a boolean secret must be masked", out.contains("true"))
        assertTrue("a non-secret value must survive", out.contains("ada"))
        assertTrue("a non-secret set must survive", out.contains("/sdcard/a.txt"))
        assertTrue("a non-secret string with an extra attribute must survive", out.contains("keep me"))
        assertTrue("the marker must not carry the secret length", out.contains("***redacted***"))
    }

    @Test
    fun `redaction leaves a prefs file without secrets byte-identical`() {
        val xml = "<map><string name=\"theme\">dark</string></map>"
        assertEquals(xml, DebugHttp.redactPrefs(xml))
    }

    @Test
    fun `the jail refuses anything outside filesDir`() {
        val root = Files.createTempDirectory("debug-jail").toFile()
        try {
            File(root, "sub").mkdirs()
            File(root, "sub/file.txt").writeText("ok")

            assertEquals(File(root, "sub/file.txt").canonicalFile, DebugHttp.jail(root, "sub/file.txt"))
            assertEquals(File(root, "sub/file.txt").canonicalFile, DebugHttp.jail(root, "sub/../sub/file.txt"))
            assertEquals(root.canonicalFile, DebugHttp.jail(root, ""))
            assertNull(DebugHttp.jail(root, "../outside.txt"))
            assertNull(DebugHttp.jail(root, "/etc/passwd"))
            assertNull(DebugHttp.jail(root, "sub/../../outside.txt"))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `the jail refuses a symlink that points outside filesDir`() {
        val root = Files.createTempDirectory("debug-jail-link").toFile()
        val outside = Files.createTempDirectory("debug-jail-outside").toFile()
        try {
            File(outside, "secret.txt").writeText("not yours")
            Files.createSymbolicLink(File(root, "link.txt").toPath(), File(outside, "secret.txt").toPath())
            assertNull("a symlink out of filesDir must be refused", DebugHttp.jail(root, "link.txt"))
        } finally {
            root.deleteRecursively()
            outside.deleteRecursively()
        }
    }

    @Test
    fun `redaction catches the names this app actually stores secrets under`() {
        val xml = """
            <map>
              <string name="edge_header_value">1:deadbeef</string>
              <string name="profiles_json">[{"token":"sk-live"}]</string>
              <string name="access_token">eyJhbGciOi</string>
              <string name="termux_ssh_pass">hunter2</string>
              <string name="theme_mode">dark</string>
            </map>
        """.trimIndent()

        val out = DebugHttp.redactPrefs(xml)
        assertFalse(out.contains("deadbeef"))
        assertFalse(out.contains("sk-live"))
        assertFalse(out.contains("eyJhbGciOi"))
        assertFalse(out.contains("hunter2"))
        assertTrue("a harmless value must survive", out.contains("dark"))
    }

    @Test
    fun `a line is read bounded and without its terminator`() {
        assertEquals("GET /status HTTP/1.1", DebugHttp.readLine(ByteArrayInputStream("GET /status HTTP/1.1\r\n".toByteArray())))
        assertEquals("", DebugHttp.readLine(ByteArrayInputStream("\r\n".toByteArray())))
        assertNull(DebugHttp.readLine(ByteArrayInputStream(ByteArray(0))))
        assertEquals("tail", DebugHttp.readLine(ByteArrayInputStream("tail".toByteArray())))
        try {
            DebugHttp.readLine(ByteArrayInputStream("x".repeat(64).toByteArray()), max = 8)
            throw AssertionError("a line longer than the cap must throw")
        } catch (expected: IOException) {
            assertNotNull(expected.message)
        }
    }

    @Test
    fun `token compare accepts only the exact token`() {
        val token = "0123456789abcdef01234567"
        assertTrue(DebugHttp.sameToken(token, token))
        assertFalse(DebugHttp.sameToken("0123456789abcdef0123456", token))
        assertFalse(DebugHttp.sameToken("0123456789abcdef01234568", token))
        assertFalse(DebugHttp.sameToken("", token))
        assertFalse(DebugHttp.sameToken(token, ""))
    }

    @Test
    fun `reason phrases are real ones`() {
        assertEquals("OK", DebugHttp.reason(200))
        assertEquals("Unauthorized", DebugHttp.reason(401))
        assertEquals("Not Found", DebugHttp.reason(404))
        assertEquals("Payload Too Large", DebugHttp.reason(413))
        assertEquals("Error", DebugHttp.reason(599))
    }
}
