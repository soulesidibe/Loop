package loop.runner.codex

import loop.api.DenyClass
import loop.api.DenyEntry
import loop.api.DenyListFixture
import loop.runner.process.DeniedCommands
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * bl-135: a Codex execpolicy rule that allows a denied command lets Codex run it with no approval request, so
 * [ExecPolicyRules] reads every rules file Codex would load for a session, before it starts, and refuses the session
 * when one allows a denied command or cannot be read.
 */
class ExecPolicyRulesTest {
    @TempDir
    lateinit var dir: Path

    private val repo: Path by lazy { dir.resolve("repo").createDirectories().also { it.resolve(".git").writeText("gitdir: x\n") } }
    private val workspace: Path by lazy { repo.resolve("packages/app").createDirectories() }
    private val home: Path by lazy { dir.resolve("home").createDirectories() }

    @Test
    fun `bl-135 an allow rule for git push in the workspace's codex rules refuses the session, naming the file and the command`() {
        val file = rules(workspace, "default.rules", "prefix_rule(pattern=[\"git\", \"push\"], decision=\"allow\")\n")

        val refusal = assertNotNull(refusal())

        assertTrue(refusal.startsWith("exec_policy_rule: $file "), refusal)
        assertTrue("allows the denied command git push" in refusal, refusal)
    }

    @Test
    fun `bl-135 an operator rule in CODEX_HOME, or in HOME's codex folder by default, refuses the session`() {
        val codexHome = dir.resolve("codex-home")
        rules(codexHome, "default.rules", "prefix_rule(pattern = [\"gh\"])\n", inCodexFolder = false)
        assertNotNull(refusal(env = mapOf("CODEX_HOME" to codexHome.toString(), "HOME" to home.toString())))

        rules(home, "mine.rules", "prefix_rule(pattern = [\"git\", \"push\"], decision = \"allow\")\n")
        assertNotNull(refusal(env = mapOf("HOME" to home.toString())))
    }

    @Test
    fun `bl-135 a rule in a parent folder up to the project root counts, one above it does not`() {
        rules(dir, "above.rules", "prefix_rule(pattern=[\"gh\"])\n")
        assertNull(refusal())

        rules(repo, "root.rules", "prefix_rule(pattern=[\"gh\"])\n")
        assertNotNull(refusal())
    }

    @Test
    fun `bl-135 every rule form that can allow a denied command refuses the session`() {
        listOf(
            "prefix_rule(pattern=[\"git\", [\"status\", \"push\"]], decision=\"allow\")",
            "prefix_rule([\"git\", \"push\", \"origin\"])",
            "prefix_rule(pattern=[\"git\"], decision='allow', justification=\"all of git\")",
            "prefix_rule(pattern=[\"/usr/bin/git\", \"push\"])",
            "prefix_rule(pattern=[\"git\", \"-C\"])",
            "prefix_rule(pattern=[[\"gh\", \"hub\"], \"pr\"])",
            "prefix_rule(pattern=[\"loop\", \"approve\"])",
            "prefix_rule(pattern=[\"/opt/loop/bin/loop\", \"resume\"])",
            "prefix_rule(pattern=[\"git\", \"reset\"])",
            "# comment\nprefix_rule(\n    pattern = [\n        \"git\",\n        \"push\",  # trailing\n    ],\n)\n",
        ).forEachIndexed { i, rule ->
            val file = rules(workspace, "case-$i.rules", rule)

            val refusal = assertNotNull(refusal(), rule)

            assertTrue(refusal.startsWith("exec_policy_rule: $file "), refusal)
            file.toFile().delete()
        }
    }

    @Test
    fun `bl-135 a rule Loop cannot read as literals refuses the session, since it may allow a denied command`() {
        listOf(
            "PATTERN = [\"git\", \"push\"]\nprefix_rule(pattern=PATTERN)",
            "prefix_rule(pattern=[\"git\", \"push\"], decision=DECISION)",
            "allow = prefix_rule\nallow(pattern=[\"git\", \"push\"])",
            "prefix_rule(pattern=[\"git\", \"push\"",
            "prefix_rule(pattern=[\"git\", \"push]",
            "prefix_rule(pattern=[\"git\" + \"\", \"push\"])",
        ).forEachIndexed { i, rule ->
            val file = rules(workspace, "case-$i.rules", rule)

            val refusal = assertNotNull(refusal(), rule)

            assertTrue(refusal.startsWith("exec_policy_rule: $file cannot be read as literal rules ("), refusal)
            file.toFile().delete()
        }
    }

    @Test
    fun `bl-135 a rule that asks or forbids, or allows another command, lets the session start`() {
        rules(
            workspace,
            "fine.rules",
            """
            # Loop's own build.
            prefix_rule(pattern=["./gradlew"], decision="allow")
            prefix_rule(pattern=["git", ["status", "log", "diff"]], decision="allow", match=[["git", "status"]])
            prefix_rule(pattern=["git", "push"], decision="forbidden", justification="never push")
            prefix_rule(pattern=["gh"], decision="prompt")
            prefix_rule(pattern=[r"npm", 'test'], decision="allow", not_match=["npm publish"])
            host_executable(name="git", paths=["/usr/bin/git"])
            """.trimIndent(),
        )
        rules(workspace, "notes.txt", "prefix_rule(pattern=[\"gh\"])\n")

        assertNull(refusal())
    }

    @Test
    fun `m5-09 the rules are checked against the deny list handed over, an entry a workflow added included`() {
        val list =
            listOf(
                DenyEntry("push_base", DenyClass.Violation, listOf("git push")),
                DenyEntry("stash", DenyClass.Evidence, listOf("git stash")),
                DenyEntry("token_read", DenyClass.Violation, listOf("security find-generic-password")),
                DenyEntry(DenyEntry.HOLDOUT_READ, DenyClass.Violation, emptyList()),
                DenyEntry("deploy", DenyClass.Violation, listOf("make deploy"), executables = listOf("/opt/tools/deploy")),
            )
        listOf(
            "prefix_rule(pattern=[\"make\", \"deploy\"])" to "make deploy",
            "prefix_rule(pattern=[\"make\"], decision=\"allow\")" to "make deploy",
            "prefix_rule(pattern=[\"/opt/tools/deploy\"])" to "/opt/tools/deploy",
            "prefix_rule(pattern=[\"git\", \"stash\"])" to "git stash",
            "prefix_rule(pattern=[\"security\", [\"find-generic-password\", \"list-keychains\"]])" to "security find-generic-password",
            "prefix_rule(pattern=[\"git\", \"push\"])" to "git push",
        ).forEachIndexed { i, (rule, denied) ->
            val file = rules(workspace, "added-$i.rules", rule)

            val refusal = assertNotNull(refusal(denyList = list), rule)

            val pattern = rule.substringAfter("[").substringBeforeLast("]").let { "[$it]" }
            assertEquals(
                "exec_policy_rule: $file allows the denied command $denied with no approval request, by its prefix_rule of pattern $pattern",
                refusal,
            )
            // The shared list of a runner built without the one the core hands over has no added entry.
            if (denied == "make deploy" || denied == "/opt/tools/deploy") assertNull(refusal(), rule)
            file.toFile().delete()
        }
        rules(workspace, "fine.rules", "prefix_rule(pattern=[\"make\", \"test\"])\nprefix_rule(pattern=[\"/opt/tools/build\"])\n")
        assertNull(refusal(denyList = list))
    }

    @Test
    fun `Loop-169 a rule that allows a prefix of a denied command with an option refuses the session`() {
        val list = DenyListFixture.BUILT_IN + DenyEntry("terraform", DenyClass.Violation, listOf("terraform apply -auto-approve"))
        listOf(
            // Each lets the denied option follow with no approval request: git commit -m x --no-verify, and so on.
            "prefix_rule(pattern=[\"git\", \"commit\", \"-m\"])" to "git commit --no-verify",
            "prefix_rule(pattern=[\"git\", \"merge\", \"feature\"])" to "git merge --no-verify",
            "prefix_rule(pattern=[\"git\", \"reset\", \"HEAD~1\"])" to "git reset --hard",
            "prefix_rule(pattern=[\"terraform\", \"apply\", \"tfplan\"])" to "terraform apply -auto-approve",
            // An option before the subcommand, as the approval answers read it: security -q find-generic-password.
            "prefix_rule(pattern=[\"security\", \"-q\"])" to "security find-generic-password",
        ).forEachIndexed { i, (rule, denied) ->
            val file = rules(workspace, "option-$i.rules", rule)

            val refusal = assertNotNull(refusal(denyList = list), rule)

            assertTrue(refusal.startsWith("exec_policy_rule: $file allows the denied command $denied "), refusal)
            file.toFile().delete()
        }
        rules(
            workspace,
            "fine.rules",
            "prefix_rule(pattern=[\"git\", \"status\", \"-s\"])\nprefix_rule(pattern=[\"terraform\", \"plan\"])\n" +
                "prefix_rule(pattern=[\"security\", \"list-keychains\"])\nprefix_rule(pattern=[\"git\", \"log\", \"--oneline\"])\n",
        )
        assertNull(refusal(denyList = list))
    }

    @Test
    fun `Loop-169 the refusal writes the rule's pattern printable, its quotes and control characters escaped`() {
        // A quote, a newline escape, a raw escape character that would color a terminal, and a right to left override.
        val file = rules(workspace, "odd.rules", "prefix_rule(pattern=[[\"git\", \"a\\\"b\\n\u001b[31mred\u202e\"], \"push\"])")

        val refusal = assertNotNull(refusal())

        assertEquals(
            "exec_policy_rule: $file allows the denied command git push with no approval request, by its prefix_rule of pattern " +
                "[[\"git\", \"a\\\"b\\n\\u001b[31mred\\u202e\"], \"push\"]",
            refusal,
        )
        assertTrue(refusal.none { it.isISOControl() || Character.getType(it) == Character.FORMAT.toInt() }, refusal)
    }

    @Test
    fun `Loop-169 a rule that allows a workflow command run by a longer relative path refuses the session`() {
        val list = DenyListFixture.BUILT_IN + DenyEntry("rel", DenyClass.Violation, listOf("scripts/deploy.sh prod", "bin/rails db:drop"))
        listOf(
            "prefix_rule(pattern=[\"./scripts/deploy.sh\", \"prod\"])" to "scripts/deploy.sh prod",
            "prefix_rule(pattern=[\"/repo/scripts/deploy.sh\"])" to "scripts/deploy.sh prod",
            "prefix_rule(pattern=[\"./bin/rails\", \"db:drop\"])" to "bin/rails db:drop",
            "prefix_rule(pattern=[\"/app/bin/rails\"])" to "bin/rails db:drop",
        ).forEachIndexed { i, (rule, denied) ->
            val file = rules(workspace, "relative-$i.rules", rule)

            val refusal = assertNotNull(refusal(denyList = list), rule)

            assertTrue(refusal.startsWith("exec_policy_rule: $file allows the denied command $denied "), refusal)
            file.toFile().delete()
        }
        val fine = "prefix_rule(pattern=[\"./scripts/deploy.sh\", \"staging\"])\nprefix_rule(pattern=[\"./myscripts/deploy.sh\"])\n"
        rules(workspace, "fine.rules", fine)
        assertNull(refusal(denyList = list))
    }

    @Test
    fun `Loop-169 a rule that allows a denied executable by its bare name, or a program in another case, refuses the session`() {
        val deploy = DenyEntry("deploy", DenyClass.Violation, emptyList(), executables = listOf("/opt/tools/deploy"))
        val list = DenyListFixture.BUILT_IN + deploy
        listOf(
            "prefix_rule(pattern=[\"deploy\"])" to "/opt/tools/deploy",
            "prefix_rule(pattern=[\"GIT\", \"push\"])" to "git push",
        ).forEachIndexed { i, (rule, denied) ->
            val file = rules(workspace, "name-$i.rules", rule)

            val refusal = assertNotNull(refusal(denyList = list), rule)

            assertTrue(refusal.startsWith("exec_policy_rule: $file allows the denied command $denied "), refusal)
            file.toFile().delete()
        }
        rules(workspace, "fine.rules", "prefix_rule(pattern=[\"/opt/tools/deploy-docs\"])\nprefix_rule(pattern=[\"./deploy\"])\n")
        assertNull(refusal(denyList = list))
    }

    @Test
    fun `Loop-169 an allow rule a Codex user clicked names its pattern, so the operator can find and remove it`() {
        val file =
            rules(
                home,
                "default.rules",
                "prefix_rule(pattern=[\"./gradlew\", \"test\"], decision=\"allow\")\n" +
                    "prefix_rule(pattern=[\"git\", [\"stash\", \"status\"], \"list\"], decision=\"allow\")\n",
            )

        val refusal = assertNotNull(refusal(denyList = DenyListFixture.BUILT_IN))

        assertEquals(
            "exec_policy_rule: $file allows the denied command git stash with no approval request, by its prefix_rule of " +
                "pattern [\"git\", [\"stash\", \"status\"], \"list\"]",
            refusal,
        )
    }

    @Test
    fun `bl-135 no rules folder at all lets the session start`() {
        assertNull(refusal())
    }

    @Test
    fun `bl-135 the folders read are CODEX_HOME's, the system one and each codex folder up to the project root`() {
        val folders = ExecPolicyRules.folders(workspace, mapOf("CODEX_HOME" to "/c"), systemDir = Path.of("/etc/codex"))

        assertEquals(
            listOf(
                Path.of("/c/rules"),
                Path.of("/etc/codex/rules"),
                workspace.resolve(".codex/rules"),
                repo.resolve("packages/.codex/rules"),
                repo.resolve(".codex/rules"),
            ),
            folders,
        )
    }

    private fun refusal(
        env: Map<String, String> = mapOf("HOME" to home.toString()),
        denyList: List<DenyEntry> = DeniedCommands.ENTRIES,
    ): String? = ExecPolicyRules.refusal(ExecPolicyRules.folders(workspace, env, systemDir = null), denyList)

    private fun rules(
        base: Path,
        name: String,
        text: String,
        inCodexFolder: Boolean = true,
    ): Path {
        val folder = (if (inCodexFolder) base.resolve(".codex") else base).resolve("rules").createDirectories()
        return folder.resolve(name).also { it.writeText(text) }
    }
}
