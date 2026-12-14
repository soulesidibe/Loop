package loop.cli

import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.optional
import kotlinx.coroutines.runBlocking
import loop.api.AgentEnvPolicy
import loop.api.RunnerDoctorCheck
import loop.api.RunnerSandbox
import loop.api.SecretRedactor
import loop.core.secrets.KeychainError
import loop.core.secrets.KeychainReference
import loop.core.template.TemplateEngine
import loop.core.workflow.ConfigValue
import loop.core.workflow.WorkflowFile
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.io.path.Path

/**
 * What `loop doctor` reads from the machine (r1-06), a seam so tests do not depend on the machine running them: the Java
 * Loop runs on, its version, [javaFeature] and home, the install folder that holds `runtime/` when Loop runs from an
 * install, the tools found on the `PATH` with their version, and the free disk under a folder.
 */
class DoctorMachine(
    /** The Java version as `java.version` gives it, such as `25.0.1`. */
    val javaVersion: String,
    /** The feature release of [javaVersion], 25 for `25.0.1`. */
    val javaFeature: Int,
    val javaHome: Path,
    /** The install folder, which holds `bin/loop` and `runtime/`, or null outside an install, as in tests. */
    val installHome: Path?,
    /** The executable [name] on the `PATH`, or null. */
    val tool: (name: String) -> Path?,
    /** The first line `<tool> --version` prints, or null when it prints none. */
    val toolVersion: (tool: Path) -> String?,
    /** The bytes free under a folder, or null when they cannot be read. */
    val freeBytes: (folder: Path) -> Long?,
) {
    companion object {
        /** This JVM and the `PATH` of [host]. */
        fun of(host: Host): DoctorMachine =
            DoctorMachine(
                javaVersion = System.getProperty("java.version").orEmpty(),
                javaFeature = Runtime.version().feature(),
                javaHome = Path(System.getProperty("java.home")),
                installHome = System.getProperty(BUILD_INFO_PROPERTY)?.takeIf { it.isNotBlank() }?.let { Path(it).toAbsolutePath().parent },
                tool = { name -> onPath(name, host.path) },
                toolVersion = { tool -> versionOf(tool, host.rawEnv) },
                freeBytes = ::freeBytesUnder,
            )

        /** The start script names `build-info.properties`, at the root of the install, in this property. */
        private const val BUILD_INFO_PROPERTY = "loop.buildInfo"

        private const val VERSION_SECONDS = 10L

        private fun onPath(
            name: String,
            path: String?,
        ): Path? =
            path
                .orEmpty()
                .split(':')
                .filter { it.isNotBlank() }
                .map { Path(it, name) }
                .firstOrNull { Files.isRegularFile(it) && Files.isExecutable(it) }

        private fun versionOf(
            tool: Path,
            env: Map<String, String>,
        ): String? =
            try {
                val process =
                    ProcessBuilder(tool.toString(), "--version")
                        .redirectErrorStream(true)
                        .redirectInput(ProcessBuilder.Redirect.from(File("/dev/null")))
                        .apply {
                            environment().clear()
                            environment().putAll(env.filterKeys { it in VERSION_ENV })
                        }.start()
                val output = process.inputStream.bufferedReader().use { it.readText() }
                if (!process.waitFor(VERSION_SECONDS, TimeUnit.SECONDS)) process.destroyForcibly()
                output.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }
            } catch (e: IOException) {
                null
            }

        /** The few names a `--version` needs, never a token of the host env. */
        private val VERSION_ENV = setOf("PATH", "HOME", "LANG", "TMPDIR")

        /** The free bytes of the file store of [folder], or of its nearest folder that exists, since a workspace root may not yet. */
        private fun freeBytesUnder(folder: Path): Long? {
            var existing: Path? = folder.toAbsolutePath()
            while (existing != null && !Files.exists(existing)) existing = existing.parent
            return existing?.let { runCatching { Files.getFileStore(it).usableSpace }.getOrNull() }
        }
    }
}

/**
 * `loop doctor [path-to-WORKFLOW.md]` (r1-06): read only checks of what `loop run` needs, one line each, `ok`, `warn`
 * or `fail`, the check's name and what it found, with the command or step that fixes each line that is not `ok`. It
 * changes nothing, short of the agent keychain a runner's sign in line unlocks under a sandbox, as `loop run` does; it
 * starts no model turn, writes nothing to a tracker and never prints a secret value. Exits 1 when a check fails, 0
 * otherwise, warnings included. Without an argument it reads `./WORKFLOW.md` when present; with no workflow only the
 * machine wide checks run. The workflow passes the startup checks of `loop run` through [StartupChecks], the code
 * `loop run` calls.
 */
class DoctorCommand(
    private val host: Host,
    private val machine: () -> DoctorMachine = { DoctorMachine.of(host) },
    /** The sandbox the runner of a workflow gets, [runnerSandboxFor] it; tests give one that starts no process. */
    private val runnerSandbox: (WorkflowFile) -> Result<RunnerSandbox?> = { runnerSandboxFor(it, host) },
) : GuardedCommand("doctor", host) {
    private val workflowPath by argument(
        name = "path-to-WORKFLOW.md",
        help = "The workflow file, default ./WORKFLOW.md when present",
    ).optional()

    override fun help(context: Context): String =
        "Check Loop, its Java, the tools, the secrets, the workflow and the machine, with the fix for each problem"

    override fun body(scope: RedactorScope) {
        val machine = machine()
        val path =
            workflowPath?.let {
                host.workingDir
                    .resolve(it)
                    .toAbsolutePath()
                    .normalize()
            }
                ?: host.workingDir.resolve(DEFAULT_WORKFLOW).takeIf { Files.exists(it) }
        if (path == null) echo("No $DEFAULT_WORKFLOW in ${host.workingDir}, so only the machine wide checks run.")
        // A load that reads no secret, for the references and the settings the other checks need.
        val draft = path?.let { host.workflowLoader(deferSecrets = true).load(it).getOrNull() }
        val lines = mutableListOf<DoctorLine>()
        lines += loopLine()
        lines += javaLine(machine)
        lines += toolLine(machine, "git", required = true)
        if (draft != null && draft.trackers.all.any { it.kind == GITHUB }) lines += toolLine(machine, "gh", required = false)
        val references = path?.let { secretReferences(it, draft) }.orEmpty()
        val secrets = references.map(::secretLine)
        lines += secrets
        if (path != null) lines += workflowLines(path, scope, secretsFailed = secrets.any { it.status == Status.FAIL })
        if (draft != null) lines += runnerLines(draft)
        lines += diskLine(machine, draft?.workspaceRoot ?: path?.parent ?: host.loopHome)
        if (host.osName.startsWith("Mac")) lines += caffeinateLine(machine)
        // Lines name secrets, never their values; the redactor is a second guard over the values read.
        val values =
            SecretRedactor().apply {
                learn(keychainSecrets(host.keychain))
                learn(
                    references
                        .filterIsInstance<SecretReference.Env>()
                        .mapNotNull { ref -> host.rawEnv[ref.name]?.takeIf { it.isNotBlank() }?.let { ref.name to it } }
                        .toMap()
                        .filterValues { it.length >= SecretRedactor.MIN_SECRET_LENGTH },
                )
            }
        lines.forEach { echo(redact(values.redact(it.render()))) }
        val failed = lines.count { it.status == Status.FAIL }
        echo(summary(failed, lines.count { it.status == Status.WARN }))
        if (failed > 0) throw ProgramResult(EXIT_STARTUP)
    }

    private fun loopLine(): DoctorLine = DoctorLine(Status.OK, "loop", "version ${host.loopVersion}")

    private fun javaLine(machine: DoctorMachine): DoctorLine {
        val source = javaSource(machine.javaHome, machine.installHome, host.env("JAVA_HOME"))
        val found = "Java ${machine.javaVersion} at ${machine.javaHome}, from $source"
        return if (machine.javaFeature < MIN_JAVA) {
            DoctorLine(
                Status.FAIL,
                "java",
                "$found, under $MIN_JAVA, the minimum",
                "install Java $MIN_JAVA or later and point JAVA_HOME at it, or install a release archive with its own runtime",
            )
        } else {
            DoctorLine(Status.OK, "java", found)
        }
    }

    private fun toolLine(
        machine: DoctorMachine,
        name: String,
        required: Boolean,
    ): DoctorLine {
        val tool =
            machine.tool(name)
                ?: return DoctorLine(
                    if (required) Status.FAIL else Status.WARN,
                    name,
                    "not found on the PATH",
                    "install $name and put it on the PATH of the shell that starts loop run",
                )
        val version = machine.toolVersion(tool) ?: "no version"
        return DoctorLine(Status.OK, name, "$version at $tool")
    }

    /**
     * The secrets [path] references: each `keychain:<service>` and unset or blank `$NAME` the [draft] load deferred, then
     * each `$NAME` of a tracker's `provider` and the pull request token, in the order met, once each. When the draft
     * did not load, a best effort read of the tracker `provider` maps stands in.
     */
    private fun secretReferences(
        path: Path,
        draft: WorkflowFile?,
    ): List<SecretReference> {
        val found = linkedSetOf<SecretReference>()
        draft?.deferredSecrets?.forEach { deferred ->
            found += deferred.keychainService?.let { SecretReference.Keychain(it) } ?: SecretReference.Env(deferred.name)
        }
        val providers = draft?.trackers?.all?.map { it.provider } ?: host.workflowLoader(deferSecrets = true).trackerProviders(path)
        trackerSecretNames(providers).forEach { found += SecretReference.Env(it) }
        if (draft == null) {
            providers
                .flatMap { it.values }
                .mapNotNull { (it as? ConfigValue.Str)?.value?.let(KeychainReference::serviceOf) }
                .forEach { found += SecretReference.Keychain(it) }
        }
        draft
            ?.config
            ?.kinds
            ?.code
            ?.delivery
            ?.pullRequest
            ?.tokenEnvName
            ?.let { found += SecretReference.Env(it) }
        return found.toList()
    }

    private fun secretLine(reference: SecretReference): DoctorLine =
        when (reference) {
            is SecretReference.Env -> {
                val value = host.rawEnv[reference.name]
                val fix = "export ${reference.name} in the shell that starts loop run"
                when {
                    value == null -> DoctorLine(Status.FAIL, reference.label, "is not set", fix)
                    value.isBlank() -> DoctorLine(Status.FAIL, reference.label, "is blank", fix)
                    else -> DoctorLine(Status.OK, reference.label, "is set")
                }
            }
            is SecretReference.Keychain -> keychainLine(reference)
        }

    private fun keychainLine(reference: SecretReference.Keychain): DoctorLine {
        val service = reference.service
        if (!host.osName.startsWith("Mac")) {
            return DoctorLine(
                Status.FAIL,
                reference.label,
                "is read from the Keychain, which only macOS has, and this machine runs ${host.osName}",
                "write the token as a \$NAME reference in place of keychain:$service",
            )
        }
        val error = host.keychain.read(service).exceptionOrNull() ?: return DoctorLine(Status.OK, reference.label, "is in ${fileName()}")
        val reason = (error as? KeychainError)?.reason ?: error.sentence()
        val fix =
            if (host.keychain.writable().isSuccess) {
                "run loop keychain set $service"
            } else {
                "run loop keychain init, then loop keychain set $service"
            }
        return DoctorLine(Status.FAIL, reference.label, reason, fix)
    }

    private fun fileName(): String = "Loop's keychain file ${host.keychain.file}"

    /**
     * The workflow at [path] through the startup checks of `loop run`, the same [StartupChecks], then one read only
     * request to each of its trackers once it passed. When [secretsFailed], a failure points at the secret lines, whose
     * fix is the one the startup checks wait for.
     */
    private fun workflowLines(
        path: Path,
        scope: RedactorScope,
        secretsFailed: Boolean,
    ): List<DoctorLine> {
        val shown = runCatching { path.toRealPath() }.getOrDefault(path)
        val startup = StartupChecks(host, TemplateEngine())
        val project =
            try {
                host.openProject(path.toString(), Access.WRITE, scope, startup::load)
            } catch (e: StartupFailure) {
                val fix = if (secretsFailed) "fix the secret lines above first" else "edit $shown as the message says"
                return listOf(DoctorLine(Status.FAIL, "workflow", e.sentence, fix))
            }
        val workflow = project.workflow
        val warnings = workflow.configWarnings + startup.warnings
        val passes = "${workflow.path} passes the startup checks of loop run"
        val line =
            if (warnings.isEmpty()) {
                DoctorLine(Status.OK, "workflow", passes)
            } else {
                DoctorLine(
                    Status.WARN,
                    "workflow",
                    "$passes, with warnings: ${warnings.joinToString("; ")}",
                    "edit $shown as the warnings say",
                )
            }
        return listOf(line) + trackerLines(workflow)
    }

    /** One read only request to each tracker of [workflow], its issues in its active states. */
    private fun trackerLines(workflow: WorkflowFile): List<DoctorLine> {
        val registry =
            try {
                trackerRegistryFor(workflow, host.loopHome, plugins = host.trackerPlugins.getOrThrow())
            } catch (e: Exception) {
                return listOf(DoctorLine(Status.FAIL, "tracker", e.sentence(), "check the tracker settings of ${workflow.path}"))
            }
        return workflow.trackers.all.map { entry ->
            val name = "tracker ${entry.id}"
            val read =
                try {
                    registry.adapter(entry.id)?.let { runBlocking { it.fetchIssuesByStates(entry.activeStates) } }
                        ?: Result.failure(IllegalStateException("no tracker was built for ${entry.id}"))
                } catch (e: Exception) {
                    Result.failure(e)
                }
            read.fold(
                onSuccess = { issues ->
                    val noun = if (issues.size == 1) "issue" else "issues"
                    DoctorLine(Status.OK, name, "the ${entry.kind} tracker answered, ${issues.size} $noun in its active states")
                },
                onFailure = {
                    DoctorLine(
                        Status.FAIL,
                        name,
                        "the ${entry.kind} tracker did not answer: ${it.sentence()}",
                        "check its token, its settings and the network, then run loop doctor again",
                    )
                },
            )
        }
    }

    /**
     * The lines of the runner of [workflow] (r1-10), from its plugin's [loop.api.RunnerProvider.doctor] hook: its CLI on
     * the `PATH` of the agent env, Loop's own with the launcher folder first ([agentHostEnv]), its version and its sign in, in the agent home of the workflow's sandbox when it has
     * one. A plugin whose hook reports nothing, one built before it, gives one warning. No line when no plugin serves
     * the runner, which the workflow line already says.
     */
    private fun runnerLines(workflow: WorkflowFile): List<DoctorLine> {
        val kind = workflow.runner.kind
        val provider = host.runnerPlugins.getOrNull()?.provider(kind) ?: return emptyList()
        val name = "runner $kind"
        val sandbox =
            runnerSandbox(workflow).getOrElse {
                return listOf(
                    DoctorLine(
                        Status.FAIL,
                        name,
                        "cannot build the sandbox of the runner, so its sign in cannot be checked: ${it.sentence()}",
                        "fix the sandbox settings of ${workflow.path} as the workflow line says",
                    ),
                )
            }
        val env = AgentEnvPolicy(agentHostEnv(), agentEnvAllowedNames(workflow), workflow.config.agent.env)
        val failed = { e: Throwable ->
            listOf(
                DoctorLine(
                    Status.FAIL,
                    name,
                    "the checks of the runner plugin failed: ${e.sentence()}",
                    "check runners.${provider.section}",
                ),
            )
        }
        val checks =
            try {
                provider.doctor(workflow.runner.section(provider.section), env, sandbox)
            } catch (e: Exception) {
                return failed(e)
            } catch (e: LinkageError) {
                // A third party plugin built against another plugin-api, or missing a class it needs.
                return failed(e)
            }
        if (checks.isEmpty()) {
            return listOf(
                DoctorLine(
                    Status.WARN,
                    name,
                    "the runner plugin has no checks, so its CLI, version and sign in are not checked",
                    "check them by hand, or update the runner plugin",
                ),
            )
        }
        return checks.map { check ->
            val status =
                when (check.status) {
                    RunnerDoctorCheck.Status.OK -> Status.OK
                    RunnerDoctorCheck.Status.WARN -> Status.WARN
                    RunnerDoctorCheck.Status.FAIL -> Status.FAIL
                }
            DoctorLine(status, if (check.name.isBlank()) name else "$name ${check.name}", check.found, check.fix)
        }
    }

    /**
     * The host env the runner hook gets, its `PATH` with the folder of the launcher first, as `loop run` gives its agents
     * (Loop-429), so a CLI that sits only beside `loop` is found. With no launcher, as outside an install, the host env.
     */
    private fun agentHostEnv(): Map<String, String> {
        val launcherDir =
            host
                .launcher()
                .getOrNull()
                ?.parent
                ?.toString() ?: return host.rawEnv
        val path = host.rawEnv["PATH"]
        return host.rawEnv + ("PATH" to if (path.isNullOrEmpty()) launcherDir else "$launcherDir${File.pathSeparator}$path")
    }

    private fun diskLine(
        machine: DoctorMachine,
        folder: Path,
    ): DoctorLine {
        val free =
            machine.freeBytes(folder)
                ?: return DoctorLine(Status.WARN, "disk", "the free space under $folder cannot be read", "check that $folder is readable")
        val found = String.format(Locale.ROOT, "%.1f GB free under %s", free.toDouble() / GB, folder)
        val fix = "free disk space under $folder"
        return when {
            free < FAIL_BYTES -> DoctorLine(Status.FAIL, "disk", "$found, under 1 GB", fix)
            free < WARN_BYTES -> DoctorLine(Status.WARN, "disk", "$found, under 5 GB", fix)
            else -> DoctorLine(Status.OK, "disk", found)
        }
    }

    private fun caffeinateLine(machine: DoctorMachine): DoctorLine {
        val tool =
            machine.tool(CAFFEINATE)
                ?: return DoctorLine(
                    Status.WARN,
                    CAFFEINATE,
                    "not found on the PATH",
                    "put /usr/bin on the PATH of the shell that starts loop run, so caffeinate keeps the Mac awake during a run",
                )
        return DoctorLine(Status.OK, CAFFEINATE, "$tool keeps the Mac awake during a run")
    }

    private fun summary(
        failed: Int,
        warned: Int,
    ): String {
        val warnings = if (warned == 1) "1 warning" else "$warned warnings"
        return when {
            failed == 0 && warned == 0 -> "Every check passed."
            failed == 0 -> "No check failed, $warnings."
            else -> (if (failed == 1) "1 check failed" else "$failed checks failed") + (if (warned > 0) ", $warnings." else ".")
        }
    }

    private companion object {
        const val DEFAULT_WORKFLOW = "WORKFLOW.md"
        const val GITHUB = "github"
        const val CAFFEINATE = "caffeinate"

        /** r1-02: the oldest Java the launcher starts Loop on. */
        const val MIN_JAVA = 21

        const val GB = 1024.0 * 1024 * 1024
        const val WARN_BYTES = 5L * 1024 * 1024 * 1024
        const val FAIL_BYTES = 1L * 1024 * 1024 * 1024
    }
}

/** Where the Java at [javaHome] came from: `runtime` in [installHome], `JAVA_HOME` when it is [envJavaHome], else `PATH`. */
internal fun javaSource(
    javaHome: Path,
    installHome: Path?,
    envJavaHome: String?,
): String {
    val home = realOf(javaHome)
    return when {
        installHome != null && home == realOf(installHome.resolve("runtime")) -> "runtime"
        envJavaHome != null && home == realOf(Path(envJavaHome)) -> "JAVA_HOME"
        else -> "PATH"
    }
}

private enum class Status(
    val word: String,
) {
    OK("ok"),
    WARN("warn"),
    FAIL("fail"),
}

/** One line of `loop doctor`: its status, the check's name, what it found, and the fix of a line that is not ok. */
private class DoctorLine(
    val status: Status,
    val name: String,
    val found: String,
    val fix: String? = null,
) {
    fun render(): String {
        val head = "${status.word.padEnd(STATUS_WIDTH)}$name: $found"
        return if (status == Status.OK || fix == null) head else "$head. Fix: $fix."
    }

    private companion object {
        const val STATUS_WIDTH = 6
    }
}

/** A secret a workflow references: a variable, `$NAME`, or an item of Loop's keychain file, `keychain:<service>`. */
private sealed interface SecretReference {
    val label: String

    data class Env(
        val name: String,
    ) : SecretReference {
        override val label: String get() = "\$$name"
    }

    data class Keychain(
        val service: String,
    ) : SecretReference {
        override val label: String get() = KeychainReference.PREFIX + service
    }
}
