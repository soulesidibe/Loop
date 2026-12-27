package loop.cli

import kotlinx.coroutines.runBlocking
import loop.api.EventSink
import loop.api.ProjectId
import loop.api.Redactor
import loop.api.RunId
import loop.core.events.SandboxDenialsIncomplete
import loop.core.events.SandboxDenied
import loop.core.sandbox.GitDenials
import loop.core.sandbox.GitPlace
import loop.core.sandbox.GitProfileSandbox
import loop.core.sandbox.HostPaths
import loop.core.sandbox.Profiles
import loop.core.verify.GitSandbox
import loop.core.verify.GitSandboxes
import loop.core.workflow.WorkflowFile
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import kotlin.time.Clock

/**
 * Loop-302: the sandbox of the git Loop runs for itself in the workspaces of [workflow], null when it has no `sandbox:`
 * block or its kind is `none`, where every git starts as before. Else a [GitProfileSandbox] over the provider of [host]
 * that serves the kind, for the workspaces of [places], the workspace root by default. A failure names why it cannot be
 * built: every git in a workspace then fails, never runs host side. The denials of a git process go to [record].
 */
internal fun gitSandboxFor(
    workflow: WorkflowFile,
    host: Host,
    places: () -> List<GitPlace> = { listOf(GitPlace(workflow.workspaceRoot)) },
    record: (GitDenials) -> Unit = {},
): Result<GitProfileSandbox>? {
    val config = workflow.config.sandbox?.takeUnless { it.none } ?: return null
    return runCatching {
        val provider =
            host.sandboxPlugins.getOrThrow().provider(config.kind)
                ?: throw IllegalStateException("no sandbox plugin serves the sandbox kind ${config.kind}")
        val paths: Result<HostPaths> by lazy {
            hostPaths(host.rawEnv, host.home, host.keychain.file).map { it.withSandbox(config) }
        }
        val project = workflow.path.toAbsolutePath().parent
        GitProfileSandbox(
            // `loop run` ends its reads when it stops, as those of the agents.
            sandbox = host.denialReads.of(provider.create()),
            config = config,
            deny = workflow.config.deny,
            loopHome = host.loopHome,
            places = places,
            host = { paths },
            project = project,
            projectObjects = projectObjects(workflow, host.rawEnv) ?: Profiles.gitFolder(project)?.resolve("objects"),
            record = record,
        )
    }
}

/**
 * Loop-302: the places of `loop replay`'s git, [workspaceRoot] and the temporary [parent] of the replay site once it is
 * made. A git in a kept workspace, such as the `worktree add` that starts its copy, may write the site. A git in the site
 * writes its worktree record and reads the git folder of the repository it is a worktree of, and the [projectObjects] a
 * clone borrows.
 */
internal fun replayPlaces(
    workspaceRoot: Path,
    parent: Path?,
    projectObjects: Path?,
): List<GitPlace> =
    listOfNotNull(
        GitPlace(workspaceRoot, writable = listOfNotNull(parent)),
        parent?.let {
            GitPlace(
                it,
                readable = listOfNotNull(projectObjects),
                writableFor = { site -> listOfNotNull(worktreeRecord(site)) },
                readableFor = { site -> listOfNotNull(worktreeRecord(site)?.let(::commonDir)) },
            )
        },
    )

/** The worktree record of the linked worktree [site], the folder its `.git` file names, null when it names none. */
internal fun worktreeRecord(site: Path): Path? {
    val dotGit = site.resolve(".git")
    if (!Files.isRegularFile(dotGit, LinkOption.NOFOLLOW_LINKS)) return null
    val line = runCatching { Files.readAllLines(dotGit).firstOrNull() }.getOrNull() ?: return null
    if (!line.startsWith(GITDIR)) return null
    return site.resolve(line.removePrefix(GITDIR).trim()).normalize()
}

/** The git folder the worktree [record] belongs to, as its `commondir` file names it, else two levels up. */
private fun commonDir(record: Path): Path {
    val named = runCatching { Files.readAllLines(record.resolve("commondir")).firstOrNull()?.trim() }.getOrNull()
    return if (named.isNullOrEmpty()) record.parent.parent else record.resolve(named).normalize()
}

private const val GITDIR = "gitdir:"

/**
 * The git sandbox of the workflow in effect, one per workflow (Loop-302): `loop run` keeps one [WorkflowFile] until a
 * reload, so the sandbox is built once per workflow, not at each git call, and a reload builds the next one. [build] is
 * [gitSandboxFor] in a run.
 */
internal class GitSandboxCache(
    private val build: (WorkflowFile) -> Result<GitSandbox>?,
) {
    private var last: Pair<WorkflowFile, Result<GitSandbox>?>? = null

    /** The sandbox of [workflow], built when [workflow] is not the one asked for last. */
    @Synchronized
    fun of(workflow: WorkflowFile): Result<GitSandbox>? {
        last?.takeIf { it.first === workflow }?.let { return it.second }
        return build(workflow).also { last = workflow to it }
    }

    /** The sandboxes read on whatever [workflow] says is in effect at each call. */
    fun sandboxes(workflow: () -> WorkflowFile): GitSandboxes = GitSandboxes { of(workflow()) }
}

/**
 * Loop-302: records what the sandbox denied a git Loop ran in a workspace, [read], as events of the run [runId] through
 * [sink]: one `sandbox_denied` of the process kind `git` per denial, its operation and target redacted by [redactor],
 * then `sandbox_denials_incomplete` when they are not all known. The git does not know its attempt, so the events carry
 * none. Nothing before the run has a sink. A failed record is dropped: the git's answer stands.
 */
internal fun recordGitDenials(
    read: GitDenials,
    sink: EventSink?,
    projectId: ProjectId,
    runId: RunId,
    redactor: Redactor,
    clock: Clock,
) {
    if (sink == null) return
    runBlocking {
        read.denials.forEach { denial ->
            val data = SandboxDenied.data(redactor.redact(denial.operation), redactor.redact(denial.target), SandboxDenied.GIT)
            sink.record(SandboxDenied.event(ts = clock.now(), projectId = projectId, data = data, runId = runId))
        }
        read.gap?.let { gap ->
            val data = SandboxDenialsIncomplete.data(gap.dropped, redactor.redact(gap.reason), SandboxDenied.GIT)
            sink.record(SandboxDenialsIncomplete.event(ts = clock.now(), projectId = projectId, data = data, runId = runId))
        }
    }
}

/**
 * Loop-302: why the git of [workflow]'s workspaces cannot run in the git profile, for preflight, null when it can or when
 * the workflow has no sandbox: the sandbox cannot be built, or `git version`, the [canary], fails under the profile.
 */
internal fun gitSandboxRefusal(
    workflow: WorkflowFile,
    built: Result<GitProfileSandbox>?,
    canary: (GitProfileSandbox) -> String? = { it.canary() },
): String? {
    val sandbox = built ?: return null
    val git = sandbox.getOrElse { return "cannot build the sandbox of Loop's git: ${it.message ?: it}" }
    return canary(git)?.let { "Loop's git cannot run in the ${workflow.config.sandbox?.kind} git profile: $it" }
}
