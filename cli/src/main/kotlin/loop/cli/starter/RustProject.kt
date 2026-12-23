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
        val outside = OUTSIDE_PATH.containsMatchIn(manifest)
        val nextest = folder.path.resolve(NEXTEST_CONFIG).exists()
        val rustup = rustupHome(folder)
        val closed = gitHosts(lock, manifest)
        // With a crate from git, cargo reads ~/.gitconfig and stops when the sandbox closes it, even for a crate it has.
        val cargo = if (closed.isNotEmpty() && folder.sandboxed) "HOME=\$TMPDIR cargo" else "cargo"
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
            sandbox = sandbox(folder, rustup, closed),
            nextSteps =
                if (folder.sandboxed) {
                    listOfNotNull(missingToolchain(folder, rustup), closed.takeIf { it.isNotEmpty() }?.let(::openHosts))
                } else {
                    emptyList()
                },
            runsTool = { "cargo" in it.split(' ') },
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
                folder
                    .tool("cargo")
                    ?.let(folder.host::toolFolders)
                    .orEmpty()
                    .distinct() + listOfNotNull(toolchains?.takeIf { it.startsWith("~/") }?.let(::yamlValue)),
            readHomeNames = listOf("Rust"),
            hosts = listOf(SandboxHost("index.crates.io:443"), SandboxHost("static.crates.io:443")),
            closedHosts =
                if (closed.isEmpty()) {
                    emptyList()
                } else {
                    listOf(
                        "Some crates come with git from ${closed.joinToString()}, which stays closed: through it an agent could",
                        "reach any repository there. To let the builds fetch them, add this to the list below.",
                    ) + closed.map { "- $it:443" }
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
        val installed =
            rustup?.let { runCatching { it.resolve("toolchains").listDirectoryEntries().map(Path::name) }.getOrNull() } ?: return null
        if (installed.any { it == channel || TARGETS.any { target -> it.startsWith("$channel-$target") } }) return null
        return "Install the Rust toolchain $channel of $file: rustup toolchain install. The sandboxed processes cannot install it."
    }

    /** The hosts of the git dependencies, from [lock], which names those of every member, else from the [manifest]. */
    private fun gitHosts(
        lock: String?,
        manifest: String,
    ): List<String> =
        (lock?.let(LOCK_GIT::findAll) ?: MANIFEST_GIT.findAll(manifest))
            .map { it.groupValues[1].lowercase() }
            .distinct()
            .toList()

    private fun openHosts(hosts: List<String>): String =
        "Some crates come from ${hosts.joinToString()}, which the sandbox blocks. See the comment under sandbox in " +
            "${InitCommand.WORKFLOW} to open it."

    /** This TOML without its comment lines and the comments after a value. A `#` in a string cuts it, which finds less. */
    private fun String.withoutComments(): String = lines().joinToString("\n") { it.substringBefore('#') }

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

    /** The `path` of a dependency that is absolute or starts with `..`, in an inline table or on a line of its own. */
    private val OUTSIDE_PATH = Regex("""(?m)(?:^\s*|[{,]\s*)path\s*=\s*["'](?:/|\.\.(?:/|["']))""")

    private val LOCK_GIT = Regex("""(?m)^source\s*=\s*"git\+[a-z+]+://(?:[^/@"]*@)?([\w.-]+)""")
    private val MANIFEST_GIT = Regex("""(?m)(?:^\s*|[{,]\s*)git\s*=\s*["'][a-z+]+://(?:[^/@"']*@)?([\w.-]+)""")
}
