package loop.cli.starter

import loop.cli.InitCommandFixture
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.createFile
import kotlin.io.path.exists
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/** What `loop init` writes for a project of [RustProject]. */
internal class RustProjectTest : InitCommandFixture() {
    @Test
    fun `a Rust project with a lock file tests what it locks, with a cargo home of its own and the crates hosts`() {
        cargo()

        val result = init("--yes")

        assertEquals(0, result.statusCode, result.output)
        assertFalse(SET_CHECK in result.stdout, result.output)
        assertContains(written(), """- { type: command, run: "cargo test --locked" }""")
        assertContains(sandboxBlock(), "  env:\n    CARGO_HOME: ~/.cargo-loop\n")
        assertContains(sandboxBlock(), "  writable:\n    - ~/.cargo-loop\n")
        // A later check would run a tool planted there, or take its orders from a config planted there.
        assertContains(
            sandboxBlock(),
            "  read_only:\n    - ~/.cargo-loop/bin\n    - ~/.cargo-loop/config\n    - ~/.cargo-loop/config.toml\n",
        )
        assertContains(sandboxBlock(), "      - index.crates.io:443\n      - static.crates.io:443")
        assertFalse("RUSTUP_HOME" in written(), "no rustup on this machine")
        assertLoads(MAC)
    }

    @Test
    fun `with no lock file the check resolves the crates it has first, then asks the registry`() {
        cargo(lock = null)

        init("--yes")

        assertContains(
            written(),
            """- { type: command, run: "{ cargo generate-lockfile --offline || cargo fetch; } && cargo test" }""",
        )
        assertLoads(MAC)
    }

    @Test
    fun `a rustup under the home folder opens its toolchains and the folder of cargo, never the cargo home with its token`() {
        cargo()

        init("--yes", toolPaths = mapOf("cargo" to rustup()))

        assertContains(sandboxBlock(), "    RUSTUP_HOME: ~/.rustup\n")
        assertContains(sandboxBlock(), "  read_home:\n    - ~/.cargo/bin\n    - ~/.rustup\n")
        assertContains(sandboxBlock(), "the agent CLI and Rust.")
        assertFalse("- ~/.cargo\n" in sandboxBlock(), sandboxBlock())
        assertLoads(MAC)
    }

    @Test
    fun `a RUSTUP_HOME of the user is the one the sandbox reads`() {
        cargo()
        val toolchains = home.resolve("tools/rustup").createDirectories()

        init("--yes", toolPaths = mapOf("cargo" to rustup()), env = mapOf("RUSTUP_HOME" to toolchains.toString()))

        assertContains(sandboxBlock(), "    RUSTUP_HOME: ~/tools/rustup\n")
        assertContains(sandboxBlock(), "    - ~/tools/rustup\n")
        assertFalse("- ~/.rustup\n" in sandboxBlock(), sandboxBlock())
    }

    @Test
    fun `a toolchain the project names and rustup does not have is a step for the user, since the sandbox installs none`() {
        cargo()
        val cargo = rustup()
        val files =
            mapOf(
                "rust-toolchain.toml" to "[toolchain]\nchannel = \"1.90.0\"\n",
                "rust-toolchain" to "1.90.0\n",
            )
        files.forEach { (name, text) ->
            project.resolve(name).writeText(text)

            val missing = init("--force", "--yes", toolPaths = mapOf("cargo" to cargo))
            assertContains(missing.stdout, "Install the Rust toolchain 1.90.0 of $name: rustup toolchain install", message = name)

            val installed = home.resolve(".rustup/toolchains/1.90.0-aarch64-apple-darwin").createDirectories()
            val there = init("--force", "--yes", toolPaths = mapOf("cargo" to cargo))
            assertFalse("rustup toolchain install" in there.stdout, there.stdout)

            Files.delete(installed)
            Files.delete(project.resolve(name))
        }
        project.resolve("rust-toolchain.toml").writeText("[toolchain]\nchannel = \"1.90.0\"\n")
        val linux = init("--force", "--yes", osName = LINUX, toolPaths = mapOf("cargo" to cargo))
        assertFalse("rustup toolchain install" in linux.stdout, "with no sandbox, rustup installs it by itself")
    }

    @Test
    fun `a dated nightly is not the nightly the project names, and a rustup folder with a space is quoted once`() {
        cargo()
        val toolchains = home.resolve("my tools/toolchains").createDirectories()
        toolchains.resolve("nightly-2026-01-01-aarch64-apple-darwin").createDirectories()
        project.resolve("rust-toolchain").writeText("nightly\n")

        val result = init("--yes", toolPaths = mapOf("cargo" to rustup()), env = mapOf("RUSTUP_HOME" to toolchains.parent.toString()))

        assertContains(result.stdout, "Install the Rust toolchain nightly of rust-toolchain")
        assertContains(sandboxBlock(), "    RUSTUP_HOME: \"~/my tools\"\n")
        assertContains(sandboxBlock(), "    - \"~/my tools\"\n")
        assertLoads(MAC)
    }

    @Test
    fun `a workspace with a package at its top tests every member, unless it names its default members`() {
        cargo(manifest = "[workspace]\nmembers = [\"kit\"]\n\n[package]\nname = \"widgets\"\n")
        init("--yes")
        assertContains(written(), """run: "cargo test --workspace --locked" }""")

        cargo(manifest = "[workspace]\nmembers = [\"kit\"]\ndefault-members = [\".\"]\n\n[package]\nname = \"widgets\"\n")
        init("--force", "--yes")
        assertContains(written(), """run: "cargo test --locked" }""")

        cargo(manifest = "[workspace]\nmembers = [\"kit\"]\n")
        init("--force", "--yes")
        assertContains(written(), """run: "cargo test --locked" }""")
    }

    @Test
    fun `a git dependency on a closed host is named, from the lock file or the manifest`() {
        val fromLock =
            "[[package]]\nname = \"kit\"\nversion = \"1.0.0\"\nsource = \"git+https://github.com/owner/kit?tag=v1#0123\"\n"
        val manifest = "[package]\nname = \"widgets\"\n\n[dependencies]\nkit = { git = \"https://github.com/owner/kit\" }\n"
        listOf(fromLock to "[package]\nname = \"widgets\"\n", null to manifest).forEach { (lock, toml) ->
            cargo(lock, toml)

            val result = init("--force", "--yes")

            assertContains(sandboxBlock(), "  # - github.com:443\n")
            assertFalse("      - github.com:443\n" in written(), "github.com stays closed")
            assertContains(result.stdout, "come from github.com, which the sandbox blocks")
            // Cargo's git stops on the ~/.gitconfig the sandbox closes, even for a crate it has.
            assertContains(written(), "HOME=\$TMPDIR cargo test")
            assertFalse(Regex("(?<!TMPDIR )cargo (test|fetch|generate)").containsMatchIn(written().substringAfter("run: ").lines().first()))
            assertLoads(MAC)
        }
        val linux = init("--force", "--yes", osName = LINUX)
        assertFalse("github.com" in linux.stdout || "TMPDIR" in written(), "nothing closes the home folder there")
        cargo()
        assertFalse("github.com" in init("--force", "--yes").stdout)
        assertFalse("TMPDIR" in written())
    }

    @Test
    fun `a dependency in a folder outside the repository gets the placeholder, since no workspace holds that folder`() {
        cargo(manifest = "[package]\nname = \"widgets\"\n\n[dependencies]\nkit = { path = \"../kit\" }\n")

        val result = init("--yes")

        assertContains(written(), PLACEHOLDER)
        assertContains(written(), "# cargo test --locked\n")
        assertContains(result.stdout, SET_CHECK)
        assertLoads(MAC)
    }

    @Test
    fun `a project set up for cargo-nextest uses it when it is installed`() {
        cargo()
        project
            .resolve(".config")
            .createDirectories()
            .resolve("nextest.toml")
            .writeText("[profile.default]\n")

        init("--yes", tools = setOf("claude", "cargo-nextest"))
        assertContains(written(), """run: "cargo nextest run --locked" }""")
        assertContains(written(), "CARGO_HOME: ~/.cargo-loop")
        assertLoads(MAC)

        init("--force", "--yes")
        assertContains(written(), """run: "cargo test --locked" }""")
        assertContains(written(), "# The project configures cargo-nextest, which is not on the PATH.")
    }

    @Test
    fun `a typed cargo command keeps the Rust sandbox setup, and another one does not`() {
        val returned = answered("Cargo.toml", "\n\n")
        val check = "{ cargo generate-lockfile --offline || cargo fetch; } && cargo test"

        assertEquals(returned, answered("Cargo.toml", "\n$check\n"))
        assertEquals(returned.replace(check, "cargo test --all-features"), answered("Cargo.toml", "\ncargo test --all-features\n"))
        assertFalse("CARGO_HOME" in answered("Cargo.toml", "\nmake test\n"))
    }

    /** `cargo` as rustup installs it, a link to `rustup` in `~/.cargo/bin`, with the toolchains in `~/.rustup`. */
    private fun rustup(): Path {
        home.resolve(".rustup/toolchains").createDirectories()
        val bin = home.resolve(".cargo/bin").createDirectories()
        val rustup = bin.resolve("rustup").also { if (!it.exists()) it.createFile() }
        return bin.resolve("cargo").also { if (!it.exists()) Files.createSymbolicLink(it, rustup) }
    }

    private fun cargo(
        lock: String? = "version = 4\n",
        manifest: String = "[package]\nname = \"widgets\"\n",
    ) {
        project.resolve("Cargo.toml").writeText(manifest)
        if (lock != null) project.resolve("Cargo.lock").writeText(lock) else Files.deleteIfExists(project.resolve("Cargo.lock"))
        if (!project.resolve(".git").exists()) gitRepository()
    }
}
