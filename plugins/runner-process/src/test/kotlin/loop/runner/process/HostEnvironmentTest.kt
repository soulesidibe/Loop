package loop.runner.process

import kotlin.io.path.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class HostEnvironmentTest {
    private val host = mapOf("HOME" to "/home/me", "PATH" to "/usr/bin", "TRACKER_TOKEN" to "secret")

    @Test
    fun `the host environment plus overrides minus removed names`() {
        val env =
            agentEnvironment(
                overrides = mapOf("PATH" to "/loop/bin:/usr/bin", "LOOP_ISSUE_ID" to "m1-05"),
                host = host,
            )

        assertEquals(mapOf("HOME" to "/home/me", "PATH" to "/loop/bin:/usr/bin", "LOOP_ISSUE_ID" to "m1-05"), env)
    }

    @Test
    fun `an unlisted host variable is absent from the agent's environment`() {
        val env =
            agentEnvironment(
                allowed = setOf("JAVA_HOME"),
                host = host + mapOf("SSH_AUTH_SOCK" to "/tmp/agent.sock", "GEMINI_API_KEY" to "gemini-key"),
            )

        listOf("TRACKER_TOKEN", "SSH_AUTH_SOCK", "GEMINI_API_KEY").forEach { assertFalse(it in env, "$it reached the agent") }
    }

    @Test
    fun `a basic name is present`() {
        val basic =
            mapOf(
                "HOME" to "/home/me",
                "PATH" to "/usr/bin",
                "USER" to "me",
                "LOGNAME" to "me",
                "SHELL" to "/bin/zsh",
                "TMPDIR" to "/tmp/me",
                "LANG" to "en_US.UTF-8",
                "TERM" to "xterm",
                "LC_ALL" to "en_US.UTF-8",
                "LC_CTYPE" to "UTF-8",
            )

        assertEquals(basic, agentEnvironment(host = basic + mapOf("OTHER" to "x")))
    }

    @Test
    fun `an agent env_allow name is present`() {
        val env = agentEnvironment(allowed = setOf("JAVA_HOME", "UNSET_NAME"), host = host + mapOf("JAVA_HOME" to "/jdk"))

        assertEquals(mapOf("HOME" to "/home/me", "PATH" to "/usr/bin", "JAVA_HOME" to "/jdk"), env)
    }

    @Test
    fun `Loop's overrides survive removal and the always removed names win`() {
        val env =
            agentEnvironment(
                overrides =
                    mapOf(
                        "PATH" to "/loop/bin:/usr/bin",
                        "LOOP_ISSUE_ID" to "m1-05",
                        "ANTHROPIC_API_KEY" to "from-override",
                    ),
                allowed = setOf("ANTHROPIC_API_KEY", "ANTHROPIC_AUTH_TOKEN"),
                host = host + mapOf("ANTHROPIC_API_KEY" to "sk-host", "ANTHROPIC_AUTH_TOKEN" to "token-host"),
            )

        assertEquals(mapOf("HOME" to "/home/me", "PATH" to "/loop/bin:/usr/bin", "LOOP_ISSUE_ID" to "m1-05"), env)
    }

    @Test
    fun `added names override the host and removed names, Loop's overrides and the always removed names win`() {
        val env =
            agentEnvironment(
                overrides = mapOf("PATH" to "/loop/bin:/usr/bin"),
                allowed = setOf("GRADLE_OPTS"),
                host = host + mapOf("GRADLE_OPTS" to "-Dhost", "ANTHROPIC_API_KEY" to "sk-host"),
                added = mapOf("GRADLE_OPTS" to "-Dadded", "PATH" to "/added", "ANTHROPIC_API_KEY" to "sk-added", "NEW" to "n"),
            )

        assertEquals(
            mapOf("HOME" to "/home/me", "PATH" to "/loop/bin:/usr/bin", "GRADLE_OPTS" to "-Dadded", "NEW" to "n"),
            env,
        )
    }

    @Test
    fun `every workspace placeholder in an added value is replaced by the workspace path`() {
        val added =
            resolveAddedEnv(
                mapOf("A" to "{workspace}/x:{workspace}/y", "B" to "plain", "C" to "{other}"),
                workspace = Path("/ws/bl-01"),
            )

        assertEquals(mapOf("A" to "/ws/bl-01/x:/ws/bl-01/y", "B" to "plain", "C" to "{other}"), added)
    }
}
