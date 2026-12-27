package loop.cli

import com.github.ajalt.clikt.core.CliktCommand
import com.github.ajalt.clikt.testing.CliktCommandTestResult
import loop.tracker.github.BranchRules
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.name
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Loop-641: the question of `loop init` on GitHub notifications, end to end with [FakeGitHubApp]: the App made, taken or
 * kept, the settings that the new file gets, and every way back to the token. Each file passes the startup checks of `loop
 * run`.
 */
internal class InitGitHubAppTest : InitCommandFixture() {
    private val question = "Let Loop merge" to "Let GitHub notify you when Loop needs you, yes, no or existing [yes]: "
    private val github = FakeGitHubApp()

    /** The login of `gh`, null when it is missing, signed out or slow. */
    private var ghLogin: String? = null
    private var pressReturn = false
    private val security by lazy { FakeSecurity.write(root.resolve("fake-keychain").createDirectories()) }
    private val apps: Path get() = loopHome.resolve("github-apps")

    private fun tools(
        installTimeout: Duration = 10.seconds,
        timeout: Duration = 20.seconds,
    ) = GitHubAppTools(
        github.transport,
        github.browser,
        timeout,
        installTimeout,
        installEvery = 1.milliseconds,
        returnPressed = { pressReturn },
        login = { ghLogin },
    )

    /** Init at a terminal on a project of [owner], with a no to auto merge on macOS, then [answers]. */
    private fun ask(
        vararg answers: String,
        owner: String = "octocat",
        osName: String = MAC,
        args: List<String> = listOf("--force"),
        env: Map<String, String> = emptyMap(),
        terminal: Boolean = true,
        tools: GitHubAppTools = tools(),
        doctor: ((Host) -> CliktCommand)? = null,
        /** Whether a sentence that Loop breaks at the width is one line in the result. */
        joined: Boolean = true,
    ): CliktCommandTestResult {
        project(owner)
        github.appOwner = owner
        val others = if ("--yes" in args) emptyList() else listOf("", "", "", if (osName == MAC) "no" else "pull-request")
        val stdin = (others + answers).joinToString("\n")
        val result =
            init(
                *args.toTypedArray(),
                osName = osName,
                stdin = stdin,
                env = env,
                security = security,
                terminal = terminal,
                gitHubApp = tools,
                doctor = doctor,
            )
        github.awaitBrowser()
        assertEquals(0, result.statusCode, result.output)
        assertFalse(github.pem.lines()[1] in result.output + written(), "the key is shown")
        return if (joined) result.joined() else result
    }

    /** A Go project, whose check asks nothing more, with a remote of [owner]. */
    private fun project(owner: String) {
        files("go.mod" to "module example.com/widgets\n\ngo 1.24\n")
        if (!project.resolve(".git").exists()) gitRepository("git@github.com:$owner/widgets.git")
    }

    private fun assertToken(osName: String = MAC) {
        val reference = if (osName == MAC) "keychain:github-token" else "\$GITHUB_TOKEN"
        assertContains(written(), "    token: $reference\n")
        assertContains(written(), "        token: $reference\n")
        assertFalse("app_client_id" in written(), written())
        assertFalse("channel:" in written(), written())
    }

    private fun assertApp(
        key: String = "keychain:github-app-loop-octocat",
        approvers: String = "octocat",
        osName: String = MAC,
    ) {
        val text = written()
        assertContains(text, "    app_client_id: Iv23liExample\n")
        assertContains(text, "    app_private_key: $key\n")
        assertContains(text, "  approvers: [$approvers]\n")
        assertFalse(Regex("""(?m)^\s*token:""").containsMatchIn(text), text)
        val host = host(osName, mapOf("LOOP_GITHUB_APP_KEY" to github.pem), security)
        val checks = StartupChecks(host, loop.core.template.TemplateEngine())
        checks.load(host.workflowLoader(), workflow).exceptionOrNull()?.let { throw AssertionError("$it\n$text", it) }
    }

    /** A file from before that names an App with [key], for `--force`. */
    private fun before(
        key: String = "keychain:github-app-loop-octocat",
        repo: String = "octocat/widgets",
        approvers: String? = "[alice, bob]",
        more: String = "",
    ) {
        project
        val channel = approvers?.let { "channel:\n  approvers: $it\n" }.orEmpty()
        workflow.writeText(
            "---\ntracker:\n  kind: github\n  provider:\n    repo: $repo\n    app_client_id: Iv23liExample\n" +
                "    app_private_key: $key\n$more$channel---\nPrompt\n",
        )
    }

    private fun storeKey() {
        val keychain = host(MAC, security = security).keychain
        keychain.create().getOrThrow()
        keychain
            .store(
                "github-app-loop-octocat",
                github.pem
                    .lines()
                    .filter { "-----" !in it }
                    .joinToString(""),
            ).getOrThrow()
    }

    // Yes.

    @Test
    fun `yes makes the App, waits for its installation and writes it with the owner as approver`() {
        github.notInstalledFor = 2

        val result = ask("", "")

        assertContains(result.stdout, question.second)
        assertTrue(result.stdout.indexOf(question.first) < result.stdout.indexOf(question.second), result.output)
        assertContains(
            result.stdout,
            "Now install the App loop-octocat on octocat/widgets at https://github.com/apps/loop-octocat/installations/new",
        )
        assertContains(result.stdout, "The App loop-octocat is installed on octocat/widgets.")
        assertContains(result.stdout, "Loop posts as loop-octocat[bot], and notifies @octocat.")
        assertFalse("GitHub token" in result.stdout, result.output)
        assertFalse("Install the GitHub App" in result.stdout, result.output)
        assertApp()
        assertEquals(302, github.callbackStatus)
        assertTrue(github.asked.none { "access_tokens" in it }, "no installation token is made: ${github.asked}")
    }

    @Test
    fun `yes explains each step on GitHub, and no page opens before Enter`() {
        val end = ask("yes")

        val steps =
            listOf(
                "What you do on GitHub",
                "1. Create the App. Loop has filled in the name, loop-octocat.",
                "You set no permission: Loop asks for the ones that it needs.",
                "They are read and write for issues, pull requests, contents; read for actions, metadata.",
                "2. Install the App.",
                "Choose Only select repositories, select widgets, and click Install.",
                "3. Come back here.",
                "Press Enter to open GitHub, or type token to go on with your token: ",
            ).map { step -> end.stdout.indexOf(step).also { assertTrue(it >= 0, "$step is missing: ${end.output}") } }
        assertEquals(steps.sorted(), steps)
        assertContains(end.stdout, "No answer. So Loop posts with your token")
        assertToken()

        val token = ask("yes", "what", "token")
        assertContains(token.stdout, "Press Enter, or type token.")
        assertContains(token.stdout, "No App was made. So Loop posts with your token")
        assertToken()
        assertEquals(emptyList(), github.opened)
        assertFalse(apps.exists() && Files.list(apps).use { it.findAny().isPresent }, "no App was kept")

        val opened = ask("yes", "")
        assertTrue(opened.stdout.indexOf("Press Enter to open GitHub") < opened.stdout.indexOf("Opened http://127.0.0.1"), opened.output)
        assertEquals(1, github.opened.size)
    }

    @Test
    fun `the page that installs an App of before opens only after Enter, and later leaves it for later`() {
        ask("yes", "")
        Files.delete(workflow)
        github.opened.clear()
        github.notInstalledFor = Int.MAX_VALUE

        for (answers in listOf(listOf("yes", "yes"), listOf("yes", "yes", "what", "later"))) {
            val result = ask(*answers.toTypedArray())
            assertContains(result.stdout, "If octocat has the App already, add widgets to its repositories, and click Save.")
            assertContains(result.stdout, "Press Enter to open this page, or type later to install the App later: ")
            assertContains(result.stdout, "The App is not installed on octocat/widgets yet.")
            assertEquals(emptyList(), github.opened)
            assertApp()
            Files.delete(workflow)
        }

        github.notInstalledFor = 2
        assertContains(ask("yes", "yes", "").stdout, "The App loop-octocat is installed on octocat/widgets.")
        assertEquals(listOf("https://github.com/apps/loop-octocat/installations/new"), github.opened)
    }

    @Test
    fun `over SSH and with no-browser Loop gives the links, and asks for no Enter where it opens nothing`() {
        val ssh = mapOf("SSH_CONNECTION" to "192.0.2.1 50000 192.0.2.2 22")
        val short = tools(timeout = 200.milliseconds, installTimeout = 50.milliseconds)
        val made = ask("yes", "", "token", env = ssh, tools = short)
        assertContains(made.stdout, "Press Enter to get the link, or type token to go on with your token: ")
        assertContains(made.stdout, "  ssh -L ")
        assertEquals(emptyList(), github.opened)

        ask("yes", "")
        github.opened.clear()
        github.notInstalledFor = Int.MAX_VALUE
        for ((env, args) in listOf(ssh to listOf("--force"), emptyMap<String, String>() to listOf("--force", "--no-browser"))) {
            Files.delete(workflow)
            val saved = ask("yes", "yes", env = env, args = args, tools = short)
            assertContains(
                saved.stdout,
                "Now install the App loop-octocat on octocat/widgets at https://github.com/apps/loop-octocat/installations/new",
            )
            assertFalse("Press Enter to open" in saved.stdout, saved.output)
            assertEquals(emptyList(), github.opened)
            assertApp()
        }
    }

    @Test
    fun `auto merge with an App has no token either`() {
        project("octocat")

        val result =
            init(stdin = "\n\n\nyes\nyes\n", security = security, terminal = true, gitHubApp = tools())

        assertEquals(0, result.statusCode, result.output)
        assertContains(written(), "policy: auto\n")
        assertApp()
    }

    @Test
    fun `on Linux the key goes to a file, and the last lines print the export and no token step`() {
        // Not joined, since a line to copy that Loop breaks is a defect.
        val result = ask("yes", "", osName = LINUX, joined = false)

        val file = apps.resolve("loop-octocat.pem")
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)))
        assertContains(result.stdout, "\n  export LOOP_GITHUB_APP_KEY=\"$(cat \"$file\")\"\n")
        assertFalse("GITHUB_TOKEN" in result.stdout, result.output)
        assertApp(key = "\$LOOP_GITHUB_APP_KEY", osName = LINUX)
    }

    @Test
    fun `the real doctor ends with the Notifications line, on with an App and off with a token, before the key is exported`() {
        val doctor = { host: Host ->
            val machine =
                DoctorMachine(
                    javaVersion = "25.0.1",
                    javaFeature = 25,
                    javaHome = root.resolve("java"),
                    installHome = null,
                    tool = { name -> if (name == "git") Path.of("/usr/bin/git") else null },
                    toolVersion = { "git version 2.50" },
                    freeBytes = { 100L * 1024 * 1024 * 1024 },
                )
            DoctorCommand(
                host,
                { machine },
                { Result.success(null) },
                { _, _, _ -> BranchRules.Unreadable("no request in this test") },
                { true },
            )
        }

        val app = ask("yes", "", osName = LINUX, doctor = doctor, joined = false)
        val token = ask("no", osName = LINUX, doctor = doctor, joined = false)

        assertTrue(app.stdout.endsWith("\n  ● Notifications  Loop posts as a GitHub App and mentions @octocat\n"), app.output)
        // The terminal is 79 wide, and its fix is a line of its own.
        assertTrue(
            token.stdout.endsWith(
                "\n  ○ Notifications  Loop posts with a token, and GitHub does not notify you of\n" +
                    "    comments from your own account\n" +
                    "    → run loop github-app create, then write the lines that it prints.\n",
            ),
            token.output,
        )
    }

    @Test
    fun `an organization asks for the login, with the one of gh as the default`() {
        ghLogin = "hubot"
        val first = ask("yes", "", "", owner = "acme")

        assertContains(first.stdout, "Its owners must let you make Apps there.")
        assertContains(first.stdout, "Your GitHub login, which Loop notifies [hubot]: ")
        assertApp(key = "keychain:github-app-loop-acme", approvers = "hubot")

        ghLogin = null
        Files.delete(workflow)
        val second = ask("yes", "no", "", "", "not a login", "@alice, bob", owner = "acme")
        assertContains(second.stdout, "Answer with a GitHub login, such as octocat.")
        assertApp(key = "keychain:github-app-loop-acme", approvers = "alice, bob")
    }

    @Test
    fun `with no login for an organization the file keeps the token`() {
        val result = ask("yes", "", owner = "acme")

        assertContains(result.stdout, "Loop has no GitHub login to notify. The App loop-acme stays")
        assertToken()
    }

    @Test
    fun `Return, the time limit and an error of GitHub end the wait, and the file still gets the App`() {
        github.notInstalledFor = Int.MAX_VALUE
        pressReturn = true
        val skipped = ask("yes", "")
        pressReturn = false
        Files.delete(workflow)
        val late = ask("yes", "yes", "", tools = tools(installTimeout = 50.milliseconds))
        github.installationStatus = 500
        Files.delete(workflow)
        val failed = ask("yes", "no", "")

        for (result in listOf(skipped, late)) assertContains(result.stdout, "The App is not installed on octocat/widgets yet.")
        assertContains(failed.stdout, "Loop cannot tell whether the App is installed on octocat/widgets: ")
        for (result in listOf(skipped, failed)) {
            assertContains(
                result.stdout,
                "Install the GitHub App on octocat/widgets at https://github.com/apps/loop-octocat/installations/new",
            )
        }
        assertApp()
    }

    @Test
    fun `a browser flow with no App offers to try again, and keeps the other answers`() {
        github.conversionsToFail = 1

        val result = ask("yes", "", "again")

        assertContains(result.stdout, "The GitHub App is not set up: GitHub did not give the App: ")
        assertContains(result.stdout, "Try again, or go on with your token, again or token [again]: ")
        assertEquals(1, Regex("What you do on GitHub").findAll(result.stdout).count(), "explained once")
        assertContains(written(), "policy: human\n")
        assertApp()
    }

    @Test
    fun `after a failure token and the end of the input go on with the token`() {
        github.conversionsToFail = 2

        assertContains(ask("yes", "", "token").stdout, "Loop posts with your token, so GitHub does not notify you")
        assertToken()
        ask("yes", "")
        assertToken()
    }

    @Test
    fun `an App of another owner is refused, and its key is not kept`() {
        project("octocat")
        github.appOwner = "mallory"

        val result = init(stdin = "\n\n\nno\nyes\n\ntoken", security = security, terminal = true, gitHubApp = tools()).joined()

        assertContains(result.stdout, "it belongs to mallory, not to octocat")
        assertToken()
        assertEquals(emptyList(), Files.list(apps).use { it.toList() })
    }

    @Test
    fun `an App made before is offered again only while its key is here and GitHub takes it`() {
        ask("yes", "")
        github.opened.clear()

        val again = ask("yes", "yes", args = listOf("--force"))
        assertFalse("Use the GitHub App" in again.stdout, "the file of before has the App: ${again.output}")
        Files.delete(workflow)

        val offered = ask("yes", "yes")
        assertContains(offered.stdout, "Use the GitHub App loop-octocat that you already made, yes or no [yes]: ")
        assertEquals(emptyList(), github.opened)
        assertApp()

        // The end of the input makes no App.
        Files.delete(workflow)
        assertContains(ask("yes").stdout, "No answer. So Loop posts with your token")
        assertEquals(emptyList(), github.opened)
        assertToken()

        Files.delete(workflow)
        host(MAC, security = security).keychain.remove("github-app-loop-octocat").getOrThrow()
        assertFalse("Use the GitHub App" in ask("yes", "").stdout)
        assertEquals(1, github.opened.size)
    }

    @Test
    fun `no-browser prints the link`() {
        val result = ask("yes", "", "token", args = listOf("--force", "--no-browser"), tools = tools(timeout = 200.milliseconds))

        assertContains(result.stdout, "Press Enter to get the link, or type token to go on with your token: ")
        assertContains(result.stdout, "Open http://127.0.0.1:")
        assertContains(
            result.stdout,
            "GitHub did not come back within 0 minutes. If you made the App, delete it at https://github.com/settings/apps, then try again.",
        )
        assertEquals(emptyList(), github.opened)
    }

    // No, and no question.

    @Test
    fun `no keeps the token and says what that means`() {
        for (no in listOf("no", "n")) {
            assertContains(ask(no).stdout, "Loop posts with your token, so GitHub does not notify you of what Loop writes.")
            assertToken()
        }
        assertEquals(emptyList(), github.asked)
    }

    @Test
    fun `the question comes only at a terminal, with the github tracker and with no flag against it`() {
        val piped = ask("yes", terminal = false)
        val yes = ask(args = listOf("--force", "--yes"))
        val refused = ask("yes", args = listOf("--force", "--no-github-app"))
        val files = init("--force", stdin = "files\n\n\nno\nyes", terminal = true, gitHubApp = tools())

        for (result in listOf(piped, yes, refused, files)) assertFalse(question.second in result.stdout, result.output)
        for (result in listOf(piped, yes)) assertContains(result.stdout, "To change this, run loop init --force at a terminal")
        assertContains(refused.stdout, "because of --no-github-app")
        assertFalse("notify" in files.stdout, files.output)
        assertEquals(emptyList(), github.asked)
    }

    @Test
    fun `what was typed ahead is dropped before the question`() {
        ask("no", terminal = true)

        assertEquals(2, typedAheadDrops, "once before the auto merge question and once before this one")

        ask("yes", "")
        assertEquals(2 + 3, typedAheadDrops, "and once before the Enter that opens GitHub")

        Files.delete(workflow)
        github.notInstalledFor = Int.MAX_VALUE
        ask("yes", "yes", "later")
        assertEquals(2 + 3 + 3, typedAheadDrops, "and once before the Enter that opens the install page")
    }

    // Existing.

    @Test
    fun `existing takes the key from a pem file once GitHub took it, and says to delete the file`() {
        val file = root.resolve("my key.pem").also { it.writeText(github.pem) }
        github.permissions += mapOf("workflows" to "write", "administration" to "write")

        val result = ask("existing", "Iv23liExample", file.toString().replace(" ", "\\ "))

        assertContains(result.stdout, "Delete $file now.")
        assertContains(result.stdout, "also has the permissions administration write, which Loop does not need.")
        assertApp()
        assertEquals(listOf("loop-octocat.json"), Files.list(apps).use { all -> all.toList().map { it.name } })
    }

    @Test
    fun `existing finds the key in Loop's keychain file, and in a key file with no note`() {
        storeKey()
        val mac = ask("existing", "Iv23liExample")
        assertContains(mac.stdout, "Loop has the key of the App loop-octocat on this machine already.")
        assertApp()

        Files.delete(workflow)
        Files.delete(apps.resolve("loop-octocat.json"))
        apps.resolve("loop-octocat-2.pem").writeText(github.pem)
        val linux = ask("existing", "Iv23liExample", osName = LINUX)
        assertContains(linux.stdout, "$(cat \"${apps.resolve("loop-octocat-2.pem")}\")")
        assertApp(key = "\$LOOP_GITHUB_APP_KEY", osName = LINUX)
    }

    @Test
    fun `existing refuses a wrong key, a missing permission and another owner before it stores the key`() {
        val wrong = root.resolve("wrong.pem").also { it.writeText(FakeGitHubApp.otherPem()) }
        val right = root.resolve("right.pem").also { it.writeText(github.pem) }
        val empty = root.resolve("empty.pem").also { it.writeText("hello\n") }

        val keys =
            ask("existing", "Iv23liExample", "$wrong", "again", "Iv23liExample", "$empty", "again", "Iv23liExample", "/none.pem", "token")
        assertContains(keys.stdout, "GitHub does not take the key of $wrong for the App Iv23liExample.")
        assertContains(keys.stdout, "$empty holds no RSA private key.")
        assertContains(keys.stdout, "/none.pem is not a file.")
        github.permissions = mapOf("issues" to "read", "metadata" to "read", "actions" to "read", "contents" to "write")
        val lacking = ask("existing", "Iv23liExample", "$right", "token")
        assertContains(lacking.stdout, "does not have the permissions issues write, pull_requests write. Add them on the page of the App")

        assertToken()
        assertFalse(apps.exists(), "nothing was stored")
    }

    // A file from before.

    @Test
    fun `yes keeps the App of the file before with its approvers, and so does --yes`() {
        storeKey()
        for (args in listOf(listOf("--force"), listOf("--force", "--yes"))) {
            before()
            val result = ask("yes", args = args)
            assertContains(result.stdout, "Loop keeps posting as the GitHub App Iv23liExample, and notifies @alice, @bob.")
            assertApp(approvers = "alice, bob")
        }
        assertEquals(emptyList(), github.opened)
    }

    @Test
    fun `an App of the file before that is not installed is kept, and the last lines give the install link`() {
        storeKey()
        github.notInstalledFor = Int.MAX_VALUE
        for (args in listOf(listOf("--force"), listOf("--force", "--yes"))) {
            before()
            val result = ask("yes", args = args)
            assertContains(result.stdout, "The App is not installed on octocat/widgets yet.")
            assertContains(
                result.stdout,
                "Install the GitHub App on octocat/widgets at https://github.com/apps/loop-octocat/installations/new",
            )
            assertApp(approvers = "alice, bob")
        }
        github.offline = true
        before()
        assertFalse("not installed" in ask("yes").stdout, "Loop cannot tell")
        assertApp(approvers = "alice, bob")
    }

    @Test
    fun `with no approvers in the file before, --yes takes the person who owns the App, and the token for an organization`() {
        storeKey()
        before(approvers = null)
        ask(args = listOf("--force", "--yes"))
        assertApp()

        before(approvers = null)
        github.kinds["octocat"] = "Organization"
        val result = ask(args = listOf("--force", "--yes"))
        assertContains(result.stdout, "Loop cannot tell which GitHub login to notify. So Loop posts with your token")
        assertContains(written(), "token: keychain:github-token")

        before(approvers = null)
        ask("yes", "carol")
        assertApp(approvers = "carol")
    }

    @Test
    fun `no and --no-github-app go back to the token, and the App stays on GitHub`() {
        before()
        ask("no")
        assertToken()

        before()
        val result = ask(args = listOf("--force", "--no-github-app"))
        assertContains(result.stdout, "The GitHub App Iv23liExample stays on GitHub.")
        assertToken()
    }

    @Test
    fun `an App of another owner or of an Enterprise server is dropped`() {
        for ((repo, more) in listOf("acme/widgets" to "", "octocat/widgets" to "    api_url: https://ghe.example.com/api/v3\n")) {
            before(repo = repo, more = more)
            val result = ask(args = listOf("--force", "--yes"))
            assertContains(result.stdout, "The new WORKFLOW.md does not use the GitHub App Iv23liExample of the file before.")
            assertContains(written(), "token: keychain:github-token")
        }
    }

    @Test
    fun `a key written in the file before is neither copied nor shown`() {
        val line =
            github.pem
                .lines()
                .filter { "-----" !in it }
                .joinToString("")
        before(key = line)

        val result = ask("no")

        assertContains(result.stdout, "holds the private key of the GitHub App Iv23liExample itself, and loop init does not copy it.")
        assertContains(result.stdout, "If you have no other copy, make a new key on the page of the App.")
        for (flag in listOf("--yes", "--no-github-app")) {
            before(key = line)
            assertContains(ask(args = listOf("--force", "--yes", flag).distinct()).stdout, "make a new key on the page of the App.")
        }
        // Of another owner, so the new file does not use the App.
        before(key = line, repo = "acme/widgets")
        val other = ask(args = listOf("--force", "--yes"))
        assertContains(
            other.stdout,
            "does not use the GitHub App Iv23liExample of the file before.\n\n  That file held the private key of the App.",
        )
        assertFalse(line in other.output + written())
        before(key = line)
        ask("no")
        assertFalse(line in result.output + written())
        assertToken()
    }

    @Test
    fun `a file before with broken YAML is said in one line, and the rest goes on`() {
        project("octocat")
        workflow.writeText("---\ntracker: [\n---\n")

        val result = ask("no")

        assertContains(result.stdout, "Loop cannot read the WORKFLOW.md before, so it takes no GitHub App from it: ")
        assertToken()
    }

    @Test
    fun `on Linux a keychain reference of the file before is not kept`() {
        before()

        val result = ask(osName = LINUX, args = listOf("--force", "--yes"))

        assertContains(result.stdout, "names the GitHub App Iv23liExample, but no key that Loop can read here.")
        assertContains(written(), "token: \$GITHUB_TOKEN")
    }
}
