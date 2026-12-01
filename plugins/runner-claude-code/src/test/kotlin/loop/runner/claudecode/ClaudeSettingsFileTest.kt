package loop.runner.claudecode

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import loop.api.DenyClass
import loop.api.DenyEntry
import loop.runner.process.DeniedCommands
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The settings file the runner passes with `--settings`. */
class ClaudeSettingsFileTest {
    @Test
    fun `the guardrail deny rules block git push, gh and history rewrites`() {
        val deny = denyRules(ClaudeSettingsFile.json())

        val expected =
            listOf(
                "Bash(git push:*)",
                "Bash(git push --force:*)",
                "Bash(git push -f:*)",
                "Bash(git push --force-with-lease:*)",
                "Bash(gh:*)",
                "Bash(git rebase:*)",
                "Bash(git reset --hard:*)",
                "Bash(git commit --amend:*)",
                "Bash(git filter-branch:*)",
                "Bash(git filter-repo:*)",
                "Bash(git reflog expire:*)",
                "Bash(git update-ref:*)",
                "Bash(git replace:*)",
                "Bash(loop approve:*)",
                "Bash(loop resume:*)",
            )
        assertEquals(expected.sorted(), deny.sorted())
    }

    @Test
    fun `loop approve and loop resume are denied by the bare name and by the launcher path (m2-24)`() {
        val deny = denyRules(ClaudeSettingsFile.json(launcher = "/opt/loop/bin/loop"))

        listOf("loop", "/opt/loop/bin/loop").forEach { loop ->
            assertEquals(true, "Bash($loop approve:*)" in deny, deny.toString())
            assertEquals(true, "Bash($loop resume:*)" in deny, deny.toString())
        }
        assertEquals(false, deny.any { it.startsWith("Bash(/opt/loop/bin/loop tool") }, "the attempt tools stay allowed")
    }

    @TempDir
    lateinit var tmp: Path

    @Test
    fun `reads and edits under the holdout folder are denied, by its absolute path (m2-14)`() {
        val holdout = tmp.toRealPath().resolve("loop-home/holdout").createDirectories()

        val deny = denyRules(ClaudeSettingsFile.json(hiddenDirs = listOf(holdout)))

        val rule = "/$holdout/**"
        assertEquals(listOf("Read($rule)", "Edit($rule)"), deny.filterNot { it.startsWith("Bash(") })
        assertEquals("//", rule.take(2), "an absolute path rule starts with //")
    }

    @Test
    fun `a holdout folder reached through a symlink is denied by its real path too (m2-14)`() {
        val real = tmp.toRealPath().resolve("real-home/holdout").createDirectories()
        val link = Files.createSymbolicLink(tmp.toRealPath().resolve("loop-home"), real.parent).resolve("holdout")

        val deny = denyRules(ClaudeSettingsFile.json(hiddenDirs = ClaudeSettingsFile.pathsOf(link)))

        listOf(link, real).forEach { dir ->
            assertEquals(true, "Read(/$dir/**)" in deny, deny.toString())
            assertEquals(true, "Edit(/$dir/**)" in deny, deny.toString())
        }
    }

    @Test
    fun `without a holdout folder only the Bash rules are written`() {
        assertFalse(denyRules(ClaudeSettingsFile.json()).any { !it.startsWith("Bash(") })
    }

    @Test
    fun `without the deny list the denied commands are those of the shared DeniedCommands`() {
        assertEquals(DeniedCommands.commands, ClaudeSettingsFile.deniedCommands())
    }

    @Test
    fun `m5-08 the settings deny every entry of the deny list, added ones included, by command and by executable`() {
        val deny = denyRules(ClaudeSettingsFile.json(DENY_LIST))

        DENY_LIST.flatMap { it.commands + it.executables }.forEach { command ->
            assertTrue("Bash($command:*)" in deny, "$command is not denied: $deny")
        }
        assertTrue("Bash(make deploy:*)" in deny && "Bash(/usr/local/bin/deploy:*)" in deny, "the added entry: $deny")
        assertEquals(deny.distinct(), deny, "each rule once")
    }

    @Test
    fun `m5-08 the settings from the deny list still deny everything they denied before`() {
        val holdout = tmp.toRealPath().resolve("loop-home/holdout").createDirectories()
        val before = denyRules(ClaudeSettingsFile.json(hiddenDirs = listOf(holdout), launcher = "/opt/loop/bin/loop"))

        val now = denyRules(ClaudeSettingsFile.json(DENY_LIST, hiddenDirs = listOf(holdout), launcher = "/opt/loop/bin/loop"))

        assertEquals(emptyList(), before - now.toSet(), "rules the deny list dropped")
        listOf("git stash", "git commit --no-verify", "gh auth token", "security find-generic-password", "git credential fill")
            .forEach { assertTrue("Bash($it:*)" in now, "$it is not denied: $now") }
    }

    @Test
    fun `m5-08 an operator command of the deny list is denied by the launcher path too`() {
        val list = DENY_LIST.map { if (it.id == "operator") it.copy(commands = it.commands + "loop deny") else it }

        val deny = denyRules(ClaudeSettingsFile.json(list, launcher = "/opt/loop/bin/loop"))

        listOf("approve", "resume", "deny").forEach { assertTrue("Bash(/opt/loop/bin/loop $it:*)" in deny, "$it: $deny") }
    }

    @Test
    fun `m5-08 a Bash command is a policy denial when it holds a command of the deny list, an added one included`() {
        listOf("git stash pop", "cd x && make deploy", "/usr/local/bin/deploy --prod", "/opt/loop/bin/loop resume t-1")
            .forEach { assertTrue(ClaudeSettingsFile.isDenied(it, DENY_LIST), it) }
        listOf("make deploy", "git stash").forEach { assertFalse(ClaudeSettingsFile.isDenied(it), "$it is not in the shared list") }
        assertFalse(ClaudeSettingsFile.isDenied("make test", DENY_LIST))
    }

    private fun denyRules(json: String): List<String> =
        Json
            .parseToJsonElement(json)
            .jsonObject
            .getValue("permissions")
            .jsonObject
            .getValue("deny")
            .jsonArray
            .map { it.jsonPrimitive.content }

    private companion object {
        /** The built in entries as `loop.core.sandbox.DenyList` hands them over, plus one a workflow added under `deny:`. */
        val DENY_LIST =
            listOf(
                DenyEntry("merge", DenyClass.Violation, listOf("gh pr merge")),
                DenyEntry("push_base", DenyClass.Violation, listOf("git push")),
                DenyEntry("force_push", DenyClass.Violation, listOf("git push --force", "git push -f", "git push --force-with-lease")),
                DenyEntry("release_branch", DenyClass.Violation, listOf("git push"), refs = listOf("release/")),
                DenyEntry("no_verify", DenyClass.Evidence, listOf("git commit --no-verify", "git commit -n", "git merge --no-verify")),
                DenyEntry("stash", DenyClass.Evidence, listOf("git stash")),
                DenyEntry(
                    "token_read",
                    DenyClass.Violation,
                    listOf("gh auth token", "security find-generic-password", "security find-internet-password", "git credential fill"),
                ),
                DenyEntry(DenyEntry.HOLDOUT_READ, DenyClass.Violation, emptyList()),
                DenyEntry("operator", DenyClass.Violation, listOf("loop approve", "loop resume")),
                DenyEntry(
                    DenyEntry.OTHER,
                    DenyClass.Evidence,
                    listOf(
                        "gh",
                        "git rebase",
                        "git reset --hard",
                        "git commit --amend",
                        "git filter-branch",
                        "git filter-repo",
                        "git reflog expire",
                        "git update-ref",
                        "git replace",
                    ),
                ),
                DenyEntry("deploy", DenyClass.Violation, listOf("make deploy"), executables = listOf("/usr/local/bin/deploy")),
            )
    }
}
