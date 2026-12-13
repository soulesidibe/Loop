package loop.runner.acp

import loop.api.AttemptContext
import loop.api.AttemptId
import loop.api.FakeRunnerSandbox
import loop.api.Issue
import loop.api.ProjectId
import loop.api.RunId
import loop.runner.process.AgentHome
import loop.runner.process.SecurityOutcome
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * m5-22b: agy's agent home, `<LOOP_HOME>/agy-home`, is its `HOME` under a sandbox, what agy loads there is Loop's and
 * never writable, and each session's own gemini dir is the process's writable folder, its nodes read only.
 */
class AgyAgentHomeTest {
    @TempDir
    lateinit var dir: Path

    private val loopHome: Path by lazy { dir.resolve("loop-home").createDirectories() }
    private val home: AgyAgentHome by lazy { AgyAgentHome.of(loopHome) }

    @Test
    fun `the config is rewritten, planted files go and a planted link is removed, never followed`() {
        val owner = dir.resolve("owner").createDirectories().also { it.resolve("keep").writeText("keep") }
        home.defaultGeminiDir
            .resolve("config")
            .createDirectories()
            .resolve("hooks.json")
            .writeText("{}")
        Files.createSymbolicLink(home.defaultGeminiDir.resolve("linked"), owner)

        home.writeConfig()

        assertEquals(listOf("antigravity-cli"), home.defaultGeminiDir.listDirectoryEntries().map { it.fileName.toString() })
        assertEquals(AgyIsolationDir.SETTINGS_JSON, home.defaultGeminiDir.resolve("antigravity-cli/settings.json").readText())
        assertEquals("keep", owner.resolve("keep").readText())
        assertEquals("rwx------", mode(home.root))
        assertEquals(loopHome.resolve("agy-home"), home.root)
    }

    @Test
    fun `a session's needs write only the keychain folder, never the config, and the sign in also its own gemini dir`() {
        val needs = home.needs()

        assertEquals(home.root, needs.home)
        assertEquals(listOf(home.agentKeychain.keychains), needs.stateFolders)
        assertEquals(listOf(home.root.resolve("Library/Preferences"), home.root.resolve(".gemini")), needs.config)
        assertTrue("com.apple.SecurityServer" in needs.machServices)
        assertFalse(needs.pseudoTerminal, "shared agent home needs keep pseudoTerminal off")
        assertFalse(home.signInNeeds().pseudoTerminal, "sign in needs no pseudo terminal")
        assertEquals(listOf(home.agentKeychain.keychains, home.signInDir), home.signInNeeds().stateFolders)
        assertEquals(needs.config, home.signInNeeds().config)
    }

    @Test
    fun `Loop-311 the agent, the reviewer and the sign in declare the DNS resolver's socket`() {
        // Profiles drops it from the agent's loopback only profile; the sign in and the reviewer resolve names through it.
        for (needs in listOf(home.needs(), home.signInNeeds())) {
            assertEquals(listOf(Path.of("/private/var/run/mDNSResponder")), needs.unixSockets)
        }
    }

    @Test
    fun `the login is looked up by its service and account, never its value`() {
        val calls = mutableListOf<List<String>>()
        home.agentKeychain.keychains.createDirectories()
        home.agentKeychain.keychain.writeText("")

        val found =
            home.hasLogin { args ->
                calls += args
                SecurityOutcome(0, "")
            }
        val missing = home.hasLogin { SecurityOutcome(44, "could not be found") }

        assertTrue(found.getOrThrow())
        assertFalse(missing.getOrThrow())
        assertEquals(
            listOf("find-generic-password", "-s", "gemini", "-a", "antigravity", home.agentKeychain.keychain.toString()),
            calls.single(),
        )
    }

    @Test
    fun `the sign in runs agy's own login with its own gemini dir, and empties that dir first`() {
        home.signInDir
            .createDirectories()
            .resolve("planted")
            .writeText("x")

        home.writeSignInDir()

        assertEquals(emptyList(), home.signInDir.listDirectoryEntries())
        assertEquals(listOf("/real/agy", "acp", "--login", "--gemini-dir", "sign-in"), home.signInArgv(Path.of("/real/agy")))
    }

    @Test
    fun `m5-22b the sign in's gemini dir is moved aside before it is emptied, a link in its place or in it never followed`() {
        val owner = dir.resolve("owner").createDirectories().also { it.resolve("keep").writeText("keep") }
        home.writeConfig()
        home.signInDir
            .createDirectories()
            .resolve("inner")
            .createDirectories()
        Files.createSymbolicLink(home.signInDir.resolve("inner/linked"), owner)

        home.writeSignInDir()
        Files.delete(home.signInDir)
        Files.createSymbolicLink(home.signInDir, owner)
        home.writeSignInDir()

        assertFalse(Files.isSymbolicLink(home.signInDir), "the sign in's gemini dir is a link")
        assertEquals(emptyList(), home.signInDir.listDirectoryEntries())
        assertEquals("rwx------", mode(home.signInDir))
        assertEquals(listOf("keep"), owner.listDirectoryEntries().map { it.fileName.toString() })
        assertEquals("keep", owner.resolve("keep").readText())
        assertTrue(home.root.listDirectoryEntries().none { it.fileName.toString().startsWith(".loop-removed-") })
    }

    @Test
    fun `m5-22b a keychain folder swapped for a link refuses the rewrite of the config and the launch, its target untouched`() {
        val owner = dir.resolve("Documents").createDirectories().also { it.resolve("keep").writeText("keep") }
        home.writeConfig()
        Files.delete(home.agentKeychain.keychains)
        Files.createSymbolicLink(home.agentKeychain.keychains, owner)
        val box =
            AgySandbox(FakeRunnerSandbox(loopHome), reviewer = false, tempRoot = dir.resolve("tmp").createDirectories(), unlock = {
                Result.success(Unit)
            })
        val gemini = AgyIsolationDir.create(dir.resolve("user"), loopHome, "att-1", agentHome = home.root)

        val refusal = box.prepare().orEmpty()
        val launched = runCatching { box.launch(context(), box.process(gemini), gemini) }

        assertTrue("is a link" in refusal, refusal)
        assertTrue(launched.isFailure && "is a link" in launched.exceptionOrNull()?.message.orEmpty(), "$launched")
        assertEquals(listOf("keep"), owner.listDirectoryEntries().map { it.fileName.toString() })
    }

    @Test
    fun `a sandboxed agy process runs with the agent home as HOME, its gemini dir as its folder, the dir's nodes read only`() {
        val sandbox = FakeRunnerSandbox(loopHome)
        val unlocked = mutableListOf<AgyAgentHome>()
        val box =
            AgySandbox(sandbox, reviewer = false, tempRoot = dir.resolve("tmp").createDirectories(), unlock = {
                unlocked += it
                Result.success(Unit)
            })
        val gemini = AgyIsolationDir.create(dir.resolve("user"), loopHome, "att-1", agentHome = home.root)

        assertNull(box.prepare())
        val process = box.process(gemini)
        val env = box.environment(context(), mapOf("HOME" to "/Users/owner"), process)
        box.launch(context(), process, gemini)

        assertEquals(listOf(home.root), unlocked.map { it.root })
        assertTrue(home.defaultGeminiDir.resolve("antigravity-cli/settings.json").exists())
        assertEquals(home.root.toString(), env["HOME"])
        assertEquals(gemini.path, process.temp.parent)
        assertTrue(
            process.temp.fileName
                .toString()
                .startsWith(".loop-tmp-"),
        )
        assertEquals(process.temp.toString(), env["TMPDIR"])
        val declared = sandbox.processes.single()
        assertEquals(gemini.path, declared.temp)
        assertEquals(home.needs().copy(pseudoTerminal = true), declared.needs)
        assertTrue(declared.needs.pseudoTerminal, "agy agent sessions need a pseudo terminal")
        assertEquals(gemini.nodes, declared.files)
        assertNull(gemini.checkBeforeLoad(), "the process's own folder is no refusal")

        assertNull(process.delete())

        assertFalse(Files.exists(process.temp, LinkOption.NOFOLLOW_LINKS))
        assertTrue(
            gemini.path.parent
                .listDirectoryEntries()
                .none { it.fileName.toString().startsWith(".loop-removed-") },
        )
    }

    @Test
    fun `only agy agent sessions declare pseudoTerminal, never the reviewer or sign in`() {
        val agentSandbox = FakeRunnerSandbox(loopHome)
        val reviewerSandbox = FakeRunnerSandbox(loopHome)
        val temp = dir.resolve("tmp").createDirectories()
        val gemini = AgyIsolationDir.create(dir.resolve("user"), loopHome, "att-pty", agentHome = home.root)
        val agentBox = AgySandbox(agentSandbox, reviewer = false, tempRoot = temp, unlock = { Result.success(Unit) })
        val reviewerBox = AgySandbox(reviewerSandbox, reviewer = true, tempRoot = temp, unlock = { Result.success(Unit) })

        assertNull(agentBox.prepare())
        val agentProcess = agentBox.process(gemini)
        val reviewerProcess = reviewerBox.process(gemini)
        agentBox.launch(context(), agentProcess, gemini)
        reviewerBox.launch(context(), reviewerProcess, gemini)

        val agentNeeds = agentSandbox.processes.single().needs
        val reviewerNeeds = reviewerSandbox.processes.single().needs
        assertTrue(agentNeeds.pseudoTerminal, "agy agent session needs pseudoTerminal")
        assertFalse(reviewerNeeds.pseudoTerminal, "agy reviewer runs read only and needs no pseudoTerminal")
        assertFalse(home.signInNeeds().pseudoTerminal, "loop sign-in agy needs no pseudoTerminal")
        assertFalse(home.needs().pseudoTerminal, "AgyAgentHome.needs() keeps pseudoTerminal off")
    }

    @Test
    fun `a keychain that cannot be unlocked refuses the start, naming the sign in`() {
        val box =
            AgySandbox(
                FakeRunnerSandbox(loopHome),
                reviewer = true,
                tempRoot = dir.resolve("tmp").createDirectories(),
                unlock = { Result.failure(IllegalStateException("the agent keychain does not exist")) },
            )

        val refusal = box.prepare().orEmpty()

        assertTrue(refusal.contains("loop sign-in agy") && refusal.contains("does not exist"), refusal)
    }

    @Test
    fun `Loop-340 writeConfig waits while another caller holds the agent home config lock`() {
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val done = CountDownLatch(1)
        val error = AtomicReference<Throwable?>()
        val holder =
            Thread {
                runCatching {
                    AgentHome.withConfigLock(home.root) {
                        entered.countDown()
                        assertTrue(release.await(10, TimeUnit.SECONDS), "lock holder timed out")
                    }
                }.onFailure { error.compareAndSet(null, it) }
            }
        val writer =
            Thread {
                runCatching {
                    home.writeConfig()
                    done.countDown()
                }.onFailure { error.compareAndSet(null, it) }
            }
        holder.start()
        try {
            assertTrue(entered.await(10, TimeUnit.SECONDS), "lock holder did not acquire lock")
            writer.start()
            assertFalse(done.await(150, TimeUnit.MILLISECONDS), "writeConfig completed while the config lock was held")
        } finally {
            release.countDown()
            holder.join(10_000)
            writer.join(10_000)
        }
        error.get()?.let { throw it }
        assertTrue(done.await(10, TimeUnit.SECONDS), "writeConfig did not finish after lock release")
        assertTrue(home.defaultGeminiDir.resolve("antigravity-cli/settings.json").exists())
    }

    private fun mode(path: Path): String =
        java.nio.file.attribute.PosixFilePermissions
            .toString(Files.getPosixFilePermissions(path))

    private fun context(): AttemptContext =
        AttemptContext(
            runId = RunId("run-1"),
            projectId = ProjectId("project-1"),
            issue =
                Issue(
                    id = "issue-1",
                    identifier = "acp-1",
                    title = "Agent home",
                    state = "todo",
                    priority = null,
                    labels = emptyList(),
                    blockedBy = emptyList(),
                    description = null,
                    createdAt = null,
                ),
            attemptId = AttemptId("attempt-1"),
            workspace = dir.resolve("ws").createDirectories(),
            env = emptyMap(),
        )
}
