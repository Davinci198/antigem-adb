package ai.antigem.ui.agents

import ai.antigem.data.agent.claude.ClaudeStatus
import ai.antigem.data.agent.codex.CodexAccount
import ai.antigem.data.agent.codex.CodexState
import ai.antigem.i18n.L
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AgentApiStatusTest {
    @Test
    fun codexApiStatusRequiresAConfiguredRoute() {
        val apiKey = CodexAccount(type = "apiKey", email = null, plan = null)
        val chatGpt = CodexAccount(type = "chatgpt", email = "test@example.com", plan = "plus")

        assertTrue(CodexState.SIGNED_OUT.isReadyViaApi(account = null, hasCustomModels = true))
        assertTrue(CodexState.READY.isReadyViaApi(apiKey, hasCustomModels = false))
        assertFalse(CodexState.READY.isReadyViaApi(chatGpt, hasCustomModels = true))
        assertFalse(CodexState.READY.isReadyViaApi(account = null, hasCustomModels = false))
        assertFalse(CodexState.SIGNED_OUT.isReadyViaApi(account = null, hasCustomModels = false))

        val unavailable = CodexState.entries - setOf(CodexState.READY, CodexState.SIGNED_OUT)
        unavailable.forEach { state ->
            assertFalse(state.isReadyViaApi(apiKey, hasCustomModels = true))
            assertEquals(state, state.withCustomModels(hasCustomModels = true))
        }
    }

    @Test
    fun codexReadyEntryDistinguishesApiFromReadyWithoutAnAccount() {
        val configured = codexEntry(hasCustomModels = true)
        assertTrue(configured.isReady)
        assertEquals(L.common.apiConfigured, configured.detail)
        assertNull(configured.action)

        val noAccount = codexEntry(hasCustomModels = false)
        assertTrue(noAccount.isReady)
        assertNull(noAccount.detail)
    }

    @Test
    fun claudeCustomModelsReplaceTheSignInRequirement() {
        for (state in listOf(ClaudeStatus.SIGNED_OUT, ClaudeStatus.SIGNING_IN)) {
            val entry = claudeEntry(state, hasCustomModels = true)
            assertTrue(entry.isReady)
            assertFalse(entry.isSignedOut)
            assertFalse(entry.pending)
            assertEquals(L.common.apiConfigured, entry.detail)
            assertNull(entry.action)
        }

        val needsSignIn = claudeEntry(ClaudeStatus.SIGNED_OUT, hasCustomModels = false)
        assertTrue(needsSignIn.isSignedOut)
        assertEquals(L.common.signIn, needsSignIn.action?.label)

        val offline = claudeEntry(ClaudeStatus.BRIDGE_OFFLINE, hasCustomModels = true)
        assertFalse(offline.isReady)
        assertEquals(ClaudeStatus.BRIDGE_OFFLINE.label, offline.label)
        assertNotNull(offline.action)
    }

    private fun codexEntry(hasCustomModels: Boolean) = codexStatusEntry(
        state = CodexState.READY,
        status = null,
        account = null,
        hasCustomModels = hasCustomModels,
        serverRestarting = false,
        onSetup = {},
        onSignIn = {},
        onRestartServer = {},
        onRetry = {}
    )

    private fun claudeEntry(state: ClaudeStatus, hasCustomModels: Boolean) = claudeStatusEntry(
        state = state,
        status = null,
        hasCustomModels = hasCustomModels,
        error = null,
        serverRestarting = false,
        onSignIn = {},
        onSetup = {},
        onRestartServer = {},
        onRetry = {}
    )
}
