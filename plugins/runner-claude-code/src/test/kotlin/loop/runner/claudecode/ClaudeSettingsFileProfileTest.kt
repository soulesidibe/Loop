package loop.runner.claudecode

import loop.api.SandboxNeeds
import loop.api.SandboxPath
import loop.api.SandboxPath.Match
import loop.api.SandboxProfile
import loop.core.sandbox.AttemptPaths
import loop.core.sandbox.DenyList
import loop.core.sandbox.HostPaths
import loop.core.sandbox.Profiles
import loop.core.sandbox.SandboxConfig
import loop.core.verify.Holdouts
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Loop-330: [ClaudeSettingsFile.deniedByProfile] against the profiles [Profiles] really builds, so a change to the form
 * of the holdout secret, or to how [Profiles] resolves it, fails here instead of bringing back the holdout rules in
 * `--settings`, Claude Code's startup probe of the holdout folder and the audit parks it causes. Then the edge cases on
 * hand made secrets. The root sits in the module's `build/tmp` and its name never starts with `loop`, like ProfilesTest.
 */
class ClaudeSettingsFileProfileTest {
    private val root: Path = createTempDirectory(Path.of("build/tmp").createDirectories(), "settings-profile").toRealPath()
    private val home: Path = root.resolve("home").createDirectories()
    private val userTemp: Path = root.resolve("T").createDirectories()

    private fun host() =
        HostPaths(
            home = home,
            userTemp = userTemp,
            userCache = root.resolve("C").createDirectories(),
            keychainFile = home.resolve("Library/Keychains/loop.keychain-db"),
            agentPath = root.resolve("bin").createDirectories().toString(),
        )

    private fun attempt(loopHome: Path) =
        AttemptPaths(
            workspace = userTemp.resolve("loop_workspaces/Loop-330").createDirectories(),
            workspaceRoot = userTemp.resolve("loop_workspaces"),
            temp = userTemp.resolve("loop-attempt-1").createDirectories(),
            loopHome = loopHome,
        )

    private val sandbox = SandboxConfig(kind = "seatbelt")

    /** The agent's and the reviewer's profile, the two the runner and the reviewer pass to [ClaudeSettingsFile]. */
    private fun realProfiles(loopHome: Path): List<SandboxProfile> =
        listOf(
            Profiles.agent(sandbox, DenyList(), SandboxNeeds(), attempt(loopHome), host()).getOrThrow(),
            Profiles.reviewer(sandbox, DenyList(), SandboxNeeds(), attempt(loopHome), host()).getOrThrow(),
        )

    private fun secrets(vararg paths: SandboxPath) = SandboxProfile(secrets = paths.toList())

    @Test
    fun `the agent and reviewer profiles Profiles builds deny the holdout folder, so the settings leave it out`() {
        val loopHome = home.resolve(".loop").createDirectories()
        val holdout = Holdouts.dir(loopHome).createDirectories()

        realProfiles(loopHome).forEach { profile ->
            assertTrue(ClaudeSettingsFile.deniedByProfile(holdout, profile), "${profile.secrets}")
            assertEquals(emptyList(), ClaudeSettingsFile.settingsHiddenDirs(holdout, profile))
        }
    }

    @Test
    fun `a holdout folder not created yet is denied by the real profiles`() {
        val loopHome = home.resolve(".loop").createDirectories()
        val holdout = Holdouts.dir(loopHome)
        assertFalse(Files.exists(holdout))

        realProfiles(loopHome).forEach { profile ->
            assertTrue(ClaudeSettingsFile.deniedByProfile(holdout, profile), "${profile.secrets}")
        }
    }

    @Test
    fun `a symlinked LOOP_HOME is denied by the real profiles by its real path`() {
        val target = root.resolve("elsewhere/dot-loop").createDirectories()
        val loopHome = Files.createSymbolicLink(home.resolve(".loop"), target)
        val holdout = Holdouts.dir(loopHome).createDirectories()

        realProfiles(loopHome).forEach { profile ->
            assertTrue(ClaudeSettingsFile.deniedByProfile(holdout, profile), "${profile.secrets}")
        }
    }

    @Test
    fun `a trailing slash on the holdout folder or on the secret still matches`() {
        val loopHome = home.resolve(".loop").createDirectories()
        val holdout = Holdouts.dir(loopHome).createDirectories()

        realProfiles(loopHome).forEach { profile ->
            assertTrue(ClaudeSettingsFile.deniedByProfile(Path.of("$holdout/"), profile), "${profile.secrets}")
        }
        assertTrue(ClaudeSettingsFile.deniedByProfile(holdout, secrets(SandboxPath("$holdout/", Match.Subpath))))
    }

    @Test
    fun `a Subpath secret on an ancestor of the holdout folder denies it`() {
        val loopHome = home.resolve(".loop").createDirectories()
        val holdout = Holdouts.dir(loopHome).createDirectories()

        assertTrue(ClaudeSettingsFile.deniedByProfile(holdout, secrets(SandboxPath(loopHome.toString(), Match.Subpath))))
        assertTrue(ClaudeSettingsFile.deniedByProfile(holdout, secrets(SandboxPath(home.toString(), Match.Subpath))))
    }

    @Test
    fun `a Literal or Prefix secret, or a Subpath on a sibling, keeps the rule`() {
        val loopHome = home.resolve(".loop").createDirectories()
        val holdout = Holdouts.dir(loopHome).createDirectories()

        // A Literal denies the folder entry only, not what is under it; a Prefix is not trusted, it fails closed.
        assertFalse(ClaudeSettingsFile.deniedByProfile(holdout, secrets(SandboxPath(holdout.toString(), Match.Literal))))
        assertFalse(ClaudeSettingsFile.deniedByProfile(holdout, secrets(SandboxPath(holdout.toString(), Match.Prefix))))
        assertFalse(ClaudeSettingsFile.deniedByProfile(holdout, secrets(SandboxPath("$loopHome/hold", Match.Subpath))))
        assertEquals(ClaudeSettingsFile.pathsOf(holdout), ClaudeSettingsFile.settingsHiddenDirs(holdout, secrets()))
    }

    @Test
    fun `a holdout folder that is a dangling symlink keeps the rule, unlike Profiles which walks up`() {
        val loopHome = home.resolve(".loop").createDirectories()
        val holdout = Files.createSymbolicLink(Holdouts.dir(loopHome), root.resolve("gone"))

        realProfiles(loopHome).forEach { profile ->
            assertFalse(ClaudeSettingsFile.deniedByProfile(holdout, profile), "${profile.secrets}")
        }
    }
}
