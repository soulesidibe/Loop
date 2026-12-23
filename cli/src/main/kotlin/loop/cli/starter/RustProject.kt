package loop.cli.starter

import loop.cli.InitCommand
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name

/**
 * A Rust project. Cargo gets a home of its own, since the user's `~/.cargo` holds the token of `cargo login`. From
 * `~/.cargo` the sandbox reads `bin` alone, where rustup puts `cargo`, and the toolchains are in `~/.rustup`.
 */
internal object RustProject : ProjectType {
    override fun check(folder: ProjectFolder): StarterCheck? {
        if (MANIFEST !in folder.names) return null
        val manifest = folder.text(MANIFEST).orEmpty().withoutComments()
        val lock = folder.text(LOCK)
        val outside = localPaths(manifest).any(::leavesProject)
        val nextest = folder.path.resolve(NEXTEST_CONFIG).exists()
        val rustup = rustupHome(folder)
        val git = gitSources(lock.orEmpty(), manifest)
        // With a crate from git, cargo reads ~/.gitconfig and stops when the sandbox closes it, even for a crate it has.
        val cargo = if (git.isNotEmpty() && folder.sandboxed) "HOME=\$TMPDIR cargo" else "cargo"
        val command = command(cargo, manifest, locked = lock != null, nextest = nextest && folder.tool("cargo-nextest") != null)
        return StarterCheck(
            command.takeIf { !outside },
            comment =
                when {
                    outside ->
                        listOf(
                            "$MANIFEST names a crate in a folder outside this repository. Loop checks a clone of the repository alone,",
                            "where that folder is missing. Name a published version, then set the check command:",
                            command,
                        )
                    nextest && folder.tool("cargo-nextest") == null ->
                        listOf(
                            "The project configures cargo-nextest, which is not on the PATH. Once it is installed, " +
                                "cargo nextest run can take the place of cargo test.",
                        )
                    else -> emptyList()
                },
            sandbox = sandbox(folder, rustup, git.mapNotNull { it.address }.distinct()),
            nextSteps =
                if (folder.sandboxed) {
                    listOfNotNull(missingToolchain(folder, rustup)) + gitSteps(git)
                } else {
                    emptyList()
                },
            runsTool = { "cargo" in it.split(' ') },
            protectedPaths = PROTECTED,
        )
    }

    /**
     * With a lock file, the tests of what it locks. With none, cargo must resolve the versions before it builds, which
     * asks the registry: the check after an attempt has no network, so cargo first tries with the crates it has. `cargo fetch`
     * gets the crates of every platform, which that first try needs.
     */
    private fun command(
        cargo: String,
        manifest: String,
        locked: Boolean,
        nextest: Boolean,
    ): String {
        // In a workspace with a package at its top, cargo test covers that package alone.
        val everyMember =
            WORKSPACE.containsMatchIn(manifest) && PACKAGE.containsMatchIn(manifest) && !DEFAULT_MEMBERS.containsMatchIn(manifest)
        val test =
            listOfNotNull(
                if (nextest) "$cargo nextest run" else "$cargo test",
                "--workspace".takeIf { everyMember },
                "--locked".takeIf { locked },
            ).joinToString(" ")
        return if (locked) test else "{ $cargo generate-lockfile --offline || $cargo fetch; } && $test"
    }

    private fun sandbox(
        folder: ProjectFolder,
        rustup: Path?,
        closed: List<String>,
    ): SandboxSetup {
        val toolchains = rustup?.let { folder.host.underHome(it) ?: it.toString() }
        val gitHosts = closed.map { it.substringBefore(':') }.distinct().joinToString()
        return SandboxSetup(
            comment =
                listOf(
                    "The sandboxed processes get a cargo home of their own: the sandbox closes ~/.cargo, which can hold your " +
                        "registry token.",
                ),
            env =
                listOfNotNull(
                    SandboxVariable("CARGO_HOME", CARGO_HOME),
                    toolchains?.let {
                        SandboxVariable(
                            "RUSTUP_HOME",
                            it,
                            "The toolchains of rustup, which the sandbox reads and never changes.",
                        )
                    },
                ),
            writable = listOf(CARGO_HOME),
            // Cargo runs the tools and takes the orders it finds there, in every later check.
            readOnly = listOf("$CARGO_HOME/bin", "$CARGO_HOME/config", "$CARGO_HOME/config.toml"),
            readHome =
                (
                    folder
                        .tool("cargo")
                        ?.let(folder.host::toolFolders)
                        .orEmpty() + listOfNotNull(toolchains?.takeIf { it.startsWith("~/") })
                ).distinct().map(::yamlValue),
            readHomeNames = listOf("Rust"),
            hosts = listOf(SandboxHost("index.crates.io:443"), SandboxHost("static.crates.io:443")),
            closedHosts =
                if (closed.isEmpty()) {
                    emptyList()
                } else {
                    listOf(
                        "Some crates come with git from $gitHosts, which stays closed: through it an agent could",
                        "reach any repository there. To let the builds fetch them, add this to the list below.",
                    ) + closed.map { "- $it" }
                },
        )
    }

    /** The folder of rustup's toolchains, `RUSTUP_HOME` or `~/.rustup`, or null when this machine has none. */
    private fun rustupHome(folder: ProjectFolder): Path? =
        (
            folder.host
                .env("RUSTUP_HOME")
                ?.takeIf { it.isNotBlank() }
                ?.let { Path.of(it) } ?: folder.host.home.resolve(".rustup")
        ).takeIf { it.isAbsolute && it.isDirectory() }

    /** The step for a toolchain the project names and [rustup] does not have: in the sandbox, rustup installs none. */
    private fun missingToolchain(
        folder: ProjectFolder,
        rustup: Path?,
    ): String? {
        val file = TOOLCHAIN_FILES.firstOrNull { it in folder.names } ?: return null
        val text = folder.text(file).orEmpty().withoutComments()
        val channel = CHANNEL.find(text)?.groupValues?.get(1) ?: text.trim().takeIf { PLAIN_CHANNEL.matches(it) } ?: return null
        val toolchains = rustup?.resolve("toolchains") ?: return null
        // rustup makes the folder with its first toolchain.
        val folders = if (toolchains.exists()) runCatching { toolchains.listDirectoryEntries() }.getOrNull() else emptyList()
        val installed = folders?.map(Path::name) ?: return null
        if (installed.any { it == channel || TARGETS.any { target -> it.startsWith("$channel-$target") } }) return null
        return "Install the Rust toolchain $channel of $file: rustup toolchain install. The sandboxed processes cannot install it."
    }

    /** The crates that come with git, from [lock], which names those of every member, and from the [manifest]. */
    private fun gitSources(
        lock: String,
        manifest: String,
    ): List<GitSource> =
        (LOCK_GIT.findAll(lock) + MANIFEST_GIT.findAll(manifest))
            .map { it.groupValues }
            .map { (_, scheme, host, port) -> GitSource(scheme.lowercase(), host.lowercase(), port) }
            .distinct()
            .toList()

    /** Where a crate comes from with git. Cargo takes URLs alone, never the `git@host:owner/repo` form. */
    private data class GitSource(
        val scheme: String,
        val host: String,
        val port: String,
    ) {
        /** The `host:port` to open, or null for ssh and git's own protocol, which cannot go through the attempt's proxy. */
        val address: String? =
            when (scheme) {
                "https" -> "$host:${port.ifEmpty { "443" }}"
                "http" -> "$host:${port.ifEmpty { "80" }}"
                else -> null
            }
    }

    private fun gitSteps(git: List<GitSource>): List<String> {
        val (closed, noProxy) = git.partition { it.address != null }
        return listOfNotNull(
            closed.hosts()?.let {
                "Some crates come from $it, which the sandbox blocks. See the comment under sandbox in ${InitCommand.WORKFLOW} to open it."
            },
            noProxy.hosts()?.let {
                "Some crates come from $it over ssh or git://, which cannot leave the sandbox. Name them by an https:// URL."
            },
        )
    }

    private fun List<GitSource>.hosts(): String? = map { it.host }.distinct().takeIf { it.isNotEmpty() }?.joinToString()

    /** The folders the [manifest] names: the `path` of each dependency and the `members` of the workspace. */
    private fun localPaths(manifest: String): List<String> =
        PATH.findAll(manifest).map { it.groupValues[1] }.toList() +
            MEMBERS.findAll(manifest).flatMap { list -> STRING.findAll(list.groupValues[1]).map { it.groupValues[1] } }

    /** This TOML without its comment lines and the comments after a value. A `#` in a string cuts it, which finds less. */
    private fun String.withoutComments(): String = lines().joinToString("\n") { it.substringBefore('#') }

    /** What steers the build and the tests. `vendor/` is where `cargo vendor` puts the crates, with hashes beside them. */
    private val PROTECTED =
        StarterCheck.ANY_PROJECT +
            listOf(
                "**/Cargo.toml",
                "**/Cargo.lock",
                "**/build.rs",
                "**/rust-toolchain*",
                "**/.cargo/",
                "**/$NEXTEST_CONFIG",
                "vendor/",
            )

    private const val MANIFEST = "Cargo.toml"
    private const val LOCK = "Cargo.lock"
    private const val CARGO_HOME = "~/.cargo-loop"
    private const val NEXTEST_CONFIG = ".config/nextest.toml"

    /** The older name wins in rustup when both are there. */
    private val TOOLCHAIN_FILES = listOf("rust-toolchain", "rust-toolchain.toml")

    private val CHANNEL = Regex("""(?m)^\s*channel\s*=\s*["']([\w.-]+)["']""")

    /** How the target of this Mac starts, which rustup puts after the channel in the name of a toolchain's folder. */
    private val TARGETS = listOf("aarch64-", "x86_64-")
    private val PLAIN_CHANNEL = Regex("""[\w.-]+""")

    private val WORKSPACE = Regex("""(?m)^\s*\[workspace]""")
    private val PACKAGE = Regex("""(?m)^\s*\[package]""")
    private val DEFAULT_MEMBERS = Regex("""(?m)^\s*default-members\s*=""")

    /** The `path` of a dependency, in an inline table or on a line of its own. */
    private val PATH = Regex("""(?m)(?:^\s*|[{,]\s*)path\s*=\s*["']([^"']*)["']""")
    private val MEMBERS = Regex("""(?m)^\s*members\s*=\s*\[([^]]*)]""")
    private val STRING = Regex("""["']([^"']*)["']""")

    /** The scheme, the host and the port of a git URL. */
    private const val GIT_URL = """([a-z]+)://(?:[^/@"']*@)?([\w.-]+)(?::(\d+))?"""
    private val LOCK_GIT = Regex("""(?m)^source\s*=\s*"git\+$GIT_URL""")
    private val MANIFEST_GIT = Regex("""(?m)(?:^\s*|[{,]\s*)git\s*=\s*["']$GIT_URL""")
}
