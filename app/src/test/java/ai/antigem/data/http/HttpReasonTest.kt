package ai.antigem.data.http

import ai.antigem.i18n.I18n
import ai.antigem.i18n.L
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HttpReasonTest {

    @Test
    fun standardPhrasesAreAscii() {
        assertEquals("OK", HttpReason.of(200))
        assertEquals("No Content", HttpReason.of(204))
        assertEquals("Not Modified", HttpReason.of(304))
        assertEquals("Not Found", HttpReason.of(404))
        assertEquals("Bad Gateway", HttpReason.of(502))
        // an unknown code still gets a phrase, and it is never empty
        assertEquals("Status", HttpReason.of(418))
        for (code in listOf(200, 201, 204, 304, 400, 401, 403, 404, 500, 502, 599)) {
            assertEquals(HttpReason.of(code), HttpReason.safe(HttpReason.of(code), code))
        }
    }

    @Test
    fun aServerPhraseThatIsAlreadyAsciiIsKept() {
        assertEquals("Created", HttpReason.safe("Created", 201))
        assertEquals("No space left", HttpReason.safe("No space left", 507))
        assertEquals("OK", HttpReason.safe("  OK  ", 200))
    }

    @Test
    fun aTranslatedPhraseFallsBackToTheStandardOne() {
        // this is issue #309: the cloud preview sent the app's own translations as the reason phrase
        assertEquals("Created", HttpReason.safe("已创建", 201))
        assertEquals("Not Found", HttpReason.safe("Negăsit", 404))
        assertEquals("Internal Server Error", HttpReason.safe("Внутренняя ошибка", 500))
        assertEquals("Not Modified", HttpReason.safe("Μη τροποποιημένο", 304))
    }

    @Test
    fun blankAndMissingPhrasesFallBack() {
        assertEquals("Not Found", HttpReason.safe(null, 404))
        assertEquals("Not Found", HttpReason.safe("", 404))
        assertEquals("Not Found", HttpReason.safe("   ", 404))
    }

    @Test
    fun controlCharactersAreNotPassedThrough() {
        // a reason phrase cannot carry a line break either: it would break the status line
        assertEquals("Bad Gateway", HttpReason.safe("Bad\nGateway", 502))
        assertEquals("OK", HttpReason.safe("O\u0000K", 200))
    }

    @Test
    fun allHttpStatusCodesProducePrintableAscii() {
        for (code in 100..599) {
            val phrase = HttpReason.of(code)
            assertTrue("blank phrase for $code", phrase.isNotBlank())
            assertTrue("non-ASCII phrase for $code: $phrase", phrase.all { it in ' '..'~' })
            assertEquals(phrase, HttpReason.safe(phrase, code))
        }
    }

    @Test
    fun translatedI18nTableDoesNotAffectStandardPhrases() {
        val previous = I18n.table
        try {
            I18n.table = Array(L.COUNT) { "非ASCII" }
            for (code in 100..599) {
                val phrase = HttpReason.of(code)
                assertTrue("translated phrase leaked for $code: $phrase", phrase.isNotBlank() && phrase.all { it in ' '..'~' })
            }
        } finally {
            I18n.table = previous
        }
    }
}
