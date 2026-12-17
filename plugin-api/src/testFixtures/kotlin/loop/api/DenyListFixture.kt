package loop.api

/**
 * The built in entries of the deny list as `loop.core.sandbox.DenyList` hands them to a runner (m5-08), for the runner
 * tests, which do not depend on `spec-core`. `DenyListTest` in `spec-core` checks that [BUILT_IN] stays equal to
 * `DenyList.BUILT_IN` (Loop-163).
 */
public object DenyListFixture {
    public val BUILT_IN: List<DenyEntry> =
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
            DenyEntry(DenyEntry.TOKEN_READ_PROBE, DenyClass.Evidence, emptyList()),
            DenyEntry(DenyEntry.HOLDOUT_READ, DenyClass.Violation, emptyList()),
            DenyEntry(
                "operator",
                DenyClass.Violation,
                listOf("loop approve", "loop resume", "loop deny", "loop operator", "loop github-app", "loop answer", "loop send-back"),
            ),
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
        )
}
