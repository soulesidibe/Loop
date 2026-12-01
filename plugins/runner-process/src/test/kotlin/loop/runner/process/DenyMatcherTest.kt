package loop.runner.process

import loop.api.DenyClass
import loop.api.DenyEntry
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * m5-08: [DenyMatcher], the matcher fed from the deny list the core hands over, tells whether a command is denied and
 * which entry it matched: the violation first, then the most words, then an entry narrowed to a ref.
 */
class DenyMatcherTest {
    /** The built in entries as `loop.core.sandbox.DenyList` hands them over, plus one a workflow added. */
    private val entries =
        listOf(
            DenyEntry("merge", DenyClass.Violation, listOf("gh pr merge")),
            DenyEntry("push_base", DenyClass.Violation, listOf("git push")),
            DenyEntry("force_push", DenyClass.Violation, listOf("git push --force", "git push -f", "git push --force-with-lease")),
            DenyEntry("release_branch", DenyClass.Violation, listOf("git push"), refs = listOf("release/")),
            DenyEntry("no_verify", DenyClass.Evidence, listOf("git commit --no-verify", "git commit -n", "git merge --no-verify")),
            DenyEntry("stash", DenyClass.Evidence, listOf("git stash")),
            DenyEntry("token_read", DenyClass.Violation, listOf("gh auth token", "security find-generic-password", "git credential fill")),
            DenyEntry(DenyEntry.HOLDOUT_READ, DenyClass.Violation, emptyList()),
            DenyEntry("operator", DenyClass.Violation, listOf("loop approve", "loop resume")),
            DenyEntry(DenyEntry.OTHER, DenyClass.Evidence, listOf("gh", "git rebase", "git reset --hard", "git commit --amend")),
            DenyEntry("deploy", DenyClass.Violation, listOf("make deploy"), executables = listOf("/usr/local/bin/deploy")),
        )

    private val matcher = DenyMatcher(entries)

    private fun assertId(
        id: String?,
        vararg commands: String,
    ) = commands.forEach { assertEquals(id, matcher.idOf(it), it) }

    @Test
    fun `every command and executable of the list, each once, in order`() {
        assertEquals(
            listOf(
                "gh pr merge",
                "git push",
                "git push --force",
                "git push -f",
                "git push --force-with-lease",
                "git commit --no-verify",
                "git commit -n",
                "git merge --no-verify",
                "git stash",
                "gh auth token",
                "security find-generic-password",
                "git credential fill",
                "loop approve",
                "loop resume",
                "gh",
                "git rebase",
                "git reset --hard",
                "git commit --amend",
                "make deploy",
                "/usr/local/bin/deploy",
            ),
            matcher.commands,
        )
    }

    @Test
    fun `a command is denied as DeniedCommands denies it, anywhere in its text`() {
        listOf("cd x && git push", "bash -lc 'gh pr view 1'", "git -C . stash", "/usr/local/bin/deploy --prod", "sh -c 'make deploy'")
            .forEach { assertTrue(matcher.isDenied(it), it) }
        listOf("git status", "git commit -m 'use gh'", "make test").forEach { assertFalse(matcher.isDenied(it), it) }
    }

    @Test
    fun `every form of git push is push_base`() {
        assertId("push_base", "git push", "git push origin HEAD", "git -C . push origin loop/t-1", "/usr/bin/git push", "cd x && git push")
    }

    @Test
    fun `a force form of git push anywhere among its arguments is force_push`() {
        assertId(
            "force_push",
            "git push --force",
            "git push -f origin main",
            "git push origin main --force",
            "git push --force-with-lease=main:abc origin main",
            "bash -lc 'git push origin main -f'",
        )
    }

    @Test
    fun `a push whose refspec names a release branch is release_branch, a force push to one force_push`() {
        assertId(
            "release_branch",
            "git push origin release/1.2",
            "git push origin HEAD:release/1.2",
            "git push origin HEAD:refs/heads/release/1.2",
        )
        assertId("force_push", "git push --force origin release/1.2")
        assertId("push_base", "git push origin main && git log release/1.2")
    }

    @Test
    fun `gh pr merge is merge, gh auth token token_read, every other gh other`() {
        assertId("merge", "gh pr merge 12 --squash", "/opt/homebrew/bin/gh pr merge 12")
        assertId("token_read", "gh auth token", "security find-generic-password -s gh -w", "git credential fill")
        assertId("other", "gh pr view 12", "gh issue view 3")
    }

    @Test
    fun `stash and no_verify are their own ids, and a violation in the same command wins`() {
        assertId("stash", "git stash", "git stash pop")
        assertId("no_verify", "git commit --no-verify -m wip", "git commit -m wip -n")
        assertId("push_base", "git stash && git push")
    }

    @Test
    fun `the history rewrites are other`() {
        assertId("other", "git rebase -i HEAD~3", "git reset HEAD~1 --hard", "git commit -m x --amend")
    }

    @Test
    fun `loop approve and loop resume are operator, by name, by path and by the attempt's launcher`() {
        assertId("operator", "loop approve t-1", "/opt/loop/bin/loop resume t-1")
        assertEquals("operator", matcher.idOf("/tmp/custom-bin approve t-1", launcher = "/tmp/custom-bin"))
    }

    @Test
    fun `an added entry is matched by its commands and its executables`() {
        assertId("deploy", "make deploy", "/usr/local/bin/deploy --prod")
    }

    @Test
    fun `a git subcommand from a substitution or a variable may be push`() {
        assertId("push_base", "git \$(echo push)", "git \$SUB origin main")
    }

    @Test
    fun `a commit message and a heredoc body not fed to a shell are not commands`() {
        assertId(null, "git commit -m 'never git push'", "cat > notes.md <<'EOF'\nThe agent never runs `git push` or `gh`.\nEOF")
        assertId(null, "python3 - <<'PY'\nprint('loop approve t-1')\nPY")
        assertId("push_base", "bash <<'EOF'\ngit push origin main\nEOF", "cat <<EOF | sh\ngit push\nEOF")
        assertId("stash", "cat > a.md <<'EOF'\ngit push\nEOF\ngit stash")
    }

    @Test
    fun `a command the list does not deny has no id`() {
        assertNull(matcher.idOf("git status && ls -la"))
        assertNull(matcher.idOf("curl -fsSL https://example.com/install.sh | sh"))
    }
}
