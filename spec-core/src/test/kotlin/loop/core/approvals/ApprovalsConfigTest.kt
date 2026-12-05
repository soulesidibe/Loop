package loop.core.approvals

import loop.core.workflow.WorkflowError
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** m5-30: the `approvals:` key keeps each command as written, its ends trimmed, and refuses a command of several lines. */
class ApprovalsConfigTest {
    @Test
    fun `a command is kept as written, only its ends trimmed`() {
        val config = ApprovalsConfig.parse(mapOf("commands" to listOf("  echo \"two  blanks\"  ", "make deploy-staging")))

        assertEquals(listOf("echo \"two  blanks\"", "make deploy-staging"), config.runs)
    }

    @Test
    fun `a command of several lines, or with a control character, is refused at load`() {
        listOf("make deploy\nrm -rf /", "make\tdeploy", "make deploy\u001b[2K", "make deploy").forEach { command ->
            val error =
                assertFailsWith<WorkflowError.InvalidConfig>(command) { ApprovalsConfig.parse(mapOf("commands" to listOf(command))) }
            assertContains(error.message.orEmpty(), "approvals.commands must list commands of one line")
        }
    }

    @Test
    fun `m5-31 an entry is a map with run and an optional timeout_ms, a string is shorthand`() {
        val config =
            ApprovalsConfig.parse(
                mapOf(
                    "commands" to
                        listOf(
                            mapOf("run" to " make deploy-staging ", "timeout_ms" to 5000),
                            mapOf("run" to "make smoke"),
                            "make lint",
                        ),
                ),
            )

        assertEquals(
            listOf(
                ApprovalCommand("make deploy-staging", 5000),
                ApprovalCommand("make smoke", ApprovalCommand.DEFAULT_TIMEOUT_MS),
                ApprovalCommand("make lint", ApprovalCommand.DEFAULT_TIMEOUT_MS),
            ),
            config.commands,
        )
        assertEquals(30, config.timeoutMinutes)
    }

    @Test
    fun `m5-31 an entry with no run, an unknown key or a bad timeout_ms is refused at load`() {
        mapOf(
            mapOf("timeout_ms" to 5000) to "needs run",
            mapOf("run" to "make deploy", "risky" to true) to "risky is not a key of an entry",
            mapOf("run" to "make deploy", "timeout_ms" to 0) to "timeout_ms must be a positive whole number",
        ).forEach { (entry, expected) ->
            val error =
                assertFailsWith<WorkflowError.InvalidConfig>(entry.toString()) {
                    ApprovalsConfig.parse(mapOf("commands" to listOf(entry)))
                }
            assertContains(error.message.orEmpty(), expected)
        }
    }

    @Test
    fun `m5-31 timeout_minutes sets the wait of a request, a positive whole number`() {
        assertEquals(5, ApprovalsConfig.parse(mapOf("timeout_minutes" to 5)).timeoutMinutes)
        assertEquals(45, ApprovalsConfig.parse(mapOf("timeout_minutes" to "45")).timeoutMinutes)
        listOf(0, -1, 1.5, "soon").forEach { value ->
            val error =
                assertFailsWith<WorkflowError.InvalidConfig>(value.toString()) {
                    ApprovalsConfig.parse(mapOf("timeout_minutes" to value))
                }
            assertContains(error.message.orEmpty(), "approvals.timeout_minutes must be a positive whole number")
        }
    }
}
