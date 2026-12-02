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
    /**
     * The built in ids as `loop.core.sandbox.DenyList` hands them over, each with a part of its commands, plus one a
     * workflow added. A test list, not a copy of `DenyList.BUILT_IN`: the runner tests that need the whole list use
     * `loop.api.DenyListFixture.BUILT_IN`, which `DenyListTest` keeps equal to it (Loop-163).
     */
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
    fun `Loop-163 a quoted or partly quoted shell runs its script when a c option follows it`() {
        assertId(
            "push_base",
            "\"bash\" -c 'cd /w && git push origin main'",
            "'bash' -c 'cd /w && git push origin main'",
            "b'a'sh -c 'cd /w && git push origin main'",
            "timeout 5 \"bash\" -c 'git push'",
            "/usr/bin/env \"bash\" -c 'git push origin main'",
        )
        assertId("merge", "\"/bin/bash\" -lc \"gh pr merge 5 --squash\"")
        assertId("operator", "'sh' -c 'loop approve t-1'")
        assertId("token_read", "\"zsh\" -c \"gh auth token\"")
        assertId("no_verify", "\"bash\" -c 'git commit -m x --no-verify'")
        assertId("other", "\"bash\" -c 'git reset HEAD~1 --hard'")
        assertId("deploy", "\"bash\" -c 'make -j2 deploy'")
        // A quoted shell name without a c option is only a word.
        assertId(null, "echo \"bash\" 'git push origin main'", "echo 'sh' \"git push origin main\"")
    }

    @Test
    fun `Loop-163 fish, csh, tcsh and the SHELL variable run a script too`() {
        assertId(
            "push_base",
            "fish -c 'git push origin main'",
            "csh -c 'git push origin main'",
            "tcsh -c 'git push origin main'",
            "\$SHELL -c 'git push origin main'",
            "\"\$SHELL\" -c 'git push origin main'",
            "\${SHELL} -c 'git push origin main'",
            "\"\${SHELL}\" -lc 'git push origin main'",
        )
        assertId("other", "\$SHELL -c 'git commit -a --amend'")
    }

    @Test
    fun `Loop-163 su -c, sudo -s and env -S run their quoted words, only as the program's own option`() {
        assertId(
            "push_base",
            "su -c 'git push origin main'",
            "su - deploy -c 'git push origin main'",
            "su -l deploy -c 'git push origin main'",
            "su deploy --command 'git push origin main'",
            "sudo -s 'git push origin main'",
            "sudo -u deploy -s 'git push origin main'",
            "env -S 'git push origin main'",
            "/usr/bin/env -i -S 'git push origin main'",
        )
        // Not the user deploy here: the list denies the executable /usr/local/bin/deploy, also by its bare name.
        assertId(null, "sudo grep -s 'git push' a.txt", "env grep -S 'git push' a.txt", "su ops grep -c 'git push' a.txt")
    }

    @Test
    fun `Loop-163 the c, e, s or S argument of any other program is not a script`() {
        assertId(null, "grep -e \"git push\" a.txt", "rg -e 'gh pr merge'", "python3 -c 'import os; os.system(\"git push\")'")
        assertId(null, "node -e 'run(\"git push\")'", "perl -e 'system(\"git push\")'", "ssh host 'git push origin main'")
        assertId("other", "gh issue list -S \"git push\"")
    }

    @Test
    fun `Loop-163 a quoted argument piped into a bare shell is a script`() {
        assertId("push_base", "echo 'git push origin main' | bash", "printf '%s\\n' \"git push origin main\" | sh -s")
        assertId("no_verify", "/bin/zsh -lc \"echo 'git commit -m x --no-verify' | sh\"")
        assertId(null, "echo 'git push origin main' | grep push", "echo 'git push origin main' || bash")
    }

    @Test
    fun `Loop-163 a substitution inside a parameter expansion or a nested backtick runs`() {
        assertId("push_base", ": \${x:=\$(git push origin main)}", "x=`echo \\`git push\\``", "echo \"\${x:-`git push`}\"")
        assertId("merge", "echo \${x:-\$(gh pr merge 5)}")
        assertId(null, "echo \${x:-git push}", "echo \${x:-'\$(git push)'}")
    }

    @Test
    fun `Loop-163 an escaped blank stays in its word and an ANSI-C quote is one quote`() {
        assertId("push_base", "echo a\\ #b ; git push origin main", "echo \$'a\\'b'; git push origin main")
        assertId(null, "echo \$'git push origin main'", "echo a\\ #b")
    }

    @Test
    fun `Loop-163 a command nested deeper than three levels is still read`() {
        assertId("push_base", "echo \$(echo \$(echo \$(echo \$(git push))))")
        assertId("push_base", """bash -c "bash -c \"bash -c \\\"bash -c 'git push origin main'\\\"\"""")
        // Beyond the depth it reads, the text is read as flat words, so the command it names still counts.
        assertId("push_base", "echo " + "\$(echo ".repeat(12) + "git push" + ")".repeat(12))
    }

    @Test
    fun `Loop-163 the gh api merge endpoint with a variable segment or a query string is merge`() {
        assertId(
            "merge",
            "gh api -X PUT \"repos/\$R/pulls/1/merge\"",
            "gh api -X PUT repos/o/r/pulls/1/merge?x=1",
            "gh api -X PUT repos/{owner}/{repo}/pulls/\$PR/merge",
        )
    }

    /**
     * [entries] and two a workflow added, as `deny:` may give them: a command with an option, and commands whose
     * program is a relative path.
     */
    private val withOption =
        DenyMatcher(
            entries +
                DenyEntry("terraform", DenyClass.Violation, listOf("terraform apply -auto-approve")) +
                DenyEntry("rel", DenyClass.Violation, listOf("scripts/deploy.sh prod", "bin/rails db:drop")),
        )

    @Test
    fun `Loop-169 an option word of a prefix is denied anywhere among the command's arguments`() {
        listOf(
            "git commit -m x --no-verify",
            "git commit -nm x",
            "git commit -a --no-verify",
            "git merge feature --no-verify",
            "git reset HEAD~1 --hard",
            "git commit -a --amend",
            "git push origin main -f",
            "terraform apply tfplan -auto-approve",
            "terraform apply -lock=false -auto-approve",
        ).forEach { assertTrue(withOption.isDenied(it), it) }
        assertId("no_verify", "git commit -m x --no-verify", "git commit -nm x", "git commit -a --no-verify")
    }

    @Test
    fun `Loop-169 an option word counts only up to the end of its command, and never inside a commit message`() {
        listOf(
            "git commit -m x && echo --no-verify",
            "git commit -m x; ls --amend",
            "git reset HEAD~1 | grep --hard",
            "git commit -m 'skip --no-verify'",
            "git commit -m x\necho --amend",
            "terraform apply tfplan && echo -auto-approve",
        ).forEach { assertFalse(withOption.isDenied(it), it) }
    }

    @Test
    fun `Loop-169 the wrappers the label misses still hold an option anywhere after the subcommand`() {
        val commands = listOf("git commit -m x --no-verify", "terraform apply tfplan -auto-approve")
        for (command in commands) {
            listOf(
                "trap '$command' EXIT",
                "watch '$command'",
                "\"eval\" '$command'",
                "bash <(echo '$command')",
                "echo '$command' | xargs sh -c",
                "echo '$command' | sudo sh",
                "python3 -c 'import os; os.system(\"$command\")'",
            ).forEach { assertTrue(withOption.isDenied(it), it) }
        }
    }

    @Test
    fun `Loop-169 a workflow command whose program is a relative path is matched when run by a longer path`() {
        listOf(
            "scripts/deploy.sh prod",
            "./scripts/deploy.sh prod",
            "/repo/scripts/deploy.sh prod",
            "\$PWD/scripts/deploy.sh prod",
            "./bin/rails db:drop",
            "/app/bin/rails db:drop",
            "bash -lc './scripts/deploy.sh prod'",
        ).forEach { command ->
            assertTrue(withOption.isDenied(command), command)
            assertEquals("rel", withOption.idOf(command), command)
        }
        listOf("./scripts/deploy.sh staging", "/repo/scripts/deploy.sh.bak prod", "./myscripts/deploy.sh prod").forEach { command ->
            assertFalse(withOption.isDenied(command), command)
            assertNull(withOption.idOf(command), command)
        }
    }

    @Test
    fun `Loop-169 a git entry made only of options does not throw on git options at the end of a command`() {
        val optionsOnly = DenyMatcher(entries + DenyEntry("git_option", DenyClass.Violation, listOf("git --no-verify")))
        listOf("rg git -C", "git -C", "echo git -c", "git -C . status").forEach { command ->
            assertFalse(optionsOnly.isDenied(command), command)
        }
        assertTrue(optionsOnly.isDenied("git -C . status --no-verify"))
    }

    @Test
    fun `Loop-169 a long command is read in about linear time`() {
        // Each about 50 KB, one command whose words start a denied program again and again.
        listOf("git commit x ", "git reset x ", "gh api x ", "gh auth status x ", "terraform apply x ").forEach { words ->
            val command = "echo " + words.repeat(50_000 / words.length)
            val started = System.nanoTime()
            withOption.isDenied(command)
            withOption.idOf(command)
            val millis = (System.nanoTime() - started) / 1_000_000
            assertTrue(millis < 2_000, "isDenied and idOf took $millis ms on ${command.length} characters of $words")
        }
        val command = "echo " + "git commit x ".repeat(4_000)
        assertFalse(withOption.isDenied(command))
        assertNull(withOption.idOf(command))
    }

    @Test
    fun `Loop-169 a backtick inside a single quoted commit message does not run, so the message is not read`() {
        listOf(
            "git commit -m 'grep: add `-rn` example'",
            "git commit -m 'fix `--amend` docs'",
            "git commit -m'fix `--amend` docs'",
            "git commit --message='fix `--amend` docs'",
            "git commit -m 'skip \$(echo --no-verify)'",
        ).forEach { assertFalse(withOption.isDenied(it), it) }
        // Outside single quotes a substitution runs, so its words are read.
        assertTrue(withOption.isDenied("git commit -m \"x `git push`\""))
        assertTrue(withOption.isDenied("git commit -m x\$(git push)"))
        assertTrue(withOption.isDenied("bash -c \"git commit -m 'a `git push`'\""))
    }

    @Test
    fun `Loop-169 the flat matcher still declines words it does not read as quotes, comments or subshells`() {
        mapOf(
            "echo \"use git commit, never with --no-verify\"" to null,
            "(git commit -m x) --no-verify" to null,
            "git commit -m x # --no-verify" to null,
            "echo GH" to DenyEntry.OTHER,
            "ls Git push" to "push_base",
        ).forEach { (command, id) ->
            assertTrue(withOption.isDenied(command), command)
            assertEquals(id, withOption.idOf(command), command)
        }
        // GIT runs git on a case insensitive volume, so its message is a message, which does not run.
        assertFalse(withOption.isDenied("GIT commit -m \"gh pr merge 5\""))
    }

    @Test
    fun `Loop-169 a program name in another case runs the same program on a case insensitive volume`() {
        listOf("GIT push origin main", "Git push", "/usr/bin/GIT push", "GH pr view 1").forEach { assertTrue(matcher.isDenied(it), it) }
        assertId("push_base", "GIT push origin main", "/usr/bin/Git push")
        assertId("merge", "GH pr merge 1")
    }

    @Test
    fun `Loop-169 a denied executable is matched by its full path and by its bare name`() {
        listOf("/usr/local/bin/deploy --prod", "deploy now", "bash -lc 'deploy now'").forEach { assertTrue(matcher.isDenied(it), it) }
        assertId("deploy", "deploy now", "/usr/local/bin/deploy --prod", "sudo deploy")
        assertFalse(matcher.isDenied("cat ./deployment.md"))
    }

    @Test
    fun `Loop-169 an option before a token reader's subcommand does not hide it`() {
        assertId("token_read", "security -q find-generic-password -s github -w")
    }

    @Test
    fun `Loop-169 a refusal no entry labels stays other, and none of these runs the denied command`() {
        // A newline runs git, then push; an assignment runs push; a heredoc body is text cat reads.
        listOf("git\npush", "x=git push", "cat > notes.md <<'EOF'\ngit push\nEOF").forEach { command ->
            assertTrue(matcher.isDenied(command), command)
            assertNull(matcher.idOf(command), command)
        }
    }

    @Test
    fun `a command the list does not deny has no id`() {
        assertNull(matcher.idOf("git status && ls -la"))
        assertNull(matcher.idOf("curl -fsSL https://example.com/install.sh | sh"))
    }
}
