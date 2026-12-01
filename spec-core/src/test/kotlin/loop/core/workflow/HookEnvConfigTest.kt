package loop.core.workflow

import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** m5-12: `hooks.env_allow`, the host names a hook keeps beside the basic ones and Loop's `LOOP_*` variables. */
class HookEnvConfigTest {
    private val folder: Path = createTempDirectory("loop-hook-env").toRealPath()
    private val loader = WorkflowLoader(env = mapOf("WIDGETS_TOKEN" to "secret-value"))

    private fun write(hooks: String): Path =
        folder.resolve("WORKFLOW.md").also {
            it.writeText(
                """
                |---
                |tracker:
                |  kind: files
                |  provider:
                |    token: ${'$'}WIDGETS_TOKEN
                |runner:
                |  kind: command
                |runners:
                |  command:
                |    command: ./agent.sh
                |hooks:
                |$hooks
                |---
                |Prompt
                """.trimMargin(),
            )
        }

    private fun config(hooks: String): WorkflowConfig = loader.load(write(hooks)).getOrThrow().config

    private fun error(hooks: String): WorkflowError.InvalidConfig = assertIs(loader.load(write(hooks)).exceptionOrNull())

    @Test
    fun `no hooks env_allow gives an empty set`() {
        assertEquals(emptySet(), config("  timeout_ms: 1000").hooks.envAllow)
        assertEquals(emptySet(), config("  timeout_ms: 1000").hookEnvAllowed)
    }

    @Test
    fun `hooks env_allow names host variables a hook keeps`() {
        val config = config("  env_allow: [JAVA_HOME, LOOP_HOOK_LOCK_TIMEOUT]")

        assertEquals(setOf("JAVA_HOME", "LOOP_HOOK_LOCK_TIMEOUT"), config.hooks.envAllow)
        assertEquals(setOf("JAVA_HOME", "LOOP_HOOK_LOCK_TIMEOUT"), config.hookEnvAllowed)
    }

    @Test
    fun `a name the workflow references never reaches a hook, even listed`() {
        val config = config("  env_allow: [JAVA_HOME, WIDGETS_TOKEN]")

        assertEquals(setOf("JAVA_HOME", "WIDGETS_TOKEN"), config.hooks.envAllow)
        assertEquals(setOf("JAVA_HOME"), config.hookEnvAllowed)
    }

    @Test
    fun `hooks env_allow must be a list of strings`() {
        assertEquals("hooks.env_allow must be a list of strings", error("  env_allow: JAVA_HOME").message)
        assertEquals("hooks.env_allow must be a list of strings", error("  env_allow: [[A]]").message)
    }

    @Test
    fun `a hooks env_allow entry that is not an env var name is a config error`() {
        listOf("1ABC", "A-B", "A B", "").forEach { name ->
            assertEquals(
                "hooks.env_allow entry \"$name\" must be an environment variable name",
                error("  env_allow: [\"$name\"]").message,
            )
        }
    }
}
