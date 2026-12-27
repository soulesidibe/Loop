package loop.core.audit

import kotlinx.coroutines.runBlocking
import loop.api.FakeSandbox
import loop.api.IncompleteDenialsException
import loop.api.Sandbox
import loop.api.SandboxCommand
import loop.api.SandboxDenial
import loop.api.SandboxProfile
import loop.api.SandboxedCommand
import loop.core.sandbox.CheckSandbox
import loop.core.sandbox.DenyList
import loop.core.sandbox.GitDenials
import loop.core.sandbox.GitPlace
import loop.core.sandbox.GitProfileSandbox
import loop.core.sandbox.HostPaths
import loop.core.sandbox.SandboxConfig
import loop.core.workspace.HookName
import loop.core.workspace.HookSandbox
import loop.core.workspace.ShellHookRunner
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * Every process keeps at most 1,000 of its denials. A denial of a deny list path is among them however late it came, for
 * a check, a hook and Loop's own git; the runner's process is tested in the cli.
 */
class ForbiddenFirstSandboxTest {
    private val root: Path = createTempDirectory("forbidden-first").toRealPath()
    private val home: Path = root.resolve("home").createDirectories()
    private val loopHome: Path = home.resolve(".loop").createDirectories()
    private val workspaceRoot: Path = root.resolve("workspaces").createDirectories()
    private val workspace: Path = workspaceRoot.resolve("t-1").createDirectories()
    private val host =
        HostPaths(
            home = home,
            userTemp = root.resolve("T").createDirectories(),
            userCache = root.resolve("C").createDirectories(),
            keychainFile = home.resolve("Library/Keychains/loop.keychain-db"),
            agentPath = "/usr/bin:/bin",
        )
    private val config = SandboxConfig(kind = "fake", denyRead = listOf(home.resolve("private")))

    private val key = SandboxDenial("file-read-data", home.resolve(".ssh/id_ed25519").toString())
    private val named = SandboxDenial("file-read-data", home.resolve("private/notes").toString())
    private val gh = SandboxDenial("process-exec", "/opt/homebrew/bin/gh")

    private fun noise(count: Int) = (1..count).map { SandboxDenial("file-read-data", "/opt/noise/$it") }

    /** A sandbox that wraps nothing and hands back [read]. */
    private fun handing(read: () -> List<SandboxDenial>): Sandbox =
        object : Sandbox {
            override val kind = "fake"

            override fun wrap(
                command: SandboxCommand,
                profile: SandboxProfile,
            ): SandboxedCommand =
                object : SandboxedCommand {
                    override val argv = command.argv
                    override val environment = command.environment

                    override fun denials(): List<SandboxDenial> = read()
                }
        }

    private fun Sandbox.read(): List<SandboxDenial> =
        wrap(SandboxCommand(listOf("true"), workspace, emptyMap()), SandboxProfile()).denials()

    private fun forbiddenFirst(read: () -> List<SandboxDenial>) =
        ForbiddenFirstSandbox.of(handing(read), config, DenyList(), loopHome) { host }

    @Test
    fun `past the cap each different forbidden denial comes first, once, and none is lost`() {
        val denials = noise(1200) + key + key + named + gh + key

        val read = forbiddenFirst { denials }.read()

        assertEquals(listOf(key, named, gh), read.take(3))
        assertEquals(noise(1200) + key + key, read.drop(3), "the others keep their order, a repeat among them")
    }

    @Test
    fun `up to the cap the denials come back as the sandbox gave them`() {
        val denials = noise(999) + key

        assertSame(denials, forbiddenFirst { denials }.read())
    }

    @Test
    fun `an incomplete read puts the forbidden denials first too, and keeps its reason`() {
        val failure =
            assertFailsWith<IncompleteDenialsException> {
                forbiddenFirst { throw IncompleteDenialsException("the end marker is missing", noise(1200) + key) }.read()
            }

        assertEquals("the end marker is missing", failure.message)
        assertEquals(key, failure.denials.first())
        assertEquals(1201, failure.denials.size)
    }

    @Test
    fun `deny paths that cannot be read leave the denials in their order`() {
        val denials = noise(1200) + key
        val sandbox = ForbiddenFirstSandbox(handing { denials }) { error("no host paths") }

        assertSame(denials, sandbox.read())
    }

    @Test
    fun `a check keeps a forbidden denial that came after a thousand others`() {
        val sandbox = CheckSandbox(FakeSandbox(denials = noise(1200) + key), config, DenyList(), loopHome, workspaceRoot, host)
        val wrapped = sandbox.sandbox.wrap(SandboxCommand(listOf("true"), workspace, emptyMap()), SandboxProfile())

        val read = runBlocking { sandbox.denials(wrapped) }

        assertTrue(key in read.denials)
        assertEquals(1000, read.denials.size)
        assertEquals(201, read.gap?.dropped)
    }

    @Test
    fun `a hook keeps a forbidden denial that came after a thousand others`() {
        val sandbox =
            HookSandbox(
                sandbox = FakeSandbox(denials = noise(1200) + key),
                config = config,
                deny = DenyList(),
                project = root.resolve("project").createDirectories(),
                workspaceRoot = workspaceRoot,
                loopHome = loopHome,
                host = { Result.success(host) },
            )

        val result =
            runBlocking {
                ShellHookRunner(sandbox = sandbox)
                    .run(HookName.BEFORE_RUN, "true", workspace, mapOf("PATH" to "/usr/bin:/bin"), 10_000)
            }

        assertTrue(key in result.denials, result.output)
        assertEquals(201, result.denialsIncomplete?.dropped)
    }

    @Test
    fun `Loop's own git keeps a forbidden denial that came after a thousand others`() {
        val recorded = mutableListOf<GitDenials>()
        val sandbox =
            GitProfileSandbox(
                sandbox = FakeSandbox(denials = noise(1200) + key),
                config = config,
                deny = DenyList(),
                loopHome = loopHome,
                places = { listOf(GitPlace(workspaceRoot)) },
                host = { Result.success(host) },
                record = { recorded += it },
            )

        sandbox.wrap(SandboxCommand(listOf("git", "status"), workspace, emptyMap()), workspace).ended(readDenials = true)

        assertTrue(key in recorded.single().denials)
        assertEquals(201, recorded.single().gap?.dropped)
    }
}
