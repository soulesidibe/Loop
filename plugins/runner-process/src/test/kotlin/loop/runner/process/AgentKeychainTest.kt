package loop.runner.process

import loop.api.Sandbox
import loop.api.SandboxCommand
import loop.api.SandboxDenial
import loop.api.SandboxNeeds
import loop.api.SandboxProfile
import loop.api.SandboxedCommand
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * m5-22b, the review of PR #250: an agent writes what the agent home's keychain folder holds, so Loop never acts on that
 * folder through a link, before or after a profile that writes it is built.
 */
class AgentKeychainTest {
    private val base: Path = Files.createTempDirectory("agent-keychain").toRealPath()
    private val root: Path = base.resolve("agent-home")
    private val documents: Path = base.resolve("Documents").createDirectories().also { it.resolve("keep").writeText("keep") }
    private val keychain = AgentKeychain(root)

    @AfterTest
    fun tearDown() {
        SafeTree.deleteTree(base, "cleanup")
    }

    @Test
    fun `Loop-300 an item's modification date is read from its mdat attribute, in UTC, null for no item`() {
        keychain.ownKeychains()
        keychain.keychain.writeText("stand in")
        val attributes =
            "keychain: \"${keychain.keychain}\"\nattributes:\n" +
                "    \"mdat\"<timedate>=0x32303236313230373136333030355A00  \"20261207163005Z\\000\"\n"
        val found = SecurityCommand { SecurityOutcome(0, attributes) }
        val missing = SecurityCommand { SecurityOutcome(44, "security: The specified item could not be found in the keychain.") }
        val dateless = SecurityCommand { SecurityOutcome(0, "attributes:\n") }

        assertEquals(java.time.Instant.parse("2026-12-07T16:30:05Z"), keychain.itemSavedAt(found, "svc").getOrThrow())
        assertEquals(null, keychain.itemSavedAt(missing, "svc").getOrThrow())
        assertTrue(keychain.itemSavedAt(dateless, "svc").isFailure, "an item with no date passes")
        assertEquals(null, AgentKeychain.savedAt("\"mdat\"<timedate>=0x00  \"2026127Z\""))
        // Only an mdat line counts: the text of an account an agent chose for an item it put there is no date.
        val planted =
            "attributes:\n" +
                "    \"acct\"<blob>=\"me \"mdat\"<timedate>=0x00  \"20991231235959Z\\000\"\"\n" +
                "    \"mdat\"<timedate>=0x32303236313230373136333030355A00  \"20261207163005Z\\000\"\n"
        assertEquals(java.time.Instant.parse("2026-12-07T16:30:05Z"), AgentKeychain.savedAt(planted))
        assertEquals(null, AgentKeychain.savedAt("    \"acct\"<blob>=\"me \"mdat\"<timedate>=0x00  \"20991231235959Z\\000\"\"\n"))
    }

    @Test
    fun `the keychain folder is made when missing, mode 0700, and passes the check`() {
        keychain.ownKeychains()

        keychain.checkKeychains()
        assertEquals(
            "rwx------",
            java.nio.file.attribute.PosixFilePermissions
                .toString(Files.getPosixFilePermissions(keychain.keychains)),
        )
    }

    @Test
    fun `a keychain folder swapped for a link fails its making and the check after a build, its target untouched`() {
        root.resolve("Library").createDirectories()
        Files.createSymbolicLink(keychain.keychains, documents)

        val made = assertFailsWith<IllegalStateException> { keychain.ownKeychains() }
        val checked = assertFailsWith<IllegalStateException> { home().checkStateFolders(home().keychainNeeds()) }

        assertTrue("is a link" in made.message.orEmpty(), made.message)
        assertTrue("is a link" in checked.message.orEmpty(), checked.message)
        assertEquals(listOf("keep"), documents.listDirectoryEntries().map { it.fileName.toString() })
    }

    @Test
    fun `a keychain folder under a linked Library is refused, since its real path is not the agent home's`() {
        root.createDirectories()
        val elsewhere = base.resolve("elsewhere").createDirectories()
        elsewhere.resolve("Keychains").createDirectories()
        Files.createSymbolicLink(root.resolve("Library"), elsewhere)

        val checked = assertFailsWith<IllegalStateException> { keychain.checkKeychains() }

        assertTrue("which Loop never follows" in checked.message.orEmpty(), checked.message)
    }

    @Test
    fun `the check after a build looks at the folders of the agent home it writes, never the agent home itself`() {
        root.createDirectories()
        val setup = SandboxNeeds(home = root, stateFolders = listOf(root))

        home().checkStateFolders(setup)
    }

    @Test
    fun `AgentHomeSecurity wraps security calls with recordDenials false and releases without reading denials`() {
        root.createDirectories()
        val recordedFlag = AtomicBoolean(true)
        val denialsCalled = AtomicInteger()
        val released = AtomicInteger()
        val sandbox =
            object : Sandbox {
                override val kind: String = "seatbelt"

                override fun wrap(
                    command: SandboxCommand,
                    profile: SandboxProfile,
                ): SandboxedCommand = error("expected 3-arg wrap with recordDenials = false")

                override fun wrap(
                    command: SandboxCommand,
                    profile: SandboxProfile,
                    recordDenials: Boolean,
                ): SandboxedCommand {
                    recordedFlag.set(recordDenials)
                    return object : SandboxedCommand {
                        override val argv: List<String> = listOf("/bin/sh", "-c", "echo ok")
                        override val environment: Map<String, String> = command.environment

                        override fun denials(): List<SandboxDenial> {
                            denialsCalled.incrementAndGet()
                            return emptyList()
                        }

                        override fun release() {
                            released.incrementAndGet()
                        }
                    }
                }
            }

        val outcome = AgentHomeSecurity(root, emptyMap(), sandbox, SandboxProfile()).run(listOf("unlock-keychain"))

        assertEquals(0, outcome.exitCode)
        assertEquals("ok", outcome.output.trim())
        assertFalse(recordedFlag.get(), "AgentHomeSecurity should disable denial recording")
        assertEquals(0, denialsCalled.get(), "AgentHomeSecurity should never read denials")
        assertEquals(1, released.get(), "AgentHomeSecurity should release wrapped command")
    }

    @Test
    fun `Loop-340 withConfigLock serializes callers on the same agent home and keeps the lock file beside it`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val secondEntered = CountDownLatch(1)
        val error = AtomicReference<Throwable?>()
        val first =
            Thread {
                runCatching {
                    AgentHome.withConfigLock(root) {
                        entered.countDown()
                        assertTrue(release.await(10, TimeUnit.SECONDS), "first holder timed out waiting for release")
                    }
                }.onFailure { error.compareAndSet(null, it) }
            }
        val second =
            Thread {
                runCatching {
                    AgentHome.withConfigLock(root.resolve("../agent-home")) {
                        secondEntered.countDown()
                    }
                }.onFailure { error.compareAndSet(null, it) }
            }
        first.start()
        try {
            assertTrue(entered.await(10, TimeUnit.SECONDS), "first holder did not enter lock")
            second.start()
            assertFalse(secondEntered.await(150, TimeUnit.MILLISECONDS), "second caller entered while first held the lock")
        } finally {
            release.countDown()
            first.join(10_000)
            second.join(10_000)
        }
        error.get()?.let { throw it }
        assertTrue(secondEntered.await(10, TimeUnit.SECONDS), "second caller did not enter after release")
        val lockFile = base.resolve(".agent-home.lock")
        assertTrue(lockFile.exists(), "lock file should be created in LOOP_HOME beside the agent home")
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(lockFile, LinkOption.NOFOLLOW_LINKS)))
        assertFalse(root.exists(), "withConfigLock should not create files inside the agent home")
    }

    @Test
    fun `Loop-340 withConfigLock refuses a symlink at the lock path and never follows it`() {
        val lockFile = base.resolve(".agent-home.lock")
        Files.createSymbolicLink(lockFile, documents.resolve("keep"))

        assertFailsWith<IOException> { AgentHome.withConfigLock(root) { Unit } }
        assertEquals("keep", documents.resolve("keep").readText())
    }

    private fun home(): AgentHome =
        object : AgentHome {
            override val root: Path = this@AgentKeychainTest.root
            override val agentKeychain: AgentKeychain = keychain
            override val config: List<Path> = emptyList()
            override val runtime: String = "test"
            override val signInCommand: String = "loop sign-in test"
            override val loginItem: String = "test"

            override fun writeConfig() = Unit

            override fun signInNeeds(): SandboxNeeds = keychainNeeds()

            override fun hasLogin(security: SecurityCommand): Result<Boolean> = Result.success(false)

            override fun loginSavedAt(security: SecurityCommand): Result<java.time.Instant?> = Result.success(null)
        }
}
