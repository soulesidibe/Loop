package loop.core.workflow

import kotlinx.coroutines.runBlocking
import loop.core.sandbox.SandboxCheck
import loop.core.secrets.KeychainSecrets
import loop.core.template.TemplateEngine
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * m5-20, story 155: preflight refuses a workflow that would run its workers unsandboxed in silence. A workflow with no
 * `sandbox:` block fails with `invalid_config`, and `kind: none` is the explicit way out. `kind: seatbelt` fails off
 * macOS, with `workspace.git: hooks`, and with a runner whose `sandbox` capability is false, naming the runner. The
 * platform and the runner's capability are injected. The refusal while gh's token sits in the login keychain is not
 * built, since the m5-38 probe found that the Security framework does not reach a keychain file the profile denies.
 */
class SandboxPreflightTest {
    private val folder: Path = createTempDirectory("loop-sandbox-preflight").toRealPath()
    private val home: Path = createTempDirectory("loop-sandbox-preflight-home").toRealPath()

    /** Serves `seatbelt` only, as the host does with the Seatbelt provider of m5-38. */
    private val seatbelt = SandboxCheck { kind -> Result.success(kind == "seatbelt") }

    private fun workflow(
        sandbox: String?,
        git: String = "clone",
    ): Path =
        folder.resolve("WORKFLOW.md").also {
            it.writeText(
                """
                |---
                |tracker:
                |  kind: files
                |workspace:
                |  git: $git
                |runner:
                |  kind: command
                |runners:
                |  command:
                |    command: ./agent.sh
                |${sandbox.orEmpty()}
                |---
                |Work on {{ issue.identifier }}
                """.trimMargin(),
            )
        }

    private fun check(
        path: Path,
        osName: String = "Mac OS X",
        runnerSandbox: (WorkflowFile) -> Boolean? = { true },
    ): PreflightResult {
        val env = mapOf("HOME" to home.toString())
        val loader = WorkflowLoader(env = env, home = home, sandboxCheck = seatbelt, keychain = KeychainSecrets(env = env))
        val result =
            runBlocking {
                Preflight(
                    loader = loader,
                    path = path,
                    templates = TemplateEngine(),
                    promptModel = { null },
                    sandbox = SandboxPreflight(osName = osName, runnerSandbox = runnerSandbox),
                    trackerCheck = { null },
                ).check()
            }
        return if (result is PreflightResult.Failed) result.copy(source = null) else result
    }

    @Test
    fun `a workflow with no sandbox block fails with invalid_config naming both ways to write it`() {
        assertEquals(
            PreflightResult.Failed(
                "invalid_config",
                "WORKFLOW.md has no sandbox: block, add sandbox: { kind: seatbelt } to run the workers in the sandbox, " +
                    "or sandbox: { kind: none } to run them unsandboxed",
            ),
            check(workflow(sandbox = null)),
        )
    }

    @Test
    fun `kind none passes, whatever the platform, the git mode and the runner`() {
        val result =
            check(workflow("sandbox:\n  kind: none", git = "hooks"), osName = "Linux", runnerSandbox = { false })

        assertIs<PreflightResult.Ok>(result)
    }

    @Test
    fun `kind seatbelt with workspace git hooks fails, since a sandbox needs clone workspaces`() {
        assertEquals(
            PreflightResult.Failed(
                "invalid_config",
                "sandbox.kind is seatbelt, and workspace.git is hooks, whose workspaces keep their git folder in the " +
                    "project; a sandbox needs workspace.git: clone",
            ),
            check(workflow("sandbox:\n  kind: seatbelt", git = "hooks")),
        )
    }

    @Test
    fun `kind seatbelt with a runner whose sandbox capability is false fails naming the runner`() {
        assertEquals(
            PreflightResult.Failed(
                "invalid_config",
                "sandbox.kind is seatbelt, and the command runner cannot run in the sandbox; " +
                    "use a runner that can, or sandbox: { kind: none }",
            ),
            check(workflow("sandbox:\n  kind: seatbelt"), runnerSandbox = { false }),
        )
    }

    @Test
    fun `kind seatbelt off macOS fails with the reason`() {
        assertEquals(
            PreflightResult.Failed(
                "invalid_config",
                "sandbox.kind is seatbelt, which runs only on macOS, and this system is Linux; " +
                    "sandbox: { kind: none } runs the workers unsandboxed here",
            ),
            check(workflow("sandbox:\n  kind: seatbelt"), osName = "Linux"),
        )
    }

    @Test
    fun `kind seatbelt on macOS with clone workspaces and a runner that can run in it passes`() {
        assertIs<PreflightResult.Ok>(check(workflow("sandbox:\n  kind: seatbelt")))
    }
}
