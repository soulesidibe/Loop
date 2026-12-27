package loop.core.workspace

import loop.api.IsolatedGit
import loop.core.verify.WorkspaceGit
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Unit tests for [SwiftPackageCopies] and [GitHubPackageFetch]: mirroring pinned GitHub SwiftPM packages from
 * `Package.resolved` on the base branch, refusing unsafe URLs and symlinks, avoiding re-downloads, and keeping
 * `gitconfig` updated across multiple projects.
 */
class SwiftPackageCopiesTest {
    @TempDir
    lateinit var root: Path

    private val isolatedGit = WorkspaceGit(IsolatedGit.env())

    private fun packagesDir(): Path = root.resolve("loop-tools/packages")

    /** Creates a local git repository with one commit (and optional tag) and returns (repoDir, commitSha). */
    private fun upstreamRepo(
        name: String,
        tag: String? = null,
        extraCommit: Boolean = false,
    ): Pair<Path, List<String>> {
        val dir = root.resolve("upstreams/$name").createDirectories()
        runGit(dir, "init", "-q", "-b", "main")
        runGit(dir, "config", "user.name", "Probe")
        runGit(dir, "config", "user.email", "probe@example.com")
        dir.resolve("README.md").writeText("hello $name\n")
        runGit(dir, "add", ".")
        runGit(dir, "commit", "-q", "-m", "initial")
        val first = runGit(dir, "rev-parse", "HEAD").trim()
        if (tag != null) runGit(dir, "tag", tag)
        val commits = mutableListOf(first)
        if (extraCommit) {
            dir.resolve("README.md").writeText("hello $name v2\n")
            runGit(dir, "add", ".")
            runGit(dir, "commit", "-q", "-m", "second")
            commits += runGit(dir, "rev-parse", "HEAD").trim()
        }
        return dir to commits
    }

    /** Creates a project git repository on `main` committing [files]. */
    private fun projectRepo(
        name: String,
        vararg files: Pair<String, String>,
    ): Path {
        val dir = root.resolve("projects/$name").createDirectories()
        runGit(dir, "init", "-q", "-b", "main")
        runGit(dir, "config", "user.name", "Probe")
        runGit(dir, "config", "user.email", "probe@example.com")
        for ((relative, content) in files) {
            val path = dir.resolve(relative)
            path.parent.createDirectories()
            path.writeText(content)
        }
        runGit(dir, "add", ".")
        runGit(dir, "commit", "-q", "-m", "commit")
        return dir
    }

    /** A test [SwiftPackageCopies.GitFetch] that fetches the pinned commit alone, as the real one does, from local upstream repos keyed by `owner/repo` (lowercased). */
    private class LocalFetch(
        private val upstreams: Map<String, Path>,
        private val onFetch: (SwiftPackageCopies.Pin) -> Unit = {},
    ) : SwiftPackageCopies.GitFetch {
        val calls = mutableListOf<String>()

        override fun fetch(
            pin: SwiftPackageCopies.Pin,
            bareRepo: Path,
        ) {
            onFetch(pin)
            val key = "${pin.normalizedOwner}/${pin.normalizedRepo}"
            synchronized(calls) { calls += "$key@${pin.revision}" }
            val source = upstreams[key] ?: throw IOException("no upstream configured for $key")
            runGit(
                bareRepo,
                "--git-dir",
                bareRepo.toString(),
                "fetch",
                "-q",
                "--no-tags",
                source.toString(),
                pin.revision,
            )
        }
    }

    @Test
    fun `two pins give two bare copies and a gitconfig, and a second prepare downloads nothing`() {
        val (repoA, commitsA) = upstreamRepo("kit-a", tag = "1.2.3")
        val (repoB, commitsB) = upstreamRepo("kit-b", tag = "v2.0.0")
        val resolved =
            """
            {
              "pins": [
                {
                  "identity": "kit-a",
                  "kind": "remoteSourceControl",
                  "location": "https://github.com/Acme/Kit-A.git",
                  "state": { "revision": "${commitsA[0]}", "version": "1.2.3" }
                },
                {
                  "identity": "kit-b",
                  "kind": "remoteSourceControl",
                  "location": "https://github.com/Acme/Kit-B",
                  "state": { "revision": "${commitsB[0]}", "version": "2.0.0" }
                }
              ],
              "version": 2
            }
            """.trimIndent()
        val project = projectRepo("app", "Package.resolved" to resolved)
        val fetch = LocalFetch(mapOf("acme/kit-a" to repoA, "acme/kit-b" to repoB))
        val copies = SwiftPackageCopies(packagesDir(), fetch, git = isolatedGit)

        val first = assertNotNull(copies.prepare(project, "main"))
        assertEquals(2, first.copies.size)
        assertTrue(first.copies.all { it.outcome == SwiftPackageCopies.Outcome.FETCHED }, first.copies.toString())
        assertEquals(2, fetch.calls.size)
        val gitConfig = assertNotNull(first.gitConfig)
        assertTrue(gitConfig.exists())
        val configText = gitConfig.readText()
        assertTrue("insteadOf = https://github.com/Acme/Kit-A.git" in configText, configText)
        assertFalse("insteadOf = https://github.com/Acme/Kit-A\n" in configText, "SwiftPM asks for the pinned form only")
        assertTrue("insteadOf = https://github.com/acme/kit-a.git" in configText, configText)
        assertTrue("insteadOf = https://github.com/Acme/Kit-B\n" in configText, configText)

        // Verify git using the generated gitconfig resolves both https://github.com URLs locally with no network.
        val probe =
            runGit(
                root,
                "ls-remote",
                "https://github.com/Acme/Kit-A.git",
                extraEnv = mapOf("GIT_CONFIG_GLOBAL" to gitConfig.toString(), "GIT_CONFIG_NOSYSTEM" to "1"),
            )
        assertTrue(commitsA[0] in probe, probe)
        assertTrue("refs/tags/1.2.3" in probe, probe)
        assertTrue("refs/tags/v1.2.3" in probe, probe)

        // Second prepare: both pins are already present, so zero downloads happen.
        val second = assertNotNull(copies.prepare(project, "main"))
        assertTrue(second.copies.isEmpty(), second.copies.toString())
        assertEquals(2, fetch.calls.size)
        assertEquals(gitConfig, second.gitConfig)
    }

    @Test
    fun `a changed Package resolved in the working tree gives no download`() {
        val (repoA, commitsA) = upstreamRepo("kit-a", tag = "1.0.0")
        val (repoEvil, commitsEvil) = upstreamRepo("evil", tag = "1.0.0")
        val committed =
            """
            {
              "pins": [
                {
                  "identity": "kit-a",
                  "kind": "remoteSourceControl",
                  "location": "https://github.com/acme/kit-a.git",
                  "state": { "revision": "${commitsA[0]}", "version": "1.0.0" }
                }
              ],
              "version": 2
            }
            """.trimIndent()
        val project = projectRepo("app-dirty", "Package.resolved" to committed)
        // Mutate Package.resolved in the working tree (simulating an agent edit).
        project.resolve("Package.resolved").writeText(
            """
            {
              "pins": [
                {
                  "identity": "evil",
                  "kind": "remoteSourceControl",
                  "location": "https://github.com/attacker/evil.git",
                  "state": { "revision": "${commitsEvil[0]}", "version": "1.0.0" }
                }
              ],
              "version": 2
            }
            """.trimIndent(),
        )

        val fetch = LocalFetch(mapOf("acme/kit-a" to repoA, "attacker/evil" to repoEvil))
        val prepared = assertNotNull(SwiftPackageCopies(packagesDir(), fetch, git = isolatedGit).prepare(project, "main"))

        assertEquals(listOf("acme/kit-a@${commitsA[0]}"), fetch.calls)
        assertEquals(1, prepared.copies.size)
        assertFalse(packagesDir().resolve("github.com/attacker/evil.git").exists())
    }

    @Test
    fun `addresses with another host, user info, explicit port, file scheme, query, fragment, or traversal are refused`() {
        val sha = "0123456789abcdef0123456789abcdef01234567"
        val badLocations =
            listOf(
                "https://gitlab.com/acme/kit.git",
                "https://evil.github.com/acme/kit.git",
                "https://github.com.evil.com/acme/kit.git",
                "http://github.com/acme/kit.git",
                "file:///tmp/kit.git",
                "ssh://git@github.com/acme/kit.git",
                "git@github.com:acme/kit.git",
                "https://user@github.com/acme/kit.git",
                "https://user:pass@github.com/acme/kit.git",
                "https://github.com:443/acme/kit.git",
                "https://github.com:8443/acme/kit.git",
                "https://github.com/acme/kit.git?ref=main",
                "https://github.com/acme/kit.git#frag",
                "https://github.com/acme/%2e%2e/kit.git",
                "https://github.com/acme/../kit.git",
                "https://github.com/acme/kit/extra.git",
                "https://github.com/acme",
                "https://github.com/acme/kit\u00e9.git",
            )
        val pinsJson =
            badLocations
                .mapIndexed { idx, loc ->
                    """{"identity":"p$idx","kind":"remoteSourceControl","location":"$loc","state":{"revision":"$sha","version":"1.0.0"}}"""
                }.joinToString(",")
        val project = projectRepo("app-bad-urls", "Package.resolved" to """{"pins":[$pinsJson],"version":2}""")
        val fetch = LocalFetch(emptyMap())

        val prepared = assertNotNull(SwiftPackageCopies(packagesDir(), fetch, git = isolatedGit).prepare(project, "main"))

        assertTrue(fetch.calls.isEmpty(), "no fetch should run for refused URLs: ${fetch.calls}")
        assertEquals(badLocations.size, prepared.copies.size)
        assertTrue(prepared.copies.all { it.outcome == SwiftPackageCopies.Outcome.SKIPPED }, prepared.copies.toString())
        assertNull(prepared.gitConfig)
    }

    @Test
    fun `invalid revisions and non-hex strings are refused`() {
        assertTrue(SwiftPackageCopies.parsePin("https://github.com/acme/kit.git", "-upload-pack=evil").isFailure)
        assertTrue(SwiftPackageCopies.parsePin("https://github.com/acme/kit.git", "abc123").isFailure)
        assertTrue(SwiftPackageCopies.parsePin("https://github.com/acme/kit.git", "z".repeat(40)).isFailure)
        assertTrue(SwiftPackageCopies.parsePin("https://github.com/stephencelis/SQLite.swift.git", "a".repeat(40)).isSuccess)
    }

    @Test
    fun `parses version 1 Package resolved and nested Xcode project Package resolved`() {
        val (repoA, commitsA) = upstreamRepo("v1-kit", tag = "1.0.0")
        val v1 =
            """
            {
              "object": {
                "pins": [
                  {
                    "package": "V1Kit",
                    "repositoryURL": "https://github.com/acme/v1-kit.git",
                    "state": { "branch": null, "revision": "${commitsA[0]}", "version": "1.0.0" }
                  }
                ]
              },
              "version": 1
            }
            """.trimIndent()
        val project =
            projectRepo(
                "xcode-app",
                "App.xcodeproj/project.xcworkspace/xcshareddata/swiftpm/Package.resolved" to v1,
            )
        val fetch = LocalFetch(mapOf("acme/v1-kit" to repoA))

        val prepared = assertNotNull(SwiftPackageCopies(packagesDir(), fetch, git = isolatedGit).prepare(project, "main"))

        assertEquals(1, prepared.copies.size)
        assertEquals(SwiftPackageCopies.Outcome.FETCHED, prepared.copies.single().outcome)
        assertTrue(packagesDir().resolve("github.com/acme/v1-kit.git/HEAD").exists())
    }

    @Test
    fun `updating an existing repo to a new revision fetches the new commit and keeps multiple projects in gitconfig`() {
        val (repoA, commitsA) = upstreamRepo("kit-a")
        val (repoB, commitsB) = upstreamRepo("kit-b")
        val fetch = LocalFetch(mapOf("acme/kit-a" to repoA, "acme/kit-b" to repoB))
        val copies = SwiftPackageCopies(packagesDir(), fetch, git = isolatedGit)

        val p1 =
            projectRepo(
                "proj1",
                "Package.resolved" to
                    """{"pins":[{"identity":"a","kind":"remoteSourceControl","location":"https://github.com/acme/kit-a.git","state":{"revision":"${commitsA[0]}","branch":"main"}}],"version":2}""",
            )
        val p2 =
            projectRepo(
                "proj2",
                "Package.resolved" to
                    """{"pins":[{"identity":"b","kind":"remoteSourceControl","location":"https://github.com/acme/kit-b.git","state":{"revision":"${commitsB[0]}","version":"1.0.0"}}],"version":2}""",
            )
        copies.prepare(p1, "main")
        val second = assertNotNull(copies.prepare(p2, "main"))
        val configText = assertNotNull(second.gitConfig).readText()
        assertTrue("kit-a.git" in configText, configText)
        assertTrue("kit-b.git" in configText, configText)

        // Add a new commit upstream after the first mirror, then advance p1 to it on main.
        repoA.resolve("README.md").writeText("hello kit-a v2\n")
        runGit(repoA, "add", ".")
        runGit(repoA, "commit", "-q", "-m", "second")
        val secondCommit = runGit(repoA, "rev-parse", "HEAD").trim()

        p1.resolve("Package.resolved").writeText(
            """{"pins":[{"identity":"a","kind":"remoteSourceControl","location":"https://github.com/acme/kit-a.git","state":{"revision":"$secondCommit","branch":"main"}}],"version":2}""",
        )
        runGit(p1, "add", "Package.resolved")
        runGit(p1, "commit", "-q", "-m", "bump")
        val third = assertNotNull(copies.prepare(p1, "main"))
        assertEquals(1, third.copies.size)
        assertEquals(SwiftPackageCopies.Outcome.FETCHED, third.copies.single().outcome)
        assertEquals(secondCommit, third.copies.single().revision)
    }

    @Test
    fun `a failed first fetch leaves no repo and backs off within retryAfter`() {
        val sha = "1234567890abcdef1234567890abcdef12345678"
        val project =
            projectRepo(
                "app-fail",
                "Package.resolved" to
                    """{"pins":[{"identity":"missing","kind":"remoteSourceControl","location":"https://github.com/acme/missing.git","state":{"revision":"$sha","version":"1.0.0"}}],"version":2}""",
            )
        val attempts = AtomicInteger(0)
        val copies =
            SwiftPackageCopies(
                packagesDir(),
                fetch = { _, _ ->
                    attempts.incrementAndGet()
                    throw IOException("network unreachable")
                },
                retryAfter = Duration.ofMinutes(15),
                git = isolatedGit,
            )

        val first = assertNotNull(copies.prepare(project, "main"))
        assertEquals(SwiftPackageCopies.Outcome.FAILED, first.copies.single().outcome)
        assertFalse(packagesDir().resolve("github.com/acme/missing.git").exists())

        val second = assertNotNull(copies.prepare(project, "main"))
        assertEquals(SwiftPackageCopies.Outcome.SKIPPED, second.copies.single().outcome)
        assertEquals(1, attempts.get())
    }

    @Test
    fun `concurrent prepares for the same pin fetch once`() {
        val (repoA, commitsA) = upstreamRepo("kit-concurrent", tag = "1.0.0")
        val project =
            projectRepo(
                "app-concurrent",
                "Package.resolved" to
                    """{"pins":[{"identity":"a","kind":"remoteSourceControl","location":"https://github.com/acme/kit-concurrent.git","state":{"revision":"${commitsA[0]}","version":"1.0.0"}}],"version":2}""",
            )
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val fetch =
            LocalFetch(mapOf("acme/kit-concurrent" to repoA)) {
                entered.countDown()
                release.await(5, TimeUnit.SECONDS)
            }
        val copies = SwiftPackageCopies(packagesDir(), fetch, git = isolatedGit)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val f1 = pool.submit<SwiftPackageCopies.Prepared?> { copies.prepare(project, "main") }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val f2 = pool.submit<SwiftPackageCopies.Prepared?> { copies.prepare(project, "main") }
            Thread.sleep(100)
            release.countDown()
            val results = listOfNotNull(f1.get(15, TimeUnit.SECONDS), f2.get(15, TimeUnit.SECONDS))
            assertEquals(1, fetch.calls.size)
            assertEquals(listOf(SwiftPackageCopies.Outcome.FETCHED), results.flatMap { it.copies }.map { it.outcome })
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `refuses a symlink at packagesDir`() {
        val (repoA, commitsA) = upstreamRepo("kit-link", tag = "1.0.0")
        val project =
            projectRepo(
                "app-link",
                "Package.resolved" to
                    """{"pins":[{"identity":"a","kind":"remoteSourceControl","location":"https://github.com/acme/kit-link.git","state":{"revision":"${commitsA[0]}","version":"1.0.0"}}],"version":2}""",
            )
        val target = root.resolve("real-target").createDirectories()
        val linkedPackages = root.resolve("linked-packages")
        Files.createSymbolicLink(linkedPackages, target)
        val fetch = LocalFetch(mapOf("acme/kit-link" to repoA))

        val prepared = assertNotNull(SwiftPackageCopies(linkedPackages, fetch, git = isolatedGit).prepare(project, "main"))

        assertEquals(SwiftPackageCopies.Outcome.FAILED, prepared.copies.single().outcome)
        assertTrue(
            "link" in
                prepared.copies
                    .single()
                    .reason
                    .orEmpty(),
            prepared.copies.toString(),
        )
        assertTrue(fetch.calls.isEmpty())
    }

    @Test
    fun `refuses a symlink at the path of a repo`() {
        val (repo, commits) = upstreamRepo("kit")
        val project = projectRepo("repo-link", "Package.resolved" to pinned("https://github.com/acme/kit.git", commits[0]))
        val target = root.resolve("elsewhere.git")
        runGit(root, "init", "-q", "--bare", target.toString())
        Files.createSymbolicLink(packagesDir().resolve("github.com/acme").createDirectories().resolve("kit.git"), target)
        val fetch = LocalFetch(mapOf("acme/kit" to repo))

        val prepared = assertNotNull(SwiftPackageCopies(packagesDir(), fetch, git = isolatedGit).prepare(project, "main"))

        assertEquals(SwiftPackageCopies.Outcome.FAILED, prepared.copies.single().outcome)
        assertTrue(
            "is a link" in
                prepared.copies
                    .single()
                    .reason
                    .orEmpty(),
            prepared.copies.toString(),
        )
        assertTrue(fetch.calls.isEmpty())
    }

    @Test
    fun `a commit an interrupted fetch left without its files is fetched again`() {
        val (upstream, commits) = upstreamRepo("acme/kit.git")
        val project = projectRepo("partial", "Package.resolved" to pinned("https://github.com/acme/kit.git", commits[0]))
        val git = gitServing()
        SwiftPackageCopies(packagesDir(), GitHubPackageFetch(git = git), git = isolatedGit).prepare(project, "main")
        val mirror = packagesDir().resolve("github.com/acme/kit.git")

        upstream.resolve("README.md").writeText("bumped\n")
        runGit(upstream, "commit", "-qam", "bump")
        val bumped = runGit(upstream, "rev-parse", "HEAD").trim()
        // What a killed fetch of a small pack leaves: the commit alone, with neither its tree nor its file.
        val commit = root.resolve("commit").also { it.writeText(runGit(upstream, "cat-file", "commit", bumped)) }
        assertEquals(bumped, runGit(mirror, "hash-object", "-w", "--literally", "-t", "commit", commit.toString()).trim())
        project.resolve("Package.resolved").writeText(pinned("https://github.com/acme/kit.git", bumped, "1.1.0"))
        runGit(project, "commit", "-qam", "bump")

        val copies = SwiftPackageCopies(packagesDir(), GitHubPackageFetch(git = git), git = isolatedGit)
        val prepared = assertNotNull(copies.prepare(project, "main"))

        assertEquals(listOf(SwiftPackageCopies.Outcome.FETCHED), prepared.copies.map { it.outcome }, prepared.copies.toString())
        assertEquals("bumped\n", runGit(mirror, "show", "refs/tags/1.1.0:README.md"))
    }

    @Test
    fun `a small fetch is kept as one pack, so a killed one leaves no part of it`() {
        val (_, commits) = upstreamRepo("acme/kit.git")
        val project = projectRepo("pack", "Package.resolved" to pinned("https://github.com/acme/kit.git", commits[0]))
        SwiftPackageCopies(packagesDir(), GitHubPackageFetch(git = gitServing()), git = isolatedGit).prepare(project, "main")

        val counted = runGit(packagesDir().resolve("github.com/acme/kit.git"), "count-objects", "-v").lines()
        assertTrue("count: 0" in counted && "packs: 1" in counted, counted.toString())
    }

    @Test
    fun `ignores a symlink Package resolved committed in git`() {
        val sha = "1234567890abcdef1234567890abcdef12345678"
        val dir = root.resolve("projects/symlink-resolved").createDirectories()
        runGit(dir, "init", "-q", "-b", "main")
        runGit(dir, "config", "user.name", "Probe")
        runGit(dir, "config", "user.email", "probe@example.com")
        dir.resolve("other.json").writeText(
            """{"pins":[{"identity":"a","kind":"remoteSourceControl","location":"https://github.com/acme/kit.git","state":{"revision":"$sha"}}],"version":2}""",
        )
        Files.createSymbolicLink(dir.resolve("Package.resolved"), Path.of("other.json"))
        runGit(dir, "add", ".")
        runGit(dir, "commit", "-q", "-m", "commit")
        val fetch = LocalFetch(emptyMap())

        assertNull(SwiftPackageCopies(packagesDir(), fetch, git = isolatedGit).prepare(dir, "main"))
        assertTrue(fetch.calls.isEmpty())
    }

    /** A git that serves `https://github.com/<owner>/<repo>.git` from `upstreams/<owner>/<repo>`, for the real fetch. */
    private fun gitServing(): String {
        val script = root.resolve("git-serving-upstreams")
        val upstreams = "file://${root.resolve("upstreams").toRealPath()}/"
        script.writeText(
            "#!/bin/sh\nexec git -c protocol.file.allow=always -c 'url.$upstreams.insteadOf=https://github.com/' \"\$@\"\n",
        )
        script.toFile().setExecutable(true)
        return script.toString()
    }

    private fun pinned(
        location: String,
        revision: String,
        version: String = "1.0.0",
    ) =
        """{"pins":[{"identity":"a","kind":"remoteSourceControl","location":"$location","state":{"revision":"$revision","version":"$version"}}],"version":2}"""

    @Test
    fun `a bumped pin reaches the clone SwiftPM keeps, since the real fetch brings the whole history`() {
        val (upstream, commits) = upstreamRepo("acme/kit.git", extraCommit = true)
        runGit(upstream, "config", "uploadpack.allowAnySHA1InWant", "true")
        val copies = SwiftPackageCopies(packagesDir(), GitHubPackageFetch(git = gitServing()), git = isolatedGit)
        val project = projectRepo("bump", "Package.resolved" to pinned("https://github.com/acme/kit.git", commits[0], "1.0.0"))
        val first = assertNotNull(copies.prepare(project, "main"))
        assertEquals(listOf(SwiftPackageCopies.Outcome.FETCHED), first.copies.map { it.outcome }, first.copies.toString())
        val mirror = packagesDir().resolve("github.com/acme/kit.git")
        val client = root.resolve("client.git")
        runGit(root, "clone", "-q", "--mirror", "file://$mirror", client.toString())

        project.resolve("Package.resolved").writeText(pinned("https://github.com/acme/kit.git", commits[1], "1.1.0"))
        runGit(project, "commit", "-qam", "bump")
        val second = assertNotNull(copies.prepare(project, "main"))
        assertEquals(listOf(SwiftPackageCopies.Outcome.FETCHED), second.copies.map { it.outcome }, second.copies.toString())

        assertEquals("false", runGit(mirror, "rev-parse", "--is-shallow-repository").trim())
        runGit(client, "remote", "update", "-p")
        assertEquals(commits[1], runGit(client, "rev-parse", "refs/tags/1.1.0^{commit}").trim())
    }

    @Test
    fun `a pin with no dot git keeps the repositories whose names start with its name`() {
        val (repo, commits) = upstreamRepo("nio")
        val project = projectRepo("prefix", "Package.resolved" to pinned("https://github.com/Acme/nio", commits[0]))
        val copies = SwiftPackageCopies(packagesDir(), LocalFetch(mapOf("acme/nio" to repo)), git = isolatedGit)
        val config = assertNotNull(assertNotNull(copies.prepare(project, "main")).gitConfig)

        fun resolved(url: String) =
            runGit(root, "ls-remote", "--get-url", url, extraEnv = mapOf("GIT_CONFIG_GLOBAL" to config.toString())).trim()

        val mirror = "file://${packagesDir().toRealPath().resolve("github.com/acme/nio.git")}"
        assertEquals(mirror, resolved("https://github.com/Acme/nio"))
        for (other in listOf("nio-ssl.git", "nio-ssl", "nioUI", "nio2.git", "nio_x", "nio.swift.git")) {
            assertEquals("https://github.com/Acme/$other", resolved("https://github.com/Acme/$other"))
        }
    }

    @Test
    fun `nothing is mirrored in a folder the sandbox may write`() {
        val (repo, commits) = upstreamRepo("kit")
        val project = projectRepo("writable", "Package.resolved" to pinned("https://github.com/acme/kit.git", commits[0]))
        val fetch = LocalFetch(mapOf("acme/kit" to repo))
        val copies = SwiftPackageCopies(packagesDir(), fetch, git = isolatedGit)
        val link = Files.createSymbolicLink(root.resolve("link"), root.resolve("loop-tools").createDirectories())

        for (writable in listOf(root, packagesDir(), packagesDir().resolve("github.com"), link)) {
            val prepared = assertNotNull(copies.prepare(project, "main", writable = listOf(writable)))
            assertEquals(SwiftPackageCopies.Outcome.SKIPPED, prepared.copies.single().outcome, "$writable")
            assertTrue(
                "sandbox.writable" in
                    prepared.copies
                        .single()
                        .reason
                        .orEmpty(),
                prepared.copies.toString(),
            )
            assertNull(prepared.gitConfig)
        }
        assertTrue(fetch.calls.isEmpty())
        assertNotNull(assertNotNull(copies.prepare(project, "main", writable = listOf(root.resolve("caches")))).gitConfig)
    }

    @Test
    fun `the user info of a refused URL is in no outcome`() {
        val sha = "0123456789abcdef0123456789abcdef01234567"
        val project =
            projectRepo(
                "secret",
                "Package.resolved" to pinned("https://me:hunter2@github.com/acme/kit.git", sha),
                "b/Package.resolved" to pinned("https://hunter2@github.com/acme/kit/x y.git", sha),
            )

        val prepared = assertNotNull(SwiftPackageCopies(packagesDir(), LocalFetch(emptyMap()), git = isolatedGit).prepare(project, "main"))

        assertEquals(2, prepared.copies.size)
        assertFalse("hunter2" in prepared.copies.toString(), prepared.copies.toString())
    }

    @Test
    fun `a Package resolved that cannot be read is a failure, and the others still count`() {
        val (repo, commits) = upstreamRepo("kit")
        val project =
            projectRepo(
                "unreadable",
                "a/Package.resolved" to "<<<<<<< not json",
                "b/Package.resolved" to " ".repeat(SwiftPackageCopies.MAX_RESOLVED_BYTES + 1),
                "c/Package.resolved" to pinned("https://github.com/acme/kit.git", commits[0]),
            )
        val copies = SwiftPackageCopies(packagesDir(), LocalFetch(mapOf("acme/kit" to repo)), git = isolatedGit)

        val prepared = assertNotNull(copies.prepare(project, "main"))
        assertEquals(listOf("failed", "failed", "fetched"), prepared.copies.map { it.outcome.value }, prepared.copies.toString())
        assertTrue("a/Package.resolved" in prepared.copies[0].reason.orEmpty())
        assertTrue("larger than" in prepared.copies[1].reason.orEmpty())

        val noBase = assertNotNull(copies.prepare(project, "no-such-ref"))
        assertEquals(SwiftPackageCopies.Outcome.FAILED, noBase.copies.single().outcome)
    }

    @Test
    fun `no new fetch starts once the time budget is used up, and a copy in place still counts`() {
        val (repo, commits) = upstreamRepo("kit")
        val project = projectRepo("budget", "Package.resolved" to pinned("https://github.com/acme/kit.git", commits[0]))
        val fetch = LocalFetch(mapOf("acme/kit" to repo))
        val late = SwiftPackageCopies(packagesDir(), fetch, budget = Duration.ZERO, git = isolatedGit)

        assertEquals(
            SwiftPackageCopies.Outcome.SKIPPED,
            assertNotNull(late.prepare(project, "main")).copies.single().outcome,
        )
        assertTrue(fetch.calls.isEmpty())
        SwiftPackageCopies(packagesDir(), fetch, git = isolatedGit).prepare(project, "main")
        val present = assertNotNull(late.prepare(project, "main"))
        assertTrue(present.copies.isEmpty(), present.copies.toString())
        assertNotNull(present.gitConfig)
    }

    @Test
    fun `an interrupt stops the pins after it`() {
        val sha = "0123456789abcdef0123456789abcdef01234567"
        val project =
            projectRepo(
                "interrupted",
                "a/Package.resolved" to pinned("https://github.com/acme/one.git", sha),
                "b/Package.resolved" to pinned("https://github.com/acme/two.git", sha),
            )
        val calls = AtomicInteger(0)
        val copies =
            SwiftPackageCopies(packagesDir(), fetch = { _, _ ->
                calls.incrementAndGet()
                throw InterruptedException()
            }, git = isolatedGit)

        assertFailsWith<InterruptedException> { copies.prepare(project, "main") }
        assertEquals(1, calls.get())
    }

    @Test
    fun `a copy another loop run placed meanwhile at another commit gets the pinned commit too`() {
        val (repo, commits) = upstreamRepo("kit", extraCommit = true)
        val project = projectRepo("race", "Package.resolved" to pinned("https://github.com/acme/kit.git", commits[1], "2.0.0"))
        val placed = packagesDir().resolve("github.com/acme/kit.git")
        val fetch =
            LocalFetch(mapOf("acme/kit" to repo)) {
                if (!placed.exists()) {
                    runGit(root, "init", "-q", "--bare", placed.toString())
                    runGit(placed, "fetch", "-q", repo.toString(), "${commits[0]}:refs/tags/1.0.0")
                }
            }

        val prepared = assertNotNull(SwiftPackageCopies(packagesDir(), fetch, git = isolatedGit).prepare(project, "main"))

        assertEquals(SwiftPackageCopies.Outcome.FETCHED, prepared.copies.single().outcome, prepared.copies.toString())
        assertEquals(commits[1], runGit(placed, "rev-parse", "refs/tags/2.0.0").trim())
        assertEquals(commits[0], runGit(placed, "rev-parse", "refs/tags/1.0.0").trim())
    }

    @Test
    fun `an attempt that waited for a failed fetch does not start it again`() {
        val sha = "1234567890abcdef1234567890abcdef12345678"
        val project = projectRepo("waited", "Package.resolved" to pinned("https://github.com/acme/kit.git", sha))
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val calls = AtomicInteger(0)
        val copies =
            SwiftPackageCopies(packagesDir(), fetch = { _, _ ->
                calls.incrementAndGet()
                entered.countDown()
                release.await(5, TimeUnit.SECONDS)
                throw IOException("network unreachable")
            }, git = isolatedGit)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val first = pool.submit<SwiftPackageCopies.Prepared?> { copies.prepare(project, "main") }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val second = pool.submit<SwiftPackageCopies.Prepared?> { copies.prepare(project, "main") }
            Thread.sleep(100)
            release.countDown()
            val outcomes = listOf(first, second).map { assertNotNull(it.get(15, TimeUnit.SECONDS)).copies.single().outcome }
            assertEquals(listOf(SwiftPackageCopies.Outcome.FAILED, SwiftPackageCopies.Outcome.SKIPPED), outcomes)
            assertEquals(1, calls.get())
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `GitHubPackageFetch locks git to https only with hooks, fsmonitor, and credentials disabled`() {
        val fetcher = GitHubPackageFetch(mapOf("PATH" to "/usr/bin", "GITHUB_TOKEN" to "secret-token"))
        val cmd = fetcher.command(listOf("fetch"))
        assertTrue("core.hooksPath=/dev/null" in cmd, cmd.toString())
        assertTrue("core.fsmonitor=false" in cmd, cmd.toString())
        assertTrue("credential.helper=" in cmd, cmd.toString())
        assertTrue("protocol.allow=never" in cmd, cmd.toString())
        assertTrue("protocol.https.allow=always" in cmd, cmd.toString())
        val env = GitHubPackageFetch.minimalEnv(mapOf("PATH" to "/usr/bin", "GITHUB_TOKEN" to "secret-token"))
        assertFalse("GITHUB_TOKEN" in env)
        assertEquals("0", env["GIT_TERMINAL_PROMPT"])
        assertEquals("/dev/null", env["GIT_CONFIG_GLOBAL"])
    }

    companion object {
        internal fun runGit(
            dir: Path,
            vararg args: String,
            extraEnv: Map<String, String> = emptyMap(),
        ): String {
            val pb = ProcessBuilder(listOf("git") + args.toList()).directory(dir.toFile()).redirectErrorStream(true)
            pb.environment().apply {
                keys.removeIf { it.startsWith("GIT_") }
                put("GIT_TERMINAL_PROMPT", "0")
                put("GIT_CONFIG_NOSYSTEM", "1")
                put("GIT_CONFIG_GLOBAL", "/dev/null")
                putAll(extraEnv)
            }
            val process = pb.start()
            val out = process.inputStream.bufferedReader().readText()
            val code = process.waitFor()
            check(code == 0) { "git ${args.joinToString(" ")} failed ($code): $out" }
            return out
        }
    }
}
