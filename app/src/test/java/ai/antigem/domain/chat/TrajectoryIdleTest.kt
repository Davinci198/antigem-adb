package ai.antigem.domain.chat

import exa.language_server_pb.*
import org.junit.Assert.*
import org.junit.Test

class TrajectoryIdleTest {
    private val done = CortexStepStatus.CORTEX_STEP_STATUS_DONE
    private val prompt = Step(type = CortexStepType.CORTEX_STEP_TYPE_USER_INPUT,
        status = done, user_input = CortexStepUserInput(query = "Start"))
    private fun reply(text: String, output: Long, time: Long) = Step(
        type = CortexStepType.CORTEX_STEP_TYPE_PLANNER_RESPONSE,
        status = done, planner_response = CortexStepPlannerResponse(response = text),
        metadata = CortexStepMetadata(created_at = Timestamp(seconds = time),
            model_usage = ModelUsageStats(input_tokens = 10, output_tokens = output))
    )

    private fun frame(idle: Boolean, start: Int, vararg steps: Step) = AgentStateUpdate(
        conversation_id = "test",
        status = if (idle) CascadeRunStatus.CASCADE_RUN_STATUS_IDLE else CascadeRunStatus.CASCADE_RUN_STATUS_RUNNING,
        main_trajectory_update = if (steps.isEmpty()) null else TrajectoryUpdate(steps_update =
            StepsUpdate(indices = steps.indices.map { start + it }, steps = steps.toList(), total_length = start + steps.size))
    )

    @Test fun idleThenResumeAndReplay() {
        val engine = TrajectoryEngine(toolPreviews = true)
        engine.ingestAgentStateUpdate(frame(false, 0, prompt, reply("first", 3, 1)))
        engine.toChatMessages()
        engine.ingestAgentStateUpdate(frame(true, 0))
        for (field in listOf("activeStepsMap", "stepBlocksCache")) {
            val retained = engine.javaClass.getDeclaredField(field).apply { isAccessible = true }.get(engine)
            assertTrue((retained as Map<*, *>).isEmpty())
        }
        val late = reply("late", 5, 2)
        engine.ingestAgentStateUpdate(frame(false, 2, late))
        assertEquals(8, engine.toChatMessages().last().tokenUsage?.outputTokens)
        repeat(2) { engine.ingestAgentStateUpdate(frame(true, 2, late)) }
        val messages = engine.toChatMessages()
        assertEquals(2, messages.size)
        val final = messages.last()
        assertEquals("first\n\nlate", final.content)
        assertEquals(1000L, final.createdAt)
        assertEquals(8, final.tokenUsage?.outputTokens)
        assertEquals(18, final.tokenUsage?.totalTokens)
        assertEquals(2, final.tokenUsage?.apiCalls?.size)
        assertFalse(final.isStreaming)
    }

    @Test fun noticeLoadsFullTextOnlyOnRequest() {
        val engine = TrajectoryEngine(toolPreviews = true)
        val text = "abcdef".repeat(5000)
        val step = Step(type = CortexStepType.CORTEX_STEP_TYPE_SYSTEM_MESSAGE, status = done,
            system_message = CortexStepSystemMessage(message = text, render_info = StepRenderInfo(title = "Notice")))
        val card = engine.ingestStepsDirect(listOf(prompt, step), "test").last().toolCalls.single()
        assertTrue(card.detailPending)
        assertTrue(card.output.length < 6500)
        assertTrue(engine.askFullStep(1))
        assertTrue(engine.applyFullStep(1, listOf(step)))
        val opened = engine.toChatMessages().last().toolCalls.single()
        assertFalse(opened.detailPending)
        assertEquals(text, opened.output)
    }
}
