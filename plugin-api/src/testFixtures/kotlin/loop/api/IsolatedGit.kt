package loop.api

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * Shared test helper for running `git` without reading the machine owner's `~/.gitconfig`, `~/.config/git/ignore`,
 * `~/.config/git/attributes`, or system git config. Tests that run inside Loop's Seatbelt check sandbox cannot read
 * the owner's home directory, so every test git call and test-constructed git helper must use an isolated home and
 * config.
 */
public object IsolatedGit {
    /** Default commit identity and signing pin for test repositories. */
    public val IDENTITY: List<String> =
        listOf(
            "-c",
            "user.name=Test",
            "-c",
            "user.email=test@example.com",
            "-c",
            "commit.gpgsign=false",
        )

    /** Shared empty home folder under the test JVM's temporary directory, removed when the JVM exits. */
    public val emptyHome: Path by lazy {
        val dir = Files.createTempDirectory("test-git-home-").toRealPath()
        Runtime.getRuntime().addShutdownHook(Thread { dir.toFile().deleteRecursively() })
        dir
    }

    /**
     * Minimal environment for test `git` processes and test-constructed `WorkspaceGit` / `CoreChecks` instances.
     * Uses [home] (an empty temporary folder by default) for `HOME` and `XDG_CONFIG_HOME`, disables system config, and
     * disables global config unless [ignoreGlobalConfig] is false (for tests that intentionally place a `.gitconfig`
     * inside their own temporary [home]).
     */
    public fun env(
        home: Path = emptyHome,
        ignoreGlobalConfig: Boolean = true,
        extra: Map<String, String> = emptyMap(),
    ): Map<String, String> =
        buildMap {
            put("PATH", System.getenv("PATH") ?: "/usr/bin:/bin")
            put("HOME", home.toString())
            put("XDG_CONFIG_HOME", home.resolve(".config").toString())
            put("GIT_CONFIG_NOSYSTEM", "1")
            put("GIT_CONFIG_SYSTEM", "/dev/null")
            if (ignoreGlobalConfig) {
                put("GIT_CONFIG_GLOBAL", "/dev/null")
            }
            put("GIT_TERMINAL_PROMPT", "0")
            put("LANG", "C")
            putAll(extra)
        }

    /**
     * Isolates [builder]'s environment from the owner's git config and any inherited `GIT_*` variables while keeping
     * non-git variables such as `PATH`.
     */
    public fun apply(
        builder: ProcessBuilder,
        home: Path = emptyHome,
        ignoreGlobalConfig: Boolean = true,
        extra: Map<String, String> = emptyMap(),
    ): ProcessBuilder {
        val env = builder.environment()
        env.keys.removeIf { it.startsWith("GIT_") || it == "XDG_CONFIG_HOME" }
        env["HOME"] = home.toString()
        env["XDG_CONFIG_HOME"] = home.resolve(".config").toString()
        env["GIT_CONFIG_NOSYSTEM"] = "1"
        env["GIT_CONFIG_SYSTEM"] = "/dev/null"
        if (ignoreGlobalConfig) {
            env["GIT_CONFIG_GLOBAL"] = "/dev/null"
        }
        env["GIT_TERMINAL_PROMPT"] = "0"
        env.putAll(extra)
        return builder
    }

    /** Builds an isolated `git` [ProcessBuilder] in [dir] with [args]. */
    public fun process(
        dir: Path,
        vararg args: String,
        home: Path = emptyHome,
        identity: Boolean = true,
        ignoreGlobalConfig: Boolean = true,
        extra: Map<String, String> = emptyMap(),
    ): ProcessBuilder {
        val command = listOf("git") + (if (identity) IDENTITY else emptyList()) + args
        return apply(
            ProcessBuilder(command).directory(dir.toFile()),
            home = home,
            ignoreGlobalConfig = ignoreGlobalConfig,
            extra = extra,
        )
    }

    /** Runs `git` with [args] in [dir] using an isolated environment, throwing on non-zero exit or timeout. */
    public fun run(
        dir: Path,
        vararg args: String,
        home: Path = emptyHome,
        identity: Boolean = true,
        ignoreGlobalConfig: Boolean = true,
        extra: Map<String, String> = emptyMap(),
        timeoutSeconds: Long = 30,
    ): String {
        val process =
            process(
                dir = dir,
                args = args,
                home = home,
                identity = identity,
                ignoreGlobalConfig = ignoreGlobalConfig,
                extra = extra,
            ).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText()
        val finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS)
        if (!finished) {
            process.destroyForcibly()
            throw IllegalStateException("git ${args.toList()} timed out after ${timeoutSeconds}s: $output")
        }
        check(process.exitValue() == 0) { "git ${args.toList()} failed (exit ${process.exitValue()}): $output" }
        return output.trim()
    }
}
