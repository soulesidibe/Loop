package loop.core.audit

import loop.core.sandbox.DenyList
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * m5-27: a deny list path is matched as its volume compares names. macOS volumes are case blind by default, so a denial
 * the log names `~/.SSH/id_ed25519` is the secret folder `~/.ssh`; a case sensitive volume keeps them apart.
 */
class DenyPathsTest {
    private val root: Path = createTempDirectory("loop-deny-paths").toRealPath()
    private val home: Path = root.resolve("home").createDirectories()
    private val loopHome: Path = root.resolve("loop-home").createDirectories()

    private fun denyPaths(caseBlind: (Path) -> Boolean) =
        DenyPaths.of(
            loopHome = loopHome,
            home = home,
            keychainFile = home.resolve("Library/Keychains/loop.keychain-db"),
            deny = DenyList(),
            caseBlind = caseBlind,
        )

    @Test
    fun `on a case blind volume a deny list path is matched whatever its case`() {
        val paths = denyPaths { true }

        assertTrue(paths.matches(home.resolve(".SSH/id_ed25519").toString()))
        assertTrue(paths.matches(home.resolve(".ssh/id_ed25519").toString()))
        assertTrue(paths.matches(home.resolve("Library/Keychains/loop.keychain-db").toString()), "Loop's keychain file")
        assertTrue(paths.matches(home.resolve("Library/KEYCHAINS/LOOP.keychain-db").toString()))
        assertFalse(paths.matches(home.resolve(".sshx/id_ed25519").toString()))
    }

    @Test
    fun `on a case sensitive volume only the exact case is a deny list path`() {
        val paths = denyPaths { false }

        assertFalse(paths.matches(home.resolve(".SSH/id_ed25519").toString()))
        assertTrue(paths.matches(home.resolve(".ssh/id_ed25519").toString()))
    }

    @Test
    fun `the probe tells how the volume of a path compares names, from its nearest folder that exists`() {
        val probed = root.resolve("Probe").createDirectories()
        val flipped = root.resolve("pROBE")
        val volumeIsCaseBlind = Files.exists(flipped) && Files.isSameFile(probed, flipped)

        assertEquals(volumeIsCaseBlind, DenyPaths.caseBlind(probed))
        assertEquals(volumeIsCaseBlind, DenyPaths.caseBlind(probed.resolve("not/there/yet")))
    }
}
