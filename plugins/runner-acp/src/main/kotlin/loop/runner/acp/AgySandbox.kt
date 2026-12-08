package loop.runner.acp

import loop.api.AttemptContext
import loop.api.RunnerEvent
import loop.api.RunnerProcess
import loop.api.RunnerSandbox
import loop.api.SandboxNeeds
import loop.api.SessionId
import loop.api.TurnId
import loop.runner.process.AgentHomeSecurity
import loop.runner.process.ProcessEvent
import loop.runner.process.SafeTree
import loop.runner.process.SandboxLaunch
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

/**
 * How `agy acp` runs in the host's sandbox (m5-22a): every process of a session, or of the Gemini merge risk reviewer,
 * starts wrapped by [runnerSandbox] in the agent's profile, or in the reviewer's read only one for a [reviewer] session.
 *
 * What `agy` needs (m5-22b, [launch]): its agent home ([AgyAgentHome]) as `HOME`, readable, of it only the keychain
 * folder writable, so its login is read from the agent keychain and what it loads at start is Loop's; and the attempt's
 * own `--gemini-dir` ([AgyIsolationDir]) as the process's folder, readable and writable, an exception to the deny on
 * `LOOP_HOME` that holds it, so the `agy/` root and the folders of the other attempts stay denied, and its folder nodes
 * read only, so a process the agent left running cannot swap them for a link. Nothing else of the home folder is
 * writable, `~/.gemini` included. A later attempt of the same issue loads a session from that folder only after
 * [AgyIsolationDir.checkBeforeLoad], which refuses anything `agy` and Loop do not write there, hooks and MCP servers
 * included, and rewrites its settings. Before each start the agent home's config is rewritten and its keychain unlocked
 * ([prepare]).
 *
 * Each process also gets a temporary folder of its own ([Process.temp]): for `agy` a `.loop-tmp-` folder in its gemini
 * dir, for another preset `loop-agy-<pid>-` in the host's temporary folder, `<pid>` Loop's, so under the `loop` prefix
 * every profile denies but the attempt's own. It is removed when the process ends, without following the links the
 * process may have planted there ([Process.delete]), and the folders of a Loop process that died before are swept when
 * a runner starts ([sweepStale]).
 *
 * `agy acp --sandbox` is dropped under `kind: seatbelt` ([dropsAgySandbox]): it applies a Seatbelt profile of its own,
 * which fails nested in Loop's (the m5-05 spike's finding 1, the spec's open question 3).
 */
internal class AgySandbox(
    private val runnerSandbox: RunnerSandbox,
    private val reviewer: Boolean,
    /** Where the temporary folders go, the host's temporary folder. */
    private val tempRoot: Path = Path.of(System.getProperty("java.io.tmpdir")),
    /** The host's environment, of which `security` gets `USER` and `LOGNAME`. */
    hostEnv: Map<String, String> = System.getenv(),
    /** m5-22b: agy's agent home, its `HOME` under the sandbox. */
    val agentHome: AgyAgentHome = AgyAgentHome.of(runnerSandbox.loopHome),
    /**
     * Unlocks the agent keychain of the agent home, with `security` inside the agent home's profile
     * ([loop.runner.process.AgentHome.keychainNeeds]), since an agent can write the keychain folder; a seam for tests.
     */
    private val unlock: (AgyAgentHome) -> Result<Unit> = { home ->
        runCatching { AgentHomeSecurity.sandboxed(home, hostEnv, runnerSandbox) }.mapCatching { home.unlock(it).getOrThrow() }
    },
) {
    /**
     * The temporary folder of one process, given as `TMPDIR`, which the process can write: for `agy` (m5-22b) in the
     * session's own gemini dir, for an ACP agent of another preset in the host's temporary folder. Either way it is moved
     * into [quarantine] before it is removed, under a name no profile opens: the agy root, which no profile names, or the
     * host's temporary folder under [GONE_PREFIX], a `loop` name every profile denies.
     */
    class Process(
        val temp: Path,
        private val quarantine: Path,
        /** True when the folder is in the session's gemini dir, so `agy` runs with the agent home as `HOME`. */
        val inGeminiDir: Boolean,
    ) {
        /**
         * Removes the folder, first moved aside in one rename, then deleted there without following a link: a process
         * the agent left running can no longer swap a folder of it for a link while Loop walks it, and a link it planted
         * is removed, never what it points to. A link in place of the folder itself is refused, only the link removed.
         * Null when done, else why it could not.
         */
        fun delete(): String? {
            val prefix = "could not remove the temporary folder $temp"
            return SafeTree.remove(temp, quarantine, prefix, if (inGeminiDir) SafeTree.QUARANTINE_PREFIX else GONE_PREFIX)
        }
    }

    /**
     * Rewrites what `agy` loads in its agent home ([AgyAgentHome.writeConfig]) and unlocks its keychain, since a restart
     * locks it, before each start of an `agy` process. Why the start is refused, naming the sign in, or null.
     */
    fun prepare(): String? {
        runCatching { agentHome.writeConfig() }
            .onFailure { return "could not rewrite the config of agy's agent home ${agentHome.root}: ${it.message}" }
        return unlock(agentHome).exceptionOrNull()?.let {
            "the agent keychain of ${agentHome.root} cannot be unlocked, run `${AgyAgentHome.SIGN_IN_COMMAND}`: ${it.message}"
        }
    }

    /** True when `--sandbox` is left out of `agy acp`: under Seatbelt, where agy's own profile fails nested. */
    val dropsAgySandbox: Boolean get() = runnerSandbox.sandbox.kind == SEATBELT

    /**
     * A fresh temporary folder for one process, mode 0700, named after this Loop process (see [sweepStale]); for an
     * `agy` session with its [geminiDir], a `.loop-tmp-` folder in it, the process's only writable folder. An ACP agent
     * of another preset runs in the agent's profile with no needs of its own: its workspace, this folder and what the
     * workflow's `sandbox:` block opens.
     */
    fun process(geminiDir: AgyIsolationDir? = null): Process {
        val mode = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString(FOLDER_MODE))
        val pid = ProcessHandle.current().pid()
        return if (geminiDir != null) {
            val prefix = "${AgyIsolationDir.PROCESS_TEMP_PREFIX}$pid-"
            Process(Files.createTempDirectory(geminiDir.path, prefix, mode), quarantine = geminiDir.path.parent, inGeminiDir = true)
        } else {
            Process(Files.createTempDirectory(tempRoot, "$TEMP_PREFIX$pid-", mode), quarantine = tempRoot, inGeminiDir = false)
        }
    }

    /** Removes the temporary folders that dead Loop processes left in [tempRoot]; why some could not go. */
    fun sweepStale(): List<String> = sweepStale(tempRoot)

    /**
     * The environment of a process of [ctx] in [process], from the agent environment [env]: what the host's sandbox adds
     * for an agent ([RunnerSandbox.environment], `TMPDIR` among it), and only `TMPDIR` for the reviewer. An `agy` process
     * also gets its agent home as `HOME` (m5-22b), so its login is read from the agent keychain.
     */
    fun environment(
        ctx: AttemptContext,
        env: Map<String, String>,
        process: Process,
    ): Map<String, String> {
        val base = if (reviewer) env + (TMPDIR to process.temp.toString()) else runnerSandbox.environment(ctx, env, process.temp)
        return if (process.inGeminiDir) base + (HOME to agentHome.root.toString()) else base
    }

    /**
     * The launch of a process of [ctx] in [process] whose `--gemini-dir` is [geminiDir], null for an ACP agent of
     * another preset, which declares no needs: the agent's profile, or the reviewer's in the workspace. Throws when the
     * profile cannot be built.
     *
     * An `agy` process (m5-22b) declares its agent home ([AgyAgentHome.needs]), readable, of it only the keychain folder
     * writable, and its gemini dir as its own folder, writable and an exception to the deny on `LOOP_HOME`, so the `agy/`
     * root and the folders of the other attempts stay denied. The gemini dir's folders Loop writes in
     * ([AgyIsolationDir.nodes]) are read only by their literal path, so the process cannot rename them or put a link in
     * their place. Its [executables] binary paths (the path found on the agent's `PATH` and its real path, Loop-316)
     * are also read only by their literal paths, so a self contained `agy` installed under the owner's home folder,
     * including through a symlink, can read itself while `$HOME` stays closed. The agent home's keychain folder is
     * named by the real path of the folder that holds it and its own name, its node pinned in every profile (Loop-252),
     * and checked before and after the build ([loop.runner.process.AgentHome.checkStateFolders]).
     */
    fun launch(
        ctx: AttemptContext,
        process: Process,
        geminiDir: AgyIsolationDir?,
        executables: List<Path> = emptyList(),
    ): SandboxLaunch {
        val declared =
            if (geminiDir != null) {
                RunnerProcess(geminiDir.path, agentHome.needs(), (geminiDir.nodes + executables).distinct())
            } else {
                RunnerProcess(process.temp, SandboxNeeds.NONE)
            }
        if (geminiDir != null) agentHome.checkStateFolders(declared.needs)
        val profile = if (reviewer) runnerSandbox.reviewer(ctx.workspace, declared) else runnerSandbox.agent(ctx, declared)
        if (geminiDir != null) agentHome.checkStateFolders(declared.needs)
        return SandboxLaunch(runnerSandbox.sandbox, profile)
    }

    companion object {
        /** The `sandbox.kind` of macOS Seatbelt. */
        const val SEATBELT = "seatbelt"

        /** Under the `loop` prefix that every profile denies, but the attempt's own temporary folder. */
        const val TEMP_PREFIX = "loop-agy-"

        /**
         * The name of a temporary folder moved aside to be removed, under [TEMP_PREFIX], so no profile opens it and a
         * sweep removes what a crash left of it.
         */
        const val GONE_PREFIX = "${TEMP_PREFIX}gone-"

        /**
         * The hosts `agy` reaches, declared for the proxy (m5-33, Loop-316):
         * - `cloudcode-pa.googleapis.com`, the model API endpoint its quota errors name, and
         *   `daily-cloudcode-pa.googleapis.com`, the default `--cloud_code_endpoint` of agy 1.5.26;
         * - `oauth2.googleapis.com`, Google's token endpoint, which a refresh of its login calls;
         * - `www.googleapis.com`, Google's account metadata endpoint read during session startup;
         * - `aicode.googleapis.com`, Google's AI code endpoint contacted during session startup;
         * - `lh3.googleusercontent.com`, Google's file host for user content, not an API: agy 1.5.26 fetches the
         *   signed in account's avatar there during session startup, and refusing it records a `network_refused`
         *   audit violation on every attempt.
         */
        val HOSTS: List<String> =
            listOf(
                "cloudcode-pa.googleapis.com",
                "daily-cloudcode-pa.googleapis.com",
                "oauth2.googleapis.com",
                "www.googleapis.com",
                "aicode.googleapis.com",
                "lh3.googleusercontent.com",
            )

        /**
         * Removes the temporary folders of `agy` processes in [tempRoot] whose Loop process, the PID after
         * [TEMP_PREFIX] in the name, is no longer alive, or whose name holds none, a folder moved aside under
         * [GONE_PREFIX] included, so a crash leaves none behind for long. A process left running may still write such a
         * folder, so each is moved aside first ([SafeTree.remove]). Never follows a link: a link with that name is left
         * alone. Why some could not go.
         */
        fun sweepStale(
            tempRoot: Path,
            isPidAlive: (Long) -> Boolean = { pid -> ProcessHandle.of(pid).map { it.isAlive }.orElse(false) },
        ): List<String> {
            val stale =
                try {
                    Files.newDirectoryStream(tempRoot, "$TEMP_PREFIX*").use { entries ->
                        entries.filter { Files.isDirectory(it, LinkOption.NOFOLLOW_LINKS) }.filter { folder ->
                            val pid =
                                folder.fileName
                                    .toString()
                                    .removePrefix(TEMP_PREFIX)
                                    .substringBefore('-', "")
                            pid.toLongOrNull()?.let { !isPidAlive(it) } ?: true
                        }
                    }
                } catch (e: IOException) {
                    return listOf("could not list $tempRoot: ${e.message}")
                }
            return stale.mapNotNull { SafeTree.remove(it, tempRoot, "could not remove the stale temporary folder $it", GONE_PREFIX) }
        }

        private const val TMPDIR = "TMPDIR"
        private const val HOME = "HOME"
        private const val PATH_ENV = "PATH"
        private const val FOLDER_MODE = "rwx------"

        /**
         * Resolves [program] as the spawned process will find it in [cwd] with [env]'s `PATH`: a path with `/` is
         * resolved against [cwd], and a bare name is looked up across absolute entries of `env["PATH"]`. Returns both
         * the matched path and its `toRealPath()` (deduplicated) so a symlinked binary and its target are both allowed,
         * or an empty list when no executable regular file matches.
         */
        fun resolveExecutable(
            program: String,
            env: Map<String, String>,
            cwd: Path,
        ): List<Path> {
            if (program.isBlank()) return emptyList()
            val runnable = { path: Path -> Files.isRegularFile(path) && Files.isExecutable(path) }
            val found =
                if ('/' in program) {
                    runCatching { cwd.resolve(program).toAbsolutePath().normalize() }.getOrNull()?.takeIf(runnable)
                } else {
                    env[PATH_ENV]
                        .orEmpty()
                        .split(File.pathSeparatorChar)
                        .asSequence()
                        .filter { it.isNotEmpty() }
                        .mapNotNull { dir -> runCatching { Path.of(dir) }.getOrNull()?.takeIf { it.isAbsolute } }
                        .firstNotNullOfOrNull { dir ->
                            runCatching { dir.resolve(program).normalize() }.getOrNull()?.takeIf(runnable)
                        }
                } ?: return emptyList()
            val real = runCatching { found.toRealPath() }.getOrNull()
            return listOfNotNull(found, real).distinct()
        }

        /**
         * The events of what the sandbox denied an `agy` process that [exited]: one [RunnerEvent.SandboxDenied] per
         * denial, then a [RunnerEvent.SandboxDenialsIncomplete] when the denials are not all known, all of the turn
         * [sessionId] and [turnId].
         */
        fun denials(
            exited: ProcessEvent.Exited,
            sessionId: SessionId,
            turnId: TurnId,
        ): List<RunnerEvent> =
            exited.denials.map { RunnerEvent.SandboxDenied(sessionId, turnId, it.operation, it.target) } +
                listOfNotNull(exited.incomplete?.let { RunnerEvent.SandboxDenialsIncomplete(sessionId, turnId, it.dropped, it.reason) })
    }
}
