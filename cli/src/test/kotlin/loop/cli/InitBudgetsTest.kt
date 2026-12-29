package loop.cli

import loop.core.workflow.BudgetsConfig
import kotlin.io.path.exists
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals

/** The budgets that `loop init` writes as a comment, so the user sees the keys. */
internal class InitBudgetsTest : InitCommandFixture() {
    private fun budgets(tool: String): BudgetsConfig {
        packageJson()
        if (!project.resolve(".git").exists()) gitRepository()
        val result = init("--force", "--yes", tools = setOf(tool))
        assertEquals(0, result.statusCode, result.output)
        return loadedBudgets()
    }

    private fun loadedBudgets(): BudgetsConfig {
        assertLoads(MAC)
        return host(MAC)
            .workflowLoader()
            .load(workflow)
            .getOrThrow()
            .config.budgets
    }

    /** The budgets once the user removed the first `#` of each line of the block. */
    private fun turnedOn(): BudgetsConfig {
        val settings = written().substringAfter("\n#budgets:\n", "").lines().takeWhile { it.startsWith("#  ") }
        val block = listOf("#budgets:") + settings
        workflow.writeText(written().replace(block.joinToString("\n"), block.joinToString("\n") { it.removePrefix("#") }))
        return loadedBudgets()
    }

    @Test
    fun `the budgets are off, and each line of the comment is a setting`() {
        assertEquals(BudgetsConfig(), budgets("claude"))
        assertContains(written(), "A dollar limit holds only with the claude-code runner")

        assertEquals(BudgetsConfig(perIssueTokens = 20_000_000, perDayTokens = 100_000_000, perDayUsd = 20.0), turnedOn())
    }

    @Test
    fun `a runner that reports no cost gets no dollar budget`() {
        for (tool in listOf("codex", "agy")) {
            assertEquals(BudgetsConfig(), budgets(tool), tool)
            assertContains(written(), "A dollar limit holds only with the claude-code runner")

            assertEquals(BudgetsConfig(perIssueTokens = 20_000_000, perDayTokens = 100_000_000), turnedOn(), tool)
        }
    }
}
