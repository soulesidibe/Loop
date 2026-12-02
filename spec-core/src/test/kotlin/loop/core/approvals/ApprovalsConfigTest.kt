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

        assertEquals(listOf("echo \"two  blanks\"", "make deploy-staging"), config.commands)
    }

    @Test
    fun `a command of several lines, or with a control character, is refused at load`() {
        listOf("make deploy\nrm -rf /", "make\tdeploy", "make deploy\u001b[2K", "make deploy").forEach { command ->
            val error =
                assertFailsWith<WorkflowError.InvalidConfig>(command) { ApprovalsConfig.parse(mapOf("commands" to listOf(command))) }
            assertContains(error.message.orEmpty(), "approvals.commands must list commands of one line")
        }
    }
}
