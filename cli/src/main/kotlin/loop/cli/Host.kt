package loop.cli

import loop.api.AgentEnvPolicy
import loop.api.AgentRunner
import loop.api.DeliveryExecutor
import loop.api.HostGit
import loop.api.ProjectId
import loop.api.RiskReviewer
import loop.api.RunnerCapabilities
import loop.api.RunnerSandbox
import loop.api.SandboxProvider
import loop.api.SecretRedactor
import loop.api.TrackerAdapter
import loop.api.TrackerContext
import loop.api.TrackerError
import loop.api.isBasicEnvName
import loop.core.resources.ResourceCheck
import loop.core.sandbox.HostPaths
import loop.core.sandbox.SandboxCheck
import loop.core.sandbox.SandboxConfig
import loop.core.secrets.KeychainReference
import loop.core.secrets.KeychainSecrets
import loop.core.trackers.TrackerEntry
import loop.core.trackers.TrackerRegistry
import loop.core.verify.Holdouts
import loop.core.workflow.ChannelConfig
import loop.core.workflow.ConfigValue
import loop.core.workflow.DeliveryPolicy
import loop.core.workflow.PullRequestConfig
import loop.core.workflow.RunnerCheck
import loop.core.workflow.TrackerCheck
import loop.core.workflow.WorkflowFile
import loop.core.workflow.WorkflowLoader
import loop.core.workspace.GitHubPackageFetch
import loop.core.workspace.GradleDistributions
import loop.core.workspace.HttpDownload
import loop.core.workspace.SwiftPackageCopies
import loop.runner.acp.AcpSettings
import loop.runner.acp.AgyPreflight
import loop.runner.acp.GeminiRiskReviewer
import loop.runner.claudecode.ClaudeCodePreflight
import loop.runner.claudecode.ClaudeCodeRiskReviewer
import loop.runner.claudecode.ClaudeCodeSettings
import loop.runner.claudecode.PreflightResult
import loop.runner.codex.CodexAgentHome
import loop.runner.codex.CodexAppServerSettings
import loop.runner.codex.CodexRiskReviewer
import loop.runner.process.AgentHome
import loop.tracker.github.GitHubAppSettings
import loop.tracker.github.GitHubClients
import loop.tracker.github.GitHubCredential
import loop.tracker.github.GitHubDelivery
import loop.tracker.github.GitHubRulesets
import loop.tracker.github.GitHubToken
import loop.tracker.github.GitHubTokenShape
import loop.tracker.github.GitHubTracker
import loop.tracker.github.GitHubTrackerProvider
import loop.tracker.github.GitHubTrackerSettings
import loop.tracker.github.GitHubTransport
import loop.tracker.github.GitPush
import loop.tracker.github.JdkGitHubTransport
import java.io.File
import java.io.IOException
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.io.path.Path
import kotlin.time.Clock

/**
 * What the cli reads from the machine, read once in [main] and passed down: the env,
 * the launcher property the start script sets (plan D7) and the user's home.
 * [runnerPreflight] checks that the configured runner can start on this machine (uid,
 * managed settings), a seam so tests do not depend on the machine running them.
 */
class Host(
    env: Map<String, String>,
    private val launcherProperty: String?,
    userHome: String,
    val runnerPreflight: (WorkflowFile) -> PreflightResult = { runnerPreflight(it, env) },
    /** The running build's version (m1-12), recorded on every attempt; tests can fake it. */
    val loopVersion: String = BuildInfo.UNKNOWN,
    /** m4-09: what starts `loop run`'s sleep assertion, `caffeinate` on macOS, null on other systems; tests fake it. */
    val awakeLauncher: AwakeLauncher? = AwakeLauncher.forSystem(),
    /** Working directory for resolving relative workflow paths; defaults to the JVM's cwd. */
    val workingDir: Path = Path("").toAbsolutePath().normalize(),
    /**
     * m5-13: what the command's loads read a `keychain:<service>` reference with, host side: `/usr/bin/security`, over
     * the basic names of [env] only, from Loop's own keychain file, `LOOP_KEYCHAIN` of [env] or
     * `~/Library/Keychains/loop.keychain-db` (#196). One per command, so `loop run` reads an item once. Tests give a
     * fake `security`.
     */
    val keychain: KeychainSecrets = KeychainSecrets(env = env),
    /** m5-20: the `os.name` of this machine, which tells whether `sandbox.kind: seatbelt` can run; tests fake it. */
    val osName: String = System.getProperty("os.name").orEmpty(),
    /**
     * m5-19: what excludes a runtime's agent home from Time Machine for `loop sign-in` ([loop.runner.process.BackupExclusion]);
     * tests fake it so they do not invoke macOS backup tools.
     */
    val excludeFromBackup: (AgentHome) -> Result<Unit> = AgentHome::excludeFromBackup,
    /** m5-21: the same for Codex's agent home, for `loop sign-in codex`; tests fake it. */
    val excludeCodexHomeFromBackup: (CodexAgentHome) -> Result<Unit> = CodexAgentHome::excludeFromBackup,
    /**
     * m5-22a: the runner plugins this host uses instead of those it finds, null to find them; tests give a provider that
     * declares a capability its runner does not declare yet.
     */
    private val runners: Result<RunnerPlugins>? = null,
    /** Tests may inject sandbox plugins instead of discovering them through ServiceLoader. */
    private val sandboxes: Result<SandboxPlugins>? = null,
    /** Tests may inject host paths so sign-in tests run off macOS without `getconf DARWIN_USER_TEMP_DIR`. */
    private val hostPathsOverride: Result<HostPaths>? = null,
    /** Loop-551: what `loop run` downloads a Gradle distribution with on the host; tests fake it, so no test reaches the network. */
    val gradleDownload: GradleDistributions.Download = HttpDownload(),
    /** What `loop run` mirrors pinned GitHub Swift packages with on the host; tests fake it, so no test reaches the network. */
    val swiftPackageFetch: SwiftPackageCopies.GitFetch = GitHubPackageFetch(env),
    /** The home of the Java Loop runs on, which the agent's `loop tool` commands run on too; tests give one in a fake home. */
    javaHome: Path = Path(System.getProperty("java.home")),
) {
    /** The real path of the Java home, read once, since a profile opens it by that path. */
    val javaHome: Path = runCatching { javaHome.toRealPath() }.getOrDefault(javaHome.toAbsolutePath().normalize())

    /** The reads of what the sandbox denied the runners' and reviewers' processes, which `loop run` ends when it stops. */
    val denialReads: DenialReads = DenialReads()

    /**
     * The process env as read in [main], unfiltered. The agent env starts from it (minus the
     * names a runner removes), so no runner reads `System.getenv()` on its own.
     */
    val rawEnv: Map<String, String> = env

    /** `HOME` when set, so a test or an operator can redirect it, else the JVM's user home. */
    val home: Path = Path(env("HOME") ?: userHome).toAbsolutePath().normalize()

    /** The machine level folder (ADR 0001): `LOOP_HOME`, default `~/.loop`. */
    val loopHome: Path =
        (env("LOOP_HOME")?.let { Path(it) } ?: home.resolve(".loop"))
            .toAbsolutePath()
            .normalize()

    val path: String? get() = env("PATH")

    /** The JARs of `<LOOP_HOME>/plugins/` (m3-04), opened once, so the runner and tracker plugins of a JAR share its loader. */
    private val pluginFolder: Result<PluginFolder> by lazy { PluginFolder.open(loopHome.resolve(PLUGINS_DIR)) }

    /** The runner plugins of this host (m3-04): the classpath's, then those of the JARs in `<LOOP_HOME>/plugins/`. */
    val runnerPlugins: Result<RunnerPlugins> by lazy {
        runners ?: pluginFolder.fold(onSuccess = { RunnerPlugins.discover(it) }, onFailure = { Result.failure(it) })
    }

    /** The tracker plugins of this host (m3-05), found like [runnerPlugins]: `files` and `github` on the classpath, then the JARs'. */
    val trackerPlugins: Result<TrackerPlugins> by lazy {
        pluginFolder.fold(onSuccess = { TrackerPlugins.discover(it) }, onFailure = { Result.failure(it) })
    }

    /**
     * The event exporter plugins of this host (m4-42), found like [runnerPlugins]: `otel` on the classpath, then the
     * JARs'. Only `loop run` uses them, when `WORKFLOW.md` has an `exporters:` section.
     */
    val exporterPlugins: Result<ExporterPlugins> by lazy {
        pluginFolder.fold(onSuccess = { ExporterPlugins.discover(it) }, onFailure = { Result.failure(it) })
    }

    /**
     * The resource plugins of this host (m4-24), found like [runnerPlugins]: none on the classpath until the providers
     * of m4-27 and m4-28, then the JARs'. A `resources:` kind none serves is a plain lock.
     */
    val resourcePlugins: Result<ResourcePlugins> by lazy {
        pluginFolder.fold(onSuccess = { ResourcePlugins.discover(it) }, onFailure = { Result.failure(it) })
    }

    /**
     * The sandbox plugins of this host (m5-18), found like [runnerPlugins]: none on the classpath until the Seatbelt
     * provider of m5-38, then the JARs'. A `sandbox.kind` none serves fails preflight with `invalid_config`.
     */
    val sandboxPlugins: Result<SandboxPlugins> by lazy {
        sandboxes ?: pluginFolder.fold(onSuccess = { SandboxPlugins.discover(it) }, onFailure = { Result.failure(it) })
    }

    /** The host paths of this machine for sandbox profiles, overridable by tests running off macOS. */
    fun resolveHostPaths(): Result<HostPaths> = hostPathsOverride ?: hostPaths(rawEnv, home, keychain.file)

    /**
     * The [WorkflowLoader] every command uses: this env and home, [trackerPlugins], [runnerPlugins] and
     * [resourcePlugins]. Plugins that could not be found fail every load with the reason, resource plugins only when
     * `resources:` declares a resource. With [deferSecrets] (bl-70), an unset secret is named in
     * the loaded workflow instead of failing the load, see [WorkflowLoader].
     */
    fun workflowLoader(deferSecrets: Boolean = false): WorkflowLoader =
        workflowLoader(
            rawEnv,
            home,
            deferSecrets = deferSecrets,
            keychain = keychain,
            runners = runnerPlugins.fold({ it }, { RunnerCheck { _ -> it.sentence() } }),
            trackers =
                trackerPlugins.fold({ it }, { error ->
                    TrackerCheck { _ ->
                        Result.failure(IllegalStateException(error.sentence()))
                    }
                }),
            resources =
                resourcePlugins.fold({ it }, { error ->
                    ResourceCheck { _ ->
                        Result.failure(IllegalStateException(error.sentence()))
                    }
                }),
            sandboxes =
                sandboxPlugins.fold({ it }, { error ->
                    SandboxCheck { _ ->
                        Result.failure(IllegalStateException(error.sentence()))
                    }
                }),
        )

    /** A non blank env value, or null. */
    fun env(name: String): String? = rawEnv[name]?.takeIf { it.isNotBlank() }

    /** The `loop` launcher: the `loop.launcher` property, else `LOOP_LAUNCHER`; it must be an executable file. */
    fun launcher(): Result<Path> {
        val raw =
            launcherProperty?.takeIf { it.isNotBlank() }
                ?: env("LOOP_LAUNCHER")
                ?: return Result.failure(
                    IllegalStateException("no launcher, set the loop.launcher property or LOOP_LAUNCHER"),
                )
        val launcher = Path(raw).toAbsolutePath().normalize()
        if (!Files.isRegularFile(launcher) || !Files.isExecutable(launcher)) {
            return Result.failure(IllegalStateException("the launcher $launcher is not an executable file"))
        }
        return Result.success(launcher)
    }

    companion object {
        fun current(keychain: KeychainSecrets = keychain()): Host =
            Host(
                env = System.getenv(),
                launcherProperty = System.getProperty("loop.launcher"),
                userHome = System.getProperty("user.home"),
                loopVersion = BuildInfo.current(),
                keychain = keychain,
            )

        /**
         * m5-13: the Keychain reader of this process, `/usr/bin/security` unless [SECURITY_PROPERTY] names another, over
         * the keychain file the process env names (#196, [KeychainSecrets.fileOf]). [main] builds one and shares it
         * between the [Host] and its internal error fallback, so a crash never runs `security` again and still redacts
         * a value already read.
         */
        fun keychain(): KeychainSecrets =
            KeychainSecrets(
                security =
                    System
                        .getProperty(SECURITY_PROPERTY)
                        ?.takeIf { it.isNotBlank() }
                        ?.let(::Path)
                        ?: KeychainSecrets.DEFAULT_SECURITY,
                env = System.getenv(),
            )

        /**
         * m5-13: the property that points Loop at another `security` than `/usr/bin/security`, a seam for the tests of
         * the installed launcher, which set it in `LOOP_OPTS`. An operator never needs it. It must be an absolute path,
         * else every read fails naming the service, see [KeychainSecrets].
         */
        const val SECURITY_PROPERTY: String = "loop.keychain.security"
    }
}

/** Plan D5: the first 16 hex characters of the SHA-256 of the real path of `WORKFLOW.md`. */
fun projectIdOf(workflowRealPath: Path): ProjectId {
    val digest =
        MessageDigest
            .getInstance("SHA-256")
            .digest(workflowRealPath.toString().toByteArray(Charsets.UTF_8))
    return ProjectId(digest.joinToString("") { "%02x".format(it) }.take(PROJECT_ID_HEX_CHARS))
}

/**
 * A [WorkflowLoader] over [env] and [home] that selects the tracker with [trackers] (m3-05), checks the runner with
 * [runners] (m3-04) and tells the resource kinds a provider serves with [resources] (m4-24), all the classpath's plugins
 * by default, requiring every secret unless [deferSecrets] (bl-70). A `keychain:<service>` reference is read with
 * [keychain] (m5-13).
 */
fun workflowLoader(
    env: Map<String, String>,
    home: Path,
    runners: RunnerCheck = RunnerPlugins.classpath,
    trackers: TrackerCheck = TrackerPlugins.classpath,
    deferSecrets: Boolean = false,
    resources: ResourceCheck = ResourcePlugins.classpath,
    keychain: KeychainSecrets = KeychainSecrets(env = env),
    sandboxes: SandboxCheck = SandboxPlugins.classpath,
): WorkflowLoader =
    WorkflowLoader(
        env = env,
        home = home,
        trackerCheck = trackers,
        runnerCheck = runners,
        deferSecrets = deferSecrets,
        resourceCheck = resources,
        keychain = keychain,
        sandboxCheck = sandboxes,
    )

/**
 * The sandbox plugins of a host (m5-18, PLAN 11.2 layer 2): every [SandboxProvider] found with `ServiceLoader` on
 * `loop.api.SandboxProvider`, like the resource plugins, first on the classpath, then in each JAR of the plugin folder,
 * each serving one `sandbox.kind`. As the [SandboxCheck] of the loader, it tells whether a provider serves a kind.
 */
class SandboxPlugins private constructor(
    private val found: List<PluginFolder.Found<SandboxProvider>>,
) : SandboxCheck {
    /** The kinds served, classpath first in `ServiceLoader` order, then the JARs' by file name. */
    val kinds: List<String> = found.map { it.provider.kind }

    /** The provider serving [kind], or null when none does. */
    fun provider(kind: String): SandboxProvider? = found.firstOrNull { it.provider.kind == kind }?.provider

    override fun serves(kind: String): Result<Boolean> = Result.success(provider(kind) != null)

    companion object {
        /** The registry of [found], or a failure naming a provider of a blank kind or of `none`, or both providers of one kind. */
        fun of(found: List<PluginFolder.Found<SandboxProvider>>): Result<SandboxPlugins> {
            val owners = mutableMapOf<String, PluginFolder.Found<SandboxProvider>>()
            for (entry in found) {
                val kind = entry.provider.kind
                if (kind.isBlank() || kind == SandboxConfig.NONE) {
                    return Result.failure(IllegalStateException("the sandbox plugin ${entry.describe()} serves the kind \"$kind\""))
                }
                owners[kind]?.let {
                    return Result.failure(
                        IllegalStateException(
                            "two sandbox plugins serve the sandbox kind \"$kind\": ${it.describe()} and ${entry.describe()}",
                        ),
                    )
                }
                owners[kind] = entry
            }
            return Result.success(SandboxPlugins(found))
        }

        /** The providers of the classpath, then those of each JAR of [folder]. A JAR or a provider that cannot load fails, naming it. */
        fun discover(folder: PluginFolder): Result<SandboxPlugins> =
            runCatching { folder.providers(SandboxProvider::class.java, "sandbox plugins") }
                .fold(onSuccess = ::of, onFailure = { Result.failure(it) })

        /** The classpath's providers only, for a loader built without a host (tests, the startup redactor). */
        val classpath: SandboxPlugins by lazy { discover(PluginFolder.CLASSPATH_ONLY).getOrThrow() }

        private fun PluginFolder.Found<SandboxProvider>.describe(): String =
            "${provider.javaClass.name} from ${PluginFolder.describe(source)}"
    }
}

/**
 * The tracker named by `tracker.kind` (m3-05): the provider of [plugins] whose kind matches builds it from the
 * settings the loader read. Throws [IllegalStateException] when no provider answers to the kind (bl-104), which a
 * workflow loaded through [plugins] never has. [onWarning] gets the adapter's operator
 * warnings, such as a `blocked_by` id with no issue file (m1-09). A move to a handoff state removes [requiredLabels],
 * by default the workflow's, read at each move (m2-23). A GitHub tracker sends through [gitHub] (m4-48).
 */
fun trackerFor(
    workflow: WorkflowFile,
    loopHome: Path,
    onWarning: (String) -> Unit = {},
    onMalformed: (TrackerError.Malformed) -> Unit = {},
    requiredLabels: () -> List<String> = { workflow.requiredLabels },
    plugins: TrackerPlugins = TrackerPlugins.classpath,
    gitHub: GitHubClients = GitHubClients(),
): TrackerAdapter =
    adapterFor(workflow.trackers.primary, loopHome, onWarning, onMalformed, requiredLabels, plugins, gitHub, approversOf(workflow))

/**
 * m4-11: the [TrackerRegistry] of [workflow], each tracker built by its plugin like [trackerFor] builds the primary
 * one. m4-13: a tracker's move to a handoff state removes its own `required_labels`, never another tracker's, as
 * [requiredLabels] gives them by tracker id at each move, by default those of [workflow]. `loop run` polls them all.
 * m4-48: every GitHub tracker sends through [gitHub], so two of one origin and token share one rate limit hold, and
 * `loop run` passes the clients its pull request delivery uses too.
 */
fun trackerRegistryFor(
    workflow: WorkflowFile,
    loopHome: Path,
    onWarning: (String) -> Unit = {},
    onMalformed: (TrackerError.Malformed) -> Unit = {},
    requiredLabels: (String) -> List<String> = { id ->
        workflow.trackers
            .entry(id)
            ?.requiredLabels
            .orEmpty()
    },
    plugins: TrackerPlugins = TrackerPlugins.classpath,
    gitHub: GitHubClients = GitHubClients(),
): TrackerRegistry =
    TrackerRegistry.build(workflow.trackers) { entry ->
        adapterFor(entry, loopHome, onWarning, onMalformed, { requiredLabels(entry.id) }, plugins, gitHub, approversOf(workflow))
    }

/** The logins of `channel.approvers` of [workflow], which a tracker that posts as a GitHub App trusts (Loop-640). */
private fun approversOf(workflow: WorkflowFile): List<String> =
    workflow.config.channel.approvers
        .orEmpty()

/** The adapter of [entry] by its plugin; the GitHub plugin builds it over [gitHub], the run's clients (m4-48). */
private fun adapterFor(
    entry: TrackerEntry,
    loopHome: Path,
    onWarning: (String) -> Unit,
    onMalformed: (TrackerError.Malformed) -> Unit,
    requiredLabels: () -> List<String>,
    plugins: TrackerPlugins,
    gitHub: GitHubClients,
    approvers: List<String>,
): TrackerAdapter {
    val provider = plugins.provider(entry.kind) ?: throw IllegalStateException(plugins.unsupported(entry.kind))
    val locks = loopHome.resolve("locks")
    val context = TrackerContext(entry.dir, locks, onMalformed, onWarning, requiredLabels, entry.activeStates, approvers)
    return if (provider is GitHubTrackerProvider) {
        provider.create(
            entry.settings,
            context,
            gitHub,
        )
    } else {
        provider.create(entry.settings, context)
    }
}

/**
 * The pull request delivery of [workflow] (m2-25), null when its kind sets no `delivery.pull_request`. `repo` and
 * `token` default to the github tracker's, `api_url` to the tracker's, else GitHub's. The token is read from [env]
 * by its variable, or since m5-13 from [WorkflowFile.keychainValues] by its service; of git processes only the push
 * gets it, through a credential helper. Commits are pushed from the
 * project repository, the folder of `WORKFLOW.md`, as the worktree hooks see it, to the explicit URL of `repo` on
 * the host of `api_url`. Null too when a setting is missing, which the preflight refuses first, or when `api_url`
 * gives no URL Loop may push to. Built anew on each call: `loop run` keeps one per settings in [DeliveryExecutors].
 * Its GitHub requests go through [gitHub] (m4-48).
 */
fun deliveryFor(
    workflow: WorkflowFile,
    env: Map<String, String>,
    gitHub: GitHubClients = GitHubClients(),
): DeliveryExecutor? = DeliverySettings.of(workflow, env)?.build(env, gitHub)

/**
 * m3-15, note 12 of the triage: the pull request delivery of each workflow, built once per repository, API URL, token
 * and base and kept for the life of the run, so no HTTP client is built per poll of the CI wait. A reload with the same
 * settings keeps the same executor. [toString] never shows a token. m4-48 (bl-50): its GitHub requests, the CI wait's
 * polls included, go through the client of [gitHub] for its API URL and token, so they share one rate limit hold with
 * the run's GitHub trackers of the same origin and token, kept for the life of the run. By default its own clients over
 * [transport] and [clock].
 */
class DeliveryExecutors(
    private val env: Map<String, String>,
    transport: GitHubTransport = JdkGitHubTransport(),
    clock: Clock = Clock.System,
    private val gitHub: GitHubClients = GitHubClients(transport, clock),
) {
    private val built = ConcurrentHashMap<DeliverySettings, DeliveryExecutor>()

    /** The executor of [workflow]'s pull request delivery, the one already built for its settings; null like [deliveryFor]. */
    fun of(workflow: WorkflowFile): DeliveryExecutor? {
        val settings = DeliverySettings.of(workflow, env) ?: return null
        return built.computeIfAbsent(settings) { it.build(env, gitHub) }
    }

    override fun toString(): String = "DeliveryExecutors(${built.keys.joinToString()})"
}

/**
 * m5-28: the pull request repository of [workflow] and its base, as `loop status` names them in its ruleset line, null
 * with no `delivery.pull_request`. The repository is `repo`, else the github tracker's; null when neither is known, such
 * as a tracker whose settings a load with deferred secrets dropped and whose `repo` is not written as `owner/name`.
 */
fun pullRequestBase(workflow: WorkflowFile): Pair<String?, String>? {
    val pullRequest =
        workflow.config.kinds
            ?.code
            ?.delivery
            ?.pullRequest ?: return null
    val github = workflow.trackerSettings as? GitHubTrackerSettings
    val written = (workflow.config.trackerProvider["repo"] as? ConfigValue.Str)?.value?.trim()
    val repo = pullRequest.repo ?: github?.let { "${it.owner}/${it.repo}" } ?: written?.takeIf { OWNER_NAME.matches(it) }
    return repo to pullRequest.base
}

private val OWNER_NAME = Regex("[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+")

/**
 * m5-28: the reader of the rules that apply to the base of [workflow]'s pull request repository, with the worker token
 * the delivery pushes and merges with, resolved like [deliveryFor] does. Null when the delivery cannot be built from
 * [workflow], such as a token a load with deferred secrets did not read. Its request goes through [gitHub]. Loop-201:
 * a load that deferred the pull request token or a tracker secret gives settings `loop run` never uses, the tracker's
 * token in place of the unread one or GitHub's address in place of the tracker's, so `loop status` passes it only a
 * workflow whose load deferred neither.
 */
fun pullRequestRulesets(
    workflow: WorkflowFile,
    env: Map<String, String>,
    gitHub: GitHubClients = GitHubClients(),
): GitHubRulesets? =
    DeliverySettings.of(workflow, env)?.let { GitHubRulesets(gitHub.client(it.apiUrl, it.credential(gitHub)), it.owner, it.name) }

/**
 * What a pull request delivery is built from (m3-15): equal settings share one executor. [toString] hides the token.
 * op-07: with no token of its own and a github tracker that posts as a GitHub App, [app] is that App and [token] null.
 */
private class DeliverySettings(
    val owner: String,
    val name: String,
    val token: String?,
    val apiUrl: URI,
    val base: String,
    val projectDir: Path,
    val app: GitHubAppSettings? = null,
) {
    private val key get() = listOf(owner, name, token, app, apiUrl.toString(), base, projectDir.toString())

    /** The token or the GitHub App the delivery sends, the App's tokens shared with the tracker through [gitHub]. */
    fun credential(gitHub: GitHubClients): GitHubCredential =
        app?.let { gitHub.app(apiUrl, it, owner, name) } ?: GitHubToken(checkNotNull(token))

    override fun equals(other: Any?): Boolean = other is DeliverySettings && other.key == key

    override fun hashCode(): Int = key.hashCode()

    override fun toString(): String = "$owner/$name@$apiUrl:$base"

    fun build(
        env: Map<String, String>,
        gitHub: GitHubClients,
    ): DeliveryExecutor =
        GitHubDelivery(
            owner = owner,
            repo = name,
            credential = credential(gitHub),
            projectDir = projectDir,
            apiUrl = apiUrl,
            base = base,
            env = env,
            clients = gitHub,
        )

    companion object {
        fun of(
            workflow: WorkflowFile,
            env: Map<String, String>,
        ): DeliverySettings? {
            val pullRequest =
                workflow.config.kinds
                    ?.code
                    ?.delivery
                    ?.pullRequest ?: return null
            val github = workflow.trackerSettings as? GitHubTrackerSettings
            val repo = pullRequest.repo ?: github?.let { "${it.owner}/${it.repo}" } ?: return null
            val token = ownPullRequestToken(pullRequest, workflow, env) ?: github?.token
            val app = github?.app.takeIf { token == null }
            if (token == null && app == null) return null
            val apiUrl = pullRequest.apiUrl?.let(::URI) ?: github?.apiUrl ?: GitHubTrackerSettings.DEFAULT_API_URL
            val owner = repo.substringBefore('/')
            val name = repo.substringAfter('/')
            if (!GitPush.isPushUrl(GitPush.pushUrl(apiUrl, owner, name))) return null
            return DeliverySettings(owner, name, token, apiUrl, pullRequest.base, workflow.path.parent, app)
        }
    }
}

/**
 * m2-25: the preflight of pull request delivery, beside the loader's own checks of `repo`, `token` and `api_url`: the
 * configured remote must be a remote of the project repository, the folder of `WORKFLOW.md`. A sentence naming the
 * problem, or null when there is no `delivery.pull_request` or its remote exists. [git] runs with
 * [GitPush.minimalEnv] of [env] only.
 */
fun deliveryProblem(
    workflow: WorkflowFile,
    env: Map<String, String>,
    git: String = HostGit.command(env),
): String? {
    val pullRequest =
        workflow.config.kinds
            ?.code
            ?.delivery
            ?.pullRequest ?: return null
    val key = "kinds.code.delivery.pull_request"
    val repository = workflow.path.parent
    val found = remoteUrlExists(repository, pullRequest.remote, env, git)
    return if (found) null else "$key.remote is \"${pullRequest.remote}\", which is not a remote of the repository at $repository"
}

/**
 * m5-14, story 157: the token check of the preflight. Every GitHub token Loop writes with, the token of each github
 * tracker and the pull request's own token, must be fine grained or a GitHub App installation token unless
 * `allow_classic_token: true` sits beside it, see [GitHubTokenShape]. Each is checked as resolved: the tracker settings
 * hold the value read from `$NAME` or `keychain:`, and the pull request token is read from [env] or the Keychain values
 * of the load, as the delivery reads it. A sentence naming the setting and the prefix found, never the value, or null.
 */
fun tokenProblem(
    workflow: WorkflowFile,
    env: Map<String, String>,
): String? {
    val trackers =
        workflow.trackers.all.withIndex().firstNotNullOfOrNull { (index, entry) ->
            val settings = entry.settings as? GitHubTrackerSettings ?: return@firstNotNullOfOrNull null
            val section = if (index == 0) "tracker.provider" else "trackers[${index - 1}].provider"
            // op-07: a tracker that posts as a GitHub App holds no token; the ones it gets are installation tokens.
            val token = settings.token ?: return@firstNotNullOfOrNull null
            GitHubTokenShape.problem("$section.token", token, settings.allowClassicToken, "$section.${GitHubTokenShape.ALLOW_KEY}")
        }
    if (trackers != null) return trackers
    val pullRequest =
        workflow.config.kinds
            ?.code
            ?.delivery
            ?.pullRequest ?: return null
    val token = ownPullRequestToken(pullRequest, workflow, env) ?: return null
    val prefix = "kinds.code.delivery.pull_request"
    return GitHubTokenShape.problem("$prefix.token", token, pullRequest.allowClassicToken, "$prefix.${GitHubTokenShape.ALLOW_KEY}")
}

/**
 * op-07: the approvers check of the preflight. A github tracker that posts as a GitHub App needs `channel.approvers`
 * written: their default, the owner of the tracker token, would be the App's bot, which has no user to approve. A
 * sentence naming both settings, or null when no tracker posts as an App or the approvers are written.
 */
fun approversProblem(workflow: WorkflowFile): String? {
    if (workflow.config.channel.approvers != null) return null
    val index = workflow.trackers.all.indexOfFirst { (it.settings as? GitHubTrackerSettings)?.app != null }
    if (index < 0) return null
    val section = if (index == 0) "tracker.provider" else "trackers[${index - 1}].provider"
    return "channel.${ChannelConfig.APPROVERS} is required when $section.${GitHubTrackerSettings.APP_CLIENT_ID} is set: Loop " +
        "posts as the GitHub App, so the default approver, the token's owner, would be the App itself. " +
        "List there the GitHub logins whose comments count"
}

/**
 * The pull request's own token (m2-25, m5-13): the value of its `$NAME` in [env], or of its `keychain:<service>` in the
 * Keychain values of [workflow]; null when it has none, and then the tracker's token stands in.
 */
private fun ownPullRequestToken(
    pullRequest: PullRequestConfig,
    workflow: WorkflowFile,
    env: Map<String, String>,
): String? =
    pullRequest.tokenEnvName?.let { env[it]?.takeIf(String::isNotBlank) }
        ?: pullRequest.tokenKeychainService?.let { workflow.keychainValues[it] }

/**
 * True when `git remote get-url` [remote] succeeds in [repository], with [GitPush.minimalEnv] of [env] and no prompt;
 * git that cannot start counts as no remote.
 */
private fun remoteUrlExists(
    repository: Path,
    remote: String,
    env: Map<String, String>,
    git: String,
): Boolean =
    try {
        val process =
            ProcessBuilder(git, "remote", "get-url", "--", remote)
                .directory(repository.toFile())
                .redirectErrorStream(true)
                .apply {
                    environment().clear()
                    environment().putAll(GitPush.minimalEnv(env))
                    environment()["GIT_TERMINAL_PROMPT"] = "0"
                }.start()
        process.outputStream.close()
        process.inputStream.readAllBytes()
        process.waitFor(REMOTE_CHECK_SECONDS, TimeUnit.SECONDS) && process.exitValue() == 0
    } catch (e: IOException) {
        false
    }

private const val REMOTE_CHECK_SECONDS = 10L

/** Where the tracker of [workflow] reads its issues, for a message: the folder, or the GitHub repository. */
fun trackerLocation(workflow: WorkflowFile): String =
    when (val settings = workflow.trackerSettings) {
        is GitHubTrackerSettings -> "the github tracker of ${settings.owner}/${settings.repo}"
        else -> "the tracker at ${workflow.trackerDir}"
    }

/** The sentence for a `tracker.kind` none of [plugins] answers to. */
fun unsupportedTracker(
    workflow: WorkflowFile,
    plugins: TrackerPlugins = TrackerPlugins.classpath,
): String = plugins.unsupported(workflow.trackerKind)

/**
 * The runner named by `runner.kind` (m3-04): the provider of [plugins] whose kind matches builds it from its own
 * section under `runners`. Every runner gets the shared agent env policy, allow based since m5-11: of [hostEnv] the
 * basic names, [allowedEnvNames] and the names the runner declares, plus `agent.env` with `{workspace}` replaced, plus
 * Loop's own env. [allowedEnvNames] is `agent.env_allow` less the names `WORKFLOW.md` references, see
 * [agentEnvAllowedNames]. [holdoutDir] is the folder an agent must never read (m2-14). Since m5-08 the provider also
 * gets the deny list, its built in entries then those `deny:` adds, which the runner states in its generated policy.
 * Since m5-19 it also gets the [sandbox] of its processes, [runnerSandboxFor] the workflow, null without one.
 */
fun runnerFor(
    workflow: WorkflowFile,
    plugins: RunnerPlugins,
    hostEnv: Map<String, String>,
    allowedEnvNames: Set<String>,
    holdoutDir: Path? = null,
    sandbox: RunnerSandbox? = null,
): AgentRunner {
    val provider = plugins.providerFor(workflow.runner)
    return provider.create(
        workflow.runner.section(provider.section),
        AgentEnvPolicy(hostEnv = hostEnv, allowedEnvNames = allowedEnvNames, addedEnv = workflow.config.agent.env),
        holdoutDir,
        workflow.config.deny.entries,
        sandbox,
    )
}

/**
 * Why the runner of [workflow] cannot run under its `sandbox:` block (m5-19): a sandbox kind other than `none` for a
 * runner whose [capabilities] declare no sandbox, which would run the agent outside it. Null when it can.
 */
fun sandboxRefusal(
    workflow: WorkflowFile,
    capabilities: RunnerCapabilities,
): String? {
    val sandbox = workflow.config.sandbox?.takeUnless { it.none } ?: return null
    if (capabilities.sandbox) return null
    return "sandbox.kind is ${sandbox.kind}, but the ${workflow.runner.kind} runner cannot run in a sandbox yet, so its agent " +
        "would run outside it. Use a runner that can, or set sandbox.kind to none"
}

/** Whether a merge risk reviewer of [workflow] runs: `policy: auto` with merge and a `risk.reviewer`. */
fun riskReviewerRuns(workflow: WorkflowFile): Boolean {
    val delivery =
        workflow.config.kinds
            ?.code
            ?.delivery ?: return false
    return delivery.policy == DeliveryPolicy.Auto && delivery.pullRequest?.merge != null && delivery.risk.reviewer != null
}

/**
 * The read only reviewer of the merge risk assessment (m2-28), whatever `runner.kind` is (m4-06, bl-145), since the
 * reviewer is a concern apart from the runner that did the work: the model the workflow names in `risk.reviewer` picks
 * its runtime ([RiskReviewerRuntime], bl-214). A Codex model gets Codex's reviewer, with the settings of `runners.codex`
 * ([codexReviewerSettings]); a Gemini model Gemini's (bl-205), with [geminiReviewerSettings]; any other model Claude
 * Code's, with the [riskReviewerCommand]. The program is resolved as [resolveCommand] does, so the reviewer starts exactly
 * the file the startup check found; null when it cannot be found, or the runner section cannot be read, so the auto
 * merge gate falls back naming the reviewer setup, and the startup warns
 * ([riskReviewerWarning]). Its env is the agent env policy, of [hostEnv] only the basic names, [allowedEnvNames] (see
 * [agentEnvAllowedNames]) and its runtime's own names (m5-11), and it refuses reads under [holdoutDir], like an agent.
 * Claude Code's states the workflow's deny list in its settings too (Loop-163).
 *
 * m5-19: with a [sandbox], Claude Code's reviewer runs in its read only profile, Gemini's since m5-22a and Codex's since
 * m5-21; the denials of its process are recorded here, where it starts, as `sandbox_denied` events of the kind `reviewer`
 * through [denials], since a reviewer has no event stream ([ReviewerDenials]).
 */
fun riskReviewerFor(
    workflow: WorkflowFile,
    hostEnv: Map<String, String>,
    allowedEnvNames: Set<String>,
    holdoutDir: Path? = null,
    sandbox: RunnerSandbox? = null,
    denials: ReviewerDenials.Record? = null,
): RiskReviewer? = reviewerOf(riskReviewerRuntime(workflow), workflow, hostEnv, allowedEnvNames, holdoutDir, sandbox, denials)

/**
 * A read only reviewer of [runtime] for [workflow] (m5-36): the merge risk reviewer's ([riskReviewerFor]) or the guard
 * model's ([guardReviewerFor]), each runtime with the settings of its runner section, in its read only reviewer profile
 * when there is a [sandbox], its denials recorded through [denials].
 */
internal fun reviewerOf(
    runtime: RiskReviewerRuntime,
    workflow: WorkflowFile,
    hostEnv: Map<String, String>,
    allowedEnvNames: Set<String>,
    holdoutDir: Path?,
    sandbox: RunnerSandbox?,
    denials: ReviewerDenials.Record?,
): RiskReviewer? =
    when (runtime) {
        RiskReviewerRuntime.ClaudeCode ->
            resolveCommand(reviewerCommand(runtime, workflow), hostEnv)?.let { command ->
                val recording = sandbox?.let { RecordingRunnerSandbox(it) }
                val reviewer =
                    ClaudeCodeRiskReviewer(command, hostEnv, allowedEnvNames, holdoutDir, workflow.config.deny.entries, recording)
                if (recording != null && denials != null) ReviewerDenials(reviewer, recording, denials) else reviewer
            }
        RiskReviewerRuntime.Gemini -> {
            val recording = sandbox?.let { RecordingRunnerSandbox(it) }
            val reviewer = geminiReviewer(workflow, hostEnv, allowedEnvNames, holdoutDir, recording)
            if (reviewer != null && recording != null && denials != null) ReviewerDenials(reviewer, recording, denials) else reviewer
        }
        RiskReviewerRuntime.Codex -> {
            val recording = sandbox?.let { RecordingRunnerSandbox(it) }
            val reviewer = codexReviewer(workflow, hostEnv, allowedEnvNames, holdoutDir, recording)
            if (reviewer != null && recording != null && denials != null) ReviewerDenials(reviewer, recording, denials) else reviewer
        }
    }

/** Codex's merge risk reviewer of [workflow], wrapped by [sandbox] when there is one (m5-21), see [riskReviewerFor]. */
private fun codexReviewer(
    workflow: WorkflowFile,
    hostEnv: Map<String, String>,
    allowedEnvNames: Set<String>,
    holdoutDir: Path?,
    sandbox: RunnerSandbox?,
): RiskReviewer? {
    val settings = codexReviewerSettings(workflow, holdoutDir).getOrNull()
    val argv = settings?.argv
    return argv?.let { resolveCommand(it.first(), hostEnv) }?.let { program ->
        val command = CodexAppServerSettings.commandOf(listOf(program) + argv.drop(1))
        CodexRiskReviewer(settings.copy(command = command), hostEnv, allowedEnvNames, sandbox)
    }
}

/** Gemini's merge risk reviewer of [workflow], wrapped by [sandbox] when there is one (m5-22a), see [riskReviewerFor]. */
private fun geminiReviewer(
    workflow: WorkflowFile,
    hostEnv: Map<String, String>,
    allowedEnvNames: Set<String>,
    holdoutDir: Path?,
    sandbox: RunnerSandbox?,
): RiskReviewer? {
    val settings = geminiReviewerSettings(workflow, holdoutDir).getOrNull()
    val argv = settings?.argv
    return argv?.let { resolveCommand(it.first(), hostEnv) }?.let { program ->
        val command = AcpSettings.commandOf(listOf(program) + argv.drop(1))
        GeminiRiskReviewer(settings.copy(command = command), hostEnv, allowedEnvNames, sandbox)
    }
}

/** bl-214: the runtime of the merge risk reviewer of [workflow], from the model of `risk.reviewer`. */
fun riskReviewerRuntime(workflow: WorkflowFile): RiskReviewerRuntime =
    RiskReviewerRuntime.of(
        workflow.config.kinds
            ?.code
            ?.delivery
            ?.risk
            ?.reviewer,
    )

/**
 * bl-214: the settings of the Codex merge risk reviewer, `runners.codex` read as the Codex runner reads it, with
 * [holdoutDir]: its `command`, `read_timeout_ms` and `strict_mcp` apply, the model and the time limit are the review's.
 * No section is the defaults, `codex app-server`. A section the Codex runner refuses is a failure with its reason; under
 * `runner.kind: codex-app-server` the loader already checked it.
 */
fun codexReviewerSettings(
    workflow: WorkflowFile,
    holdoutDir: Path? = null,
): Result<CodexAppServerSettings> =
    runCatching {
        @Suppress("UNCHECKED_CAST")
        val section = workflow.runner.sections[CodexAppServerSettings.SECTION] as? Map<String, Any?>
        CodexAppServerSettings.of(section.orEmpty(), holdoutDir).also { it.argv }
    }

/**
 * bl-205: the settings of the Gemini merge risk reviewer, with [holdoutDir]. Under `runner.kind: acp` with `preset: agy`
 * they are `runners.acp` read as the ACP runner reads it, which the loader already checked: its `command`,
 * `read_timeout_ms` and `strict_mcp` apply. Under any other runner they are the defaults with `agy acp`. The model and
 * the time limit are always the review's.
 */
fun geminiReviewerSettings(
    workflow: WorkflowFile,
    holdoutDir: Path? = null,
): Result<AcpSettings> =
    runCatching {
        val settings =
            if (geminiReviewerOwnsCommand(workflow)) {
                AcpSettings.of(workflow.runner.section(AcpSettings.SECTION), holdoutDir)
            } else {
                AcpSettings(command = AcpSettings.DEFAULT_AGY_COMMAND, preset = AcpSettings.PRESET_AGY, holdoutDir = holdoutDir)
            }
        settings.also { it.argv }
    }

/** bl-205: true when the Gemini reviewer's command is `runners.acp.command`, the runner being `acp` with `preset: agy`. */
internal fun geminiReviewerOwnsCommand(workflow: WorkflowFile): Boolean = runsAgy(workflow)

/** m5-22b: true when the runner of [workflow] runs `agy`, `runner.kind: acp` with `preset: agy`. */
fun runsAgy(workflow: WorkflowFile): Boolean =
    workflow.runner.kind == AcpSettings.KIND &&
        (workflow.runner.sections[AcpSettings.SECTION] as? Map<*, *>)?.get("preset")?.let { it as? String }?.trim() ==
        AcpSettings.PRESET_AGY

/**
 * The program the merge risk reviewer runs (m4-06, bl-214, bl-205). For a Claude Code reviewer: under `runner.kind:
 * claude-code` the command of its section, which the loader checked; under any other runner `runners.claude-code.command`
 * when it is set and not blank, else [DEFAULT_REVIEWER_COMMAND]. For a Codex reviewer: the first word of the command of
 * [codexReviewerSettings], or [CodexAppServerSettings.DEFAULT_COMMAND]'s when the section cannot be read. For a Gemini
 * reviewer: the first word of the command of [geminiReviewerSettings], or `agy` when it cannot be read.
 */
fun riskReviewerCommand(workflow: WorkflowFile): String = reviewerCommand(riskReviewerRuntime(workflow), workflow)

/** The program a reviewer of [runtime] runs for [workflow], see [riskReviewerCommand] (m5-36: the guard's too). */
internal fun reviewerCommand(
    runtime: RiskReviewerRuntime,
    workflow: WorkflowFile,
): String =
    when (runtime) {
        RiskReviewerRuntime.Codex ->
            codexReviewerSettings(workflow).getOrNull()?.argv?.first()
                ?: CodexAppServerSettings.DEFAULT_COMMAND.substringBefore(' ')
        RiskReviewerRuntime.Gemini ->
            geminiReviewerSettings(workflow).getOrNull()?.argv?.first()
                ?: AcpSettings.DEFAULT_AGY_COMMAND.substringBefore(' ')
        RiskReviewerRuntime.ClaudeCode ->
            if (workflow.runner.kind == ClaudeCodeSettings.KIND) {
                ClaudeCodeSettings.of(workflow.runner.section(ClaudeCodeSettings.KIND)).command
            } else {
                (workflow.runner.sections[ClaudeCodeSettings.KIND] as? Map<*, *>)
                    ?.get("command")
                    ?.let { it as? String }
                    ?.takeIf { it.isNotBlank() }
                    ?: DEFAULT_REVIEWER_COMMAND
            }
    }

/**
 * m4-06: the startup warning of a workflow whose auto merge gate would run a merge risk reviewer, `policy: auto` with
 * `pull_request.merge` and `risk.reviewer`, while the [riskReviewerCommand] cannot be found, or, for a Codex reviewer
 * (bl-214), `runners.codex` cannot be read: every result would then wait for `loop approve`, for the reviewer setup and
 * not for the result. Null otherwise.
 */
fun riskReviewerWarning(
    workflow: WorkflowFile,
    hostEnv: Map<String, String>,
): String? {
    val delivery =
        workflow.config.kinds
            ?.code
            ?.delivery ?: return null
    if (delivery.policy != DeliveryPolicy.Auto || delivery.pullRequest?.merge == null) return null
    val model = delivery.risk.reviewer ?: return null
    val problem = riskReviewerProblem(workflow, hostEnv) ?: return null
    return "kinds.code.delivery.risk.reviewer is $model, but ${problem.found}, so no merge risk reviewer can run and every " +
        "result waits for loop approve" + problem.fix?.let { ". ${it.replaceFirstChar { first -> first.uppercase() }}" }.orEmpty()
}

/** Why the merge risk reviewer of [workflow] cannot start, for [riskReviewerWarning] and `loop doctor`; null when it can. */
internal fun riskReviewerProblem(
    workflow: WorkflowFile,
    hostEnv: Map<String, String>,
): ReviewerProblem? {
    val runtime = riskReviewerRuntime(workflow)
    if (runtime == RiskReviewerRuntime.Codex) {
        codexReviewerSettings(workflow).exceptionOrNull()?.let {
            return ReviewerProblem("runners.codex cannot be read (${it.message})", fix = null)
        }
    }
    val command = riskReviewerCommand(workflow)
    if (resolveCommand(command, hostEnv) != null) return null
    val fix =
        when (runtime) {
            RiskReviewerRuntime.ClaudeCode -> "install Claude Code or set runners.claude-code.command"
            RiskReviewerRuntime.Codex -> "install Codex or set runners.codex.command"
            RiskReviewerRuntime.Gemini ->
                if (geminiReviewerOwnsCommand(workflow)) {
                    "install the Antigravity CLI or set runners.acp.command"
                } else {
                    "install the Antigravity CLI so agy is on PATH"
                }
        }
    return ReviewerProblem("its command $command cannot be found", fix)
}

/**
 * The file [command] starts, or null when it cannot be found: a bare name is the first executable file of that name in
 * the folders of the `PATH` of [hostEnv], given as its absolute path; an absolute path is itself when it is an
 * executable file. A relative path with a slash resolves against the issue workspace, which does not exist yet, so it
 * is kept as written.
 */
internal fun resolveCommand(
    command: String,
    hostEnv: Map<String, String>,
): String? {
    val executable = { path: Path -> Files.isRegularFile(path) && Files.isExecutable(path) }
    if ('/' !in command) {
        return hostEnv["PATH"]
            .orEmpty()
            .split(File.pathSeparatorChar)
            .filter { it.isNotEmpty() }
            .firstNotNullOfOrNull { dir -> runCatching { Path.of(dir, command) }.getOrNull()?.takeIf(executable) }
            ?.toAbsolutePath()
            ?.toString()
    }
    val path = runCatching { Path.of(command) }.getOrNull() ?: return null
    return command.takeIf { !path.isAbsolute || executable(path) }
}

/** The reviewer's command when the workflow names none (m4-06). */
const val DEFAULT_REVIEWER_COMMAND = "claude"

/**
 * The env names that never pass to an agent, a check or a reviewer, even when `agent.env_allow` lists them: every
 * `$NAME` `WORKFLOW.md` references, that is every name the loader resolved and every front matter string value at any
 * depth that is exactly `$NAME`, minus the basic names ([isBasicEnvName]), which the agent needs to run. No value
 * heuristics. The runner also always drops `ANTHROPIC_API_KEY` and `ANTHROPIC_AUTH_TOKEN`. `LOOP_HOLDOUT` (m2-14) is
 * always removed too, so a host export never shows the agent or a visible check where the holdouts are; only a holdout
 * gets it, from Loop.
 */
fun agentEnvRemovedNames(workflow: WorkflowFile): Set<String> =
    (workflow.config.envRefs.map { it.name } + workflow.config.referencedEnvNames)
        .filterNotTo(mutableSetOf()) { isBasicEnvName(it) } + Holdouts.ENV

/**
 * The host names an agent, a check and the merge risk reviewer keep beside the basic ones (m5-11): `agent.env_allow`
 * less [agentEnvRemovedNames], so a secret the workflow references never passes, even listed. Every other host
 * variable, `SSH_AUTH_SOCK` or an API key included, is left out by [loop.runner.process.agentEnvironment].
 */
fun agentEnvAllowedNames(workflow: WorkflowFile): Set<String> = workflow.config.agent.envAllow - agentEnvRemovedNames(workflow)

/**
 * The secrets Loop redacts (m1-11), env name to host env value: every `tracker.provider` value, and since m4-11 every
 * `provider` value of an extra tracker of `trackers:`, that is exactly `$NAME`, except the path keys ([PATH_KEYS]), the variable of
 * `kinds.code.delivery.pull_request.token` (m2-25), plus `ANTHROPIC_API_KEY`, `ANTHROPIC_AUTH_TOKEN`, `GEMINI_API_KEY`
 * and `GOOGLE_API_KEY`. Since m5-13 also every value the load read from the Keychain, by its reference
 * `keychain:<service>`, so its marker is `[redacted:keychain:<service>]`. A `workspace.root` or `tracker.provider.dir` path stays visible.
 * Unset and blank values are skipped, and so are values under
 * [SecretRedactor.MIN_SECRET_LENGTH] characters, see [shortSecretNames].
 */
fun secretValues(
    workflow: WorkflowFile,
    env: Map<String, String>,
): Map<String, String> =
    secretValues(trackerProviders(workflow), env) +
        (envValues(deliveryTokenNames(workflow), env) + workflow.keychainValues.asSecrets())
            .filterValues { it.length >= SecretRedactor.MIN_SECRET_LENGTH }

/** m4-11: the `provider` map of every tracker of [workflow], the primary one first. */
private fun trackerProviders(workflow: WorkflowFile): List<Map<String, ConfigValue>> = workflow.trackers.all.map { it.provider }

/** The variable of `kinds.code.delivery.pull_request.token` (m2-25), a secret like the tracker's token; empty when unset. */
private fun deliveryTokenNames(workflow: WorkflowFile): List<String> =
    listOfNotNull(
        workflow.config.kinds
            ?.code
            ?.delivery
            ?.pullRequest
            ?.tokenEnvName,
    )

/** [secretValues] from one `tracker.provider` map. */
fun secretValues(
    trackerProvider: Map<String, ConfigValue>,
    env: Map<String, String>,
): Map<String, String> = secretValues(listOf(trackerProvider), env)

/** [secretValues] from the `provider` maps of several trackers (m4-11), as [WorkflowLoader.trackerProviders] reads them. */
fun secretValues(
    trackerProviders: List<Map<String, ConfigValue>>,
    env: Map<String, String>,
): Map<String, String> = secretRefs(trackerProviders, env).filterValues { it.length >= SecretRedactor.MIN_SECRET_LENGTH }

/**
 * A [SecretRedactor] for a command about to load the `WORKFLOW.md` at [path]. It learns the
 * [secretValues] of a best effort read of its `tracker.provider` map and of each extra tracker's `provider` (m4-11), so a load or preflight
 * failure message is covered even when validation fails. When the front matter does not parse,
 * only the Anthropic and Google keys and the token patterns apply.
 */
fun startupRedactor(
    path: Path,
    loader: WorkflowLoader,
    env: Map<String, String>,
): SecretRedactor = SecretRedactor().apply { learn(secretValues(loader.trackerProviders(path), env)) }

/**
 * The secret names whose value is under [SecretRedactor.MIN_SECRET_LENGTH] characters, so not redacted, sorted: a
 * variable by its name, and since m5-13 a value the load read from the Keychain by its reference `keychain:<service>`.
 */
fun shortSecretNames(
    workflow: WorkflowFile,
    env: Map<String, String>,
): List<String> =
    (secretRefs(trackerProviders(workflow), env) + envValues(deliveryTokenNames(workflow), env) + workflow.keychainValues.asSecrets())
        .filterValues { it.length < SecretRedactor.MIN_SECRET_LENGTH }
        .keys
        .sorted()

/** The warning of a name of [shortSecretNames]: `$NAME` for a variable, the Keychain item for a reference (m5-13). */
fun shortSecretWarning(name: String): String {
    val secret = KeychainReference.serviceOf(name)?.let { "the Keychain item $it" } ?: "\$$name"
    return "$secret is under ${SecretRedactor.MIN_SECRET_LENGTH} characters, so Loop does not redact it"
}

/** What a reload from [previous] to [reloaded] cannot apply live (m1-15), one sentence each without a final period. */
fun reloadWarnings(
    previous: WorkflowFile,
    reloaded: WorkflowFile,
    env: Map<String, String>,
): List<String> {
    // The tracker adapter is built once per run; its states and labels follow the effective workflow.
    val previousGitHub = previous.trackerSettings as? GitHubTrackerSettings
    val reloadedGitHub = reloaded.trackerSettings as? GitHubTrackerSettings
    val tracker =
        if (reloaded.trackerKind != previous.trackerKind) {
            listOf(
                "tracker.kind changed to ${reloaded.trackerKind}, " +
                    "Loop keeps reading ${trackerLocation(previous)} until loop run is restarted",
            )
        } else if (reloaded.trackerKind == FILES_TRACKER && reloaded.trackerDir != previous.trackerDir) {
            listOf(
                "tracker.provider.dir changed to ${reloaded.trackerDir}, " +
                    "Loop keeps reading ${previous.trackerDir} until loop run is restarted",
            )
        } else if (previousGitHub != null && reloadedGitHub != null && previousGitHub != reloadedGitHub) {
            // The settings never print the token, so the warning names the repository only.
            listOf(
                "tracker.provider changed to ${reloadedGitHub.owner}/${reloadedGitHub.repo}, " +
                    "Loop keeps reading ${previousGitHub.owner}/${previousGitHub.repo} until loop run is restarted",
            )
        } else {
            emptyList()
        }
    // m3-05: an unknown key a reload adds is warned about once, like at startup.
    val unknown = reloaded.configWarnings.filter { it !in previous.configWarnings }
    val known = shortSecretNames(previous, env).toSet()
    val short =
        shortSecretNames(reloaded, env)
            .filter { it !in known }
            .map(::shortSecretWarning)
    // Loop-361: a guard model a reload names that cannot run is warned about as at startup, once while it stays so.
    val guard = guardWarning(reloaded, env)?.takeIf { it != guardWarning(previous, env) }
    // Loop-469: so is a comment reader that cannot run.
    val reader = commentReaderWarning(reloaded, env)?.takeIf { it != commentReaderWarning(previous, env) }
    return tracker + listOfNotNull(approversWarning(previous, reloaded)) + unknown + short + listOfNotNull(guard, reader)
}

/**
 * Loop-640: the warning of a reload that changes `channel.approvers` while a tracker posts as a GitHub App. Mentions and
 * approvals read the new list at once, but the tracker trusts the authors it was built with. Null when nothing changes.
 */
private fun approversWarning(
    previous: WorkflowFile,
    reloaded: WorkflowFile,
): String? {
    if (previous.trackers.all.none { (it.settings as? GitHubTrackerSettings)?.app != null }) return null

    fun logins(workflow: WorkflowFile) = approversOf(workflow).map { it.trim().lowercase() }.toSet()
    if (logins(previous) == logins(reloaded)) return null
    return "channel.${ChannelConfig.APPROVERS} changed, Loop mentions and obeys the new approvers now, but it keeps trusting the " +
        "issues and comments of the approvers it started with until loop run is restarted"
}

private fun secretRefs(
    trackerProviders: List<Map<String, ConfigValue>>,
    env: Map<String, String>,
): Map<String, String> = envValues((trackerSecretNames(trackerProviders) + ANTHROPIC_KEYS + GOOGLE_KEYS).distinct(), env)

/**
 * The variables the `provider` maps [trackerProviders] reference as exactly `$NAME`, but under a path key ([PATH_KEYS]),
 * in the order written: the secrets [secretValues] redacts, and the `$NAME` references `loop doctor` checks (r1-06).
 */
internal fun trackerSecretNames(trackerProviders: List<Map<String, ConfigValue>>): List<String> =
    trackerProviders.flatMap { provider ->
        provider
            .filterKeys { it !in PATH_KEYS }
            .values
            .flatMap { it.credentialRefs() }
    }

/**
 * The names this value references as exactly `$NAME`, at any depth of a map or list: the credential
 * rule the tool config snapshot uses to omit a field (m1-23).
 */
private fun ConfigValue.credentialRefs(): List<String> =
    when (this) {
        is ConfigValue.Str -> listOfNotNull(ENV_REF.matchEntire(value)?.groupValues?.get(1))
        is ConfigValue.ListValue -> items.flatMap { it.credentialRefs() }
        is ConfigValue.MapValue -> entries.values.flatMap { it.credentialRefs() }
        ConfigValue.Null -> emptyList()
    }

private fun envValues(
    names: List<String>,
    env: Map<String, String>,
): Map<String, String> =
    names
        .mapNotNull { name -> env[name]?.takeIf { it.isNotBlank() }?.let { name to it } }
        .toMap()

/** The Anthropic credentials the Claude Code runner drops from the agent env, redacted wherever they show up. */
private val ANTHROPIC_KEYS = listOf("ANTHROPIC_API_KEY", "ANTHROPIC_AUTH_TOKEN")

/** The Google API keys the agy preset drops from the agent env, redacted wherever they show up. */
private val GOOGLE_KEYS = listOf("GEMINI_API_KEY", "GOOGLE_API_KEY")

/** `tracker.provider` keys that hold a path, not a credential. */
private val PATH_KEYS = setOf("dir")

private val ENV_REF = Regex("""\$([A-Za-z_][A-Za-z0-9_]*)""")

/**
 * m3-21: the startup warning of a workflow whose runner reports no cost, the Codex runner and the command runner among
 * them, while it sets dollar budgets: such a runner spends nothing against them, since Loop keeps no price table, so
 * they never warn nor park. Null when the runner reports a cost per [capabilities] or no dollar budget is set. Token
 * budgets still hold, as the warning says.
 */
fun dollarBudgetWarning(
    workflow: WorkflowFile,
    capabilities: RunnerCapabilities,
): String? {
    if (capabilities.cost) return null
    val budgets = workflow.config.budgets
    val set =
        listOf(
            "budgets.per_attempt_usd" to budgets.perAttemptUsd,
            "budgets.per_issue_usd" to budgets.perIssueUsd,
            "budgets.per_day_usd" to budgets.perDayUsd,
        ).filter { it.second != null }.map { it.first }
    if (set.isEmpty()) return null
    val named = if (set.size == 1) "${set.single()} is" else "${set.dropLast(1).joinToString(", ")} and ${set.last()} are"
    return "$named set, but the ${workflow.runner.kind} runner reports no cost, so dollar budgets do not hold for it: " +
        "its attempts spend nothing against them. Token budgets still hold"
}

/**
 * The startup checks of the runner named by `runner.kind` on this machine: an error that stops the run, and warnings.
 * `claude-code` checks root uid, managed settings and, since bl-210, that `<command> --version` is of the pinned major
 * version, the preflight built by [claudeCode] from `runners.claude-code.command` and [hostEnv]; `acp` with
 * `preset: agy` checks binary reachability, pinned major version `1` and at least `1.5.18` (the minimum since
 * 2026-11-26), and warns on login or model list issues. The
 * check of a plugin's section against its profile (m3-05) is the loader's, on every load.
 */
fun runnerPreflight(
    workflow: WorkflowFile,
    hostEnv: Map<String, String> = System.getenv(),
    claudeCode: (command: String, hostEnv: Map<String, String>) -> ClaudeCodePreflight = { command, env ->
        ClaudeCodePreflight(command, hostEnv = env)
    },
): PreflightResult =
    when (workflow.runner.kind) {
        ClaudeCodeSettings.KIND -> {
            val settings = ClaudeCodeSettings.of(workflow.runner.section(ClaudeCodeSettings.KIND))
            claudeCode(settings.command, hostEnv).check()
        }
        AcpSettings.KIND -> {
            val settings = AcpSettings.of(workflow.runner.section(AcpSettings.SECTION))
            if (settings.isAgyPreset) {
                val result = AgyPreflight(settings.command, settings.model, hostEnv).check()
                PreflightResult(error = result.error, warnings = result.warnings)
            } else {
                PreflightResult()
            }
        }
        else -> PreflightResult()
    }

/**
 * The tracker check of the preflight (plan D2), run at startup and every tick:
 * `tracker.kind` has a provider among [plugins], and every configured state is one it defines.
 * A sentence naming the problem, or null when the settings are fine.
 */
fun trackerProblem(
    workflow: WorkflowFile,
    plugins: TrackerPlugins = TrackerPlugins.classpath,
): String? {
    // The provider knows its states without building the tracker, so no HTTP client is built every tick.
    val defined = plugins.provider(workflow.trackerKind)?.definedStates ?: return unsupportedTracker(workflow, plugins)
    return listOf(
        "tracker.active_states" to workflow.activeStates,
        "tracker.terminal_states" to workflow.terminalStates,
    ).firstNotNullOfOrNull { (key, states) ->
        states.firstOrNull { it !in defined }?.let { unknown ->
            "$key has \"$unknown\", which is not a state of the ${workflow.trackerKind} tracker. " +
                "Valid states: ${defined.joinToString(", ")}"
        }
    } ?: gitHubHandoffProblem(workflow)
}

/**
 * The github tracker's handoff checks, null when they pass or for another tracker. A handoff state is made of labels
 * on an `open` issue, so a workflow must let a move to one take the issue out of the active set:
 * - bl-46: no handoff state in `tracker.active_states` or `tracker.terminal_states`. It matches no issue, and the
 *   orchestrator would not see a move to it as a handoff, so the worker would go on.
 * - bl-46: `tracker.required_labels` not empty once trimmed. A handoff move removes the required labels, and the
 *   tracker refuses it when there are none, so every handoff would fail at the drain after the work is done.
 * - m2-23: no handoff label that is also a required label, compared case insensitively, since the very move that adds
 *   it would remove it.
 */
private fun gitHubHandoffProblem(workflow: WorkflowFile): String? {
    val settings = workflow.trackerSettings as? GitHubTrackerSettings ?: return null
    val listed =
        listOf(
            "tracker.active_states" to workflow.activeStates,
            "tracker.terminal_states" to workflow.terminalStates,
        ).firstNotNullOfOrNull { (key, states) ->
            // The state check above already refused any spelling that is not exactly a defined state.
            states.firstOrNull { it in GitHubTracker.HANDOFF_STATES }?.let { state ->
                "$key has \"$state\", a handoff state of the github tracker. A handoff state matches no issue, " +
                    "and a move to it would not stop the worker, so list only open and closed there"
            }
        }
    val required =
        workflow.requiredLabels
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
            .toSet()
    return listed
        ?: if (required.isEmpty()) {
            "tracker.required_labels is empty, so every move to ${GitHubTracker.HANDOFF_STATES.joinToString(" or ")} " +
                "would be refused: the move removes the required labels to take the issue out of the active set. " +
                "Add the label that routes an issue to Loop, for example ready-for-agent"
        } else {
            handoffLabelProblem(settings, required)
        }
}

/** m2-23: the first handoff label that is also one of the [required] labels, given trimmed and lowercased. */
private fun handoffLabelProblem(
    settings: GitHubTrackerSettings,
    required: Set<String>,
): String? =
    settings.handoffLabels.entries.firstOrNull { it.value.trim().lowercase() in required }?.let { (state, label) ->
        "tracker.provider.handoff_labels.$state is \"$label\", which is also in tracker.required_labels, so a move to $state would remove it"
    }

/** An exception message as the end of a sentence, without its own final period. */
fun Throwable.sentence(): String = (message ?: this::class.simpleName ?: "unknown error").trimEnd('.')

private const val PROJECT_ID_HEX_CHARS = 16

private const val FILES_TRACKER = "files"

/** The folder of plugin JARs under `LOOP_HOME` (m3-04). */
private const val PLUGINS_DIR = "plugins"
