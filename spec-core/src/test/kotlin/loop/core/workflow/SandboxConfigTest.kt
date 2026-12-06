package loop.core.workflow

import kotlinx.coroutines.runBlocking
import loop.core.sandbox.HostPattern
import loop.core.sandbox.NetworkConfig
import loop.core.sandbox.SandboxCheck
import loop.core.sandbox.SandboxConfig
import loop.core.secrets.KeychainSecrets
import loop.core.template.TemplateEngine
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

/**
 * m5-18: the `sandbox:` keys of `WORKFLOW.md`. `kind` selects a sandbox provider registered by kind, `none` is the
 * explicit way out, and `writable`, `read_only`, `read_home` and `deny_read` list paths the agent's profile reads. A
 * kind no provider serves fails preflight with `invalid_config` naming it.
 */
class SandboxConfigTest {
    private val folder: Path = createTempDirectory("loop-sandbox-config").toRealPath()
    private val home: Path = createTempDirectory("loop-sandbox-home").toRealPath()

    /** Serves `seatbelt` only, as the host will once m5-38 registers its provider. */
    private val seatbelt = SandboxCheck { kind -> Result.success(kind == "seatbelt") }

    private fun write(extra: String): Path =
        folder.resolve("WORKFLOW.md").also {
            it.writeText(
                """
                |---
                |tracker:
                |  kind: files
                |runner:
                |  kind: command
                |runners:
                |  command:
                |    command: ./agent.sh
                |$extra
                |---
                |Work on {{ issue.identifier }}
                """.trimMargin(),
            )
        }

    private fun loader(
        check: SandboxCheck = seatbelt,
        hostEnv: Map<String, String> = emptyMap(),
    ): WorkflowLoader {
        val env = mapOf("HOME" to home.toString()) + hostEnv
        return WorkflowLoader(env = env, home = home, sandboxCheck = check, keychain = KeychainSecrets(env = env))
    }

    private fun load(
        extra: String,
        check: SandboxCheck = seatbelt,
    ): WorkflowFile = loader(check).load(write(extra)).getOrThrow()

    private fun preflight(
        extra: String,
        check: SandboxCheck = seatbelt,
        hostEnv: Map<String, String> = emptyMap(),
    ): PreflightResult =
        runBlocking {
            // A preflight on macOS whatever this JVM runs on, so a seatbelt workflow is never refused for its platform.
            Preflight(
                loader = loader(check, hostEnv),
                path = write(extra),
                templates = TemplateEngine(),
                promptModel = { null },
                sandbox = SandboxPreflight(osName = "Mac OS X"),
                trackerCheck = { null },
            ).check()
        }

    @Test
    fun `the sandbox keys parse, a tilde path under the home folder and a relative one under the workflow's folder`() {
        val workflow =
            load(
                """
                |sandbox:
                |  kind: seatbelt
                |  writable: [~/.gradle, ~/Library/Caches/org.swift.swiftpm]
                |  read_only: [~/.gradle/init.d, ~/.gradle/gradle.properties]
                |  read_home: [~/.m2, ~/Library/Developer]
                |  deny_read: [secrets, /opt/company/keys]
                """.trimMargin(),
            )

        assertEquals(
            SandboxConfig(
                kind = "seatbelt",
                writable = listOf(home.resolve(".gradle"), home.resolve("Library/Caches/org.swift.swiftpm")),
                readOnly = listOf(home.resolve(".gradle/init.d"), home.resolve(".gradle/gradle.properties")),
                readHome = listOf(home.resolve(".m2"), home.resolve("Library/Developer")),
                denyRead = listOf(folder.resolve("secrets"), Path.of("/opt/company/keys")),
            ),
            workflow.config.sandbox,
        )
    }

    @Test
    fun `sandbox network takes an allow list of host patterns and an ask list of host maps or plain strings`() {
        val workflow =
            load(
                """
                |sandbox:
                |  kind: seatbelt
                |  network:
                |    allow:
                |      - repo.maven.apache.org
                |      - "*.gradle.org"
                |      - "registry.npmjs.org:443"
                |      - host: nexus.corp.example
                |        local: true
                |    ask:
                |      - host: "*.githubusercontent.com"
                |      - pypi.org
                """.trimMargin(),
            )

        val network = workflow.config.sandbox?.network
        assertEquals(
            listOf(
                HostPattern("repo.maven.apache.org"),
                HostPattern("gradle.org", wildcard = true),
                HostPattern("registry.npmjs.org", port = 443),
                HostPattern("nexus.corp.example", local = true),
            ),
            network?.allow,
        )
        assertEquals(listOf(HostPattern("githubusercontent.com", wildcard = true), HostPattern("pypi.org")), network?.ask?.map { it.host })
        assertEquals(NetworkConfig(), load("sandbox:\n  kind: seatbelt").config.sandbox?.network, "no network key, empty lists")
    }

    @Test
    fun `a malformed sandbox network fails with invalid_config naming the key`() {
        listOf(
            "sandbox:\n  kind: seatbelt\n  network: [a.example.com]" to "sandbox.network must be a map",
            "sandbox:\n  kind: seatbelt\n  network:\n    deny: [a.example.com]" to
                "sandbox.network.deny is not a key of sandbox.network",
            "sandbox:\n  kind: seatbelt\n  network:\n    allow: a.example.com" to "sandbox.network.allow must be a list of hosts",
            "sandbox:\n  kind: seatbelt\n  network:\n    allow: [localhost]" to
                "sandbox.network.allow holds localhost, which is not a host",
            "sandbox:\n  kind: seatbelt\n  network:\n    allow: [\"*\"]" to "sandbox.network.allow holds *, which is not a host",
            "sandbox:\n  kind: seatbelt\n  network:\n    ask:\n      - name: a.example.com" to "sandbox.network.ask.name is not a key",
            "sandbox:\n  kind: seatbelt\n  network:\n    ask:\n      - {}" to "sandbox.network.ask entry needs a host",
            "sandbox:\n  kind: seatbelt\n  network:\n    allow:\n      - host: a.example.com\n        local: yes please" to
                "sandbox.network.allow.local must be true or false",
            "sandbox:\n  kind: seatbelt\n  network:\n    allow:\n      - port: 443" to "sandbox.network.allow.port is not a key",
        ).forEach { (extra, message) ->
            val result = preflight(extra)
            assertIs<PreflightResult.Failed>(result, extra)
            assertEquals("invalid_config", result.code, extra)
            assertContains(result.message, message)
        }
    }

    @Test
    fun `kind none is accepted with no provider at all, and a workflow without the block has none`() {
        val none = load("sandbox:\n  kind: none", check = SandboxCheck.NONE)

        assertEquals(SandboxConfig(kind = SandboxConfig.NONE), none.config.sandbox)
        assertEquals(true, none.config.sandbox?.none)
        assertNull(load("").config.sandbox, "no sandbox block, which m5-20 refuses")
    }

    @Test
    fun `a kind no provider serves fails preflight with invalid_config naming the kind`() {
        val result = preflight("sandbox:\n  kind: seatbelt", check = SandboxCheck.NONE)

        assertIs<PreflightResult.Failed>(result, result.toString())
        assertEquals("invalid_config", result.code)
        assertContains(result.message, "sandbox.kind is seatbelt")
        assertContains(result.message, "no sandbox plugin serves")
    }

    @Test
    fun `a missing kind, an unknown key and a path that is not a list fail with invalid_config naming the key`() {
        listOf(
            "sandbox:\n  writable: [~/.gradle]" to "sandbox.kind is required",
            "sandbox:\n  kind: seatbelt\n  writeable: [~/.gradle]" to "sandbox.writeable is not a key of sandbox",
            "sandbox:\n  kind: seatbelt\n  read_home: ~/.m2" to "sandbox.read_home must be a list of paths",
            "sandbox: seatbelt" to "sandbox must be a map",
        ).forEach { (extra, message) ->
            val result = preflight(extra)
            assertIs<PreflightResult.Failed>(result, extra)
            assertEquals("invalid_config", result.code, extra)
            assertContains(result.message, message)
        }
    }

    @Test
    fun `Loop's keychain file inside a folder the sandbox block opens fails preflight with invalid_config`() {
        val result = preflight("sandbox:\n  kind: seatbelt\n  read_home: [~/Library]")

        assertIs<PreflightResult.Failed>(result, result.toString())
        assertEquals("invalid_config", result.code)
        assertContains(result.message, "Loop's keychain file ${home.resolve("Library/Keychains/loop.keychain-db")}")
        assertContains(result.message, "sandbox.read_home")
        assertIs<PreflightResult.Ok>(preflight("sandbox:\n  kind: none\n  read_home: [~/Library]"), "kind none opens nothing")
    }

    @Test
    fun `a sandbox path with a variable or another user's home folder fails with invalid_config, never read as relative`() {
        listOf(
            "sandbox:\n  kind: seatbelt\n  writable: [\$HOME/.gradle]" to "sandbox.writable holds \$HOME/.gradle",
            "sandbox:\n  kind: seatbelt\n  read_home: [\"\${HOME}/.m2\"]" to "sandbox.read_home holds \${HOME}/.m2",
            "sandbox:\n  kind: seatbelt\n  deny_read: [~alice/keys]" to "sandbox.deny_read holds ~alice/keys",
        ).forEach { (extra, message) ->
            val result = preflight(extra)
            assertIs<PreflightResult.Failed>(result, extra)
            assertEquals("invalid_config", result.code, extra)
            assertContains(result.message, message)
        }
    }

    @Test
    fun `sandbox env keeps each value as written, a tilde value resolved against the home folder, and is empty by default`() {
        val workflow =
            load(
                """
                |sandbox:
                |  kind: seatbelt
                |  env:
                |    GRADLE_USER_HOME: ~/.gradle-loop
                |    npm_config_cache: /opt/caches/npm
                |    PIP_CACHE_DIR: build/pip
                |    MAVEN_OPTS: -Dmaven.repo.local=/opt/m2 -Xmx1g
                |    EMPTY: ""
                |  writable: [~/.gradle-loop]
                """.trimMargin(),
            )

        assertEquals(
            mapOf(
                "GRADLE_USER_HOME" to home.resolve(".gradle-loop").toString(),
                "npm_config_cache" to "/opt/caches/npm",
                "PIP_CACHE_DIR" to "build/pip",
                "MAVEN_OPTS" to "-Dmaven.repo.local=/opt/m2 -Xmx1g",
                "EMPTY" to "",
            ),
            workflow.config.sandbox?.env,
        )
        assertEquals(listOf(home.resolve(".gradle-loop")), workflow.config.sandbox?.writable, "env makes no folder writable")
        assertEquals(emptyMap(), load("sandbox:\n  kind: seatbelt").config.sandbox?.env, "no env key, no variable")
        assertEquals(
            mapOf("GRADLE_USER_HOME" to home.resolve(".gradle-loop").toString()),
            load("sandbox:\n  kind: none\n  env:\n    GRADLE_USER_HOME: ~/.gradle-loop", check = SandboxCheck.NONE).config.sandbox?.env,
            "kind none reads the key too, and Profiles.environment ignores it",
        )
    }

    @Test
    fun `a malformed sandbox env fails preflight with invalid_config naming the key or the entry`() {
        listOf(
            "sandbox:\n  kind: seatbelt\n  env: [GRADLE_USER_HOME]" to "sandbox.env must be a map of variable names to values",
            "sandbox:\n  kind: seatbelt\n  env: ~/.gradle-loop" to "sandbox.env must be a map of variable names to values",
            "sandbox:\n  kind: seatbelt\n  env:\n    my-var: x" to "sandbox.env key \"my-var\" must be an environment variable name",
            "sandbox:\n  kind: seatbelt\n  env:\n    1ST: x" to "sandbox.env key \"1ST\" must be an environment variable name",
            "sandbox:\n  kind: seatbelt\n  env:\n    CACHE: [a, b]" to "sandbox.env.CACHE must be a string",
            "sandbox:\n  kind: seatbelt\n  env:\n    CACHE: { dir: a }" to "sandbox.env.CACHE must be a string",
            "sandbox:\n  kind: seatbelt\n  env:\n    CACHE:" to "sandbox.env.CACHE must be a string",
            "sandbox:\n  kind: seatbelt\n  env:\n    CACHE: \$HOME/.cache" to "sandbox.env.CACHE holds a \$",
            "sandbox:\n  kind: seatbelt\n  env:\n    TOKEN: \$GITHUB_TOKEN" to "sandbox.env.TOKEN holds a \$",
            "sandbox:\n  kind: seatbelt\n  env:\n    CACHE: \"\${HOME}/c\"" to "sandbox.env.CACHE holds a \$",
        ).forEach { (extra, message) ->
            val result = preflight(extra)
            assertIs<PreflightResult.Failed>(result, extra)
            assertEquals("invalid_config", result.code, extra)
            assertContains(result.message, message)
        }
    }

    @Test
    fun `a sandbox env name Loop sets for a sandboxed process fails preflight with invalid_config naming the entry`() {
        val loops =
            listOf("HOME", "TMPDIR", "PATH", "LOOP_HOME", "LOOP_NETWORK_PROXY", "LOOP_ANYTHING") +
                listOf("HTTPS_PROXY", "HTTP_PROXY", "https_proxy", "http_proxy", "NO_PROXY", "no_proxy")
        loops.forEach { name ->
            val result = preflight("sandbox:\n  kind: seatbelt\n  env:\n    $name: /opt/x")
            assertIs<PreflightResult.Failed>(result, name)
            assertEquals("invalid_config", result.code, name)
            assertContains(result.message, "sandbox.env.$name is set by Loop for every sandboxed process")
        }
    }

    @Test
    fun `a sandbox env name agent env sets, a referenced name or an Anthropic key fails preflight with invalid_config`() {
        val bothEnvs = "agent:\n  env:\n    GRADLE_USER_HOME: /opt/a\nsandbox:\n  kind: seatbelt\n  env:\n    GRADLE_USER_HOME: /opt/b"
        val both = preflight(bothEnvs)
        assertIs<PreflightResult.Failed>(both, both.toString())
        assertEquals("invalid_config", both.code)
        assertContains(both.message, "sandbox.env.GRADLE_USER_HOME is set in agent.env too")

        // A name the workflow references as $NAME may hold a secret, a tracker token for example.
        val hostEnv = mapOf("WS_ROOT" to folder.resolve("ws").toString())
        val referenced =
            preflight(
                "workspace:\n  root: \$WS_ROOT\n  git: clone\nsandbox:\n  kind: seatbelt\n  env:\n    WS_ROOT: /opt/ws",
                hostEnv = hostEnv,
            )
        assertIs<PreflightResult.Failed>(referenced, referenced.toString())
        assertEquals("invalid_config", referenced.code)
        assertContains(referenced.message, "sandbox.env.WS_ROOT names a variable the workflow references as \$WS_ROOT")
        val other =
            preflight(
                "workspace:\n  root: \$WS_ROOT\n  git: clone\nsandbox:\n  kind: seatbelt\n  env:\n    OTHER: /opt/ws",
                hostEnv = hostEnv,
            )
        assertIs<PreflightResult.Ok>(other, other.toString())

        listOf("ANTHROPIC_API_KEY", "ANTHROPIC_AUTH_TOKEN").forEach { name ->
            val result = preflight("sandbox:\n  kind: seatbelt\n  env:\n    $name: x")
            assertIs<PreflightResult.Failed>(result, name)
            assertEquals("invalid_config", result.code, name)
            assertContains(result.message, "sandbox.env.$name is never passed to a sandboxed process")
        }
    }

    @Test
    fun `a relative LOOP_KEYCHAIN fails preflight under a sandbox, whose profile denies one stable path`() {
        val relative = mapOf(KeychainSecrets.FILE_ENV to "keys/loop.keychain-db")

        val result = preflight("sandbox:\n  kind: seatbelt", hostEnv = relative)

        assertIs<PreflightResult.Failed>(result, result.toString())
        assertEquals("invalid_config", result.code)
        assertContains(result.message, "LOOP_KEYCHAIN must be an absolute path, got \"keys/loop.keychain-db\"")
        assertIs<PreflightResult.Ok>(preflight("sandbox:\n  kind: none", hostEnv = relative), "kind none denies nothing")
    }

    @Test
    fun `Loop's keychain file inside the workspace root fails preflight under a sandbox, not at the attempt`() {
        val extra = "workspace:\n  root: ~/Library/Keychains\nsandbox:\n  kind: seatbelt"

        val result = preflight(extra)

        assertIs<PreflightResult.Failed>(result, result.toString())
        assertEquals("invalid_config", result.code)
        assertContains(result.message, "workspace.root")
        assertContains(result.message, "Loop's keychain file")
        assertIs<PreflightResult.Ok>(preflight("workspace:\n  root: ~/Library/Keychains\nsandbox:\n  kind: none"))
    }
}
