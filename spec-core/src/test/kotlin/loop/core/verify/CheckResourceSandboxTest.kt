package loop.core.verify

import kotlinx.coroutines.runBlocking
import loop.api.AttemptId
import loop.api.FakeSandbox
import loop.api.ResourceDeclaration
import loop.api.ResourceException
import loop.api.ResourceHolder
import loop.api.ResourceProvider
import loop.api.ResourceSandboxNeeds
import loop.api.SandboxPath
import loop.api.SandboxPath.Match
import loop.api.SandboxProfile
import loop.core.sandbox.CheckResources
import loop.core.sandbox.CheckSandbox
import loop.core.sandbox.DenyList
import loop.core.sandbox.HostPaths
import loop.core.sandbox.Profiles
import loop.core.sandbox.SandboxConfig
import loop.core.workflow.CheckConfig
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempDirectory
import kotlin.io.path.exists
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * m5-26: a `command` check that holds a resource gets what the resource's provider declares for it in its profile, and
 * only that check: the mach services, and the granted folders writable, made by Loop before the check and pinned. The fake
 * sandbox records each profile and runs the command unwrapped, so this runs without macOS. The root's name never starts
 * with `loop`, which every profile denies in the temporary folders.
 */
class CheckResourceSandboxTest {
    private val root: Path = createTempDirectory("check-resource").toRealPath()
    private val home: Path = root.resolve("home").createDirectories()
    private val loopHome: Path = home.resolve(".loop").createDirectories()
    private val workspaceRoot: Path = root.resolve("workspaces").createDirectories()
    private val workspace: Path = workspaceRoot.resolve("v-1").createDirectories()
    private val hostPaths =
        HostPaths(
            home = home,
            userTemp = root.resolve("T").createDirectories(),
            userCache = root.resolve("C").createDirectories(),
            keychainFile = home.resolve("Library/Keychains/loop.keychain-db"),
            agentPath = "/usr/bin:/bin",
        )

    /** A provider of `sim` that grants each entry the folder its `provider.folder` names, and looks up `com.example.sim`. */
    private class SimProvider : ResourceProvider {
        val asked = mutableListOf<Pair<String, Path>>()

        override val kinds = setOf(KIND)

        override fun prepare(
            resource: ResourceDeclaration,
            attemptId: AttemptId,
        ): Map<String, String> = emptyMap()

        override fun release(resource: ResourceDeclaration) = Unit

        override fun readOnlyCheck(resource: ResourceDeclaration): List<String> = emptyList()

        override fun recover(liveHolders: List<ResourceHolder>) = Unit

        override fun sandboxNeeds(
            resource: ResourceDeclaration,
            home: Path,
            workspace: Path,
        ): ResourceSandboxNeeds {
            asked += resource.id to workspace
            val folder = resource.provider["folder"] ?: throw ResourceException("${resource.id} names no folder")
            return ResourceSandboxNeeds(listOf(SERVICE), listOf(home.resolve(folder)))
        }
    }

    private val provider = SimProvider()

    private fun runner(
        sandbox: FakeSandbox,
        declarations: List<ResourceDeclaration>,
    ): CoreCheckRunner {
        val resources = CheckResources(declarations) { kind -> provider.takeIf { kind in it.kinds } }
        val checks =
            CheckSandbox(
                sandbox = sandbox,
                config = SandboxConfig(kind = sandbox.kind),
                deny = DenyList(),
                loopHome = loopHome,
                workspaceRoot = workspaceRoot,
                host = hostPaths,
                tempRoot = hostPaths.userTemp,
                resources = resources,
            )
        return CoreCheckRunner(sandbox = Result.success(checks))
    }

    private fun sim(
        id: String,
        folder: String?,
    ) = ResourceDeclaration(kind = KIND, id = id, provider = listOfNotNull(folder?.let { "folder" to it }).toMap())

    private fun run(
        runner: CoreCheckRunner,
        resource: String?,
        process: CheckProcess = CheckProcess.CHECK,
    ): CheckResult = runBlocking { runner.run(CheckConfig.Command("true", resource = resource), workspace, emptyMap(), process) }

    private fun SandboxProfile.writes(path: Path) = writable.any { it.match == Match.Subpath && path.startsWith(it.path) }

    @Test
    fun `a check holding a resource gets its provider's mach services and folders, made and pinned, a check holding none gets neither`() {
        val sandbox = FakeSandbox()
        val runner = runner(sandbox, listOf(sim("iphone", "DerivedData/v-1"), sim("ipad", "Caches/sim")))
        val derivedData = home.resolve("DerivedData/v-1")
        val cache = home.resolve("Caches/sim")

        val held = run(runner, KIND)
        val holdout = run(runner, KIND, CheckProcess.HOLDOUT)
        val plain = run(runner, null)

        listOf(held, holdout, plain).forEach { assertTrue(it.passed, it.toString()) }
        val (heldProfile, holdoutProfile, plainProfile) = sandbox.wrapped.map { it.profile }
        for (profile in listOf(heldProfile, holdoutProfile)) {
            assertEquals(Profiles.CHECK_MACH_SERVICES + SERVICE, profile.machServices)
            assertTrue(profile.writes(derivedData.resolve("Build")) && profile.writes(cache.resolve("x")), "$profile")
            assertContains(profile.pinned, SandboxPath(derivedData.toString(), Match.Literal))
            assertContains(profile.pinned, SandboxPath(cache.toString(), Match.Literal))
        }
        assertTrue(Files.isDirectory(derivedData, LinkOption.NOFOLLOW_LINKS), "Loop did not make the granted folder")
        assertTrue(Files.isDirectory(cache, LinkOption.NOFOLLOW_LINKS), "Loop did not make the granted folder")
        assertEquals(Profiles.CHECK_MACH_SERVICES, plainProfile.machServices)
        assertFalse(plainProfile.writes(derivedData.resolve("Build")), "a check holding no resource writes the granted folder")
        assertEquals(listOf(SandboxPath(workspace.toString(), Match.Literal), tempPin(plainProfile)), plainProfile.pinned)
        assertEquals(listOf("iphone", "ipad", "iphone", "ipad").map { it to workspace }, provider.asked)
    }

    @Test
    fun `a kind no provider serves, a plain lock, needs nothing`() {
        val sandbox = FakeSandbox()
        val lock = ResourceDeclaration(kind = "printer", id = "p1")

        val result = run(runner(sandbox, listOf(lock)), "printer")

        assertTrue(result.passed, result.toString())
        assertEquals(
            Profiles.CHECK_MACH_SERVICES,
            sandbox.wrapped
                .single()
                .profile.machServices,
        )
    }

    @Test
    fun `a check whose provider cannot say what it needs could not run, and never runs outside the sandbox`() {
        val sandbox = FakeSandbox()
        val marker = workspace.resolve("ran.txt")
        val runner = runner(sandbox, listOf(sim("iphone", null)))

        val result = runBlocking { runner.run(CheckConfig.Command("touch '$marker'", resource = KIND), workspace, emptyMap()) }

        assertTrue(result.couldNotRun.orEmpty().contains("iphone names no folder"), result.toString())
        assertFalse(marker.exists(), "the check ran")
        assertEquals(emptyList(), sandbox.wrapped)
    }

    @Test
    fun `a granted folder in the workspace is never made by Loop, so a link the agent left there leads Loop nowhere`() {
        val sandbox = FakeSandbox()
        val documents = home.resolve("Documents").createDirectories()
        Files.createSymbolicLink(workspace.resolve("out"), documents)
        val inside = ResourceDeclaration(kind = KIND, id = "iphone", provider = mapOf("folder" to "../workspaces/v-1/out/DerivedData"))

        val result = run(runner(sandbox, listOf(inside)), KIND)

        assertTrue(result.passed, result.toString())
        assertFalse(documents.resolve("DerivedData").exists(), "Loop made a folder through the agent's link")
        val profile = sandbox.wrapped.single().profile
        assertEquals(listOf(SandboxPath(workspace.toString(), Match.Literal), tempPin(profile)), profile.pinned)
    }

    /** The pin of the check's own temporary folder (m5-40), a `loop-check-` folder of the user temporary folder here. */
    private fun tempPin(profile: SandboxProfile): SandboxPath =
        profile.pinned.single { it.path.startsWith(hostPaths.userTemp.resolve(CheckSandbox.TEMP_PREFIX).toString()) }

    private companion object {
        const val KIND = "sim"
        const val SERVICE = "com.example.sim"
    }
}
