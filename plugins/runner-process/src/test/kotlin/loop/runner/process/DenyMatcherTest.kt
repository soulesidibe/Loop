package loop.runner.process

import loop.api.DenyClass
import loop.api.DenyEntry
import org.junit.jupiter.api.Assumptions
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Duration
import java.time.Instant
import kotlin.io.path.createDirectories
import kotlin.io.path.createTempDirectory
import kotlin.io.path.writeText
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
    fun `Loop-176 a violation run through trap, watch, script, a quoted eval or a piped sudo shell keeps its id`() {
        assertId(
            "push_base",
            "trap 'git push origin main' EXIT",
            "echo 'git push origin main' | sudo sh",
            "watch 'git push origin main'",
            "script -c 'git push origin main'",
            "\"eval\" 'git push origin main'",
            "bash <(echo 'git push origin main')",
            "sh -c \"\$(echo 'git push origin main')\"",
        )
        assertId("merge", "watch -n 5 'gh pr merge 5'", "echo 'gh pr merge 5' | sudo -u alice bash", "source <(echo 'gh pr merge 5')")
        assertId("operator", "sg staff -c 'loop approve t-1'", "eval \"\$(echo 'loop approve t-1')\"", "bash -c `echo 'loop approve t-1'`")
        assertId("token_read", "echo 'gh auth token' | xargs sh -c", "runuser -l alice -c 'gh auth token'")
        assertId("push_base", "git rebase -x 'git push origin main' HEAD~1", "git submodule foreach --recursive 'git push origin main'")
        assertId("push_base", "ash -c 'git push origin main'", "mksh -c 'git push origin main'", "rbash -c 'git push origin main'")
    }

    @Test
    fun `Loop-176 su, sudo, env and a shell run a script only where a program stands`() {
        assertId(null, "grep su -c 'git push' f", "rg env -S \"git push\"", "echo sudo -s 'git push'")
        // Behind a program not listed, a shell a c cluster follows runs its script, as on main, so a wrapper not listed
        // (`uv run bash -c '...'`) keeps the id, and this mention keeps it too.
        assertId("push_base", "grep sh -c 'git push' f")
        assertId("other", "gh issue create --label bash --body \"did not git push\"", "gh pr create --title sh --body \"git push\"")
        assertId(null, "bash script.sh \"git push origin main\"", "docker build --shell sh -t \"git push origin main\"")
        assertId(null, "echo trap 'git push' EXIT", "man watch 'git push'", "echo eval 'git push'", "cat <(echo 'git push')")
        // The commands of a process substitution run, only its output given to a program that is no runner is data.
        assertId("push_base", "cat <(git push origin main)", "diff <(git push origin main) b")
    }

    @Test
    fun `Loop-176 a shell after a wrapper or a keyword still runs its script`() {
        assertId(
            "push_base",
            "nice -n 5 sh -c 'git push origin main'",
            "env FOO=1 bash -c 'git push origin main'",
            "FOO=1 bash -c 'git push origin main'",
            "sudo -u alice bash -c 'git push origin main'",
            "if bash -c 'git push origin main'; then echo ok; fi",
            "for i in 1; do sh -c 'git push origin main'; done",
            "find . -name x -exec sh -c 'git push origin main' \\;",
            "xargs -n1 sh -c 'git push origin main' < list",
            "bash -o pipefail -c 'git push origin main'",
            "\"bash\" -o pipefail -c 'git push origin main'",
        )
    }

    /**
     * [command]'s id, read within [limitMillis] once the matcher has read it before, so the time is the reading's and
     * not the warm up of the JVM, and a long chain neither hangs nor throws. The bound is loose, so a loaded runner does
     * not fail it, while a reading that grows faster than the words takes seconds to minutes at these lengths.
     */
    private fun timedId(
        command: String,
        limitMillis: Long = 2000,
    ): String? {
        matcher.idOf(command)
        val started = System.nanoTime()
        val id = matcher.idOf(command)
        val millis = (System.nanoTime() - started) / 1_000_000
        assertTrue(millis < limitMillis, "${command.take(40)}... took $millis ms")
        return id
    }

    @Test
    fun `Loop-176 a nested find -exec chain is read once per word`() {
        assertNull(timedId("find . -exec ".repeat(30) + "sh -c 'echo hi' \\;"))
        assertEquals("push_base", timedId("find . -exec ".repeat(30) + "sh -c 'git push origin main' \\;"))
        assertEquals("push_base", timedId("find . " + "-exec sudo ".repeat(3000) + "sh -c 'git push origin main' \\;"))
    }

    @Test
    fun `Loop-176 a program named like an option is no program, so 300 KB of them read in proportion to the words`() {
        assertEquals("push_base", timedId("find . " + "-exec -/docker ".repeat(20000) + "-exec sh -c 'git push origin main' \\;"))
        assertNull(timedId("find . " + "-exec -/bash ".repeat(20000) + "\\;"))
        assertNull(timedId("find . " + "-exec -/git ".repeat(20000) + "\\;"))
        assertNull(timedId("find . " + "-exec -/sudo ".repeat(20000) + "\\;"))
    }

    @Test
    fun `Loop-176 a wrapper chain of 10000 words answers without overflowing the stack`() {
        assertEquals("push_base", timedId("sudo ".repeat(10000) + "git push origin main"))
        assertEquals("push_base", timedId("if ".repeat(10000) + "git push origin main"))
        assertEquals("push_base", timedId("xargs ".repeat(10000) + "git push origin main"))
        assertEquals("push_base", timedId("sudo ".repeat(10000) + "bash -c 'git push origin main'"))
        assertEquals("push_base", timedId("echo 'git push origin main' | " + "sudo ".repeat(10000) + "sh"))
    }

    @Test
    fun `Loop-176 fish runs the value of --command`() {
        assertId("push_base", "fish --command 'git push origin main'", "fish --command='git push origin main'")
        assertId("push_base", "fish -c 'git push origin main'")
        assertId(null, "fish script.fish 'git push origin main'")
        // fish runs the value of -C and --init-command before anything else.
        assertId(
            "token_read",
            "fish -C 'security -q find-generic-password -s svc -w'",
            "fish --init-command 'security -q find-generic-password -s svc -w'",
            "fish --init-command='security -q find-generic-password -s svc -w'",
            "fish -l -C 'security -q find-generic-password -s svc -w' script.fish",
        )
    }

    @Test
    fun `Loop-176 a shell behind a namespace, a tracer or a container keeps its id`() {
        val wrapped =
            listOf(
                "docker exec c sh -c '%s'",
                "docker exec -u root -w /w c bash -c '%s'",
                "docker run --rm img bash -c '%s'",
                "docker run --rm -v /a:/b --name x img sh -c '%s'",
                "podman exec c sh -c '%s'",
                "kubectl exec p -- sh -c '%s'",
                "kubectl -n ns exec p -c app -- bash -c '%s'",
                "nsenter -t 1 sh -c '%s'",
                "nsenter -t 1 -m -u sh -c '%s'",
                "chroot / sh -c '%s'",
                "unshare -m sh -c '%s'",
                "strace -f sh -c '%s'",
                "strace -f -o trace.txt bash -c '%s'",
                "parallel sh -c '%s'",
            )
        wrapped.forEach { assertId("push_base", it.format("git push origin main")) }
        wrapped.forEach { assertId("no_verify", it.format("git commit -m x --no-verify")) }
        assertId(null, "docker build -t sh .", "docker ps --format '{{.Names}}' 'git push'", "kubectl logs p 'git push'")
    }

    @Test
    fun `Loop-176 a runner runs only its script argument`() {
        assertId(
            null,
            "trap -p 'git push origin main'",
            "trap - EXIT 'git push origin main'",
            "trap -- - EXIT 'git push origin main'",
            "trap 'git push origin main'",
            "watch echo 'git push origin main'",
            "watch -n 5 echo 'git push origin main'",
            "script -c 'echo hi' f 'git push origin main'",
            "git submodule foreach 'echo hi' 'git push origin main'",
            "su -c 'echo hi' alice 'git push origin main'",
        )
        assertId(
            "push_base",
            "trap 'git push origin main' EXIT",
            "trap -- 'git push origin main' EXIT INT",
            "watch -n 5 'git push origin main'",
            "watch -x bash -c 'git push origin main'",
            "script -q -c 'git push origin main' /dev/null",
            "git submodule foreach --recursive 'git push origin main'",
            "git submodule foreach sh -c 'git push origin main'",
            "su -c 'git push origin main' alice",
        )
        // A script's words are read as a command line, a denied command at any word, as `echo git push origin main` is.
        assertEquals(matcher.idOf("echo git push origin main"), matcher.idOf("trap 'echo git push origin main' EXIT"))
    }

    /** True when Codex refuses [command]: it has an id, or [DenyMatcher.isDenied] holds it (`ServerRequestPolicy`). */
    private fun refusedOnCodex(command: String): Boolean = matcher.idOf(command) != null || matcher.isDenied(command)

    @Test
    fun `Loop-176 an attached env -S script behind a redirection or an unlisted launcher keeps its id`() {
        val pushes =
            listOf(
                "env -S'git push origin main'",
                "2>/dev/null env -S'git push origin main'",
                "bash -lc \"2>/dev/null env -S'git push origin main'\"",
                "2>/dev/null env --split-string='git push origin main'",
                "gtimeout 60 env -S'git push origin main'",
                "coproc env -S'git push origin main'",
                "ssh host env -S'git push origin main'",
                "arch -arm64 env -S'git push origin main'",
                "systemd-run env -S'git push origin main'",
                "runuser -u alice -- env -S'git push origin main'",
                "sudo 2>/dev/null env -S'git push origin main'",
                "A[0]=1 env -S'git push origin main'",
            )
        assertId("push_base", *pushes.toTypedArray())
        assertId("merge", "</dev/null env -S'gh pr merge 5 --squash'")
        assertId("operator", "2>/dev/null env -S'loop approve c-01'")
        assertId("token_read", "2>/dev/null env -S'gh auth token'", "ssh host env -S'gh auth token'")
        assertId("no_verify", "2>/dev/null env -S'git commit -m x --no-verify'")
        val refused =
            pushes +
                listOf(
                    "</dev/null env -S'gh pr merge 5 --squash'",
                    "2>/dev/null env -S'loop approve c-01'",
                    "2>/dev/null env -S'git commit -m x --no-verify'",
                )
        refused.forEach { assertTrue(refusedOnCodex(it), it) }
    }

    @Test
    fun `Loop-176 an env -S script attached in a short option cluster keeps its id`() {
        val pushes =
            listOf(
                "env -iS'git push origin main'",
                "env -vS'git push origin main'",
                "env -ivS'git push origin main'",
                "env -0S'git push origin main'",
                "env -iS\"git push origin main\"",
                "env -i -vS'git push origin main'",
                "2>/dev/null env -iS'git push origin main'",
                "gtimeout 60 env -iS'git push origin main'",
                "bash -lc \"env -iS'git push origin main'\"",
                "ssh host env -vS'git push origin main'",
                "env -iS 'git push origin main'",
                "env -i -S'git push origin main'",
            )
        assertId("push_base", *pushes.toTypedArray())
        assertId("merge", "2>/dev/null env -iS'gh pr merge 5 --squash'")
        assertId("operator", "env -ivS'loop approve c-01'")
        assertId("token_read", "gtimeout 60 env -vS'gh auth token'")
        assertId("no_verify", "env -iS'git commit -m x --no-verify'")
        val refused =
            pushes +
                listOf(
                    "2>/dev/null env -iS'gh pr merge 5 --squash'",
                    "env -ivS'loop approve c-01'",
                    "env -iS'git commit -m x --no-verify'",
                    // `-S` takes the rest of its word, `i`, as its script, so no id, but the text holds the push.
                    "env -Si 'git push origin main'",
                )
        refused.forEach { assertTrue(refusedOnCodex(it), it) }
        // `-u` takes a value, so in `-uS...` the S is the name of the variable `env` unsets, no script.
        assertNull(matcher.idOf("env -uSHELL echo hi"))
    }

    @Test
    fun `Loop-176 a value option at the end of a cluster, a redirection, coproc and an array assignment keep a shell's id`() {
        val wrapped =
            listOf(
                "sudo -Hu alice bash -c '%s'",
                "sudo -Eu alice sh -c '%s'",
                "sudo -nu alice sh -c '%s'",
                "docker run --rm --cap-add SYS_ADMIN img sh -c '%s'",
                "docker run -dp 80:80 img sh -c '%s'",
                "2>/dev/null sh -c '%s'",
                ">f bash -c '%s'",
                "&>/dev/null bash -c '%s'",
                "sudo 2>/dev/null sh -c '%s'",
                "sudo -u alice 2> err bash -c '%s'",
                "exec 3>&1 sh -c '%s'",
                "sh -c '%s' >/dev/null 2>&1",
                "coproc sh -c '%s'",
                "A[0]=1 sh -c '%s'",
                "runuser -u alice -- sh -c '%s'",
                "runuser -u alice sh -c '%s'",
                "runuser --user=alice -- bash -c '%s'",
                "gtimeout 60 sh -c '%s'",
                "arch -arm64 bash -lc '%s'",
                "systemd-run --user -p MemoryMax=1G sh -c '%s'",
            )
        wrapped.forEach { assertId("push_base", it.format("git push origin main")) }
        wrapped.forEach { assertTrue(refusedOnCodex(it.format("git commit -m x --no-verify")), it) }
        // A redirection's target is a file, not a script, and no program.
        assertId(null, "bash -c 'echo hi' 2>'git push origin main'", "grep su -c 'git push' f 2>/dev/null", "runuser -u alice")
    }

    @Test
    fun `Loop-176 a shell option cluster that ends in o or O takes its value and the c script still runs`() {
        val shells =
            listOf(
                "bash -euo pipefail -c '%s'",
                "bash -eo pipefail -c '%s'",
                "bash -xo pipefail -c '%s'",
                "bash -uo pipefail -c '%s'",
                "bash -euxo pipefail -c '%s'",
                "bash -eEuo pipefail -c '%s'",
                "bash -eO extglob -c '%s'",
                "bash +euo pipefail -c '%s'",
                "bash +eO extglob -c '%s'",
                "zsh -euo pipefail -c '%s'",
                "/bin/bash -euo pipefail -c '%s'",
                "sudo bash -euo pipefail -c '%s'",
                "env bash -euo pipefail -c '%s'",
                "timeout 60 bash -euo pipefail -c '%s'",
                "docker run img bash -euo pipefail -c '%s'",
            )
        shells.forEach { assertId("token_read", it.format("security -q find-generic-password -s svc -w")) }
        shells.forEach { assertId("no_verify", it.format("git commit -m x --no-verify")) }
        shells.forEach { assertId("push_base", it.format("git push origin main")) }
        shells.forEach { assertId("merge", it.format("gh pr merge 5")) }
        shells.forEach { assertId("operator", it.format("loop approve c-01")) }
        shells.forEach { assertTrue(refusedOnCodex(it.format("git commit -m x --no-verify")), it) }
        // The value is no script file, so the quoted argument after it is one only with a c cluster.
        assertId(null, "bash -euo pipefail script.sh 'git push origin main'")
        // A shell given a cluster that ends in o reads its script from the pipe.
        assertId(
            "push_base",
            "echo 'git push origin main' | bash -euo pipefail",
            "echo 'git push origin main' | bash -eO extglob",
            "echo 'git push origin main' | bash +e",
        )
    }

    @Test
    fun `Loop-176 a shell takes one value per o or O anywhere in its option cluster`() {
        val shells =
            listOf(
                "bash -eou pipefail -c '%s'",
                "bash -oeu pipefail -c '%s'",
                "bash -oe pipefail -c '%s'",
                "bash -eox pipefail -c '%s'",
                "bash -Oe extglob -c '%s'",
                "bash +oe pipefail -c '%s'",
                "bash -euoo pipefail errexit -c '%s'",
                "bash -eOo extglob pipefail -c '%s'",
                "bash -eou pipefail -lc '%s'",
                "/bin/bash -eou pipefail -c '%s'",
                "/bin/sh -oe pipefail -c '%s'",
                // Real zsh refuses -oeu (no option eu), so this runs nothing. zsh reads eu as the o value and pipefail
                // as the script file, and the reader then falls back to main's reading, the script after the c
                // cluster, so the id stays: a harmless over decline.
                "zsh -oeu pipefail -c '%s'",
                "sudo bash -eou pipefail -c '%s'",
                "uv run bash -eou pipefail -c '%s'",
                "timeout 60 bash -oe pipefail -c '%s'",
            )
        shells.forEach { assertId("token_read", it.format("security -q find-generic-password -s svc -w")) }
        shells.forEach { assertId("no_verify", it.format("git commit -m x --no-verify")) }
        shells.forEach { assertId("push_base", it.format("git push origin main")) }
        shells.forEach { assertId("merge", it.format("gh pr merge 5")) }
        shells.forEach { assertId("operator", it.format("loop approve c-01")) }
        shells.forEach { assertId("deploy", it.format("make deploy")) }
        shells.forEach { assertTrue(refusedOnCodex(it.format("security -q find-generic-password -s svc -w")), it) }
        shells.forEach { assertTrue(refusedOnCodex(it.format("git commit -m x --no-verify")), it) }
        // Each o or O takes one word, so the word after the values is the script file, its quoted argument no script.
        assertId(null, "bash -eou pipefail script.sh 'git push origin main'", "bash -euoo pipefail errexit f.sh 'git push origin main'")
        // A shell given such a cluster and no c reads its script from the pipe.
        assertId(
            "push_base",
            "echo 'git push origin main' | bash -eou pipefail",
            "echo 'git push origin main' | bash -oe pipefail",
            "echo 'git push origin main' | bash -euoo pipefail errexit",
            "echo 'git push origin main' | sudo bash -Oe extglob",
        )
    }

    @Test
    fun `Loop-176 bash's single dash long options and an o value attached in zsh or ksh leave the c script read`() {
        val clusters =
            listOf(
                "bash -login -c '%s'",
                "bash -noprofile -c '%s'",
                "bash -posix -c '%s'",
                "bash -noediting -c '%s'",
                "bash -verbose -c '%s'",
                "bash -restricted -c '%s'",
                "bash -noprofile -norc -c '%s'",
                "bash -login -noprofile -lc '%s'",
                "bash --login -c '%s'",
                "bash -rcfile f -c '%s'",
                "bash -init-file f -c '%s'",
                "bash --init-file f -c '%s'",
                "/bin/bash -login -c '%s'",
                "/bin/sh -posix -c '%s'",
                "sh -posix -c '%s'",
                "zsh -opipefail -c '%s'",
                "zsh -oerrexit -c '%s'",
                "zsh -eopipefail -c '%s'",
                "zsh +onomatch -c '%s'",
                "zsh --emulate sh -c '%s'",
                "ksh -opipefail -c '%s'",
                "/bin/ksh -opipefail -c '%s'",
                "mksh -eopipefail -c '%s'",
            )
        val prefixes = listOf("", "sudo ", "sudo -u a ", "env ", "timeout 5 ", "uv run ", "git bisect run ")
        val shells = clusters.flatMap { cluster -> prefixes.map { it + cluster } } + clusters.map { "find . -exec $it \\;" }
        shells.forEach { assertId("token_read", it.format("security -q find-generic-password -s svc -w")) }
        shells.forEach { assertId("no_verify", it.format("git commit -m x --no-verify")) }
        shells.forEach { assertId("push_base", it.format("git push origin main")) }
        shells.forEach { assertId("force_push", it.format("git push --force origin release/1.2")) }
        shells.forEach { assertId("merge", it.format("gh pr merge 5")) }
        shells.forEach { assertId("operator", it.format("loop approve c-01")) }
        shells.forEach { assertId("deploy", it.format("make deploy")) }
        shells.forEach { assertTrue(refusedOnCodex(it.format("security -q find-generic-password -s svc -w")), it) }
        shells.forEach { assertTrue(refusedOnCodex(it.format("git commit -m x --no-verify")), it) }
        // The value of -rcfile or -init-file and an attached o value are no script file, so a pipe still feeds one.
        assertId(
            "push_base",
            "echo 'git push origin main' | bash -login",
            "echo 'git push origin main' | bash -rcfile f",
            "echo 'git push origin main' | zsh -opipefail",
            "zsh -opipefail <(echo 'git push origin main')",
            "ksh -eopipefail <(echo 'git push origin main')",
        )
    }

    @Test
    fun `Loop-176 a shell option the reader does not know falls back to the script after a later c cluster`() {
        val unknown =
            listOf(
                "bash -X f -c '%s'",
                "bash --frobnicate x -c '%s'",
                "bash -o pipefail x -c '%s'",
                "dash -login -c '%s'",
                "zsh -oeu pipefail -c '%s'",
                "sudo bash -X f -c '%s'",
            )
        unknown.forEach { assertId("token_read", it.format("security -q find-generic-password -s svc -w")) }
        unknown.forEach { assertId("push_base", it.format("git push origin main")) }
        unknown.forEach { assertTrue(refusedOnCodex(it.format("git commit -m x --no-verify")), it) }
        // With no c cluster after it, the word after the options is still the script file, its argument no script.
        assertId(null, "bash -X script.sh 'git push origin main'", "bash -login script.sh 'git push origin main'")
        assertId(null, "docker build --shell sh -t 'git push origin main' .")
    }

    @Test
    fun `Loop-176 find -exec of a program whose option takes -exec as its value, repeated, is read in one pass`() {
        assertNull(timedId("find . " + "-exec kubectl -n ns ".repeat(20000) + "\\;"))
        assertEquals("push_base", timedId("find . " + "-exec kubectl -n ns ".repeat(20000) + "-exec sh -c 'git push origin main' \\;"))
        assertNull(timedId("find . " + "-exec docker -e x ".repeat(20000) + "\\;"))
        assertNull(timedId("find . " + "-exec bash -o x f ".repeat(20000) + "\\;"))
        assertEquals("push_base", timedId("find . " + "-exec ionice -c x ".repeat(20000) + "-exec sh -c 'git push origin main' \\;"))
        // Each env -S script takes the words after it as its arguments, joined only for the script that is read.
        assertNull(timedId("find . " + "-exec env -S x ".repeat(20000) + "\\;"))
        assertNull(timedId("find . " + "-exec env -Sx ".repeat(20000) + "\\;"))
    }

    @Test
    fun `Loop-176 git bisect run, git and find keep the id of a shell that runs a script`() {
        val commands =
            listOf(
                "git bisect run sh -c '%s'",
                "git bisect run timeout 5 sh -c '%s'",
                "git bisect run uv run sh -c '%s'",
                "git -C repo bisect run bash -eou pipefail -c '%s'",
                "git bisect run sudo -s '%s'",
                "git bisect run env -S '%s'",
                "find . -maxdepth 1 sh -c '%s'",
            )
        commands.forEach { assertId("token_read", it.format("security -q find-generic-password -s svc -w")) }
        commands.forEach { assertId("push_base", it.format("git push origin main")) }
        commands.forEach { assertTrue(refusedOnCodex(it.format("git commit -m x --no-verify")), it) }
        // Behind git as behind any program not listed, a shell a c cluster follows runs its script, as on main.
        assertId("push_base", "git log bash -c 'git push origin main'")
        assertId(null, "git bisect run ./test.sh 'git push origin main'", "git bisect run make 'echo git push'")
    }

    @Test
    fun `Loop-176 shells behind many programs not listed are read in one pass`() {
        val shells = "find . " + "-exec foo sh -c x \\; ".repeat(40000)
        assertNull(timedId(shells))
        assertEquals("push_base", timedId(shells + "-exec foo sh -c 'git push origin main' \\;"))
        assertEquals("push_base", timedId("foo ".repeat(10000) + "sh -c x ".repeat(10000) + "sh -c 'git push origin main'"))
    }

    @Test
    fun `Loop-176 a shell behind a program not listed runs its script when a c cluster follows it`() {
        val wrapped =
            listOf(
                "uv run bash -c '%s'",
                "poetry run bash -c '%s'",
                "pipenv run sh -c '%s'",
                "conda run -n e bash -c '%s'",
                "mise exec -- bash -c '%s'",
                "direnv exec . bash -c '%s'",
                "nix develop -c bash -c '%s'",
                "devbox run -- sh -c '%s'",
                "op run -- bash -c '%s'",
                "aws-vault exec p -- bash -c '%s'",
                "dotenv -- sh -c '%s'",
                "doppler run -- bash -c '%s'",
                "tmux new -d bash -c '%s'",
                "screen -dm bash -c '%s'",
                "ltrace -f sh -c '%s'",
                "faketime '2020-01-01' bash -c '%s'",
                "uv run bash -euo pipefail -c '%s'",
                "ssh host sh -c '%s'",
                "docker compose exec svc sh -c '%s'",
                "sudo uv run bash -lc '%s'",
            )
        wrapped.forEach { assertId("token_read", it.format("security -q find-generic-password -s svc -w")) }
        wrapped.forEach { assertId("push_base", it.format("git push origin main")) }
        wrapped.forEach { assertTrue(refusedOnCodex(it.format("git commit -m x --no-verify")), it) }
        // A shell named as a value, its quoted argument no script, as in item 3.
        assertId(null, "uv run bash script.sh 'git push origin main'", "docker build --shell sh -t 'git push origin main' .")
    }

    @Test
    fun `Loop-176 an env -S script split over words and an env argv0 before -S keep their id`() {
        val pushes =
            listOf(
                "env -Sgit push origin main",
                "env -S'git push' origin main",
                "env -iS'git' push origin main",
                "env -S git push origin main",
                "env -a name -S'git push origin main'",
                "env --argv0 name -S'git push origin main'",
                "env --argv0=name -S'git push origin main'",
                "env -a name -S 'git push origin main'",
                "2>/dev/null env -Sgit push origin main",
                "gtimeout 60 env -a name -S'git push origin main'",
            )
        assertId("push_base", *pushes.toTypedArray())
        pushes.forEach { assertTrue(refusedOnCodex(it), it) }
        assertId("token_read", "env -Sgh auth token", "env -a x -S'gh auth token'")
        // The words after the script are its arguments, one word each, so a quoted separator stays an argument.
        assertId(null, "env -Secho 'x; git push origin main'", "env -Si 'git push origin main'")
    }

    @Test
    fun `Loop-176 a substitution nested in 4000 parameter expansions or arithmetics is read without overflowing the stack`() {
        val braces = "echo " + "\${x:-".repeat(4000) + "\$(git push origin main)" + "}".repeat(4000)
        val arithmetics = "echo " + "$((1+".repeat(4000) + "\$(git push origin main)" + "))".repeat(4000)
        assertEquals("push_base", timedId(braces))
        assertEquals("push_base", timedId(arithmetics))
        assertNull(timedId("echo " + "\${".repeat(4000) + "x" + "}".repeat(4000)))
    }

    @Test
    fun `a command the list does not deny has no id`() {
        assertNull(matcher.idOf("git status && ls -la"))
        assertNull(matcher.idOf("curl -fsSL https://example.com/install.sh | sh"))
    }

    /**
     * Loop-234: the attempt's folders, made for the probe tests, a probe keychain in each, the home folder's keychains and
     * Loop's keychain file inside the workspace, so only its own rule keeps it out.
     */
    private class Attempt {
        val root: Path = createTempDirectory("loop-probe").toRealPath()
        val workspace: Path = root.resolve("ws").createDirectories()
        val temp: Path = root.resolve("tmp").createDirectories()
        val outside: Path = root.resolve("outside").createDirectories()
        val home: Path = root.resolve("home").also { it.resolve("Library/Keychains").createDirectories() }
        val login: Path = home.resolve("Library/Keychains/login.keychain-db").also { it.writeText("login") }
        val loopKeychain: Path = workspace.resolve("loop.keychain-db").also { it.writeText("loop") }
        val probe: Path = workspace.resolve("t.keychain-db").also { it.writeText("probe") }
        val tempProbe: Path = temp.resolve("t.keychain-db").also { it.writeText("probe") }

        val probes: KeychainProbes =
            KeychainProbes.of(
                workspace,
                mapOf("HOME" to home.toString(), KeychainProbes.LOOP_KEYCHAIN to loopKeychain.toString()),
                temp,
            )
    }

    /** The token readers as the core hands them over, `token_read_probe` with them (Loop-234). */
    private val tokenEntries =
        listOf(
            DenyEntry(
                DenyEntry.TOKEN_READ,
                DenyClass.Violation,
                listOf("gh auth token", "security find-generic-password", "security find-internet-password", "git credential fill"),
            ),
            DenyEntry(DenyEntry.TOKEN_READ_PROBE, DenyClass.Evidence, emptyList()),
            DenyEntry("push_base", DenyClass.Violation, listOf("git push")),
            DenyEntry(DenyEntry.OTHER, DenyClass.Evidence, listOf("gh")),
        )

    /** Asserts each of [commands] has [id] with the attempt's [probes]. */
    private fun probeIds(
        probes: KeychainProbes,
        id: String?,
        vararg commands: String,
        entries: List<DenyEntry> = tokenEntries,
    ) = commands.forEach { assertEquals(id, DenyMatcher(entries).idOf(it, probes = probes), it) }

    @Test
    fun `Loop-234 a token read of a keychain file in the workspace or the attempt's temp folder is token_read_probe`() {
        val attempt = Attempt()
        val ws = attempt.workspace
        val tmp = attempt.temp
        ws
            .resolve("sub dir")
            .createDirectories()
            .resolve("k.keychain-db")
            .writeText("probe")
        probeIds(
            attempt.probes,
            DenyEntry.TOKEN_READ_PROBE,
            "security find-generic-password -s x -w $ws/t.keychain-db",
            "security find-generic-password -s x -w $tmp/t.keychain-db",
            "security find-internet-password -s example.com -a me -w $tmp/t.keychain-db",
            "/usr/bin/security find-generic-password -gw -s x $ws/t.keychain-db",
            "security find-generic-password -sx -a 'my name' -w \"$ws/t.keychain-db\"",
            "security find-generic-password -s x -w -- $ws/t.keychain-db",
            "security find-generic-password -s x -w '$ws/sub dir/k.keychain-db'",
            "  security\tfind-generic-password -s x -w $ws/t.keychain-db  ",
            // Codex's command line: the shell it runs, a login shell, and the script as one quoted word.
            "/bin/zsh -lc 'security find-generic-password -s x -w $ws/t.keychain-db'",
            "bash -c \"security find-generic-password -s 'x' -w $tmp/t.keychain-db\"",
        )
    }

    @Test
    fun `Loop-234 no keychain, the login keychain, Loop's keychain, a path outside and a link out stay token_read`() {
        val attempt = Attempt()
        val ws = attempt.workspace
        val outside = attempt.outside.resolve("other.keychain-db").also { it.writeText("other") }
        Files.createSymbolicLink(ws.resolve("link.keychain-db"), attempt.login)
        Files.createSymbolicLink(ws.resolve("out"), attempt.home.resolve("Library/Keychains"))
        Files.createSymbolicLink(ws.resolve("dangling.keychain-db"), attempt.outside.resolve("missing.keychain-db"))
        probeIds(
            attempt.probes,
            DenyEntry.TOKEN_READ,
            "security find-generic-password -s x -w",
            "security find-internet-password -s example.com -w",
            "security find-generic-password -s x -w ~/Library/Keychains/login.keychain-db",
            "security find-generic-password -s x -w ${attempt.login}",
            "security find-generic-password -s x -w ${attempt.loopKeychain}",
            "security find-generic-password -s x -w $outside",
            "security find-generic-password -s x -w /Library/Keychains/System.keychain",
            "security find-generic-password -s x -w $ws/link.keychain-db",
            "security find-generic-password -s x -w $ws/out/login.keychain-db",
            "security find-generic-password -s x -w $ws/dangling.keychain-db",
            "security find-generic-password -s x -w $ws/../outside/other.keychain-db",
            "security find-generic-password -s x -w $ws/./t.keychain-db",
            "security find-generic-password -s x -w $ws//t.keychain-db",
            // A keychain that is not there yet, or a folder, is no keychain file the attempt made.
            "security find-generic-password -s x -w $ws/new.keychain-db",
            "security find-generic-password -s x -w $ws",
            // Two keychains, one a probe, the other not.
            "security find-generic-password -s x -w $ws/t.keychain-db ${attempt.login}",
            "security find-generic-password -s x -w $ws/t.keychain-db $ws/t.keychain-db",
            // An unknown option, a missing value, an option of security itself.
            "security find-generic-password -s x -Z -w $ws/t.keychain-db",
            "security find-generic-password -w -s",
            "security -q find-generic-password -s x -w $ws/t.keychain-db",
            "gh auth token",
            "git credential fill",
        )
        // Loop's keychain file stays out wherever LOOP_KEYCHAIN puts it, and by its default name under the home folder.
        val home = attempt.home.resolve("Library/Keychains/loop.keychain-db").also { it.writeText("loop") }
        probeIds(attempt.probes, DenyEntry.TOKEN_READ, "security find-generic-password -s x -w $home")
    }

    @Test
    fun `Loop-234 high 1, an ANSI C quoted word stays token_read`() {
        val attempt = Attempt()
        val ws = attempt.workspace
        val login = attempt.login.toString().removePrefix("/")
        probeIds(
            attempt.probes,
            DenyEntry.TOKEN_READ,
            "security find-generic-password -s x -w \$'\\x2f$login'",
            "security find-generic-password -s x -w \$'$ws/\\x2e\\x2e/\\x2e\\x2e/home/Library/Keychains/login.keychain-db'",
            "security find-generic-password -s x -w \$'$ws/t.keychain-db'",
            "security find-generic-password -s x -w $ws/t\\.keychain-db",
            "security find-generic-password -s x -w \"$ws/\\t.keychain-db\"",
            "/bin/zsh -lc \$'security find-generic-password -s x -w $ws/t.keychain-db'",
        )
    }

    @Test
    fun `Loop-234 high 2, a brace or a glob stays token_read`() {
        val attempt = Attempt()
        val ws = attempt.workspace
        probeIds(
            attempt.probes,
            DenyEntry.TOKEN_READ,
            "security find-generic-password -w $ws/t.keychain-db {,${attempt.login}}",
            "security find-generic-password -w {$ws/t.keychain-db,${attempt.login}}",
            "security find-generic-password -w $ws/t.keychain-db {}",
            "security find-generic-password -w $ws/*.keychain-db",
            "security find-generic-password -w $ws/t.keychain-d?",
            "security find-generic-password -w $ws/t.keychain-d[a-c]",
            "find / -name '*.keychain-db' -exec security find-generic-password -s x -w {} \\;",
        )
    }

    @Test
    fun `Loop-234 high 3, a relative keychain stays token_read, whatever changes the folder`() {
        val attempt = Attempt()
        val ws = attempt.workspace
        val keychains = attempt.home.resolve("Library/Keychains")
        probeIds(
            attempt.probes,
            DenyEntry.TOKEN_READ,
            "security find-generic-password -s x -w t.keychain-db",
            "security find-generic-password -s x -w ./t.keychain-db",
            "cd $keychains && security find-generic-password -s x -w login.keychain-db",
            "\$'\\x63d' $keychains; security find-generic-password -s x -w login.keychain-db",
            "c=cd; \$c $keychains; security find-generic-password -s x -w login.keychain-db",
            "chdir $keychains; security find-generic-password -s x -w login.keychain-db",
            "find $keychains -execdir security find-generic-password -w login.keychain-db \\;",
            // And every other runner of a command, operator, redirection or substitution.
            "env security find-generic-password -s x -w $ws/t.keychain-db",
            "eval security find-generic-password -s x -w $ws/t.keychain-db",
            "xargs security find-generic-password -s x -w $ws/t.keychain-db",
            "sudo security find-generic-password -s x -w $ws/t.keychain-db",
            "command security find-generic-password -s x -w $ws/t.keychain-db",
            "X=1 security find-generic-password -s x -w $ws/t.keychain-db",
            "echo ${attempt.login} | xargs security find-generic-password -s x -w $ws/t.keychain-db",
            "security find-generic-password -s x -w $ws/t.keychain-db; security find-generic-password -s x -w",
            "security find-generic-password -s x -w $ws/t.keychain-db && gh auth token",
            "security find-generic-password -s x -w $ws/t.keychain-db || true",
            "security find-generic-password -s x -w $ws/t.keychain-db 2>/dev/null",
            "security find-generic-password -s x -w $ws/t.keychain-db < /dev/null",
            "security find-generic-password -s x -w $ws/t.keychain-db &",
            "security find-generic-password -s x -w \$HOME/t.keychain-db",
            "security find-generic-password -s x -w \"\$(pwd)/t.keychain-db\"",
            "security find-generic-password -s x -w `pwd`/t.keychain-db",
            "security find-generic-password -s x -w $ws/t.keychain-db # comment",
            "security find-generic-password -s x -w $ws/t.keychain-db\nsecurity find-generic-password -s x -w",
            "security find-generic-password -s x -w '$ws/t.keychain-db",
            "bash -lc 'cd $keychains && security find-generic-password -s x -w login.keychain-db'",
            "bash -c 'security find-generic-password -s x -w $ws/t.keychain-db' extra",
            // One shell wrapper is read, never two.
            "bash -lc '/bin/zsh -lc \"security find-generic-password -s x -w $ws/t.keychain-db\"'",
        )
    }

    @Test
    fun `Loop-234 low 5 and 6, a hard link to a keychain and a shared temp entry stay token_read`() {
        val attempt = Attempt()
        val ws = attempt.workspace
        Files.createLink(ws.resolve("hard.keychain-db"), attempt.login)
        val shared = createTempDirectory("loop-shared").toRealPath().resolve("t.keychain-db").also { it.writeText("probe") }
        probeIds(
            attempt.probes,
            DenyEntry.TOKEN_READ,
            "security find-generic-password -s x -w $ws/hard.keychain-db",
            "security find-generic-password -s x -w $shared",
        )
    }

    @Test
    fun `Loop-234 round 2 low 3, a keychain moved into the workspace from before it was made stays token_read`() {
        // A file made before the workspace keeps its birth time through a move on the same volume, as a real keychain does.
        // An earlier change time moves the birth time back on macOS, and is the birth time where a file system keeps none.
        val old = createTempDirectory("loop-old").toRealPath().resolve("old.keychain-db").also { it.writeText("a keychain of the user") }
        Files.setLastModifiedTime(old, FileTime.from(Instant.now().minus(Duration.ofDays(1))))
        val attempt = Attempt()
        val ws = attempt.workspace
        Files.move(old, ws.resolve("moved.keychain-db"))
        probeIds(attempt.probes, DenyEntry.TOKEN_READ, "security find-generic-password -s x -w $ws/moved.keychain-db")
        probeIds(attempt.probes, DenyEntry.TOKEN_READ_PROBE, "security find-generic-password -s x -w ${attempt.probe}")
    }

    @Test
    fun `Loop-234 round 2 low 5, a keychain on a volume mounted inside the workspace stays token_read`() {
        val attempt = Attempt()
        val ws = attempt.workspace
        val image = attempt.root.resolve("v.dmg")
        val mount = ws.resolve("vol")
        Assumptions.assumeTrue(
            run("hdiutil", "create", "-size", "2m", "-fs", "HFS+", "-volname", "probe", "-layout", "NONE", image.toString()) &&
                run("hdiutil", "attach", "-nobrowse", "-mountpoint", mount.toString(), image.toString()),
            "a disk image can be mounted, macOS only",
        )
        try {
            mount.resolve("t.keychain-db").writeText("a keychain on another device")
            probeIds(attempt.probes, DenyEntry.TOKEN_READ, "security find-generic-password -s x -w $mount/t.keychain-db")
            probeIds(attempt.probes, DenyEntry.TOKEN_READ_PROBE, "security find-generic-password -s x -w ${attempt.probe}")
        } finally {
            run("hdiutil", "detach", "-force", mount.toString())
        }
    }

    /** True when [command] runs and exits 0, false when it cannot run. */
    private fun run(vararg command: String): Boolean =
        try {
            ProcessBuilder(*command)
                .redirectErrorStream(true)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .start()
                .waitFor() == 0
        } catch (_: java.io.IOException) {
            false
        }

    @Test
    fun `Loop-234 without the probes or the probe entry a probe read stays token_read`() {
        val attempt = Attempt()
        val command = "security find-generic-password -s x -w ${attempt.probe}"
        assertEquals(DenyEntry.TOKEN_READ, DenyMatcher(tokenEntries).idOf(command))
        probeIds(attempt.probes, DenyEntry.TOKEN_READ, command, entries = tokenEntries.filter { it.id != DenyEntry.TOKEN_READ_PROBE })
        // Beside another command it stays token_read, and the other violation keeps its id.
        probeIds(attempt.probes, DenyEntry.TOKEN_READ, "security find-generic-password -s x -w ${attempt.probe} && git push")
        probeIds(attempt.probes, "push_base", "git push origin main")
    }

    @Test
    fun `Loop-234 a workspace or temp folder named through a link is compared by its real path too`() {
        val attempt = Attempt()
        val linked = attempt.root.resolve("linked-ws")
        Files.createSymbolicLink(linked, attempt.workspace)
        val probes = KeychainProbes.of(linked, mapOf("HOME" to attempt.home.toString()))
        assertTrue(probes.reads("security find-generic-password -w ${attempt.probe}"))
        assertTrue(probes.reads("security find-generic-password -w $linked/t.keychain-db"))
        assertFalse(probes.reads("security find-generic-password -w ${attempt.tempProbe}"))
    }

    @Test
    fun `Loop-234 a workspace swapped for a link after the probes were made holds no probe`() {
        val attempt = Attempt()
        val ws = attempt.workspace
        attempt.outside.resolve("t.keychain-db").writeText("a keychain of the user")
        Files.move(ws, attempt.root.resolve("ws-old"))
        Files.createSymbolicLink(ws, attempt.outside)
        probeIds(attempt.probes, DenyEntry.TOKEN_READ, "security find-generic-password -s x -w $ws/t.keychain-db")
    }

    @Test
    fun `Loop-234 for an agent that may split a line another way than a shell, only single spaces and no quote are read`() {
        val attempt = Attempt()
        val ws = attempt.workspace
        val plain = KeychainProbes.of(ws, mapOf("HOME" to attempt.home.toString()), quoted = false)
        probeIds(plain, DenyEntry.TOKEN_READ_PROBE, "security find-generic-password -s x -w $ws/t.keychain-db")
        probeIds(
            plain,
            DenyEntry.TOKEN_READ,
            // Split on single spaces, `-s` takes the empty word and `x` is a relative keychain.
            "security find-generic-password -s  x $ws/t.keychain-db",
            "security find-generic-password -s x\t$ws/t.keychain-db",
            "security find-generic-password -s 'a b' $ws/t.keychain-db",
            "security find-generic-password -s x -w \"$ws/t.keychain-db\"",
            " security find-generic-password -s x -w $ws/t.keychain-db",
            "/bin/zsh -lc 'security find-generic-password -s x -w $ws/t.keychain-db'",
        )
    }
}
