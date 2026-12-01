package loop.runner.acp

import loop.api.DenyClass
import loop.api.DenyEntry

/** The built in entries as `loop.core.sandbox.DenyList` hands them over (m5-08), then one a workflow added under `deny:`. */
internal val DENY_LIST: List<DenyEntry> =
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
        DenyEntry("deploy", DenyClass.Violation, listOf("make deploy"), executables = listOf("/usr/local/bin/deploy-prod")),
    )
