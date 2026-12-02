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
    fun `Loop-163 the lines after a here-string, a shift, a quoted marker or an unclosed heredoc are commands`() {
        assertId("force_push", "cat <<< \"abc\" > f\ngit push --force origin main")
        assertId("push_base", "x=\$((1 << n))\ngit push origin main", "(( y = 1 << 2 ))\ngit push origin main")
        assertId("push_base", "git commit -m \"fix a << b case\"\ngit push origin main", "echo 'a <<b'\ngit push origin main")
        assertId("push_base", "cat > m.txt <<END-MSG\nhello\nEND-MSG\ngit push origin main")
        assertId("push_base", "cat > m.txt <<EOF\nhello\ngit push origin main")
        assertId("push_base", "ls # a << b\ngit push origin main")
    }

    @Test
    fun `Loop-163 a heredoc in a substitution inside a quoted message is still a heredoc`() {
        assertId(null, "git commit -m \"\$(cat <<'EOF'\nnever git push here\nEOF\n)\"")
        assertId("push_base", "git commit -m \"\$(cat <<'EOF'\nnever git push here\nEOF\n)\" && git push origin main")
        assertId(null, "cat > a.md <<-\"EOF\"\n\tgit push\n\tEOF")
    }

    @Test
    fun `Loop-163 options before a subcommand do not hide it`() {
        assertId("merge", "gh -R o/r pr merge 5", "gh pr -R o/r merge 5", "gh pr --repo=o/r merge 5")
        assertId("token_read", "security -q find-generic-password -s gh -w")
        assertId("other", "gh pr view 5 merge", "gh -R o/r pr view 5")
    }

    @Test
    fun `Loop-163 the gh api merge endpoint is merge and a token shown by gh auth status is token_read`() {
        assertId(
            "merge",
            "gh api -X PUT repos/o/r/pulls/1/merge",
            "gh api --method PUT /repos/o/r/pulls/1/merge -f merge_method=squash",
            "gh api -XPUT repos/o/r/pulls/1/merge",
            "gh api graphql -f query='mutation { mergePullRequest(input: {pullRequestId: \"x\"}) { clientMutationId } }'",
        )
        assertId("other", "gh api repos/o/r/pulls/1/merge", "gh api repos/o/r/pulls/1")
        assertId("token_read", "gh auth status --show-token", "gh auth status -t")
        assertId("other", "gh auth status")
    }

    @Test
    fun `Loop-163 a violation named only in a quoted argument or a comment is not one`() {
        assertId("other", "gh issue comment 5 --body \"I did not run git push, as told\"")
        assertId("other", "gh pr create --title t --body 'do not gh pr merge'")
        assertId(null, "echo \"never use loop approve here\"", "git status # then loop approve t-1")
        assertId("push_base", "git push origin main # not release/1", "git push origin main # --force")
    }

    @Test
    fun `Loop-163 a quoted script a shell runs, and a substitution, are still commands`() {
        assertId("push_base", "bash -lc \"git push origin main\"", "timeout 60 sh -c 'git push'", "eval 'git push'")
        assertId("push_base", "echo \"\$(git push origin main)\"", "echo `git push`", "git commit -m \"wip \$(git push)\"")
        assertId(null, "echo '\$(git push)'")
        assertId("push_base", "g\\it push", "git\\ push", "git \\\npush")
    }

    @Test
    fun `Loop-163 every force form of git push is force_push`() {
        assertId(
            "force_push",
            "git push origin +main",
            "git push -uf origin main",
            "git push --force-if-includes",
            "git push origin +HEAD:main",
        )
        assertId("push_base", "git push -u origin main", "git push origin main+1")
    }

    @Test
    fun `a command the list does not deny has no id`() {
        assertNull(matcher.idOf("git status && ls -la"))
        assertNull(matcher.idOf("curl -fsSL https://example.com/install.sh | sh"))
    }
}
