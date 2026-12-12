package loop.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.core.subcommands
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.optional
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.options.required
import kotlinx.coroutines.runBlocking
import loop.core.approvals.BuildFiles
import loop.core.approvals.GuardReplay
import loop.core.approvals.GuardReplayCases
import loop.core.verify.Holdouts
import kotlin.io.path.isDirectory

/** `loop guard <subcommand>`: commands about the guard model (m5-46). */
class GuardCommand(
    host: Host,
) : CliktCommand(name = "guard") {
    init {
        subcommands(GuardReplayCommand(host))
    }

    override fun help(context: Context): String = "Commands about the guard model"

    override fun run() = Unit
}

/**
 * `loop guard replay <folder> --model <name> [WORKFLOW.md]` (m5-46): each case of the replay set in [folder], one JSON
 * file per case ([GuardReplayCases]), asked of the guard model [model] through the guard Loop runs ([GuardReplay]), on
 * the runtime the model name picks, as `loop run` starts it ([guardReviewerFor]): with the runner sections of the
 * workflow, in the reviewer's read only profile under its sandbox, in a fresh folder under its workspace root. It prints
 * each case as it finishes, then how many answers matched, overall and by kind, and each case that did not match. It
 * stops once the first [GuardReplay.STOP_AFTER] cases asked got no answer, so a model name with a typo does not pay
 * for every call.
 *
 * Run by hand, never in CI: it calls a model. It never opens the store, records nothing and answers no real request.
 * Exit 0 printed, whatever matched; 1 the workflow cannot be loaded, the model's runtime cannot run here or no case got
 * an answer; 2 usage, a folder that does not exist or a malformed case.
 */
class GuardReplayCommand(
    private val host: Host,
) : GuardedCommand("replay", host) {
    private val folder by argument(name = "folder", help = "The folder of the replay set, one JSON file per case")
    private val model by option("--model", help = "The guard model to replay, its runtime chosen from its name").required()
    private val workflowPath by argument(
        name = "path-to-WORKFLOW.md",
        help = "The workflow whose runner sections and sandbox the guard runs with, default ./WORKFLOW.md",
    ).optional()

    override fun help(context: Context): String = "Run a replay set of approval requests and gray findings through a guard model"

    override fun body(scope: RedactorScope) {
        val name = model.trim()
        if (name.isEmpty()) refuse("--model must name the guard's model, such as claude-haiku-4-5", EXIT_USAGE)
        val dir =
            host.workingDir
                .resolve(folder)
                .toAbsolutePath()
                .normalize()
        if (!dir.isDirectory()) refuse("$dir is not a folder", EXIT_USAGE)
        val cases = GuardReplayCases.load(dir).getOrElse { refuse(it.message.orEmpty(), EXIT_USAGE) }
        val project =
            try {
                host.openProject(workflowPath ?: DEFAULT_WORKFLOW, Access.READ, scope)
            } catch (e: StartupFailure) {
                refuse(e.sentence, EXIT_STARTUP)
            }
        val workflow = project.workflow
        val runtime = RiskReviewerRuntime.of(name)
        guardUnavailable(workflow, name, host.rawEnv)?.let { why ->
            val fix = why.fix?.let { ". $it" }.orEmpty()
            refuse("the model $name runs on ${runtimeName(runtime)}, but ${why.cause}$fix", EXIT_STARTUP)
        }
        val sandbox =
            runnerSandboxFor(workflow, host).getOrElse { refuse("cannot build the sandbox of the guard: ${it.sentence()}", EXIT_STARTUP) }
        val reviewer =
            guardReviewerFor(workflow, name, host.rawEnv, agentEnvAllowedNames(workflow), Holdouts.dir(host.loopHome), sandbox)
                ?: refuse("the model $name runs on ${runtimeName(runtime)}, which cannot start here", EXIT_STARTUP)
        val guard = ReviewerGuardModel(name, reviewer, workflow.workspaceRoot)
        val buildFiles = workflow.config.guard?.buildFiles ?: BuildFiles.DEFAULT
        val report = runBlocking { GuardReplay(name, guard, buildFiles, project.redactor).run(cases) { echo(redact(it.line())) } }
        echo()
        report.lines().forEach { echo(redact(it)) }
        if (report.answered == 0) {
            refuse("the guard gave no answer to any case, check the model name and that its runtime runs here", EXIT_STARTUP)
        }
    }

    /** Prints [why] and exits with [code]. */
    private fun refuse(
        why: String,
        code: Int,
    ): Nothing {
        echo(redact("loop guard replay: $why."), err = true)
        throw ProgramResult(code)
    }

    private fun runtimeName(runtime: RiskReviewerRuntime): String =
        when (runtime) {
            RiskReviewerRuntime.ClaudeCode -> "Claude Code"
            RiskReviewerRuntime.Codex -> "Codex"
            RiskReviewerRuntime.Gemini -> "agy"
        }

    private companion object {
        const val DEFAULT_WORKFLOW = "WORKFLOW.md"
    }
}
