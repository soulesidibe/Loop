package loop.core.verify

import loop.api.HostGit
import loop.api.IsolatedGit
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.createTempDirectory
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/**
 * m2-26 (part of bl-55): every git command Loop runs in a workspace for the merge check, the tree restore and the
 * fingerprint gets `core.hooksPath=/dev/null`, `core.fsmonitor=false`, the minimal environment, no token and a
 * timeout. A hook or an fsmonitor planted in the shared `.git/config` never runs.
 */
class WorkspaceGitTest {
    @Test
    fun `a timeout takes precedence over closed stream failures`() {
        val process = ClosedStreamProcess()
        val git = WorkspaceGit(timeout = 1.seconds, startProcess = { process })

        val error = assertFailsWith<IOException> { git.run(repo, "status") }

        assertTrue("did not finish within" in error.message!!, error.message)
        assertEquals(2, process.failures.get())
    }

    @Test
    fun `the entries no commit holds are the ignored and the untracked ones, a folder as one line`() {
        git("init", "-q", "-b", "main")
        repo.resolve(".gitignore").writeText("dist/\nnode_modules/\n*.log\n")
        Files.createDirectories(repo.resolve("src"))
        commit("src/app.js", "one\n", "first")
        git("add", ".gitignore")
        git("commit", "-q", "-m", "ignore")
        Files.createDirectories(repo.resolve("dist")).resolve("clamp.js").writeText("x\n")
        Files.createDirectories(repo.resolve("node_modules/a/lib")).resolve("index.js").writeText("x\n")
        repo.resolve("src/debug.log").writeText("x\n")
        repo.resolve("src/new.js").writeText("x\n")
        // An ignore rule that is in no diff hides a file too.
        repo.resolve(".git/info/exclude").writeText("lib/\n")
        Files.createDirectories(repo.resolve("lib")).resolve("generated.js").writeText("x\n")
        Files.createDirectories(repo.resolve("empty"))

        val entries = workspaceGit.untracked(repo)

        assertEquals(listOf("dist/", "lib/", "node_modules/", "src/debug.log", "src/new.js"), entries)
        assertFailsWith<IOException> { workspaceGit.untracked(folder.resolve("home")) }
    }

    @Test
    fun `a clean work tree has no entry outside the commit, and the files of the result folder are listed each`() {
        git("init", "-q", "-b", "main")
        commit("a.txt", "one\n", "first")

        assertEquals(emptyList(), workspaceGit.untracked(repo))

        Files.createDirectories(repo.resolve(".loop")).resolve("result.json").writeText("{}\n")
        repo.resolve(".loop/notes.md").writeText("x\n")

        assertEquals(listOf(".loop/notes.md", ".loop/result.json"), workspaceGit.untracked(repo))
    }

    @Test
    fun `the files changed since a commit are the committed, the uncommitted and the untracked ones`() {
        git("init", "-q", "-b", "main")
        val start = commit("a.txt", "one\n", "first")
        commit("build.gradle.kts", "plugins {}\n", "build")
        repo.resolve("a.txt").writeText("two\n")
        Files.createDirectories(repo.resolve("scripts")).resolve("run.sh").writeText("echo\n")
        repo.resolve(".gitignore").writeText("ignored.txt\n")
        repo.resolve("ignored.txt").writeText("ignored\n")

        val changed = workspaceGit.changedSince(repo, start)

        assertEquals(listOf(".gitignore", "a.txt", "build.gradle.kts", "scripts/run.sh"), changed)
        assertFailsWith<IOException> { workspaceGit.changedSince(repo, "0000000000000000000000000000000000000000") }
    }

    private val folder: Path = createTempDirectory("loop-workspace-git").toRealPath()
    private val home: Path = Files.createDirectories(folder.resolve("home"))
    private val repo: Path = Files.createDirectories(folder.resolve("repo"))
    private val marker: Path = folder.resolve("hook-ran")

    /** A host env with a token, an Anthropic key and a `GIT_` variable, none of which may reach git. */
    private val hostEnv =
        mapOf(
            "PATH" to System.getenv("PATH").orEmpty(),
            "HOME" to home.toString(),
            "LANG" to "C",
            "LOOP_PR_TOKEN" to "ghp_secretToken0123456789abcdefghijklmn",
            "ANTHROPIC_API_KEY" to "sk-ant-secret",
            "GIT_DIR" to folder.resolve("elsewhere").toString(),
        )

    private val workspaceGit = WorkspaceGit(hostEnv)

    private fun git(
        vararg args: String,
        dir: Path = repo,
    ): String = IsolatedGit.run(dir, *(TEST_PINS + args).toTypedArray(), home = home)

    private fun commit(
        file: String,
        text: String,
        message: String,
    ): String {
        repo.resolve(file).writeText(text)
        git("add", file)
        git("commit", "-q", "-m", message)
        return git("rev-parse", "HEAD")
    }

    /** A repository with a main branch and a work branch that both moved since their fork. */
    private fun forked(conflict: Boolean = false): Pair<String, String> {
        git("init", "-q", "-b", "main")
        commit("a.txt", "one\n", "first")
        git("checkout", "-q", "-b", "loop/t-1")
        val work = commit("b.txt", "work\n", "work")
        git("checkout", "-q", "main")
        val base = if (conflict) commit("b.txt", "other\n", "base") else commit("c.txt", "base\n", "base")
        git("checkout", "-q", "loop/t-1")
        return work to base
    }

    /** Plants hooks and an fsmonitor in the shared config, each writing [marker] when it runs. */
    private fun plantHooks() {
        val hooks = Files.createDirectories(folder.resolve("hooks"))
        val script = "#!/bin/sh\necho \"\$0\" >> '$marker'\nexit 0\n"
        listOf(
            "pre-merge-commit",
            "prepare-commit-msg",
            "commit-msg",
            "post-merge",
            "post-checkout",
            "reference-transaction",
            "post-commit",
        ).forEach { name ->
            val hook = hooks.resolve(name)
            hook.writeText(script)
            Files.setPosixFilePermissions(hook, PosixFilePermissions.fromString("rwxr-xr-x"))
        }
        val monitor = folder.resolve("fsmonitor.sh")
        monitor.writeText(script)
        Files.setPosixFilePermissions(monitor, PosixFilePermissions.fromString("rwxr-xr-x"))
        git("config", "core.hooksPath", hooks.toString())
        git("config", "core.fsmonitor", monitor.toString())
    }

    /** A `git` wrapper that logs its arguments and environment, then runs the real git. */
    private fun loggingGit(sleep: Int = 0): Pair<Path, Path> {
        val log = folder.resolve("git.log")
        val wrapper = folder.resolve("git-wrapper.sh")
        val real =
            ProcessBuilder("sh", "-c", "command -v git")
                .start()
                .inputStream
                .bufferedReader()
                .readText()
                .trim()
        wrapper.writeText(
            "#!/bin/sh\n{ echo \"ARGS \$*\"; env | sed 's/^/ENV /'; } >> '$log'\n" +
                (if (sleep > 0) "sleep $sleep\n" else "") +
                "exec '$real' \"\$@\"\n",
        )
        Files.setPosixFilePermissions(wrapper, PosixFilePermissions.fromString("rwxr-xr-x"))
        return wrapper to log
    }

    @Test
    fun `every command carries the pins and only the minimal environment`() {
        forked()
        val (wrapper, log) = loggingGit()

        WorkspaceGit(hostEnv, git = wrapper.toString()).head(repo)
        WorkspaceFingerprinter(WorkspaceGit(hostEnv, git = wrapper.toString())).of(repo).getOrThrow()
        WorkspaceFingerprinter(WorkspaceGit(hostEnv, git = wrapper.toString())).restore(repo).getOrThrow()

        val lines = log.readText().lines()
        val args = lines.filter { it.startsWith("ARGS ") }
        assertTrue(args.size >= 4, "git ran ${args.size} times")
        args.forEach { line ->
            assertTrue(line.startsWith("ARGS -c core.hooksPath=/dev/null -c core.fsmonitor=false -c commit.gpgsign=false "), line)
            // bl-32: merge base and ancestor answers never come from a commit graph file an agent can edit.
            assertTrue(line.contains(" -c core.commitGraph=false "), line)
            assertTrue(line.contains(" -C "), line)
        }
        val env = lines.filter { it.startsWith("ENV ") }.map { it.removePrefix("ENV ").substringBefore('=') }.toSet()
        assertFalse("LOOP_PR_TOKEN" in env)
        assertFalse("ANTHROPIC_API_KEY" in env)
        assertFalse("GIT_DIR" in env)
        assertTrue("GIT_TERMINAL_PROMPT" in env)
        assertFalse(log.readText().contains("ghp_secretToken"))
    }

    @Test
    fun `host side git starts by the command of HostGit, never by the launcher of macOS`() {
        forked()
        val started = mutableListOf<String>()
        val recording =
            WorkspaceGit(hostEnv, startProcess = { builder ->
                started += builder.command().first()
                builder.start()
            })

        recording.run(repo, "status")
        recording.stream(repo, listOf("log", "-1")) { it.readBytes() }
        recording.head(repo)

        assertTrue(started.size >= 3, "git ran ${started.size} times")
        started.forEach { command ->
            assertEquals(HostGit.command(hostEnv), command)
            assertFalse(Path.of(command).isAbsolute && Path.of(command).toRealPath() == Path.of("/usr/bin/git"), command)
        }
    }

    @Test
    fun `bl-246 every process runs with lazy fetch off, set last so a caller's extra variable cannot turn it on`() {
        forked()
        val seen = mutableListOf<Map<String, String>>()
        val recording =
            WorkspaceGit(hostEnv + ("GIT_NO_LAZY_FETCH" to "0"), startProcess = { builder ->
                seen += builder.environment().toMap()
                builder.start()
            })

        recording.run(repo, "status", extra = mapOf("GIT_NO_LAZY_FETCH" to "0"))
        recording.stream(repo, listOf("log", "-1"), extra = mapOf("GIT_NO_LAZY_FETCH" to "0")) { it.readBytes() }
        recording.head(repo)
        WorkspaceFingerprinter(recording).of(repo).getOrThrow()

        assertTrue(seen.size >= 4, "git ran ${seen.size} times")
        seen.forEach { env -> assertEquals("1", env["GIT_NO_LAZY_FETCH"], env.toString()) }
    }

    @Test
    fun `bl-246 a promisor the agent configures never runs from the fingerprint, the merge check or any other read`() {
        val (work, base) = forked()
        val trap = LazyFetchTrap(repo, folder.resolve("lazy-fetch-ran"), "refs/heads/loop/t-1").arm()
        trap.proveLive()
        // Each call Loop makes in a workspace, live unguarded: without the variable it runs the agent's program.
        val calls: List<Pair<String, (WorkspaceGit) -> Unit>> =
            listOf(
                "fingerprint" to { git -> WorkspaceFingerprinter(git).of(repo).getOrThrow() },
                "merge" to { git -> git.merge(repo, base, "bl-246: merge the base") },
                "ancestor" to { git -> git.isAncestor(repo, base, "HEAD") },
                "status" to { git -> git.run(repo, "status", "--porcelain") },
            )
        val dead =
            calls.filter { (_, call) ->
                runCatching { call(LazyFetchTrap.unguarded(hostEnv)) }
                !Files.deleteIfExists(trap.marker)
            }
        assertEquals(emptyList(), dead.map { it.first }, "these calls do not fetch unguarded, so the test proves nothing for them")

        for ((name, call) in calls) {
            runCatching { call(workspaceGit) }
            assertFalse(trap.marker.exists(), "$name ran the agent's program")
        }
        // HEAD unpeeled, merge-tree and diff of commit ids do not fetch even unguarded (the bl-246 replay), the
        // environment test covers them.
        runCatching { workspaceGit.head(repo) }
        runCatching { workspaceGit.mergeTree(repo, base, LazyFetchTrap.MISSING) }
        runCatching { workspaceGit.mergeTree(repo, base, work) }
        runCatching { workspaceGit.diffStat(repo, base, LazyFetchTrap.MISSING) }
        assertFalse(trap.marker.exists(), "rev-parse HEAD, merge-tree or diff ran the agent's program")
    }

    @Test
    fun `a git that does not finish in time is stopped`() {
        forked()
        val (wrapper, _) = loggingGit(sleep = 30)
        val slow = WorkspaceGit(hostEnv, git = wrapper.toString(), timeout = 1.seconds)

        val started = System.nanoTime()
        val error = assertFailsWith<IOException> { slow.head(repo) }

        assertTrue(error.message!!.contains("did not finish within"), error.message)
        assertTrue((System.nanoTime() - started) / 1_000_000_000 < 20, "the timeout stopped git")
    }

    @Test
    fun `the diff against a base lists each file of the branch's own changes with its lines, the base's left out (m2-28)`() {
        val (_, base) = forked()
        repo.resolve("b.txt").writeText("work\nmore\nlines\n")
        repo.resolve("bin.dat").toFile().writeBytes(byteArrayOf(0, 1, 2, 0, 3))
        git("add", "b.txt", "bin.dat")
        git("commit", "-q", "-m", "more")
        git("merge", "-q", "--no-edit", base)
        val head = git("rev-parse", "HEAD")

        assertEquals(
            listOf(DiffEntry("b.txt", 3, 0), DiffEntry("bin.dat", 1, 0)),
            workspaceGit.diffStat(repo, base, head).sortedBy { it.path },
        )
        val text = workspaceGit.diffText(repo, base, head, maxChars = 10_000)
        assertTrue("+more" in text, text)
        assertFalse("c.txt" in text, text)
        assertEquals(20, workspaceGit.diffText(repo, base, head, maxChars = 20).length)
    }

    @Test
    fun `bl-96 a binary file whose name starts with a newline keeps its name and counts its lines (finding 24 of bl-76)`() {
        val (_, base) = forked()
        val name = "\nlead.dat"
        repo.resolve(name).toFile().writeBytes(byteArrayOf(0, 1, '\n'.code.toByte(), 2, '\n'.code.toByte(), 3))
        git("add", "--", name)
        git("commit", "-q", "-m", "binary")
        val head = git("rev-parse", "HEAD")

        assertEquals(
            listOf(DiffEntry(name, 3, 0), DiffEntry("b.txt", 1, 0)),
            workspaceGit.diffStat(repo, base, head),
        )
    }

    @Test
    fun `op-17 past the cap of files counted as text, binary files are kept as not counted`() {
        val (_, base) = forked()
        val count = WorkspaceGit.TEXT_COUNTS_MAX + 2
        repeat(count) { i ->
            repo.resolve("bin-%03d.dat".format(i)).toFile().writeBytes(byteArrayOf(0, 1, '\n'.code.toByte(), 2))
        }
        git("add", "--all")
        git("commit", "-q", "-m", "binaries")
        val head = git("rev-parse", "HEAD")

        val binaries = workspaceGit.diffStat(repo, base, head).filter { it.path.startsWith("bin-") }

        assertEquals(count, binaries.size)
        assertEquals(WorkspaceGit.TEXT_COUNTS_MAX, binaries.count { it.counted })
        assertTrue(binaries.filter { it.counted }.all { it.added == 2 && it.deleted == 0 }, binaries.toString())
        assertEquals(2, binaries.count { !it.counted && it.added == 0 && it.deleted == 0 })
    }

    @Test
    fun `bl-96 a gitlink move counts even when the shared config ignores submodules (finding 23 of bl-76)`() {
        val (_, base) = forked()
        git("config", "diff.ignoreSubmodules", "all")
        git("update-index", "--add", "--cacheinfo", "160000,${"1".repeat(40)},vendor/lib")
        git("commit", "-q", "-m", "gitlink")
        val head = git("rev-parse", "HEAD")

        assertEquals(
            listOf(DiffEntry("b.txt", 1, 0), DiffEntry("vendor/lib", 1, 0)),
            workspaceGit.diffStat(repo, base, head).sortedBy { it.path },
        )
        assertTrue("vendor/lib" in workspaceGit.diffText(repo, base, head, maxChars = 10_000))
    }

    @Test
    fun `bl-96 the reviewer's diff text keeps its first characters of a large diff, and a git failure names its exit code`() {
        val (_, base) = forked()
        val head = commit("big.txt", (1..20_000).joinToString("") { "line $it of a large diff\n" }, "big")

        val text = workspaceGit.diffText(repo, base, head, maxChars = 1_000)
        assertEquals(1_000, text.length)
        assertTrue(text.startsWith("diff --git "), text.take(100))
        val error = assertFailsWith<IOException> { workspaceGit.diffText(repo, "0".repeat(40), head, maxChars = 1_000) }
        assertTrue("git diff exited with code" in error.message!!, error.message)
    }

    /** A branch whose last commit adds a 3 line Kotlin file, the base of its fork and the head. */
    private fun kotlinChange(): Pair<String, String> {
        val (_, base) = forked()
        val head = commit("App.kt", "fun a() = 1\nfun b() = 2\nfun c() = 3\n", "kotlin")
        return base to head
    }

    @Test
    fun `a committed gitattributes marking a file -diff hides none of its lines (send back 2 of PR 75)`() {
        val (_, base) = forked()
        repo.resolve(".gitattributes").writeText("*.kt -diff\n")
        git("add", ".gitattributes")
        git("commit", "-q", "-m", "attributes")
        val head = commit("App.kt", "fun a() = 1\nfun b() = 2\nfun c() = 3\n", "kotlin")

        assertEquals(
            listOf(DiffEntry(".gitattributes", 1, 0), DiffEntry("App.kt", 3, 0), DiffEntry("b.txt", 1, 0)),
            workspaceGit.diffStat(repo, base, head).sortedBy { it.path },
        )
        val text = workspaceGit.diffText(repo, base, head, maxChars = 10_000)
        assertTrue("+fun c() = 3" in text, text)
        assertFalse("Binary files" in text, text)
    }

    @Test
    fun `a -diff line in the info attributes of the shared git folder hides none of the lines (send back 2 of PR 75)`() {
        val (base, head) = kotlinChange()
        Files.createDirectories(repo.resolve(".git/info"))
        repo.resolve(".git/info/attributes").writeText("*.kt -diff\n* binary\n")
        val globalAttributes = folder.resolve("attributes").also { it.writeText("*.kt -diff\n") }
        git("config", "core.attributesFile", globalAttributes.toString())

        assertEquals(
            listOf(DiffEntry("App.kt", 3, 0), DiffEntry("b.txt", 1, 0)),
            workspaceGit.diffStat(repo, base, head).sortedBy { it.path },
        )
        val text = workspaceGit.diffText(repo, base, head, maxChars = 10_000)
        assertTrue("+fun c() = 3" in text, text)
        assertFalse("Binary files" in text, text)
    }

    @Test
    fun `bl-136 the work tree fingerprint follows tracked and untracked files and ignores what git ignores`() {
        git("init", "-q", "-b", "main")
        repo.resolve(".gitignore").writeText(".scratch/\n")
        git("add", ".gitignore")
        commit("a.txt", "one\n", "first")
        val clean = workspaceGit.workTree(repo)
        assertEquals(clean, workspaceGit.workTree(repo), "the same tree reads the same twice")

        // A file of the gitignored .scratch folder changes nothing.
        Files.createDirectories(repo.resolve(".scratch/t-1")).resolve("progress.md").writeText("notes\n")
        assertEquals(clean, workspaceGit.workTree(repo))

        // An edit of a tracked file changes it, and a second edit of the same file changes it again.
        repo.resolve("a.txt").writeText("two\n")
        val edited = workspaceGit.workTree(repo)
        assertTrue(edited != clean)
        repo.resolve("a.txt").writeText("three\n")
        val editedAgain = workspaceGit.workTree(repo)
        assertTrue(editedAgain != edited)

        // A new untracked file changes it, and so do its contents.
        repo.resolve("b.txt").writeText("new\n")
        val untracked = workspaceGit.workTree(repo)
        assertTrue(untracked != editedAgain)
        repo.resolve("b.txt").writeText("newer\n")
        assertTrue(workspaceGit.workTree(repo) != untracked)

        // Back to the committed content with nothing untracked is the clean tree again.
        Files.delete(repo.resolve("b.txt"))
        repo.resolve("a.txt").writeText("one\n")
        assertEquals(clean, workspaceGit.workTree(repo))
    }

    @Test
    fun `bl-136 a folder that is not a git work tree has no fingerprint`() {
        assertFailsWith<IOException> { workspaceGit.workTree(Files.createDirectories(folder.resolve("plain"))) }
    }

    @Test
    fun `bl-149 the work tree fingerprint reads file content only, so index only changes read the same`() {
        git("init", "-q", "-b", "main")
        commit("a.txt", "one\n", "first")
        repo.resolve("a.txt").writeText("two\n")
        repo.resolve("b.txt").writeText("new\n")
        val changed = workspaceGit.workTree(repo)

        git("add", "a.txt", "b.txt")
        assertEquals(changed, workspaceGit.workTree(repo), "git add changes no content")
        git("reset", "-q")
        assertEquals(changed, workspaceGit.workTree(repo), "git reset changes no content")

        // A stash takes the change out of the work tree, its pop puts the same content back.
        git("stash", "push", "-q")
        assertTrue(workspaceGit.workTree(repo) != changed, "the stash itself changes the content")
        git("stash", "pop", "-q")
        assertEquals(changed, workspaceGit.workTree(repo), "a stash and its pop change no content")
    }

    @Test
    fun `bl-149 a deleted file reads as a change, staged or not`() {
        git("init", "-q", "-b", "main")
        commit("a.txt", "one\n", "first")
        val clean = workspaceGit.workTree(repo)

        Files.delete(repo.resolve("a.txt"))
        val deleted = workspaceGit.workTree(repo)
        assertTrue(deleted != clean)

        git("rm", "-q", "a.txt")
        assertEquals(deleted, workspaceGit.workTree(repo), "staging the deletion changes no content")
    }

    @Test
    fun `bl-149 a symbolic link reads as the name of its target`() {
        git("init", "-q", "-b", "main")
        commit("a.txt", "one\n", "first")
        commit("b.txt", "two\n", "second")
        val clean = workspaceGit.workTree(repo)
        val link = repo.resolve("link")

        Files.createSymbolicLink(link, Path.of("a.txt"))
        val linked = workspaceGit.workTree(repo)
        assertTrue(linked != clean)

        Files.delete(link)
        Files.createSymbolicLink(link, Path.of("b.txt"))
        assertTrue(workspaceGit.workTree(repo) != linked, "a new target reads differently")

        Files.delete(link)
        Files.createSymbolicLink(link, Path.of("missing.txt"))
        assertTrue(workspaceGit.workTree(repo) != linked, "a dangling link reads too")
    }

    @Test
    fun `bl-149 a file Loop cannot open leaves the fingerprint readable and still shows its changes`() {
        git("init", "-q", "-b", "main")
        commit("a.txt", "one\n", "first")
        val secret = repo.resolve("secret.txt")
        secret.writeText("first secret\n")
        try {
            Files.setPosixFilePermissions(secret, PosixFilePermissions.fromString("---------"))
            val first = workspaceGit.workTree(repo)
            assertEquals(first, workspaceGit.workTree(repo), "an unchanged unreadable file reads the same")

            Files.setPosixFilePermissions(secret, PosixFilePermissions.fromString("rw-------"))
            secret.writeText("a second, longer secret\n")
            Files.setPosixFilePermissions(secret, PosixFilePermissions.fromString("---------"))
            assertTrue(workspaceGit.workTree(repo) != first, "a changed unreadable file reads differently")
        } finally {
            Files.setPosixFilePermissions(secret, PosixFilePermissions.fromString("rw-------"))
        }
    }

    @Test
    fun `bl-149 a file over the byte cap is read by its size and modified time, not its content`() {
        val capped = WorkspaceGit(hostEnv, workTreeLimits = WorkTreeLimits(fileBytes = 16))
        git("init", "-q", "-b", "main")
        commit("a.txt", "one\n", "first")
        val big = repo.resolve("big.bin")
        big.writeText("x".repeat(100))
        val time = FileTime.fromMillis(1_700_000_000_000L)
        Files.setLastModifiedTime(big, time)
        val first = capped.workTree(repo)

        big.writeText("y".repeat(100))
        Files.setLastModifiedTime(big, time)
        assertEquals(first, capped.workTree(repo), "the content past the cap is not read")

        Files.setLastModifiedTime(big, FileTime.fromMillis(1_700_000_010_000L))
        assertTrue(capped.workTree(repo) != first, "a new modified time reads differently")
    }

    @Test
    fun `bl-149 a work tree listing more entries than the cap has no fingerprint`() {
        val capped = WorkspaceGit(hostEnv, workTreeLimits = WorkTreeLimits(entries = 3))
        git("init", "-q", "-b", "main")
        commit("a.txt", "one\n", "first")
        (1..3).forEach { repo.resolve("new-$it.txt").writeText("$it\n") }
        capped.workTree(repo)
        repo.resolve("new-4.txt").writeText("4\n")

        val error = assertFailsWith<IOException> { capped.workTree(repo) }

        assertTrue("more than 3" in error.message!!, error.message)
    }

    @Test
    fun `bl-149 an edit inside a nested repository reads as a change`() {
        git("init", "-q", "-b", "main")
        commit("a.txt", "one\n", "first")
        val nested = Files.createDirectories(repo.resolve("nested"))
        git("init", "-q", "-b", "main", dir = nested)
        nested.resolve("n.txt").writeText("one\n")
        git("add", "n.txt", dir = nested)
        git("commit", "-q", "-m", "nested", dir = nested)
        val first = workspaceGit.workTree(repo)

        nested.resolve("n.txt").writeText("two\n")
        val edited = workspaceGit.workTree(repo)
        assertTrue(edited != first, "an uncommitted edit inside reads differently")

        git("commit", "-q", "-am", "nested work", dir = nested)
        assertTrue(workspaceGit.workTree(repo) != edited, "a commit inside reads differently")
    }

    @Test
    fun `bl-149 a cancelled work tree read stops its git at once`() {
        val script = folder.resolve("slow-git")
        script.writeText("#!/bin/sh\nexec sleep 30\n")
        Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwxr-xr-x"))
        val slow = WorkspaceGit(hostEnv, git = script.toString())
        val cancellation = WorkspaceGit.Cancellation()
        Thread {
            Thread.sleep(300)
            cancellation.cancel()
        }.apply { isDaemon = true }.start()
        val started = System.nanoTime()

        assertFailsWith<IOException> { slow.workTree(repo, cancellation) }

        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assertTrue(elapsedMs < 10_000, "the read took $elapsedMs ms")
        assertTrue(cancellation.cancelled)
    }

    @Test
    fun `a base already in the branch is an ancestor`() {
        val (work, base) = forked()

        assertFalse(workspaceGit.isAncestor(repo, base, work))
        git("merge", "-q", "--no-edit", base)
        assertTrue(workspaceGit.isAncestor(repo, base, git("rev-parse", "HEAD")))
        assertTrue(workspaceGit.hasCommit(repo, base))
        assertFalse(workspaceGit.hasCommit(repo, "0".repeat(40)))
    }

    @Test
    fun `a merge makes a merge commit by Loop and no planted hook runs`() {
        val (work, base) = forked()
        plantHooks()

        val merged = assertIs<WorkspaceGit.MergeOutcome.Merged>(workspaceGit.merge(repo, base, "m2-26: merge the base"))

        assertEquals(merged.head, git("rev-parse", "HEAD"))
        assertEquals("$work $base", git("log", "-1", "--format=%P"))
        assertEquals("Loop <loop@localhost>", git("log", "-1", "--format=%an <%ae>"))
        assertEquals("loop/t-1", git("rev-parse", "--abbrev-ref", "HEAD"))
        assertFalse(marker.exists(), "a hook ran: ${if (marker.exists()) marker.readText() else ""}")
    }

    @Test
    fun `a conflict is aborted and the work tree stays at its commit`() {
        val (work, base) = forked(conflict = true)
        plantHooks()

        val conflict = assertIs<WorkspaceGit.MergeOutcome.Conflict>(workspaceGit.merge(repo, base, "m2-26: merge the base"))

        assertTrue(conflict.detail.contains("b.txt"), conflict.detail)
        assertEquals(work, git("rev-parse", "HEAD"))
        assertEquals("", git("status", "--porcelain"))
        assertFalse(marker.exists(), "a hook ran")
    }

    /** The work tree, the index, `HEAD` and every ref of [repo], to show a read only call left them as they were. */
    private fun state(): List<String> =
        listOf(git("rev-parse", "HEAD"), git("status", "--porcelain"), git("ls-files", "--stage"), git("for-each-ref"))

    @Test
    fun `bl-178, merge-tree reads a clean merge and writes no work tree, index or ref`() {
        val (work, base) = forked()
        plantHooks()
        val before = state()

        assertEquals(WorkspaceGit.MergeTreeOutcome.Clean, workspaceGit.mergeTree(repo, base, work))

        assertEquals(before, state())
        assertFalse(marker.exists(), "a hook ran")
    }

    @Test
    fun `bl-178, merge-tree names the conflicted paths and leaves the workspace as it was`() {
        val (work, base) = forked(conflict = true)
        plantHooks()
        val before = state()

        val conflict = assertIs<WorkspaceGit.MergeTreeOutcome.Conflict>(workspaceGit.mergeTree(repo, base, work))

        assertEquals(listOf("b.txt"), conflict.paths)
        assertEquals("conflict in b.txt", conflict.detail)
        assertEquals(before, state())
        assertFalse(marker.exists(), "a hook ran")
    }

    @Test
    fun `bl-178, merge-tree of a commit the repository does not hold is an error, not a conflict`() {
        val (work, _) = forked()

        val error = assertFailsWith<IOException> { workspaceGit.mergeTree(repo, "0123456789".repeat(4), work) }

        assertTrue(error.message!!.startsWith("git merge-tree exited with code"), error.message)
    }

    @Test
    fun `the restore and the fingerprint run no planted hook or fsmonitor`() {
        forked()
        plantHooks()
        repo.resolve("a.txt").writeText("changed by a check\n")
        repo.resolve("new.txt").writeText("created by a check\n")

        val fingerprinter = WorkspaceFingerprinter(workspaceGit)
        fingerprinter.of(repo).getOrThrow()
        fingerprinter.restore(repo).getOrThrow()

        assertEquals("", git("status", "--porcelain"))
        assertFalse(marker.exists(), "a hook ran")
    }

    /** The commit graph files an automatic maintenance writes, to see whether one ran. */
    private fun commitGraphs(): List<String> =
        Files.list(repo.resolve(".git/objects/info")).use { files ->
            files.map { it.fileName.toString() }.filter { it.startsWith("commit-graph") }.toList()
        }

    /** [sha] once more, as a commit carrying a `gpgsig` header like the merges GitHub signs; its id. */
    private fun signed(sha: String): String {
        val body = git("cat-file", "commit", sha)
        val (headers, message) = body.split("\n\n", limit = 2).let { it[0] to it.getOrElse(1) { "" } }
        val signature =
            listOf("-----BEGIN PGP SIGNATURE-----", "", "iQEzBAABCAAdFiEEfakefakefakefakefake", "=abcd", "-----END PGP SIGNATURE-----")
        val text = headers + "\ngpgsig " + signature.joinToString("\n ") + "\n\n" + message + "\n"
        val input = folder.resolve("signed-commit.txt")
        input.writeText(text)
        return git("hash-object", "-t", "commit", "-w", input.toString())
    }

    @Test
    fun `every command also pins signatures, gpg, automatic gc and maintenance off and ignores replace refs`() {
        forked()
        val (wrapper, log) = loggingGit()
        val logged = WorkspaceGit(hostEnv, git = wrapper.toString())

        logged.head(repo)
        WorkspaceFingerprinter(logged).of(repo).getOrThrow()
        WorkspaceFingerprinter(logged).restore(repo).getOrThrow()

        val args = log.readText().lines().filter { it.startsWith("ARGS ") }
        assertTrue(args.size >= 4, "git ran ${args.size} times")
        args.forEach { line ->
            for (pin in listOf(
                "-c merge.verifySignatures=false",
                "-c gpg.program= ",
                "-c gc.auto=0",
                "-c maintenance.auto=false",
                "--no-replace-objects",
            )) {
                assertTrue(pin in line, "$pin is missing: $line")
            }
        }
    }

    @Test
    fun `a signed base tip merges with no gpg program run and no automatic maintenance`() {
        val (work, base) = forked()
        val signedBase = signed(base)
        Files.createDirectories(repo.resolve(".git/objects/info"))
        val gpg = folder.resolve("gpg.sh")
        gpg.writeText("#!/bin/sh\necho gpg \"\$@\" >> '$marker'\nexit 1\n")
        Files.setPosixFilePermissions(gpg, PosixFilePermissions.fromString("rwxr-xr-x"))
        for ((key, value) in listOf(
            "merge.verifySignatures" to "true",
            "gpg.program" to gpg.toString(),
            "gpg.ssh.program" to gpg.toString(),
            "gpg.x509.program" to gpg.toString(),
            // An automatic maintenance after the merge would write a commit graph, in the foreground.
            "maintenance.auto" to "true",
            "maintenance.autoDetach" to "false",
            "maintenance.commit-graph.enabled" to "true",
            "maintenance.commit-graph.auto" to "-1",
            "gc.auto" to "1",
            "gc.autoDetach" to "false",
        )) {
            git("config", key, value)
        }

        val merged = assertIs<WorkspaceGit.MergeOutcome.Merged>(workspaceGit.merge(repo, signedBase, "m2-26: merge the base"))

        assertFalse(marker.exists(), "the gpg program ran: ${if (marker.exists()) marker.readText() else ""}")
        assertEquals(git("rev-parse", "HEAD"), merged.head)
        assertEquals(signedBase, git("rev-parse", "HEAD^2"))
        assertEquals(emptyList(), commitGraphs(), "an automatic maintenance ran")
        assertEquals(work, git("rev-parse", "HEAD^1"))
    }

    @Test
    fun `a merge that fails without a conflicted path is an error, not a conflict, and HEAD stays`() {
        val (work, base) = forked()
        val lock = Files.createFile(repo.resolve(".git/index.lock"))

        val error = assertFailsWith<IOException> { workspaceGit.merge(repo, base, "m2-26: merge the base") }

        assertTrue(error.message!!.contains("index.lock"), error.message)
        Files.delete(lock)
        assertEquals(work, git("rev-parse", "HEAD"))
        assertEquals("", git("status", "--porcelain"))
    }

    @Test
    fun `an untracked file in the way fails the merge as an error, not a conflict`() {
        val (work, base) = forked()
        repo.resolve("c.txt").writeText("an untracked file the base also adds\n")

        val error = assertFailsWith<IOException> { workspaceGit.merge(repo, base, "m2-26: merge the base") }

        assertTrue(error.message!!.contains("c.txt") || error.message!!.contains("untracked"), error.message)
        assertEquals(work, git("rev-parse", "HEAD"))
        assertEquals("an untracked file the base also adds\n", repo.resolve("c.txt").readText())
    }

    /** bl-253: the folder of the clone workspaces of a clone mode workflow whose project is [repo]. */
    private val clonesRoot: Path = Files.createDirectories(folder.resolve("workspaces"))

    /** The command and the environment of every process a recording git starts. */
    private val started = mutableListOf<Pair<List<String>, Map<String, String>>>()

    private fun recording(roots: CloneRoots): WorkspaceGit =
        WorkspaceGit(hostEnv, clones = roots, startProcess = { builder ->
            started += builder.command().toList() to builder.environment().toMap()
            builder.start()
        })

    private val cloneMode = CloneRoots.of(CloneScope(clonesRoot, repo))

    private val pinNames = listOf(WorkspaceGit.GIT_DIR, WorkspaceGit.GIT_COMMON_DIR, WorkspaceGit.GIT_WORK_TREE)

    /** Variables a caller passes that would point git at the project. */
    private val hostileExtra =
        mapOf(
            WorkspaceGit.GIT_DIR to repo.resolve(".git").toString(),
            WorkspaceGit.GIT_COMMON_DIR to repo.resolve(".git").toString(),
            WorkspaceGit.GIT_WORK_TREE to repo.toString(),
            WorkspaceGit.NO_LAZY_FETCH to "0",
        )

    /** The processes started in [root], by its `-C`. */
    private fun startedIn(root: Path) = started.filter { (command, _) -> command.windowed(2).any { it == listOf("-C", root.toString()) } }

    @Test
    fun `bl-253 in clone mode every git in a clone workspace is pinned to it through run and stream, over the caller's variables`() {
        val clone = Files.createDirectories(clonesRoot.resolve("t-1"))
        git("init", "-q", "--initial-branch=main", dir = clone)
        val git = recording(cloneMode)

        git.run(clone, "status", extra = hostileExtra)
        git.stream(clone, listOf("status"), extra = hostileExtra) { it.readBytes() }

        val inClone = startedIn(clone)
        assertEquals(2, inClone.size, started.toString())
        inClone.forEach { (_, env) ->
            assertEquals(clone.resolve(".git").toString(), env[WorkspaceGit.GIT_DIR])
            assertEquals(clone.resolve(".git").toString(), env[WorkspaceGit.GIT_COMMON_DIR])
            assertEquals(clone.toString(), env[WorkspaceGit.GIT_WORK_TREE])
            assertEquals("1", env[WorkspaceGit.NO_LAZY_FETCH])
        }
        // The extensions.refStorage read of each check runs outside the workspace, unpinned.
        val reads = started - inClone.toSet()
        assertTrue(
            reads.isNotEmpty() &&
                reads.all { (command, env) ->
                    "--file" in command && pinNames.none { it in env }
                },
            reads.toString(),
        )
    }

    @Test
    fun `bl-253 git in the project and in an import repository gets none of the three variables`() {
        forked()
        Files.createDirectories(clonesRoot.resolve("t-1"))
        val git = recording(cloneMode)
        val dir = Files.createDirectories(folder.resolve("import"))
        val repository = dir.resolve("import.git")

        git.run(repo, "status", extra = mapOf("GIT_OPTIONAL_LOCKS" to "0"))
        git.stream(repo, listOf("log", "-1")) { it.readBytes() }
        assertEquals(0, git.run(dir, "init", "--bare", "--quiet", "--template=", repository.toString()).code)
        assertEquals(0, git.run(dir, "--git-dir=$repository", "rev-parse", "--git-dir").code)

        assertEquals(4, started.size)
        started.forEach { (command, env) -> assertTrue(pinNames.none { it in env }, "$command got $env") }
    }

    @Test
    fun `bl-253 in clone mode a refused layout runs no git and fails the call naming the path`() {
        val clone = Files.createDirectories(clonesRoot.resolve("t-1"))
        clone.resolve(".git").writeText("gitdir: ${repo.resolve(".git")}\n")
        val git = recording(cloneMode)

        val run = assertFailsWith<IOException> { git.run(clone, "status") }
        val stream = assertFailsWith<IOException> { git.stream(clone, listOf("status")) { it.readBytes() } }

        // m5-17: a `.git` file is named by the workspace path, in the fix the reason gives.
        assertTrue("git worktree remove --force $clone, " in run.message!!, run.message)
        assertTrue("git worktree remove --force $clone, " in stream.message!!, stream.message)
        assertEquals(emptyList(), started)
    }

    @Test
    fun `bl-254 in clone mode a workspace linked to the project, or the project under another name, runs no git`() {
        val link = Files.createSymbolicLink(clonesRoot.resolve("t-2"), repo)
        val git = recording(cloneMode)

        assertTrue(CloneScope(clonesRoot, repo).covers(link), "a name under the workspace root is covered, never resolved")
        val linked = assertFailsWith<IOException> { git.run(link, "status") }
        assertEquals(
            "Loop runs no git in the clone $link: the workspace $link resolves to the project folder ${repo.toRealPath()}",
            linked.message,
        )

        // The workspace root is another name for the project's parent: the workspace is no link, yet it is the project.
        val alias = Files.createSymbolicLink(folder.resolve("alias"), folder)
        val aliased = alias.resolve(repo.fileName.toString())
        val aliasMode = recording(CloneRoots.of(CloneScope(alias, repo)))
        val other = assertFailsWith<IOException> { aliasMode.run(aliased, "status") }
        assertEquals(
            "Loop runs no git in the clone $aliased: the workspace $aliased resolves to the project folder ${repo.toRealPath()}",
            other.message,
        )
        assertEquals(emptyList(), started, "no git ran in either")
        assertTrue(!CloneScope(clonesRoot, repo).covers(repo), "the project itself is never a clone workspace")
    }

    @Test
    fun `bl-253 in hooks mode a workspace gets neither the check nor the pins, whatever its git is`() {
        val worktree = Files.createDirectories(clonesRoot.resolve("t-1"))
        worktree.resolve(".git").writeText("gitdir: ${folder.resolve("nowhere")}\n")
        val git = recording(CloneRoots.NONE)

        val outcome = git.run(worktree, "status", extra = mapOf(WorkspaceGit.GIT_WORK_TREE to worktree.toString()))
        git.stream(worktree, listOf("status")) { it.readBytes() }

        assertTrue(outcome.code != 0, "git itself ran and failed on the broken gitdir: $outcome")
        assertEquals(2, started.size, "no layout read ran")
        started.forEach { (_, env) ->
            assertEquals(null, env[WorkspaceGit.GIT_DIR])
            assertEquals(null, env[WorkspaceGit.GIT_COMMON_DIR])
        }
        assertEquals(
            worktree.toString(),
            started.first().second[WorkspaceGit.GIT_WORK_TREE],
            "a caller's variable is its own in hooks mode",
        )
    }

    private companion object {
        /** The test's own git commands never run what the test plants either. */
        val TEST_PINS = listOf("-c", "core.hooksPath=/dev/null", "-c", "core.fsmonitor=false")
    }
}

private class ClosedStreamProcess : Process() {
    private val stopped = java.util.concurrent.CountDownLatch(1)
    private val reading = java.util.concurrent.CountDownLatch(2)
    val failures =
        java.util.concurrent.atomic
            .AtomicInteger()

    private fun stream() =
        object : java.io.InputStream() {
            override fun read(): Int {
                reading.countDown()
                check(stopped.await(5, java.util.concurrent.TimeUnit.SECONDS))
                failures.incrementAndGet()
                throw java.io.IOException("Stream closed")
            }
        }

    override fun getInputStream() = stream()

    override fun getErrorStream() = stream()

    override fun getOutputStream() = java.io.ByteArrayOutputStream()

    override fun waitFor(): Int {
        check(stopped.await(5, java.util.concurrent.TimeUnit.SECONDS))
        return 1
    }

    override fun waitFor(
        timeout: Long,
        unit: java.util.concurrent.TimeUnit,
    ): Boolean {
        check(reading.await(5, java.util.concurrent.TimeUnit.SECONDS))
        return false
    }

    override fun exitValue() = 1

    override fun isAlive() = stopped.count != 0L

    override fun descendants(): java.util.stream.Stream<ProcessHandle> =
        java.util.stream.Stream
            .empty()

    override fun destroy() {
        stopped.countDown()
    }

    override fun destroyForcibly(): Process {
        destroy()
        return this
    }
}
