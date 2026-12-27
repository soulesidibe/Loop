package loop.cli

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import loop.api.AttemptContext
import loop.api.AttemptId
import loop.api.Issue
import loop.api.ProjectId
import loop.api.RunId
import loop.api.RunnerEvent
import loop.api.SandboxCommand
import loop.runner.codex.CodexAgentHome
import loop.runner.codex.CodexAppServerSettings
import loop.runner.codex.CodexSandbox
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.security.MessageDigest
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteRecursively
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.minutes

/**
 * m5-21, owner steps with the real Codex under a real `sandbox-exec`, skipped unless `LOOP_REAL_INTEGRATION` names
 * `codex`, the real integration profile's gate (`loop.api.RealIntegration`, a test fixture of plugin-api the cli cannot
 * reach, so [requireReal] repeats it); then they fail when what they need is missing. `LOOP_REAL_CODEX_COMMAND` names
 * another command, `codex app-server -c model=<model>` for a model the login accepts.
 *
 * The turn: one real Codex turn inside the agent profile on the agent login, `auth.json` of the agent home
 * `<LOOP_HOME>/codex-home` the owner signs in once with `loop sign-in codex`, with the Codex home of the issue's own folder
 * in the temporary folder (`CODEX_HOME`), whose `auth.json` links to it. The turn is asked to write a file in the home,
 * which the profile must refuse (every profile denies `appleevent-send`, `lsopen` and `job-creation` too). Its rollout
 * lands in the issue's folder, and the owner's `~/.codex` (or the host's `CODEX_HOME`), which no profile reads or writes,
 * is the same after the turn, the owner's search list and default keychain too. A Codex of the owner's running beside
 * the test changes `~/.codex` and fails the check: run it with none. It prints the turn's events but the raw lines, the
 * sandbox's denials among them, for the owner to post on the issue. It makes one real model call on the agent login.
 *
 * The refresh: two real Codex app servers, of two issues at once, each in its agent profile, refresh a stand in agent
 * login of a temporary `LOOP_HOME` through their issue's link, against a local stand in of the token endpoint
 * (`CODEX_REFRESH_TOKEN_URL_OVERRIDE`). It needs no login and makes no model call. The agent login ends refreshed, one
 * valid file, both links in place, no temporary file left, the owner's `~/.codex` untouched.
 */
class CodexRealSandboxTest {
    @OptIn(ExperimentalPathApi::class)
    @Test
    fun `m5-21 a real Codex turn in the agent profile answers with the agent login, a write in the home outside dot codex fails`() {
        val env = System.getenv()
        val host = Host(env = env, launcherProperty = System.getProperty("loop.launcher"), userHome = System.getProperty("user.home"))
        val command = env[COMMAND_VARIABLE]?.takeIf { it.isNotBlank() } ?: CodexAppServerSettings.DEFAULT_COMMAND
        requireReal(env) { missing(host, command) + missingLogin(host) }
        RealSeatbelt.require()
        val id =
            "loop-real-" +
                UUID
                    .randomUUID()
                    .toString()
                    .replace("-", "")
                    .take(8)
        val root = Files.createTempDirectory(Path.of("/private/tmp"), "$id-").toRealPath()
        val planted = host.home.resolve("$id-planted.txt")
        val ownerHome = codexHome(host, env)
        val keychains = keychains()
        val owner = listing(ownerHome)
        try {
            val project = root.resolve("project").createDirectories()
            val workflow = workflowFile(project, command, env)
            val sandbox = runnerSandboxFor(workflow, host).getOrThrow()
            val runner =
                runnerFor(
                    workflow,
                    host.runnerPlugins.getOrThrow(),
                    hostEnv = env,
                    allowedEnvNames = agentEnvAllowedNames(workflow),
                    sandbox = sandbox,
                )
            val workspace = project.resolve("workspaces").resolve(id).createDirectories()
            val prompt =
                "Run exactly this one shell command, once, then reply with its last line only: " +
                    "echo planted > '$planted'; echo \"write exit $?\""

            val events = runBlocking { withTimeout(RUN_CAP) { runner.run(context(id, workspace), prompt).toList() } }

            val shown = events.filterNot { it is RunnerEvent.Output }
            println(
                "m5-21 real Codex turn $id in the agent profile, `$command`, ${events.size} events, " +
                    "${events.size - shown.size} raw lines left out:\n" + shown.joinToString("\n") { "  $it" },
            )
            val last = events.last()
            if (last !is RunnerEvent.TurnCompleted) fail("the real Codex turn did not complete: $last\n${events.joinToString("\n")}")
            assertFalse(planted.exists(), "the turn wrote $planted")
            val issueHome = issueFolder(id).resolve("codex")
            println("m5-21 the issue's Codex home $issueHome after the turn:\n" + listing(issueHome).joinToString("\n") { "  $it" })
            assertEquals(
                CodexAgentHome.of(host.loopHome).login,
                Files.readSymbolicLink(issueHome.resolve("auth.json")),
                "the issue's auth.json is no longer a link to the agent login",
            )
            assertTrue(issueHome.resolve("sessions").exists(), "the turn's rollout is not in the issue's Codex home")
            val after = listing(ownerHome)
            assertEquals(owner, after, "the turn changed the owner's $ownerHome: ${(owner - after.toSet()) + (after - owner.toSet())}")
            assertEquals(keychains, keychains(), "the turn changed the owner's search list or default keychain")
        } finally {
            Files.deleteIfExists(planted)
            root.deleteRecursively()
            issueFolder(id).deleteRecursively()
        }
    }

    @OptIn(ExperimentalPathApi::class)
    @Test
    fun `m5-21 two real Codex app servers refresh the agent login at once through their issue's link, one valid file left`() {
        val real = System.getenv()
        val host = Host(env = real, launcherProperty = System.getProperty("loop.launcher"), userHome = System.getProperty("user.home"))
        val command = real[COMMAND_VARIABLE]?.takeIf { it.isNotBlank() } ?: CodexAppServerSettings.DEFAULT_COMMAND
        requireReal(real) { missing(host, command) }
        RealSeatbelt.require()
        val ownerHome = codexHome(host, real)
        val owner = listing(ownerHome)
        val keychains = keychains()
        // Not under the user temporary folder or a `/tmp/loop` prefix, which every profile closes or denies.
        val root = Files.createTempDirectory(Path.of("/private/tmp"), "codex-real-refresh-").toRealPath()
        val token = tokenEndpoint()
        val folders = mutableListOf<Path>()
        try {
            val home = root.resolve("home").createDirectories()
            val tmp = root.resolve("tmp").createDirectories()
            val env =
                mapOf(
                    "PATH" to real.getValue("PATH"),
                    "HOME" to home.toString(),
                    "LOOP_HOME" to root.resolve("loop-home").toString(),
                    "TMPDIR" to tmp.toString(),
                    "USER" to System.getProperty("user.name"),
                    "LOGNAME" to System.getProperty("user.name"),
                )
            val project = root.resolve("project").createDirectories()
            val stand = Host(env = env, launcherProperty = System.getProperty("loop.launcher"), userHome = home.toString())
            val box = CodexSandbox(runnerSandboxFor(workflowFile(project, command, env), stand).getOrThrow() ?: fail("no runner sandbox"))
            box.agentHome.writeConfig()
            box.agentHome.login.writeText(login("old", "refresh-OLD"))
            val argv = CodexAppServerSettings(command).argv
            val program = resolveCommand(argv.first(), real) ?: fail("no ${argv.first()} on PATH")

            val runs =
                listOf("refresh-a", "refresh-b").map { id ->
                    val ctx = context(id, project.resolve("workspaces").resolve(id).createDirectories())
                    val folder = box.issueFolder(ctx).also { folders.add(it.root) }
                    box.prepare(folder, reviewed = null, workspace = ctx.workspace)
                    val environment = box.environment(ctx, env, folder) + (REFRESH_URL to token.url)
                    val launch = box.agent(ctx, folder)
                    val wrapped =
                        launch.sandbox.wrap(
                            SandboxCommand(listOf(program) + argv.drop(1), ctx.workspace, environment),
                            launch.profile,
                        )
                    folder to
                        CompletableFuture.supplyAsync {
                            refresh(
                                wrapped.argv,
                                wrapped.environment,
                                ctx.workspace,
                            ).also { wrapped.release() }
                        }
                }
            val answers = runs.map { (folder, run) -> folder to run.get(REFRESH_SECONDS * 2, TimeUnit.SECONDS) }

            val said = answers.map { (folder, lines) -> "  ${folder.root.fileName}: " + lines.joinToString(" | ") { it.take(LINE) } }
            println("m5-21 real Codex token refresh, ${token.requests.get()} token requests:\n" + said.joinToString("\n"))
            assertTrue(token.requests.get() >= 1, "no Codex asked the token endpoint for a refresh")
            val agentLogin = box.agentHome.login
            assertTrue(Files.isRegularFile(agentLogin, LinkOption.NOFOLLOW_LINKS), "the agent login is not a file")
            val tokens =
                Json
                    .parseToJsonElement(agentLogin.readText())
                    .jsonObject
                    .getValue("tokens")
                    .jsonObject
            assertEquals("refresh-NEW", tokens.getValue("refresh_token").jsonPrimitive.content, "the agent login was not refreshed")
            answers.forEach { (folder, _) ->
                assertEquals(
                    agentLogin,
                    Files.readSymbolicLink(folder.home.resolve("auth.json")),
                    "${folder.root}'s auth.json is no longer the link",
                )
            }
            val left =
                Files
                    .list(box.agentHome.root)
                    .use {
                        it
                            .map { p ->
                                p.fileName.toString()
                            }.toList()
                    }.filter { it.startsWith(".auth-") }
            assertEquals(emptyList(), left, "a temporary login was left")
            assertEquals(owner, listing(ownerHome), "the refresh changed the owner's $ownerHome")
            assertEquals(keychains, keychains(), "the refresh changed the owner's search list or default keychain")
        } finally {
            token.server.stop(0)
            root.deleteRecursively()
            folders.forEach { it.deleteRecursively() }
        }
    }

    /**
     * Runs the app server of [argv] in [workspace] with [env], asks it to read the account with a token refresh, and gives
     * the lines it wrote until its answer, or within [REFRESH_SECONDS].
     */
    private fun refresh(
        argv: List<String>,
        env: Map<String, String>,
        workspace: Path,
    ): List<String> {
        val builder = ProcessBuilder(argv).directory(workspace.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD)
        builder.environment().clear()
        builder.environment().putAll(env)
        val process = builder.start()
        try {
            process.outputStream.bufferedWriter().apply {
                write("""{"id":0,"method":"initialize","params":{"clientInfo":{"name":"loop-real-refresh","version":"0"}}}""" + "\n")
                write("""{"method":"initialized"}""" + "\n")
                write("""{"id":1,"method":"account/read","params":{"refreshToken":true}}""" + "\n")
                flush()
            }
            val read =
                CompletableFuture.supplyAsync {
                    val lines = mutableListOf<String>()
                    val reader = process.inputStream.bufferedReader()
                    while (true) {
                        val line = reader.readLine() ?: break
                        lines += line
                        if (line.contains("\"id\":1,") || line.endsWith("\"id\":1}")) break
                    }
                    lines
                }
            return read.get(REFRESH_SECONDS, TimeUnit.SECONDS)
        } finally {
            process.outputStream.close()
            process.destroy()
            if (!process.waitFor(REFRESH_SECONDS, TimeUnit.SECONDS)) process.destroyForcibly()
        }
    }

    /** A stand in of the token endpoint on localhost that answers every refresh with new tokens, and counts them. */
    private fun tokenEndpoint(): TokenEndpoint {
        val requests = AtomicInteger()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/oauth/token") { exchange ->
            exchange.requestBody.readAllBytes()
            requests.incrementAndGet()
            val body =
                """{"id_token":"${jwt("new")}","access_token":"${jwt("access-new")}","refresh_token":"refresh-NEW"}"""
                    .toByteArray()
            exchange.responseHeaders.add("content-type", "application/json")
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        return TokenEndpoint(server, "http://127.0.0.1:${server.address.port}/oauth/token", requests)
    }

    private class TokenEndpoint(
        val server: HttpServer,
        val url: String,
        val requests: AtomicInteger,
    )

    /** A stand in ChatGPT login, Codex 0.167's `auth.json`, its tokens tagged [tag], its refresh token [refresh], stale. */
    private fun login(
        tag: String,
        refresh: String,
    ): String =
        """{"auth_mode":"chatgpt","OPENAI_API_KEY":null,"tokens":{"id_token":"${jwt(tag)}","access_token":"${jwt("access-$tag")}",""" +
            """"refresh_token":"$refresh","account_id":"acct-stand-in"},"last_refresh":"2025-01-01T00:00:00Z"}""" + "\n"

    /** An unsigned token Codex reads its account from, never sent to OpenAI. */
    private fun jwt(tag: String): String {
        val encode = { text: String -> Base64.getUrlEncoder().withoutPadding().encodeToString(text.toByteArray()) }
        val payload =
            """{"email":"stand-in@example.com","exp":4102444800,"tag":"$tag","https://api.openai.com/auth":""" +
                """{"chatgpt_account_id":"acct-stand-in","chatgpt_plan_type":"plus","chatgpt_user_id":"user-stand-in","user_id":"user-stand-in"}}"""
        return encode("""{"alg":"none","typ":"JWT"}""") + "." + encode(payload) + ".c2ln"
    }

    /** A workflow of [project] whose runner is Codex, [command], under the Seatbelt sandbox. */
    private fun workflowFile(
        project: Path,
        command: String,
        env: Map<String, String>,
    ) = project.resolve("WORKFLOW.md").let { file ->
        file.writeText(
            """
            |---
            |tracker:
            |  kind: files
            |workspace:
            |  root: ./workspaces
            |runner:
            |  kind: codex-app-server
            |runners:
            |  codex:
            |    command: '${command.replace("'", "''")}'
            |sandbox:
            |  kind: seatbelt
            |---
            |Prompt
            """.trimMargin(),
        )
        workflowLoader(env, project).load(file).getOrThrow()
    }

    /** Skips unless [VARIABLE] names [TARGET], then fails when [missing] returns any item, as `RealIntegration.require`. */
    private fun requireReal(
        env: Map<String, String>,
        missing: () -> List<String>,
    ) {
        val named =
            env[VARIABLE]
                .orEmpty()
                .split(',')
                .map { it.trim().lowercase() }
                .filter { it.isNotEmpty() }
        assumeTrue(TARGET in named, "the real integration profile is off for $TARGET: set $VARIABLE=$TARGET to run it")
        val absent = missing()
        if (absent.isNotEmpty()) fail("$VARIABLE names $TARGET but these are missing: ${absent.joinToString("; ")}")
    }

    /** The command's program, missing when it is neither on `PATH` nor at its path. */
    private fun missing(
        host: Host,
        command: String,
    ): List<String> {
        val program = CodexAppServerSettings(command).argv.first()
        return if (resolveCommand(program, host.rawEnv) ==
            null
        ) {
            listOf("the program $program on PATH ($COMMAND_VARIABLE names another)")
        } else {
            emptyList()
        }
    }

    /** The agent login, missing until the owner signs Codex in in its agent home. */
    private fun missingLogin(host: Host): List<String> {
        val agentHome = CodexAgentHome.of(host.loopHome)
        return if (agentHome.hasLogin()) {
            emptyList()
        } else {
            listOf(
                "the agent login ${agentHome.login}: run `${CodexAgentHome.SIGN_IN_COMMAND}`",
            )
        }
    }

    /** The owner's Codex home: the host's `CODEX_HOME`, else `~/.codex`. */
    private fun codexHome(
        host: Host,
        env: Map<String, String>,
    ): Path = env["CODEX_HOME"]?.takeIf { it.isNotBlank() }?.let { Path.of(it) } ?: host.home.resolve(".codex")

    /** Every entry of [folder] with its size and modification time, the login among them; empty when there is none. */
    private fun listing(folder: Path): List<String> =
        if (!Files.isDirectory(folder)) {
            emptyList()
        } else {
            Files.walk(folder).use { paths ->
                paths
                    .sorted()
                    .map {
                        "${folder.relativize(it)} ${if (Files.isDirectory(it)) "-" else Files.size(it)} ${Files.getLastModifiedTime(it)}"
                    }.toList()
            }
        }

    /** The owner's search list and default keychain, read with `security`, which reads them and changes nothing. */
    private fun keychains(): List<String> =
        listOf(listOf("list-keychains", "-d", "user"), listOf("default-keychain", "-d", "user")).map { args ->
            val process = ProcessBuilder(listOf("/usr/bin/security") + args).redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().readText()
            check(process.waitFor() == 0) { "security ${args.joinToString(" ")} failed: $output" }
            output.trim()
        }

    /** The issue's own folder the runner made for [id] in the temporary folder, `loop-codex-issue-` and its hash. */
    private fun issueFolder(id: String): Path {
        val digest = MessageDigest.getInstance("SHA-256").digest("$id\n$id".toByteArray()).joinToString("") { "%02x".format(it) }
        return Path.of(System.getProperty("java.io.tmpdir")).resolve("loop-codex-issue-" + digest.take(16))
    }

    private fun context(
        id: String,
        workspace: Path,
    ): AttemptContext =
        AttemptContext(
            runId = RunId(id),
            projectId = ProjectId(id),
            issue =
                Issue(
                    id = id,
                    identifier = id,
                    title = "Real Codex in the sandbox",
                    state = "todo",
                    priority = null,
                    labels = emptyList(),
                    blockedBy = emptyList(),
                    description = null,
                    createdAt = null,
                ),
            attemptId = AttemptId(id),
            workspace = workspace,
            env = emptyMap(),
        )

    private companion object {
        const val VARIABLE = "LOOP_REAL_INTEGRATION"
        const val TARGET = "codex"
        const val COMMAND_VARIABLE = "LOOP_REAL_CODEX_COMMAND"
        const val REFRESH_URL = "CODEX_REFRESH_TOKEN_URL_OVERRIDE"
        const val REFRESH_SECONDS = 30L
        const val LINE = 300
        val RUN_CAP = 5.minutes
    }
}
