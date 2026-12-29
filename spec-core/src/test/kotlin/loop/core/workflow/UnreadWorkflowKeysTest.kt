package loop.core.workflow

import loop.api.PluginProfile
import loop.api.ProfileKey
import loop.api.ProfileType
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals

/** A key of `WORKFLOW.md` that Loop does not read gives one warning, and the load goes on. */
class UnreadWorkflowKeysTest {
    private val folder: Path = createTempDirectory("loop-unread-keys").toRealPath()

    private val bare = "tracker:\n  kind: files\nrunner:\n  kind: command\nrunners:\n  command:\n    command: ./agent.sh\n"

    private val runners =
        object : RunnerCheck {
            override fun problem(settings: RunnerSettings): String? = null

            override fun profile(kind: String): RunnerProfile? =
                RunnerProfile("command", PluginProfile(listOf(ProfileKey("command", ProfileType.STRING, required = true))))

            override fun sections(): List<String> = listOf("command", "claude-code")
        }

    private fun load(
        front: String,
        runnerCheck: RunnerCheck? = null,
    ): WorkflowFile {
        val file = folder.resolve("WORKFLOW.md").also { it.writeText("---\n$front---\nPrompt\n") }
        return WorkflowLoader(env = emptyMap(), runnerCheck = runnerCheck).load(file).getOrThrow()
    }

    private fun warnings(more: String): List<String> = load(bare + more).configWarnings

    /** The keys of the `code` kind in [lines], beside the check it needs. */
    private fun kind(
        verify: String = "",
        delivery: String = "",
    ) = "kinds:\n  code:\n    verify:\n      checks: [{ type: command, run: make check }]\n$verify" +
        if (delivery.isEmpty()) "" else "    delivery:\n$delivery"

    @Test
    fun `a misspelled budget is named with its path and the key it is close to`() {
        val workflow = load(bare + "budgets:\n  per_dy_usd: 20\n")

        assertEquals(
            listOf("budgets.per_dy_usd is not a key of budgets, Loop ignores it (did you mean per_day_usd?)"),
            workflow.configWarnings,
        )
        assertEquals(BudgetsConfig(), workflow.config.budgets)
    }

    @Test
    fun `a misspelled key of each section is named`() {
        val typos =
            mapOf(
                "budget:\n  per_day_usd: 20\n" to "budget is not a key of WORKFLOW.md, Loop ignores it (did you mean budgets?)",
                "poling:\n  interval_ms: 5\n" to "poling is not a key of WORKFLOW.md, Loop ignores it (did you mean polling?)",
                "zzz: 1\n" to "zzz is not a key of WORKFLOW.md, Loop ignores it",
                "agent:\n  max_turn: 3\n" to "agent.max_turn is not a key of agent, Loop ignores it (did you mean max_turns?)",
                "agent:\n  maxTurns: 3\n" to "agent.maxTurns is not a key of agent, Loop ignores it (did you mean max_turns?)",
                "retries:\n  attempts: 3\n" to "retries.attempts is not a key of retries, Loop ignores it",
                "hooks:\n  timeout: 3\n" to "hooks.timeout is not a key of hooks, Loop ignores it (did you mean timeout_ms?)",
                "workspace:\n  rot: x\n" to "workspace.rot is not a key of workspace, Loop ignores it (did you mean root?)",
                kind(verify = "      guards:\n        protect: [WORKFLOW.md]\n        denny: [added_skips]\n") to
                    "kinds.code.verify.guards.denny is not a key of kinds.code.verify.guards, Loop ignores it (did you mean deny?)",
                kind(verify = "      gaurds:\n        protect: [WORKFLOW.md]\n") to
                    "kinds.code.verify.gaurds is not a key of kinds.code.verify, Loop ignores it (did you mean guards?)",
                kind(delivery = "      auto_merge:\n        enable: true\n") to
                    "kinds.code.delivery.auto_merge.enable is not a key of kinds.code.delivery.auto_merge, " +
                    "Loop ignores it (did you mean enabled?)",
                "kinds:\n  code:\n    verify:\n      checks:\n        - { type: command, run: make, timout_ms: 5 }\n" to
                    "kinds.code.verify.checks[0].timout_ms is not a key of kinds.code.verify.checks[0], " +
                    "Loop ignores it (did you mean timeout_ms?)",
            )

        typos.forEach { (text, warning) -> assertEquals(listOf(warning), warnings(text), text) }
    }

    @Test
    fun `a key with no value is named too, and what is under an unread key is not`() {
        assertEquals(
            listOf("budgets.per_day is not a key of budgets, Loop ignores it (did you mean per_day_tokens?)"),
            warnings("budgets:\n  per_day:\n"),
        )
        assertEquals(1, warnings("extra:\n  one: { two: 3 }\n").size)
    }

    @Test
    fun `a misspelled label filter of the primary tracker is named`() {
        val text = bare.replace("  kind: files\n", "  kind: files\n  require_labels: [ready-for-agent]\n")

        assertEquals(
            listOf("tracker.require_labels is not a key of tracker, Loop ignores it (did you mean required_labels?)"),
            load(text).configWarnings,
        )
    }

    @Test
    fun `the budgets come before every other warning`() {
        val text = bare.replace("    command: ./agent.sh\n", "    command: ./agent.sh\n    comand: x\n")

        val warnings = load("zzz: 1\n${text}budget:\n  x: 1\nbudgets:\n  per_dy_usd: 20\n", runners).configWarnings

        assertEquals(
            listOf("budget", "budgets.per_dy_usd", "runners.command.comand", "zzz"),
            warnings.map { it.substringBefore(' ') },
        )
    }

    @Test
    fun `a runner section that no runner reads is named, one of another runner is not`() {
        val other = bare.replace("runners:\n", "runners:\n  claude-code:\n    any: 1\n")
        assertEquals(emptyList(), load(other, runners).configWarnings)

        assertEquals(
            listOf("runners.claude_code is not a key of runners, Loop ignores it (did you mean claude-code?)"),
            load(other.replace("claude-code", "claude_code"), runners).configWarnings,
        )
    }

    @Test
    fun `the maps with free names give no warning`() {
        val free =
            """
            |hooks:
            |  before_run: echo hi
            |codex:
            |  approval_policy: { anything: { here: 1 } }
            |agent:
            |  env: { ANY_NAME: x }
            |  max_concurrent_agents_by_state: { any state: 2 }
            |  max_concurrent_agents_by_tracker: { default: 1 }
            |context:
            |  windows: { any/model: 1000 }
            |exporters:
            |  any: { key: 1 }
            |resources:
            |  - { kind: any, id: one, provider: { any: x } }
            |kinds:
            |  code:
            |    verify:
            |      checks: [{ type: command, run: make check }]
            |    delivery:
            |      pull_request:
            |        repo: acme/widgets
            |        token: keychain:any
            |        milestone_bases: { Any title: release/1 }
            |        merge: { ci: none }
            |      on_delivered:
            |        move_to: { default: done }
            |  any-name:
            |    match: { label: any }
            |    verify:
            |      checks: [{ type: command, run: make check }]
            |
            """.trimMargin()
        val file = folder.resolve("WORKFLOW.md").also { it.writeText("---\n$bare$free---\nPrompt\n") }

        val warnings =
            WorkflowLoader(env = emptyMap(), deferSecrets = true)
                .load(file)
                .getOrThrow()
                .configWarnings

        assertEquals(listOf("resources kind \"any\" has no resource provider, Loop holds its resources as plain locks"), warnings)
    }

    @Test
    fun `two loads at once keep their own keys`() {
        val loader = WorkflowLoader(env = emptyMap())
        val files =
            listOf("budgets:\n  per_day_usd: 1\n", "budgets:\n  per_dy_usd: 1\n").mapIndexed { index, text ->
                folder.resolve("$index.md").also { it.writeText("---\n$bare$text---\nPrompt\n") }
            }

        val counts =
            (0 until 200)
                .toList()
                .parallelStream()
                .map {
                    it % 2 to
                        loader
                            .load(files[it % 2])
                            .getOrThrow()
                            .configWarnings.size
                }.toList()

        counts.forEach { (index, warnings) -> assertEquals(index, warnings) }
    }
}
