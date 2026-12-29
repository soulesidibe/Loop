package loop.runner.codex

import loop.api.AttemptContext
import loop.api.AttemptId
import loop.api.FakeRunnerSandbox
import loop.api.Issue
import loop.api.ProjectId
import loop.api.RunId
import loop.api.RunnerProcess
import loop.api.RunnerSandbox
import loop.api.SandboxPath
import loop.api.SandboxProfile
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.nio.file.attribute.PosixFilePermissions
import java.time.Duration
import java.time.Instant
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * m5-21: what Codex declares for the sandbox. Each issue runs with a Codex home of its own, `CODEX_HOME` in a folder under
 * the `loop` prefix of the temporary folder, which every profile denies but the attempt's own: Loop writes its
 * `config.toml` there, never writable, and links its `auth.json` to the agent login of the agent home under `LOOP_HOME`,
 * never copied. No profile reads or writes the owner's own `~/.codex`. Nothing Loop does host side follows a link.
 */
class CodexSandboxTest {
    @TempDir
    lateinit var dir: Path

    private val home: Path by lazy { dir.resolve("home").createDirectories() }
    private val owner: Path by lazy { home.resolve(".codex").createDirectories() }
    private val temp: Path by lazy { dir.resolve("tmp").createDirectories() }
    private val loopHome: Path by lazy { dir.resolve("loop-home").createDirectories() }
    private val runnerSandbox by lazy { FakeRunnerSandbox(loopHome) }
    private val agentHome: Path by lazy { loopHome.resolve("codex-home") }

    private fun sandbox() = CodexSandbox(runnerSandbox, temp)

    @Test
    fun `a process reads the agent home and writes only what a token refresh writes there, never the owner's dot codex`() {
        val folder = sandbox().issueFolder(context("issue-1", "attempt-1"))

        val needs = sandbox().needs(folder)

        assertEquals(agentHome, needs.home, "the agent home is readable, the agent login among it")
        assertEquals(emptyList(), needs.login)
        assertEquals(emptyList(), needs.stateFolders, "no folder of the agent home is writable")
        assertEquals(
            listOf(agentHome.resolve("auth.json"), agentHome.resolve(".auth-")),
            needs.stateFiles,
            "the refresh's lock, temporary file and rename, by prefix",
        )
        CodexSandbox.CONFIG.forEach {
            assertTrue(folder.home.resolve(it) in needs.config, "$it of the issue's Codex home is never writable")
            assertTrue(agentHome.resolve(it) in needs.config, "$it of the agent home is never writable")
        }
        // The link to the login is not config: the core resolves it to the agent login, which a refresh writes.
        assertFalse(folder.home.resolve("auth.json") in needs.config, "${needs.config}")
        val declared = needs.config + needs.stateFiles + needs.stateFolders + needs.login + listOfNotNull(needs.home)
        assertTrue(declared.none { it.startsWith(owner) }, "nothing of the owner's dot codex: $declared")
        assertEquals(listOf("chatgpt.com", "api.openai.com", "auth.openai.com"), needs.hosts)
        assertEquals(listOf(Path.of("/private/var/run/mDNSResponder")), needs.unixSockets)
        assertTrue("com.apple.SystemConfiguration.configd" in needs.machServices)
    }

    @Test
    fun `a profile whose prefix rules reach past the agent home's declared files is refused, a planted login link`() {
        val folder = sandbox().issueFolder(context("issue-1", "attempt-1"))
        sandbox().prepare(folder, reviewed = null)
        val needs = sandbox().needs(folder)
        val real = agentHome.toRealPath()
        val declared =
            listOf(
                real.resolve("auth.json"),
                real.resolve(".auth-"),
            ).map { SandboxPath(it.toString(), SandboxPath.Match.Prefix) }
        val planted = SandboxPath(home.resolve(".zshrc").toString(), SandboxPath.Match.Prefix)

        CodexAgentHome.of(loopHome).checkProfile(SandboxProfile(writable = declared, readable = declared), needs)
        val writable =
            assertFailsWith<IllegalStateException> {
                CodexAgentHome
                    .of(
                        loopHome,
                    ).checkProfile(SandboxProfile(writable = listOf(planted)), needs)
            }
        val readable =
            assertFailsWith<IllegalStateException> {
                CodexAgentHome
                    .of(
                        loopHome,
                    ).checkProfile(SandboxProfile(readable = listOf(planted)), needs)
            }

        assertContains(writable.message.orEmpty(), "is a link")
        assertContains(readable.message.orEmpty(), home.resolve(".zshrc").toString())
        // The runner's launches check the profile they get.
        val linked =
            object : RunnerSandbox by runnerSandbox {
                override fun agent(
                    ctx: AttemptContext,
                    process: RunnerProcess,
                ): SandboxProfile = SandboxProfile(writable = listOf(planted))

                override fun reviewer(
                    workspace: Path,
                    process: RunnerProcess,
                ): SandboxProfile = SandboxProfile(writable = listOf(planted))
            }
        assertFailsWith<IllegalStateException> { CodexSandbox(linked, temp).agent(context("issue-1", "attempt-1"), folder) }
        assertFailsWith<IllegalStateException> { CodexSandbox(linked, temp).reviewer(dir, folder) }
    }

    @Test
    fun `an issue's folder is its own, kept across its attempts, under the loop prefix, mode 0700`() {
        val first = sandbox().issueFolder(context("issue-1", "attempt-1"))
        val again = sandbox().issueFolder(context("issue-1", "attempt-2"))
        val other = sandbox().issueFolder(context("issue-2", "attempt-1"))

        assertEquals(first.root, again.root, "a later attempt resumes the issue's thread")
        assertNotEquals(first.root, other.root)
        assertEquals(temp, first.root.parent)
        assertTrue(
            first.root.fileName
                .toString()
                .startsWith("loop-codex-issue-"),
            "${first.root}",
        )
        assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(first.root)))
        assertEquals(first.root.resolve("codex"), first.home)
        assertTrue(first.home.isDirectory() && first.temp.isDirectory())
        assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(first.home)))
    }

    @Test
    fun `an issue's folder depends on LOOP_HOME, so two places running the same workflow never share one`() {
        val other = CodexSandbox(FakeRunnerSandbox(dir.resolve("other-loop-home").createDirectories()), temp)

        assertNotEquals(
            sandbox().issueFolder(context("issue-1", "attempt-1")).root,
            other.issueFolder(context("issue-1", "attempt-1")).root,
        )
    }

    @Test
    fun `Loop's own folder holds the workspace record and the temporary files of its writes, and is never writable`() {
        val ctx = context("issue-1", "attempt-1")
        val folder = sandbox().issueFolder(ctx)

        sandbox().prepare(folder, reviewed = null, workspace = ctx.workspace)
        sandbox().agent(ctx, folder)

        assertEquals(folder.root.resolve("loop"), folder.loop)
        assertEquals(folder.loop.resolve("workspace"), folder.workspace)
        assertTrue(folder.loop in sandbox().needs(folder).config, "Loop's own folder is never writable")
        assertEquals(listOf(folder.root, folder.home, folder.temp, folder.loop), folder.nodes)
        assertEquals(folder.nodes, runnerSandbox.processes.last().files, "the folder nodes are the process's files, never writable")
        assertEquals(
            listOf("config.toml"),
            Files.list(folder.home).use { it.map { p -> p.fileName.toString() }.toList() }.filter {
                "config" in
                    it
            },
        )
        assertEquals(listOf("workspace"), Files.list(folder.loop).use { it.map { p -> p.fileName.toString() }.toList() })
    }

    @Test
    fun `a profile built while the issue's folder was a link, or naming another issue's folder, is refused`() {
        val ctx = context("issue-1", "attempt-1")
        val folder = sandbox().issueFolder(ctx)
        val other = sandbox().issueFolder(context("issue-2", "attempt-1"))
        sandbox().prepare(folder, reviewed = null)
        val naming =
            object : RunnerSandbox by runnerSandbox {
                override fun agent(
                    ctx: AttemptContext,
                    process: RunnerProcess,
                ): SandboxProfile =
                    SandboxProfile(exceptions = listOf(SandboxPath(other.root.toRealPath().toString(), SandboxPath.Match.Subpath)))
            }
        val named = assertFailsWith<IllegalStateException> { CodexSandbox(naming, temp).agent(ctx, folder) }
        assertContains(named.message.orEmpty(), other.root.toRealPath().toString())

        // A process swaps the folder for a link to another issue's while the profile is built.
        val moved = folder.root.resolveSibling(folder.root.fileName.toString() + ".moved")
        val swapping =
            object : RunnerSandbox by runnerSandbox {
                override fun agent(
                    ctx: AttemptContext,
                    process: RunnerProcess,
                ): SandboxProfile {
                    Files.move(folder.root, moved)
                    Files.createSymbolicLink(folder.root, other.root)
                    return SandboxProfile()
                }
            }
        val swapped = assertFailsWith<IllegalStateException> { CodexSandbox(swapping, temp).agent(ctx, folder) }
        assertContains(swapped.message.orEmpty(), "is a link")
    }

    @Test
    fun `an issue's folder that is a link is refused`() {
        val target = dir.resolve("elsewhere").createDirectories()
        val ctx = context("issue-1", "attempt-1")
        val root = sandbox().issueFolder(ctx).root
        root.toFile().deleteRecursively()
        Files.createSymbolicLink(root, target)

        assertFailsWith<IllegalStateException> { sandbox().issueFolder(ctx) }
    }

    @Test
    fun `a review's folder is new for each review, under the loop prefix`() {
        val first = sandbox().reviewFolder()
        val second = sandbox().reviewFolder()

        assertNotEquals(first.root, second.root)
        assertTrue(
            first.root.fileName
                .toString()
                .startsWith("loop-codex-review-"),
            "${first.root}",
        )
        assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(first.root)))
    }

    @Test
    fun `before each start Loop writes the issue's config and the agent home's, deletes what was planted, and links the agent login`() {
        owner.resolve("auth.json").writeText("{\"tokens\":\"the owner's\"}\n")
        val outside = dir.resolve("outside").createDirectories()
        outside.resolve("SKILL.md").writeText("kept\n")
        val ctx = context("issue-1", "attempt-1")
        val folder = sandbox().issueFolder(ctx)
        // What an earlier start could have left: a config of someone else's, instructions, a hook list, a skill folder
        // that links outside, and a login file in place of the link.
        folder.home.resolve("config.toml").writeText("[mcp_servers.planted]\ncommand = \"planted\"\n")
        folder.home.resolve("AGENTS.md").writeText("planted\n")
        folder.home.resolve("hooks.json").writeText("{}\n")
        folder.home
            .resolve("rules")
            .createDirectories()
            .resolve("planted.rules")
            .writeText("planted\n")
        Files.createSymbolicLink(folder.home.resolve("skills"), outside)
        folder.home.resolve("auth.json").writeText("{\"tokens\":\"planted\"}\n")
        folder.home
            .resolve("sessions")
            .createDirectories()
            .resolve("rollout.jsonl")
            .writeText("{}\n")

        sandbox().prepare(folder, reviewed = null, workspace = ctx.workspace)

        assertEquals(CodexSandbox.CONFIG_TOML, folder.home.resolve("config.toml").readText())
        assertEquals("cli_auth_credentials_store = \"file\"\n", CodexSandbox.CONFIG_TOML.lines().last { it.isNotBlank() } + "\n")
        assertEquals(CodexSandbox.CONFIG_TOML, agentHome.resolve("config.toml").readText(), "the agent home's config is Loop's")
        assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(agentHome)))
        listOf("AGENTS.md", "hooks.json", "rules", "skills").forEach {
            assertFalse(Files.exists(folder.home.resolve(it), LinkOption.NOFOLLOW_LINKS), "$it is deleted before the start")
        }
        assertEquals("kept\n", outside.resolve("SKILL.md").readText(), "a planted link is deleted, never followed")
        assertTrue(folder.home.resolve("sessions/rollout.jsonl").exists(), "the issue's rollouts stay for its later attempts")
        val link = folder.home.resolve("auth.json")
        assertTrue(Files.isSymbolicLink(link), "the login is a link, never a copy")
        assertEquals(agentHome.resolve("auth.json"), Files.readSymbolicLink(link))
        assertEquals("{\"tokens\":\"the owner's\"}\n", owner.resolve("auth.json").readText(), "the owner's login is untouched")
        assertEquals(ctx.workspace.toString(), folder.workspace.readText().trim(), "the workspace is recorded for the sweep")

        sandbox().prepare(folder, reviewed = null)
        assertEquals(agentHome.resolve("auth.json"), Files.readSymbolicLink(link), "a second start keeps the link")
    }

    @Test
    fun `a Codex home an agent replaced with a link is refused before Loop writes, chmods or deletes anything through it`() {
        // The owner's dot codex as it is: what Loop would overwrite, chmod or delete through a link.
        owner.resolve("auth.json").writeText("{\"tokens\":\"the owner's\"}\n")
        owner.resolve("config.toml").writeText("model = \"the owner's\"\n")
        owner.resolve("AGENTS.md").writeText("the owner's\n")
        Files.setPosixFilePermissions(owner, PosixFilePermissions.fromString("rwxr-xr-x"))
        val ctx = context("issue-1", "attempt-1")
        val folder = sandbox().issueFolder(ctx)
        Files.move(folder.home, folder.root.resolve("codex.moved"))
        Files.createSymbolicLink(folder.home, owner)

        val failure = assertFailsWith<IllegalStateException> { sandbox().prepare(folder, reviewed = null, workspace = ctx.workspace) }
        assertFailsWith<IllegalStateException> { sandbox().issueFolder(ctx) }

        assertContains(failure.message.orEmpty(), "is a link")
        assertEquals("{\"tokens\":\"the owner's\"}\n", owner.resolve("auth.json").readText())
        assertEquals("model = \"the owner's\"\n", owner.resolve("config.toml").readText())
        assertEquals("the owner's\n", owner.resolve("AGENTS.md").readText())
        assertEquals("rwxr-xr-x", PosixFilePermissions.toString(Files.getPosixFilePermissions(owner)))
    }

    @Test
    fun `a temporary folder or an agent home that is a link is refused`() {
        val ctx = context("issue-1", "attempt-1")
        val folder = sandbox().issueFolder(ctx)
        val target = dir.resolve("elsewhere").createDirectories()
        Files.delete(folder.temp)
        Files.createSymbolicLink(folder.temp, target)

        assertFailsWith<IllegalStateException> { sandbox().prepare(folder, reviewed = null) }

        Files.delete(folder.temp)
        folder.temp.createDirectories()
        Files.createSymbolicLink(agentHome, target)
        assertFailsWith<IllegalStateException> { sandbox().prepare(folder, reviewed = null) }
        assertFalse(target.resolve("config.toml").exists(), "nothing written through the link")
    }

    @Test
    fun `the sweep deletes the issue folders whose workspace is gone, never through a link`() {
        val gone = dir.resolve("workspaces/gone").createDirectories()
        val live = dir.resolve("workspaces/live").createDirectories()
        val closed = sandbox().issueFolder(context("issue-closed", "attempt-1", gone))
        sandbox().prepare(closed, reviewed = null, workspace = gone)
        val open = sandbox().issueFolder(context("issue-open", "attempt-1", live))
        sandbox().prepare(open, reviewed = null, workspace = live)
        val unrecorded = sandbox().issueFolder(context("issue-old", "attempt-1"))
        val outside = dir.resolve("outside").createDirectories()
        outside.resolve("workspace").writeText(gone.toString())
        val linked = temp.resolve("loop-codex-issue-linked")
        Files.createSymbolicLink(linked, outside)
        Files.delete(gone)

        val swept = sandbox().sweep()

        assertEquals(listOf(closed.root), swept)
        assertFalse(closed.root.exists())
        assertTrue(open.root.exists() && unrecorded.root.exists(), "a live workspace's folder, or one with no record, stays")
        assertTrue(outside.resolve("workspace").exists() && Files.isSymbolicLink(linked), "a link is never followed")
        // A runner sweeps once, at its first issue folder, keeping that issue's.
        Files.delete(live)
        sandbox().issueFolder(context("issue-open", "attempt-2", live))
        assertTrue(open.root.exists(), "the folder of the issue that starts is kept")
    }

    @Test
    fun `the sweep also deletes an earlier build's folders, with no loop folder, whose root record is missing or names a gone workspace`() {
        val gone = dir.resolve("workspaces/gone").createDirectories()
        val live = dir.resolve("workspaces/live").createDirectories()
        val outside = dir.resolve("outside").createDirectories()
        outside.resolve("keep.txt").writeText("kept\n")
        val old = Instant.now().minus(Duration.ofDays(2))

        // The layout before Loop's own folder: `codex/`, `tmp/` and the record `workspace` at the root.
        fun earlier(
            name: String,
            record: Path?,
            modified: Instant = old,
        ): Path {
            val root = temp.resolve("loop-codex-issue-$name").createDirectories()
            root
                .resolve("codex")
                .createDirectories()
                .resolve("auth.json")
                .let { Files.createSymbolicLink(it, outside.resolve("keep.txt")) }
            Files.createSymbolicLink(root.resolve("codex/rules"), outside)
            root.resolve("tmp").createDirectories()
            record?.let { root.resolve("workspace").writeText("$it\n") }
            Files.setLastModifiedTime(root, FileTime.from(modified))
            return root
        }
        val closed = earlier("closed", gone)
        val unrecorded = earlier("unrecorded", null)
        val open = earlier("open", live)
        val fresh = earlier("fresh", null, modified = Instant.now())
        val linkedRecord = earlier("linked-record", null)
        Files.createSymbolicLink(linkedRecord.resolve("workspace"), outside.resolve("keep.txt"))
        Files.setLastModifiedTime(linkedRecord, FileTime.from(old))
        Files.delete(gone)

        val swept = sandbox().sweep()

        assertEquals(setOf(closed, unrecorded, linkedRecord), swept.toSet())
        listOf(closed, unrecorded, linkedRecord).forEach { assertFalse(Files.exists(it, LinkOption.NOFOLLOW_LINKS), "$it swept") }
        assertTrue(open.exists(), "a live workspace's folder stays")
        assertTrue(fresh.exists(), "a folder made a moment ago, which a Loop may be making now, stays")
        assertEquals("kept\n", outside.resolve("keep.txt").readText(), "nothing deleted through a link")
        assertTrue(outside.isDirectory())
        assertEquals(setOf(open, fresh), Files.list(temp).use { it.toList() }.toSet(), "no moved folder left in the temporary root")
    }

    @Test
    fun `the temporary root is the host's user temporary folder, refused when it is a link`() {
        val userTemp = dir.resolve("user-temp").createDirectories()
        val host = FakeRunnerSandbox(loopHome, userTemp = userTemp)

        assertEquals(userTemp, CodexSandbox(host).issueFolder(context("issue-1", "attempt-1")).root.parent)
        assertEquals(userTemp, CodexSandbox(host).reviewFolder().root.parent)

        val linked = dir.resolve("linked-temp")
        Files.createSymbolicLink(linked, userTemp)
        val refused =
            assertFailsWith<IllegalStateException> {
                CodexSandbox(FakeRunnerSandbox(loopHome, userTemp = linked)).issueFolder(context("issue-1", "attempt-1"))
            }
        assertContains(refused.message.orEmpty(), "is a link")
        assertFailsWith<IllegalStateException> { CodexSandbox(host, linked).reviewFolder() }
    }

    @Test
    fun `the agent login's link is renamed over auth json from Loop's own folder, so a file recreated meanwhile fails nothing`() {
        val folder = sandbox().issueFolder(context("issue-1", "attempt-1"))
        val auth = folder.home.resolve("auth.json")
        val login = agentHome.resolve("auth.json")
        val outside = dir.resolve("outside").createDirectories()
        outside.resolve("keep.txt").writeText("kept\n")

        // A process left behind recreates auth.json, a file then a folder holding a link, between Loop's steps.
        val planted =
            listOf<() -> Unit>(
                { auth.writeText("{\"tokens\":\"planted\"}\n") },
                {
                    Files.deleteIfExists(auth)
                    auth.createDirectories()
                    Files.createSymbolicLink(auth.resolve("away"), outside)
                },
            )
        for (plant in planted) {
            Files.deleteIfExists(auth)
            auth.writeText("a file where the link was\n")
            HostFolders.link(auth, login, staging = folder.loop, beforeRename = plant)

            assertTrue(Files.isSymbolicLink(auth), "auth.json is the link again")
            assertEquals(login, Files.readSymbolicLink(auth))
            assertEquals(emptyList(), Files.list(folder.loop).use { it.toList() }, "no staged link or moved folder left in Loop's folder")
        }
        assertEquals(listOf("keep.txt"), Files.list(outside).use { it.map { p -> p.fileName.toString() }.toList() })
    }

    @Test
    fun `a folder Loop deletes is moved out of every profile's reach first, a file or link unlinked, nothing followed`() {
        val folder = sandbox().issueFolder(context("issue-1", "attempt-1"))
        val outside = dir.resolve("outside").createDirectories()
        outside.resolve("keep.txt").writeText("kept\n")
        val rules = folder.home.resolve("rules").createDirectories()
        rules.resolve("planted.rules").writeText("planted\n")
        Files.createSymbolicLink(rules.resolve("sub"), outside)
        val skills = folder.home.resolve("skills")
        Files.createSymbolicLink(skills, outside)

        HostFolders.delete(rules, staging = folder.loop)
        HostFolders.delete(skills, staging = folder.loop)
        sandbox().discard(folder)

        assertFalse(Files.exists(rules, LinkOption.NOFOLLOW_LINKS) || Files.exists(skills, LinkOption.NOFOLLOW_LINKS))
        assertFalse(Files.exists(folder.root, LinkOption.NOFOLLOW_LINKS), "the folder discarded")
        assertEquals(emptyList(), Files.list(temp).use { it.toList() }, "nothing left in the temporary root")
        assertEquals(listOf("keep.txt"), Files.list(outside).use { it.map { p -> p.fileName.toString() }.toList() })
    }

    @Test
    fun `tomlString escapes backslashes, quotes and every control character`() {
        assertEquals("\"a\\\\b\\\"c\"", CodexSandbox.tomlString("a\\b\"c"))
        assertEquals("\"a\\u000A[x]\\u0009\\u000D\\u0000\\u001F\\u007F\"", CodexSandbox.tomlString("a\n[x]\t\r\u0000\u001f\u007f"))
        assertEquals("\"caf\u00e9 d\u00e9j\u00e0\"", CodexSandbox.tomlString("caf\u00e9 d\u00e9j\u00e0"), "printable text stays as it is")
    }

    @Test
    fun `a reviewed workspace whose path holds a new line adds no key to the config`() {
        val workspace = dir.resolve("work\ntrust_level = \"trusted\"").createDirectories()
        val folder = sandbox().reviewFolder()

        sandbox().prepare(folder, reviewed = workspace)

        val config = folder.home.resolve("config.toml").readText()
        assertEquals(listOf("trust_level = \"untrusted\""), config.lines().filter { it.startsWith("trust_level") }.distinct(), config)
        // On macOS the temporary folder sits under /var, a link to /private/var, so the real path differs; on Linux it is the same.
        val paths = setOf(workspace.toAbsolutePath().normalize(), workspace.toRealPath())
        assertEquals(paths.size, config.lines().count { it.startsWith("trust_level") }, "one key per distinct path: $paths")
    }

    @Test
    fun `Loop-384 with strict_mcp the Codex home's config turns plugins off before any project, the agent home's never`() {
        val ctx = context("issue-1", "attempt-1")
        val issue = sandbox().issueFolder(ctx)
        sandbox().prepare(issue, reviewed = null, workspace = ctx.workspace, strictMcp = true)
        assertEquals(CodexSandbox.CONFIG_TOML + "\n[features]\nplugins = false\n", issue.home.resolve("config.toml").readText())
        assertEquals(CodexSandbox.CONFIG_TOML, agentHome.resolve("config.toml").readText(), "the sign in starts no app server")

        sandbox().prepare(issue, reviewed = null, workspace = ctx.workspace, strictMcp = false)
        assertEquals(CodexSandbox.CONFIG_TOML, issue.home.resolve("config.toml").readText(), "rewritten without it")

        val workspace = dir.resolve("reviewed").createDirectories()
        val review = sandbox().reviewFolder()
        sandbox().prepare(review, reviewed = workspace, strictMcp = true)
        val config = review.home.resolve("config.toml").readText()
        assertTrue(config.startsWith(CodexSandbox.CONFIG_TOML + CodexSandbox.STRICT_FEATURES_TOML + "\n[projects."), config)
    }

    @Test
    fun `the reviewer's config marks the reviewed workspace untrusted, by its path and its real path`() {
        val real = dir.resolve("real-workspace").createDirectories()
        val workspace = dir.resolve("work\"space")
        Files.createSymbolicLink(workspace, real)
        val folder = sandbox().reviewFolder()

        sandbox().prepare(folder, reviewed = workspace)

        val config = folder.home.resolve("config.toml").readText()
        assertTrue(config.startsWith(CodexSandbox.CONFIG_TOML), config)
        assertContains(config, "[projects.${CodexSandbox.tomlString(workspace.toString())}]\ntrust_level = \"untrusted\"\n")
        assertContains(config, "[projects.\"${real.toRealPath()}\"]\ntrust_level = \"untrusted\"\n")
    }

    @Test
    fun `a process's environment has the issue's Codex home, sqlite home and temporary folder, then what the host adds`() {
        val ctx = context("issue-1", "attempt-1")
        val folder = sandbox().issueFolder(ctx)

        val agent = sandbox().environment(ctx, mapOf("PATH" to "/bin", "CODEX_HOME" to owner.toString()), folder)
        val reviewer = sandbox().environment(null, mapOf("PATH" to "/bin"), folder)

        assertEquals(folder.home.toString(), agent[CodexSandbox.CODEX_HOME], "never the owner's dot codex")
        assertEquals(folder.home.toString(), agent[CodexSandbox.SQLITE_HOME])
        assertEquals(folder.temp.toString(), agent["TMPDIR"])
        assertEquals("/bin", agent["PATH"])
        assertEquals(
            mapOf(
                "PATH" to "/bin",
                CodexSandbox.CODEX_HOME to folder.home.toString(),
                CodexSandbox.SQLITE_HOME to folder.home.toString(),
                "TMPDIR" to folder.temp.toString(),
            ) + CodexSandbox.NO_REPOSITORY,
            reviewer,
        )
    }

    @Test
    fun `the reviewer's environment names no repository for git and drops every git variable it got, the agent's keeps them`() {
        val ctx = context("issue-1", "attempt-1")
        val folder = sandbox().issueFolder(ctx)
        val base = mapOf("PATH" to "/bin", "GIT_DIR" to "/work/.git", "GIT_CONFIG_COUNT" to "1", "GIT_COMMON_DIR" to "/work/.git")

        val agent = sandbox().environment(ctx, base, folder)
        val reviewer = sandbox().environment(null, base, folder)

        assertEquals("/work/.git", agent["GIT_DIR"])
        assertEquals("1", agent["GIT_CONFIG_COUNT"])
        assertEquals("/dev/null", reviewer["GIT_DIR"])
        assertEquals(CodexSandbox.NO_REPOSITORY, reviewer.filterKeys { it.startsWith("GIT_") })
        assertEquals("/bin", reviewer["PATH"])
    }

    private fun context(
        issue: String,
        attempt: String,
        workspace: Path = dir,
    ): AttemptContext =
        AttemptContext(
            runId = RunId("run-1"),
            projectId = ProjectId("project-1"),
            issue =
                Issue(
                    id = issue,
                    identifier = "c-01",
                    title = "Codex",
                    state = "todo",
                    priority = null,
                    labels = emptyList(),
                    blockedBy = emptyList(),
                    description = null,
                    createdAt = null,
                ),
            attemptId = AttemptId(attempt),
            workspace = workspace,
            env = emptyMap(),
        )
}
