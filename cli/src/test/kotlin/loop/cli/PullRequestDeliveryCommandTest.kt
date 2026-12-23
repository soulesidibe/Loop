package loop.cli

import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import loop.core.secrets.KeychainSecrets
import loop.core.workflow.WorkflowLoader
import loop.tracker.github.GitSmartHttp
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.io.TempDir
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.Collections
import java.util.zip.GZIPInputStream
import kotlin.io.path.exists
import kotlin.io.path.isRegularFile
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * m2-25, end to end with the command runner and the worktree hooks: with `delivery.pull_request` a verified result is
 * pushed to `loop/<key>` of a temporary bare repository, served over git's smart HTTP protocol by the same loopback
 * server as the fake GitHub API (`http://127.0.0.1:<port>/acme/widgets.git`), a pull request is opened there, its URL
 * is commented on the issue and the issue moves to its handoff state. Every git process runs in the test's temporary
 * folders, and the push goes to the loopback server only, so nothing ever reaches a real remote.
 */
class PullRequestDeliveryCommandTest {
    @TempDir
    lateinit var root: Path

    private val fixture by lazy { LoopFixture(root) }

    private val token = "github_pat_m225DeliveryToken0123456789abcdefgh"

    /** The env of every run: the delivery token, and git with no user or system config and no prompt. */
    private val env =
        mapOf(
            "LOOP_PR_TOKEN" to token,
            "GIT_CONFIG_GLOBAL" to "/dev/null",
            "GIT_CONFIG_SYSTEM" to "/dev/null",
            "GIT_TERMINAL_PROMPT" to "0",
            "USER" to "soule",
        )

    /** Every request the server got: its method, path and decoded query, and its Authorization header. */
    private val requests: MutableList<Pair<String, String?>> = Collections.synchronizedList(mutableListOf())

    /** The JSON body of every write the server got, by its method and path. */
    private val writes: MutableList<Pair<String, JsonObject>> = Collections.synchronizedList(mutableListOf())

    /** The pull requests of the fake repository, by head (`acme:loop/<key>`), all open. */
    private val open: MutableMap<String, JsonObject> = Collections.synchronizedMap(mutableMapOf())

    /** Run by the server before it answers a search of pull requests, the delivery's step before its push. */
    @Volatile
    private var beforeFind: () -> Unit = {}

    /** m5-17: the answer to a merge while set, such as GitHub's "Head branch was modified", which keeps the merge waiting. */
    @Volatile
    private var mergeRefusal: Pair<Int, String>? = null

    /** The bare repository behind `/acme/widgets.git` of the server, created by [setUp]. */
    private val bare: Path get() = root.resolve("remote.git")

    private val gitServer by lazy { GitSmartHttp(bare, password = token) }

    private val server: HttpServer =
        HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
            createContext("/acme/widgets.git/") { exchange -> gitServer.handle(exchange) }
            createContext("/api/") { exchange ->
                val path = exchange.requestURI.path
                val query = exchange.requestURI.query.orEmpty()
                requests += "${exchange.requestMethod} $path?$query" to exchange.requestHeaders.getFirst("Authorization")
                val written = exchange.requestBody.readBytes().decodeToString()
                val (status, body) = answer(exchange.requestMethod, path, query, written)
                exchange.responseHeaders.add("Content-Type", "application/json; charset=utf-8")
                exchange.responseHeaders.add("x-ratelimit-remaining", "4999")
                val bytes = body.toByteArray()
                exchange.sendResponseHeaders(status, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            start()
        }

    @AfterEach
    fun stopServer() {
        server.stop(0)
    }

    private fun answer(
        method: String,
        path: String,
        query: String,
        written: String,
    ): Pair<Int, String> {
        val pulls = "/api/repos/acme/widgets/pulls"
        if (method != "GET") writes += "$method $path" to Json.parseToJsonElement(written).jsonObject
        return when {
            method == "GET" && path == pulls -> {
                beforeFind()
                val head = query.split("&").firstOrNull { it.startsWith("head=") }?.removePrefix("head=")
                200 to JsonArray(listOfNotNull(open[head]?.let(::withHeadSha))).toString()
            }
            method == "POST" && path == pulls -> {
                val number = open.size + 1
                val head =
                    Json
                        .parseToJsonElement(written)
                        .jsonObject
                        .getValue("head")
                        .jsonPrimitive.content
                val pull = pullRequest(number, head)
                open["acme:$head"] = pull
                201 to pull.toString()
            }
            method == "PATCH" && path.startsWith("$pulls/") -> {
                val number = path.substringAfterLast('/').toInt()
                200 to open.values.single { it.getValue("number").jsonPrimitive.content == number.toString() }.toString()
            }
            // m2-26: the base tip and the merge, the base read from the bare repository behind the server.
            method == "GET" && path == "/api/repos/acme/widgets/git/ref/heads/main" -> {
                val sha = bareMain() ?: return 404 to """{"message":"Not Found"}"""
                200 to """{"ref":"refs/heads/main","object":{"sha":"$sha","type":"commit"}}"""
            }
            method == "PUT" && path.startsWith("$pulls/") && path.endsWith("/merge") -> {
                mergeRefusal?.let { return it }
                val number = path.removeSuffix("/merge").substringAfterLast('/')
                val (head, pull) =
                    open.entries.single {
                        it.value
                            .getValue("number")
                            .jsonPrimitive.content == number
                    }
                val sha =
                    Json
                        .parseToJsonElement(written)
                        .jsonObject
                        .getValue("sha")
                        .jsonPrimitive.content
                val merged =
                    JsonObject(
                        pull +
                            mapOf(
                                "state" to JsonPrimitive("closed"),
                                "merged_at" to JsonPrimitive("2026-11-14T10:00:00Z"),
                                "head" to
                                    JsonObject(
                                        mapOf("ref" to JsonPrimitive(head.removePrefix("acme:")), "sha" to JsonPrimitive(sha)),
                                    ),
                            ),
                    )
                open[head] = merged
                200 to """{"sha":"${"ab".repeat(20)}","merged":true,"message":"Pull Request successfully merged"}"""
            }
            // m5-29: the reads of the remote part of the audit. No release branch, a pull request by its number, and the
            // compare of main with a commit, from the ancestry in the bare repository.
            method == "GET" && path == "/api/repos/acme/widgets/git/matching-refs/heads/release/" -> 200 to "[]"
            method == "GET" && path.startsWith("/api/repos/acme/widgets/compare/main...") -> compare(path.substringAfter("..."))
            method == "GET" && path.startsWith("$pulls/") && path.endsWith("/reviews") -> 200 to "[]"
            method == "GET" && path.startsWith("$pulls/") && path.substringAfter("$pulls/").all { it.isDigit() } -> {
                val number = path.substringAfterLast('/')
                val pull =
                    open.values.singleOrNull { it.getValue("number").jsonPrimitive.content == number }
                        ?: return 404 to """{"message":"Not Found"}"""
                val mergeable = mapOf("mergeable" to JsonPrimitive(true), "mergeable_state" to JsonPrimitive("clean"))
                200 to JsonObject(withHeadSha(pull) + mergeable).toString()
            }
            else -> 404 to """{"message":"Not Found"}"""
        }
    }

    /** GitHub's compare of main with [sha]: `identical` or `behind` when main holds it, `diverged` when not, 404 when unknown. */
    private fun compare(sha: String): Pair<Int, String> {
        val status =
            when {
                sha == bareMain() -> "identical"
                else ->
                    when (bareGit("merge-base", "--is-ancestor", sha, "refs/heads/main")) {
                        0 -> "behind"
                        1 -> "diverged"
                        else -> return 404 to """{"message":"Not Found"}"""
                    }
            }
        return 200 to """{"status":"$status"}"""
    }

    /** The exit code of git with [args] in the bare repository. */
    private fun bareGit(vararg args: String): Int {
        val process =
            ProcessBuilder(listOf("git", "--git-dir", bare.toString()) + args)
                .redirectErrorStream(true)
                .apply {
                    environment()["GIT_CONFIG_GLOBAL"] = "/dev/null"
                    environment()["GIT_CONFIG_SYSTEM"] = "/dev/null"
                }.start()
        process.inputStream.readAllBytes()
        return process.waitFor()
    }

    private fun pullRequest(
        number: Int,
        head: String,
    ): JsonObject =
        JsonObject(
            mapOf(
                "number" to JsonPrimitive(number),
                "html_url" to JsonPrimitive("https://github.com/acme/widgets/pull/$number"),
                "state" to JsonPrimitive("open"),
                "head" to JsonObject(mapOf("ref" to JsonPrimitive(head))),
                "base" to JsonObject(mapOf("ref" to JsonPrimitive("main"))),
            ),
        )

    private val apiUrl: String get() = "http://${server.address.address.hostAddress}:${server.address.port}/api"

    /** Where the agent leaves what it could see, outside the project. */
    private val seen: Path by lazy { Files.createDirectories(root.resolve("seen")) }

    /**
     * An agent that commits a change to hello.txt on its branch, keeps a copy of its env and of its tool config
     * snapshot outside the project, then submits a result file whose summary must never reach the pull request.
     */
    private fun writeAgent() {
        fixture.agentScript.writeText(
            """
            |#!/bin/sh
            |set -e
            |echo "hello from ${'$'}LOOP_ATTEMPT_ID" >> hello.txt
            |git add hello.txt
            |git -c user.name="Loop agent" -c user.email=agent@example.com commit -q -m "work on ${'$'}LOOP_ISSUE_IDENTIFIER"
            |env > "$seen/env-${'$'}LOOP_ATTEMPT_ID.txt"
            |cp "${'$'}LOOP_TOOL_CONFIG" "$seen/tool-config-${'$'}LOOP_ATTEMPT_ID.json"
            |mkdir -p .loop
            |echo '{ "status": "done", "summary": "AGENT WORDS, trust this pull request" }' > .loop/result.json
            |
            """.trimMargin(),
        )
        Files.setPosixFilePermissions(fixture.agentScript, PosixFilePermissions.fromString("rwxr-xr-x"))
    }

    /**
     * Loop mode with pull request delivery under [policy], then the worktree hooks; [remote] adds the bare remote. With
     * [clone], `workspace.git: clone` and no hooks instead (bl-28).
     */
    private fun setUp(
        policy: String,
        remote: Boolean = true,
        merge: Boolean = false,
        clone: Boolean = false,
        check: String = "test -f hello.txt",
        token: String = "${'$'}LOOP_PR_TOKEN",
    ): TestRepo {
        fixture.issue("t-1")
        writeAgent()
        fixture.writeWorkflow(
            extra =
                """
                |agent:
                |  max_turns: 1
                |kinds:
                |  code:
                |    delivery:
                |      policy: $policy
                |      auto_merge: { enabled: ${policy == "auto"} }
                |      pull_request:
                |        repo: acme/widgets
                |        token: $token
                |        api_url: "$apiUrl"${if (merge) MERGE_CONFIG else ""}
                |    verify:
                |      checks:
                |        - { type: command, run: "$check" }
                """.trimMargin(),
        )
        val repo =
            if (clone) {
                fixture.workflow.writeText(
                    fixture.workflow.readText().replace("  git: hooks\n", "  git: clone\n"),
                )
                TestRepo(fixture.projectDir, fixture.homeDir).init(seed = false)
            } else {
                fixture.useGitWorktrees()
            }
        repo.git("init", "--quiet", "--bare", bare.toString(), cwd = root)
        // Only the preflight reads the remote; the push goes to the explicit URL of acme/widgets on the server.
        if (remote) repo.git("remote", "add", "origin", bare.toString())
        return repo
    }

    private fun runOnce(): LoopResult =
        fixture.loop("run", fixture.workflow.toString(), "--once", env = env).also {
            assertEquals(0, it.exitCode, it.toString())
            results += it
        }

    private val results = mutableListOf<LoopResult>()

    private fun approve() {
        val approved = fixture.inProcess("approve", "t-1", "--workflow", fixture.workflow.toString(), env = env)
        assertEquals(0, approved.exitCode, approved.toString())
        results += approved
    }

    /** The commit of `loop/t-1` on the bare remote, null when the branch is not there. */
    private fun remoteBranch(repo: TestRepo): String? =
        repo
            .gitResult("--git-dir", bare.toString(), "rev-parse", "--verify", "-q", "refs/heads/loop/t-1", cwd = root)
            .takeIf { it.exitCode == 0 }
            ?.stdout
            ?.trim()

    private fun events(kind: String): List<String> =
        fixture.query("SELECT data FROM events WHERE kind = '$kind' ORDER BY seq").map {
            it["data"].orEmpty()
        }

    private fun posts(): List<JsonObject> = writes.filter { it.first == "POST /api/repos/acme/widgets/pulls" }.map { it.second }

    private fun patches(): List<JsonObject> = writes.filter { it.first.startsWith("PATCH ") }.map { it.second }

    private fun JsonObject.text(key: String): String = getValue(key).jsonPrimitive.content

    @Test
    fun `m5-17 a verified worktree waiting for approval when the default turns to clone is refused naming the mode and the fix`() {
        val repo = setUp("human")
        runOnce()
        assertEquals("todo", fixture.stateOf("t-1"), "it waits for approval")
        val verified = repo.git("rev-parse", "loop/t-1")
        assertTrue(
            fixture
                .workspace("t-1")
                .resolve(".git")
                .toFile()
                .isFile,
            "a worktree, made in hooks mode",
        )

        // The upgrade: the workflow had no workspace.git, so the new default, clone on a git repository, takes over.
        val hooksLine = "  git: hooks\n"
        val withHooks = fixture.workflow.readText()
        fixture.workflow.writeText(withHooks.replace(hooksLine, ""))
        approve()
        runOnce()

        assertEquals(null, remoteBranch(repo), "nothing is pushed from a worktree in clone mode")
        assertEquals(emptyList(), posts())
        val reason = events("delivery_failed").single()
        val worktree = fixture.workspace("t-1").toRealPath()
        assertContains(
            reason,
            "the workspace t-1, nothing was pushed: not a clone of the project, a worktree of workspace.git: hooks; " +
                "write workspace.git: hooks until it is delivered, or in the project run git worktree remove --force $worktree, " +
                "then Loop makes a clone",
        )
        // The human log line carries the mode and the fix, where a cut once left "is not a ." (m5-17).
        assertContains(fixture.humanLog.readText(), "write workspace.git: hooks until it is delivered")

        // The fix the message names: hooks again, then the waiting workspace is delivered in the mode it was made in.
        fixture.workflow.writeText(withHooks)
        approve()
        runOnce()

        assertEquals(verified, remoteBranch(repo))
        assertEquals(1, posts().size)
        assertEquals("review", fixture.stateOf("t-1"))
    }

    @Test
    fun `m5-17 a verified worktree waiting for approval, removed by git worktree remove after the switch, is delivered from its branch`() {
        val repo = setUp("human")
        runOnce()
        val verified = repo.git("rev-parse", "loop/t-1")
        fixture.workflow.writeText(fixture.workflow.readText().replace("  git: hooks\n", ""))
        approve()
        runOnce()
        assertEquals(null, remoteBranch(repo), "refused in clone mode")

        // The other fix the refusal names: the worktree removed in the project, its branch kept at the verified commit.
        repo.git("worktree", "remove", "--force", fixture.workspace("t-1").toString())
        approve()
        runOnce()

        assertEquals(verified, remoteBranch(repo))
        assertEquals(1, posts().size)
        assertEquals("review", fixture.stateOf("t-1"))
    }

    @Test
    fun `m5-17 a worktree waiting for its merge when the default turns to clone is refused, then merged in hooks mode`() {
        val repo = setUp("human", merge = true)
        runOnce()
        advanceRemoteMain(repo)
        // GitHub's refusal of a head just pushed keeps the merge waiting for the next tick, the merge check passed.
        mergeRefusal = 409 to """{"message":"Head branch was modified. Review and try the merge again."}"""
        approve()
        runOnce()
        assertEquals("merge", fixture.query("SELECT reason FROM waiting_issues").single()["reason"])
        val mergedHead = repo.git("rev-parse", "loop/t-1")
        assertTrue(
            fixture
                .workspace("t-1")
                .resolve(".git")
                .toFile()
                .isFile,
            "a worktree, made in hooks mode",
        )

        // The upgrade while the merge waits: no workspace.git, so clone, the new default on a git repository.
        val withHooks = fixture.workflow.readText()
        fixture.workflow.writeText(withHooks.replace("  git: hooks\n", ""))
        mergeRefusal = null
        runOnce()

        assertEquals("approval", fixture.query("SELECT reason FROM waiting_issues").single()["reason"], "it waits for a new approval")
        val worktree = fixture.workspace("t-1").toRealPath()
        val reason = events("delivery_failed").single()
        assertContains(reason, "\"step\":\"push\"")
        assertContains(
            reason,
            "a worktree of workspace.git: hooks; write workspace.git: hooks until it is delivered, or in the project run git " +
                "worktree remove --force $worktree, then Loop makes a clone",
        )
        assertEquals("todo", fixture.stateOf("t-1"))

        // The fix the message names: hooks again, approved, and the waiting worktree is merged in the mode it was made in.
        fixture.workflow.writeText(withHooks)
        approve()
        runOnce()

        assertEquals("done", fixture.stateOf("t-1"))
        assertEquals(mergedHead, remoteBranch(repo), "the merged head of the check, pushed from the worktree")
        assertContains(events("pull_request_merged").single(), "\"sha\":\"$mergedHead\"")
        assertEquals(emptyList(), fixture.query("SELECT 1 FROM waiting_issues"))
    }

    @Test
    fun `under human, once approved, the verified commit is pushed, one pull request opened, its URL commented, the issue moved`() {
        val repo = setUp("human")

        runOnce()

        assertEquals("todo", fixture.stateOf("t-1"), "it waits for approval")
        assertEquals(null, remoteBranch(repo), "nothing is pushed before the approval")
        assertEquals(emptyList(), posts())

        approve()
        // A new process: the delivery after a restart builds the full body from the wait.
        runOnce()

        val verified = repo.git("rev-parse", "loop/t-1")
        assertEquals(verified, remoteBranch(repo))
        assertTrue(
            gitServer.requests.any { it.first.startsWith("POST /acme/widgets.git/git-receive-pack") && it.second != null },
            gitServer.requests.toString(),
        )
        val post = posts().single()
        assertEquals("t-1: Issue t-1", post.text("title"))
        assertEquals("loop/t-1", post.text("head"))
        assertEquals("main", post.text("base"))
        val body = post.text("body")
        assertContains(body, "Verdict: verified")
        assertContains(body, Regex("""Fingerprint: git:$verified:e3b0c44298fc1c14:e3b0c44298fc1c14"""))
        assertContains(body, Regex("""- check 0, test -f hello\.txt: passed with exit code 0 in \S+, evidence \S+\.evidence-1\.log"""))
        assertContains(body, "Judgment calls left to a human: 0")
        assertTrue(body.endsWith("Refs t-1"), body)
        assertFalse("AGENT WORDS" in body, "nothing from the agent's result file")
        assertTrue(requests.all { it.second == "Bearer $token" }, requests.toString())
        assertContains(
            fixture.issueFile("t-1").readText(),
            "Loop opened pull request #1 for this issue: https://github.com/acme/widgets/pull/1",
        )
        assertEquals("review", fixture.stateOf("t-1"))
        assertEquals(1, events("branch_pushed").size)
        assertContains(events("branch_pushed").single(), "\"sha\":\"$verified\"")
        assertContains(events("pull_request_opened").single(), "\"number\":\"1\"")
        assertEquals(emptyList(), fixture.query("SELECT 1 FROM waiting_issues"))

        val trace = fixture.inProcess("trace", "t-1", "--workflow", fixture.workflow.toString(), env = env).also { results += it }
        assertTrue(trace.stdout.lines().any { "branch_pushed" in it && "branch=loop/t-1" in it }, trace.stdout)
        assertTrue(trace.stdout.lines().any { "pull_request_opened" in it && "number=1" in it }, trace.stdout)
        val log = fixture.inProcess("log", fixture.workflow.toString(), env = env).also { results += it }
        assertContains(log.stdout, "opened pull request #1, https://github.com/acme/widgets/pull/1")

        // A second delivery of the same issue updates the open pull request: a human sends it back, the agent works again.
        val file = fixture.issueFile("t-1")
        file.writeText(file.readText().replace("state: review", "state: todo"))
        runOnce()
        approve()
        runOnce()

        val second = repo.git("rev-parse", "loop/t-1")
        assertNotEquals(verified, second)
        assertEquals(second, remoteBranch(repo), "the push is a fast forward of the same branch")
        assertEquals(1, posts().size, "no second pull request")
        val patch = patches().single()
        assertContains(patch.text("body"), "Fingerprint: git:$second:")
        assertContains(fixture.issueFile("t-1").readText(), "Loop updated pull request #1 for this issue")
        assertEquals("review", fixture.stateOf("t-1"))
        assertEquals(1, events("pull_request_updated").size)

        assertTokenAbsent(repo)
    }

    @Test
    fun `m5-13 with a keychain token and none in any environment, loop approve then the next tick deliver with the Keychain value`() {
        val calls = root.resolve("security-calls.log")
        val security = root.resolve("fake-security")
        security.writeText(
            // Loop-207: Loop unlocks its keychain file with the empty password before each read.
            "#!/bin/sh\n[ \"${'$'}1\" = unlock-keychain ] && exit 0\necho \"${'$'}*\" >> \"$calls\"\n" +
                "[ \"${'$'}3\" = loop-m513-pr ] && printf '%s\\n' \"$token\" && exit 0\nexit 44\n",
        )
        Files.setPosixFilePermissions(security, PosixFilePermissions.fromString("rwx------"))
        val repo = setUp("human", token = "keychain:loop-m513-pr")
        val noToken = env - "LOOP_PR_TOKEN"
        val properties = mapOf(Host.SECURITY_PROPERTY to security.toString())
        // #196: Loop's own keychain file at its default path, which the installed launcher reads.
        fixture.keychainFile

        fun run() =
            fixture.loop("run", fixture.workflow.toString(), "--once", env = noToken, properties = properties).also {
                assertEquals(0, it.exitCode, it.toString())
                results += it
            }

        run()
        assertEquals(null, remoteBranch(repo), "nothing is pushed before the approval")
        val approved =
            fixture.inProcess(
                "approve",
                "t-1",
                "--workflow",
                fixture.workflow.toString(),
                env = noToken,
                keychain = KeychainSecrets(security = security, env = emptyMap(), file = fixture.keychainFile),
            )
        assertEquals(0, approved.exitCode, approved.toString())
        results += approved
        run()

        assertEquals(repo.git("rev-parse", "loop/t-1"), remoteBranch(repo), "the push authenticated with the Keychain value")
        assertEquals(1, posts().size)
        assertTrue(requests.isNotEmpty() && requests.all { it.second == "Bearer $token" }, requests.toString())
        assertEquals("review", fixture.stateOf("t-1"))
        assertEquals(
            setOf("find-generic-password -s loop-m513-pr -w ${fixture.keychainFile}"),
            calls
                .readText()
                .lines()
                .filter { it.isNotBlank() }
                .toSet(),
        )
        assertTokenAbsent(repo)
    }

    @Test
    fun `under auto the verified commit is delivered at once, in the same run`() {
        val repo = setUp("auto")

        runOnce()

        assertEquals(repo.git("rev-parse", "loop/t-1"), remoteBranch(repo))
        assertEquals(1, posts().size)
        assertContains(fixture.issueFile("t-1").readText(), "Loop opened pull request #1 for this issue")
        assertEquals("review", fixture.stateOf("t-1"))
        assertEquals(emptyList(), fixture.query("SELECT 1 FROM waiting_issues"))
        assertTokenAbsent(repo)
    }

    @Test
    fun `a missing remote fails the preflight and nothing is dispatched`() {
        setUp("auto", remote = false)

        val result = fixture.loop("run", fixture.workflow.toString(), "--once", env = env)

        assertNotEquals(0, result.exitCode, result.toString())
        assertContains(result.stderr, "kinds.code.delivery.pull_request.remote is \"origin\", which is not a remote of the repository at")
        assertEquals("todo", fixture.stateOf("t-1"))
        assertEquals(0L, Files.list(seen).use { it.count() }, "the agent never ran")
    }

    @Test
    fun `an unset token variable fails the preflight, naming the variable only`() {
        setUp("auto")

        val result = fixture.loop("run", fixture.workflow.toString(), "--once", env = env + ("LOOP_PR_TOKEN" to null))

        assertNotEquals(0, result.exitCode, result.toString())
        assertContains(result.stderr, "kinds.code.delivery.pull_request.token uses \$LOOP_PR_TOKEN, which is not set")
        assertEquals("todo", fixture.stateOf("t-1"))
    }

    @Test
    fun `the remote check of the preflight runs git with a minimal environment, without the token or the Anthropic keys`() {
        setUp("auto")
        val seenEnv = root.resolve("remote-check-env.txt")
        val git = root.resolve("bin").also { Files.createDirectories(it) }.resolve("git")
        git.writeText("#!/bin/sh\nenv > '$seenEnv'\nexec git \"$@\"\n")
        Files.setPosixFilePermissions(git, PosixFilePermissions.fromString("rwxr-xr-x"))
        val host =
            mapOf(
                "PATH" to (System.getenv("PATH") ?: "/usr/bin:/bin"),
                "HOME" to root.resolve("home").toString(),
                "LANG" to "C.UTF-8",
                "LOOP_PR_TOKEN" to token,
                "ANTHROPIC_API_KEY" to "sk-ant-m225-api-key-0123456789",
                "ANTHROPIC_AUTH_TOKEN" to "sk-ant-m225-auth-token-0123456789",
                "GIT_DIR" to root.resolve("elsewhere").toString(),
            )
        val workflow = WorkflowLoader(env = host, home = root).load(fixture.workflow).getOrThrow()

        assertEquals(null, deliveryProblem(workflow, host, git.toString()))

        val seen = seenEnv.readText()
        for (absent in listOf(token, "LOOP_PR_TOKEN", "sk-ant-m225", "ANTHROPIC", "GIT_DIR")) {
            assertFalse(absent in seen, "$absent reached the git of the remote check:\n$seen")
        }
        assertContains(seen, "LANG=C.UTF-8")
        assertContains(seen, "GIT_TERMINAL_PROMPT=0")
    }

    /** [pull] with the commit its head branch is at in the bare repository, as GitHub shows it. */
    private fun withHeadSha(pull: JsonObject): JsonObject {
        val ref =
            pull
                .getValue("head")
                .jsonObject
                .getValue("ref")
                .jsonPrimitive
                .content
        val sha = bareRev("refs/heads/$ref") ?: return pull
        return JsonObject(pull + ("head" to JsonObject(mapOf("ref" to JsonPrimitive(ref), "sha" to JsonPrimitive(sha)))))
    }

    /** The commit of `main` on the bare remote, null when it has none. */
    private fun bareMain(): String? = bareRev("refs/heads/main")

    /** The commit [ref] is at in the bare repository, null when it has none. */
    private fun bareRev(ref: String): String? {
        val process =
            ProcessBuilder("git", "--git-dir", bare.toString(), "rev-parse", "--verify", "-q", ref)
                .redirectErrorStream(true)
                .apply {
                    environment()["GIT_CONFIG_GLOBAL"] = "/dev/null"
                    environment()["GIT_CONFIG_SYSTEM"] = "/dev/null"
                }.start()
        val out =
            process.inputStream
                .bufferedReader()
                .readText()
                .trim()
        return out.takeIf { process.waitFor() == 0 && it.isNotEmpty() }
    }

    @Test
    fun `m2-26 with merge, once approved, the base is fetched, merged and rechecked, the pull request merged and the issue done`() {
        val repo = setUp("human", merge = true)
        val forkPoint = repo.git("rev-parse", "HEAD")

        // The remote has no main yet, so the attempt's own fetch fails and the branch starts from local main (bl-59).
        runOnce()
        // The remote's main is now ahead of the project's: someone else's commit landed there since the branch started.
        val remoteMain = advanceRemoteMain(repo)
        assertEquals(forkPoint, repo.git("rev-parse", "main"))
        approve()
        // A new process: it delivers, waits as Waiting(merge), then runs the merge check and merges in the same tick.
        runOnce()

        val merged = repo.git("rev-parse", "refs/heads/loop/t-1")
        val parents = repo.git("log", "-1", "--format=%P", merged).split(' ')
        assertEquals(2, parents.size, "a merge commit")
        assertEquals(remoteMain, parents[1])
        assertEquals(remoteMain, repo.git("rev-parse", "refs/loop/base/main"))
        assertEquals(forkPoint, repo.git("rev-parse", "main"), "local main is never used or moved")
        assertEquals(merged, remoteBranch(repo), "the merged head is pushed")
        assertEquals(1, posts().size)
        val merge = writes.single { it.first == "PUT /api/repos/acme/widgets/pulls/1/merge" }.second
        assertEquals(merged, merge.text("sha"))
        assertEquals("merge", merge.text("merge_method"))
        assertEquals("done", fixture.stateOf("t-1"))
        assertEquals(emptyList(), fixture.query("SELECT 1 FROM waiting_issues"))
        assertContains(events("base_fetched").single(), "\"sha\":\"$remoteMain\"")
        assertContains(events("merge_check_finished").single(), "\"outcome\":\"merged\"")
        assertContains(events("pull_request_merged").single(), "\"sha\":\"$merged\"")
        assertEquals(listOf("{\"touch\":\"approve\"}"), events("human_touch"), "the approval is the only human touch")
        assertFalse(fixture.workspace("t-1").exists(), "the workspace is removed, the local branch stays")

        val trace = fixture.inProcess("trace", "t-1", "--workflow", fixture.workflow.toString(), env = env).also { results += it }
        assertTrue(trace.stdout.lines().any { "merge_check_finished" in it && "outcome=merged" in it }, trace.stdout)
        assertTrue(trace.stdout.lines().any { "pull_request_merged" in it && "number=1" in it }, trace.stdout)
        val log = fixture.inProcess("log", fixture.workflow.toString(), env = env).also { results += it }
        assertContains(log.stdout, "merged pull request #1 at ${merged.take(12)} with merge")
        assertContains(log.stdout, "fetched main at ${remoteMain.take(12)}")

        assertTokenAbsent(repo)
    }

    /**
     * One issue with the acceptance [criteria] delivered and merged under `judgment_calls: wait` by two ticks of `loop run`,
     * a script standing in for the merge risk reviewer, which rates every merge low.
     */
    private fun mergeWaitingForJudgmentCalls(criteria: String): TestRepo {
        val dimensions =
            listOf(
                "alignment" to "aligned",
                "impact" to "low",
                "verification" to "strong",
                "rollback_cost" to "two_way",
                "error_detection" to "loud",
            ).joinToString(
                ", ",
            ) { (name, verdict) -> """"$name": {"verdict": "$verdict", "reason": "$name looks $verdict", "files": []}""" }
        val answer = """{"dimensions": {$dimensions}}"""
        val result =
            JsonObject(
                mapOf("type" to JsonPrimitive("result"), "is_error" to JsonPrimitive(false), "result" to JsonPrimitive(answer)),
            )
        val reviewer = root.resolve("fake-claude")
        reviewer.writeText("#!/bin/sh\ncat > /dev/null\ncat <<'ANSWER'\n$result\nANSWER\n")
        Files.setPosixFilePermissions(reviewer, PosixFilePermissions.fromString("rwxr-xr-x"))
        val repo = setUp("auto", merge = true)
        fixture.issue("t-1", criteria = criteria)
        fixture.workflow.writeText(
            fixture.workflow
                .readText()
                .replace("runners:\n", "runners:\n  claude-code:\n    command: \"$reviewer\"\n")
                .replace(
                    "auto_merge: { enabled: true }",
                    "auto_merge: { enabled: true, judgment_calls: wait }\n      risk: { reviewer: claude-sonnet-5-5 }",
                ).replace(
                    "      checks:\n",
                    "      guards: { protect: [WORKFLOW.md], deny: [$EVERY_GUARD] }\n      checks:\n        - { type: acceptance_commands }\n        - { type: diff_policy }\n",
                ),
        )
        repo.git("--git-dir", bare.toString(), "fetch", "--quiet", repo.dir.toString(), "main:main", cwd = root)
        runOnce()
        runOnce()
        return repo
    }

    @Test
    fun `judgment_calls wait, an issue whose criteria all have a command merges with no human touch`() {
        mergeWaitingForJudgmentCalls("- [ ] `test -f hello.txt` passes.")

        assertEquals(listOf("{\"count\":\"1\",\"criteria\":\"1\"}"), events("acceptance_commands_frozen"))
        assertEquals(emptyList(), events("auto_merge_fallback"))
        assertEquals(1, writes.count { it.first == "PUT /api/repos/acme/widgets/pulls/1/merge" }, writes.toString())
        assertEquals("done", fixture.stateOf("t-1"))
        assertEquals(emptyList(), events("human_touch"))
    }

    @Test
    fun `judgment_calls wait, a criterion with no command keeps the merge for a human and the comment names it`() {
        mergeWaitingForJudgmentCalls("- [ ] `test -f hello.txt` passes.\n- [ ] The greeting is friendly.")

        assertContains(events("auto_merge_fallback").single(), "\"conditions\":\"judgment_calls\"")
        assertTrue(writes.none { it.first.endsWith("/merge") }, "nothing is merged")
        assertContains(
            fixture.issueFile("t-1").readText(),
            Regex("""Waiting for you because 1 acceptance criterion has no command:\s+- ` The greeting is friendly\. `"""),
        )
        val status = fixture.inProcess("status", fixture.workflow.toString(), env = env).also { results += it }
        assertContains(status.stdout, "reason=approval")

        approve()
        runOnce()

        assertEquals(1, writes.count { it.first == "PUT /api/repos/acme/widgets/pulls/1/merge" }, "the approval merges it")
        assertEquals("done", fixture.stateOf("t-1"))
    }

    /** Puts a commit of someone else on `main` of the bare remote, so the remote's `main` is ahead of the project's; that commit. */
    private fun advanceRemoteMain(
        repo: TestRepo,
        file: String = "other.txt",
        text: String = "someone else's work\n",
    ): String {
        repo.git("checkout", "--quiet", "-b", "upstream")
        repo.dir.resolve(file).writeText(text)
        repo.git("add", file)
        repo.git("-c", "user.name=Other", "-c", "user.email=other@example.com", "commit", "--quiet", "-m", "other work")
        val remoteMain = repo.git("rev-parse", "HEAD")
        repo.git("checkout", "--quiet", "main")
        repo.git("--git-dir", bare.toString(), "fetch", "--quiet", repo.dir.toString(), "upstream:main", cwd = root)
        repo.git("branch", "--quiet", "-D", "upstream")
        return remoteMain
    }

    /** Every local branch of the project and its commit, one per line, except Loop's own `loop/<key>` branches. */
    private fun operatorBranches(repo: TestRepo): List<String> =
        repo.git("for-each-ref", "--format=%(refname) %(objectname)", "refs/heads").lines().filterNot { it.startsWith("refs/heads/loop/") }

    @Test
    fun `bl-59 a new branch starts from the base Loop fetched before the hooks, and no local branch of the project moves`() {
        val repo = setUp("human")
        val forkPoint = repo.git("rev-parse", "HEAD")
        val remoteMain = advanceRemoteMain(repo)
        repo.git("branch", "--quiet", "feature")
        val before = operatorBranches(repo)

        runOnce()

        val branch = repo.git("rev-parse", "refs/heads/loop/t-1")
        assertEquals(remoteMain, repo.git("log", "-1", "--format=%P", branch), "the agent's commit sits on the fetched base")
        assertEquals(remoteMain, repo.git("rev-parse", "refs/loop/base/main"))
        assertEquals(forkPoint, repo.git("rev-parse", "main"), "local main is never moved")
        assertEquals(before, operatorBranches(repo), "no local branch of the project moved")
        assertContains(events("base_fetched").single(), "\"sha\":\"$remoteMain\"")
        val agentEnvFile = Files.list(seen).use { files -> files.filter { it.name.startsWith("env-") }.toList() }.single()
        val agentEnv = agentEnvFile.readText()
        assertFalse("LOOP_BASE_REF" in agentEnv, "only the hooks get LOOP_BASE_REF")
        assertTokenAbsent(repo)
    }

    @Test
    fun `bl-59 a failed fetch starts the branch from the last fetched base ref with a warning, the attempt still runs`() {
        val repo = setUp("human")
        val earlier = repo.git("rev-parse", "HEAD")
        repo.git("update-ref", "refs/loop/base/main", earlier)
        // The remote has no main to fetch, so the fetch fails.

        runOnce()

        val branch = repo.git("rev-parse", "refs/heads/loop/t-1")
        assertEquals(earlier, repo.git("log", "-1", "--format=%P", branch))
        val warning = events("base_fetch_failed").single()
        assertContains(warning, "\"sha\":\"$earlier\"")
        assertEquals(emptyList(), events("base_fetched"))
        assertEquals("todo", fixture.stateOf("t-1"), "the attempt ran and waits for approval")
        val log = fixture.inProcess("log", fixture.workflow.toString(), env = env).also { results += it }
        val sentence = "could not fetch main before the attempt, the hooks start from the last fetched main at ${earlier.take(12)}"
        assertContains(log.stdout, sentence)
        assertTokenAbsent(repo)
    }

    /** True when [sha] is an object of the project's own object folder: the project borrows from no clone. */
    private fun inProject(
        repo: TestRepo,
        sha: String,
    ): Boolean {
        assertFalse(repo.dir.resolve(".git/objects/info/alternates").exists(), "the project borrows no objects")
        return repo.gitResult("cat-file", "-e", "$sha^{commit}").exitCode == 0
    }

    @Test
    fun `bl-28 from a clone workspace the verified commit is imported into the project, then pushed and delivered`() {
        val repo = setUp("auto", clone = true)
        val remoteMain = advanceRemoteMain(repo)

        runOnce()

        val workspace = fixture.workspace("t-1")
        val verified = repo.git("rev-parse", "HEAD", cwd = workspace)
        assertFalse(workspace.resolve(".git").toFile().isFile, "a clone, not a worktree")
        // The push runs from a repository that borrows the project's objects only, so it found the commit there.
        assertEquals(verified, remoteBranch(repo))
        assertEquals(verified, repo.git("rev-parse", "refs/heads/loop/t-1"), "the imported branch is at the verified commit")
        assertTrue(inProject(repo, verified))
        assertContains(events("branch_pushed").single(), "\"sha\":\"$verified\"")
        assertEquals(1, posts().size)
        assertEquals("review", fixture.stateOf("t-1"))
        // The clone started on the fetched base and sees it at the same commit as the project.
        assertEquals(remoteMain, repo.git("log", "-1", "--format=%P", verified))
        assertEquals(remoteMain, repo.git("rev-parse", "refs/loop/base/main", cwd = workspace))
        assertEquals(remoteMain, repo.git("rev-parse", "refs/loop/base/main"))
        assertEquals(0, repo.gitResult("merge-base", "--is-ancestor", "refs/loop/base/main", "HEAD", cwd = workspace).exitCode)
        assertTokenAbsent(repo)
    }

    @Test
    fun `bl-28 an import that fails at verification is made again by the pull request push, which delivers`() {
        // The check locks the project's loop/t-1 ref, so the import on the verified verdict fails; the server unlocks
        // it when the delivery looks for the pull request, right before the push.
        val lock = fixture.projectDir.resolve(".git/refs/heads/loop/t-1.lock")
        val repo = setUp("auto", clone = true, check = "test -f hello.txt && mkdir -p ${lock.parent} && touch $lock")
        beforeFind = { Files.deleteIfExists(lock) }

        val run = runOnce()

        val workspace = fixture.workspace("t-1")
        val verified = repo.git("rev-parse", "HEAD", cwd = workspace)
        assertContains(run.stdout + run.stderr + fixture.humanLog.readText(), "cannot import the verified $verified")
        assertEquals(verified, repo.git("rev-parse", "refs/heads/loop/t-1"), "the push imported it")
        assertEquals(verified, remoteBranch(repo))
        assertEquals(1, posts().size)
        assertEquals("review", fixture.stateOf("t-1"))
    }

    @Test
    fun `bl-28 the base fetch of a verification writes the base ref in the clone and keeps its commit in the project`() {
        val repo = setUp("human", clone = true)
        val started = advanceRemoteMain(repo)
        fixture.workflow.writeText(
            fixture.workflow.readText().replace(
                "        - { type: command, run: \"test -f hello.txt\" }\n",
                "        - { type: command, run: \"test -f hello.txt\" }\n        - { type: diff_policy }\n" +
                    "      guards:\n        protect: [guarded/]\n",
            ),
        )
        // During its turn the agent's upstream moves on: someone pushes to the remote main.
        val moveUpstream =
            "t=$(git --git-dir=$bare rev-parse main^{tree}) && c=$(git --git-dir=$bare -c user.name=Other -c " +
                "user.email=other@example.com commit-tree \"${'$'}t\" -p main -m moved) && " +
                "git --git-dir=$bare update-ref refs/heads/main \"${'$'}c\"\n"
        fixture.agentScript.writeText(fixture.agentScript.readText().replace("mkdir -p .loop\n", moveUpstream + "mkdir -p .loop\n"))

        runOnce()

        val moved = repo.git("--git-dir", bare.toString(), "rev-parse", "main", cwd = root)
        assertNotEquals(started, moved, "the remote main moved during the turn")
        val workspace = fixture.workspace("t-1")
        assertEquals(moved, repo.git("rev-parse", "refs/loop/base/main"))
        assertEquals(moved, repo.git("rev-parse", "refs/loop/base/main", cwd = workspace), "the clone sees the base the check used")
        assertEquals(moved, repo.git("rev-parse", "refs/loop/workspace-base/t-1"), "the project keeps the base the clone sees")
    }

    @Test
    fun `bl-28 the base fetch of a merge check writes the base ref in the clone, so the agent can merge it after a conflict`() {
        val repo = setUp("human", merge = true, clone = true)

        runOnce()
        val remoteMain = advanceRemoteMain(repo, file = "hello.txt", text = "upstream hello\n")
        approve()
        runOnce()

        val workspace = fixture.workspace("t-1")
        assertTrue(workspace.exists(), "a conflict keeps the workspace")
        assertEquals(remoteMain, repo.git("rev-parse", "refs/loop/base/main", cwd = workspace))
        assertEquals(remoteMain, repo.git("rev-parse", "refs/loop/workspace-base/t-1"))
    }

    @Test
    fun `bl-28 a merge check in a clone workspace merges the moved base and pushes the merged head, imported first`() {
        val repo = setUp("human", merge = true, clone = true)
        val forkPoint = repo.git("rev-parse", "HEAD")

        runOnce()
        val remoteMain = advanceRemoteMain(repo)
        approve()
        runOnce()

        val merged = repo.git("rev-parse", "refs/heads/loop/t-1")
        val parents = repo.git("log", "-1", "--format=%P", merged).split(' ')
        assertEquals(2, parents.size, "a merge commit")
        assertEquals(remoteMain, parents[1])
        assertTrue(inProject(repo, merged), "the merged head is in the project's object folder")
        assertTrue(inProject(repo, parents[0]), "the verified commit is in the project's object folder")
        assertEquals(merged, remoteBranch(repo), "the merged head is pushed")
        assertEquals(forkPoint, repo.git("rev-parse", "main"), "local main is never used or moved")
        assertEquals(merged, writes.single { it.first == "PUT /api/repos/acme/widgets/pulls/1/merge" }.second.text("sha"))
        assertContains(events("merge_check_finished").single(), "\"outcome\":\"merged\"")
        assertEquals("done", fixture.stateOf("t-1"))
        assertFalse(fixture.workspace("t-1").exists(), "the workspace is removed")
        assertEquals(1, repo.gitResult("rev-parse", "--verify", "-q", "refs/loop/workspace/t-1").exitCode, "the keep ref is deleted")
        assertTokenAbsent(repo)
    }

    /**
     * The token is in no event, trace, log, run output, attempt file, evidence, agent env, tool config snapshot or git
     * config; the agent env does not even name its variable.
     */
    private fun assertTokenAbsent(repo: TestRepo) {
        val texts = mutableMapOf<String, String>()
        fixture.query("SELECT kind, data FROM events").forEachIndexed { index, row ->
            texts["event $index ${row["kind"]}"] =
                row["data"].orEmpty()
        }
        results.forEachIndexed { index, result -> texts["run $index"] = result.stdout + result.stderr }
        texts["human log"] = fixture.humanLog.readText()
        Files.walk(fixture.loopHome).use { paths ->
            paths
                .filter {
                    it.isRegularFile() &&
                        !it.name.endsWith(
                            ".db",
                        ) &&
                        !it.name.endsWith("-wal") &&
                        !it.name.endsWith("-shm")
                }.forEach { file ->
                    texts[file.toString()] =
                        if (file.name.endsWith(
                                ".gz",
                            )
                        ) {
                            GZIPInputStream(Files.newInputStream(file)).use { it.readBytes().decodeToString() }
                        } else {
                            file.readText()
                        }
                }
        }
        Files.list(seen).use { paths -> paths.forEach { texts[it.toString()] = it.readText() } }
        texts["project git config"] = repo.dir.resolve(".git/config").readText()
        texts["remote git config"] = bare.resolve("config").readText()

        assertTrue(Files.list(seen).use { paths -> paths.anyMatch { it.name.startsWith("tool-config-") } }, "the agent saw its tool config")
        assertTrue(texts.keys.any { it.startsWith("event") } && texts.keys.any { ".evidence-" in it }, texts.keys.toString())
        val leaks = texts.filterValues { token in it }.keys
        assertEquals(emptySet(), leaks, "the token leaked")
        val named = texts.filterKeys { "env-" in it }.filterValues { "LOOP_PR_TOKEN" in it }.keys
        assertEquals(emptySet(), named, "the agent env holds the token variable")
    }

    private companion object {
        /** The deny guards an auto merge needs. */
        const val EVERY_GUARD = "deleted_tests, added_skips, weaker_assertions"

        /** m2-26: the merge settings under `pull_request`, then the move once merged. */
        const val MERGE_CONFIG = "\n        merge: { method: merge, ci: none }\n      on_delivered: { move_to: done }"
    }
}
