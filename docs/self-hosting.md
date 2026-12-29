# Self hosting

From the end of M1 phase one, Loop works its own `ready-for-agent` issues. The running Loop is an installed build outside the repository. It changes only when the operator runs `./gradlew installLoop`, typically after merging work Loop should use, never during a run with active Attempts, and every Attempt records the version it ran with. This page covers the install, the version and how to run Loop on its own issues.

Written 2026-11-11 in issue m1-12. Terms follow [`CONTEXT.md`](../CONTEXT.md).

## Contents

1. [Install](#install)
2. [Version](#version)
   - [Java](#java)
3. [Known limits](#known-limits)
4. [Running Loop on its own issues](#running-loop-on-its-own-issues)
   - [Check the machine with loop doctor](#check-the-machine-with-loop-doctor)
   - [The sandbox block](#the-sandbox-block)
     - [The network allow list](#the-network-allow-list)
     - [The sandbox environment](#the-sandbox-environment)
     - [The Gradle distribution](#the-gradle-distribution)
   - [Issue ids in commands](#issue-ids-in-commands)
   - [Drain before a stop](#drain-before-a-stop)
   - [Sleep while work runs](#sleep-while-work-runs)
   - [Network loss](#network-loss)
   - [Gradle daemons per Attempt](#gradle-daemons-per-attempt)
   - [Notifications on your phone](#notifications-on-your-phone)
   - [Approvals in the middle of a run](#approvals-in-the-middle-of-a-run)
     - [The guard model](#the-guard-model)
     - [Shadow mode](#shadow-mode)
     - [The guard replay](#the-guard-replay)
   - [Loop mode on Loop's own backlog](#loop-mode-on-loops-own-backlog)
   - [Branch protection on Loop's main](#branch-protection-on-loops-main)
     - [The required checks](#the-required-checks)
     - [Backlog notes in batches](#backlog-notes-in-batches)
   - [Release branches](#release-branches)
5. [GitHub playground](#github-playground)
   - [Token](#token)
   - [A WORKFLOW.md for the playground](#a-workflowmd-for-the-playground)

## Install

Running Loop on its own issues stays on `installLoop`, a build of the checkout you work on. It installs the commits you merged, not only the last release, and it refuses while a run is live (exit 2 below), so a run's agents never lose the Loop they call in the middle of an Attempt. The one line installer, Homebrew and the release archives of the [README](../README.md#install) are for using Loop on other projects. The installer refuses an upgrade during a live run too, but installs only releases, and Homebrew cannot check for a run at all: its upgrade deletes the versioned folder the agents call.

```sh
./gradlew installLoop
./gradlew installLoop -PloopInstallDir=/path/to/dest
```

- The default destination is `$LOOP_HOME/install`, so `~/.loop/install` when `LOOP_HOME` is unset.
- The task builds the distribution with `installDist`, then runs its hidden `loop install --repo <repo> <dest>` command, which checks the destination and copies the build.
- The copy goes to `<dest>.tmp` first. An existing install is renamed to `<dest>.old`, the new build takes its place, and `<dest>.old` is deleted.
- `build` and `check` never run `installLoop`. The installed build changes only when you run it by hand, typically after merging work Loop should use. Never install during a run with active Attempts: stop the run first, then start it again on the new build. Each Attempt records the version it ran with, so a trace shows which build worked it.

Success prints `Installed loop <version> at <dest>.`, or `Installed loop (version unknown) at <dest>.` when no version was recorded, and exits 0. The install refuses with one of these exit codes:

| Exit | Reason | What to do |
|---|---|---|
| 1 | The destination is inside the repository, nests with the install the command runs from, holds `LOOP_HOME` or your home folder, cannot be read, or is a folder that is not empty and is not a Loop install. A leftover `<dest>.tmp` or `<dest>.old` that is not a Loop install is refused too. | Choose another path, or check the leftover folder. Nothing was changed. |
| 2 | A `loop run` is live under the same `LOOP_HOME`, or a run file or the run folder cannot be read. The message names the project, the pid and the workflow. | Stop the run with `loop stop <WORKFLOW.md>`, or check the file, then install again. |
| 3 | The copy or the swap failed. | Read the message. After a copy failure the destination is unchanged. After a swap failure the install tries to restore the previous build, and the message says where each build is. |

Only a live run blocks the install. The run file lock decides: a stale run file (its process is gone) is removed, as `loop stop` does, and an Attempt left open in the store by a dead process never blocks.

## Version

The version comes from the release tags, bare semver with no `v` prefix, through `git describe --tags --match '[0-9]*' --abbrev=12 --always --dirty`:

- On a release tag it is the tag: `0.1.0`.
- After a tag it is the tag, the number of commits since and the commit: `0.1.0-5-g3f2a9c1d7e4b`. This is a label, not a semver to compare: semver sorts it before `0.1.0`, though it is newer.
- With no tag reachable, or a clone without tags, it is the 12 character hex git SHA: `3f2a9c1d7e4b`. A tag that is not a semver gives the SHA too.
- `-dirty` is appended when tracked files had uncommitted changes at build time: `0.1.0-dirty`, `3f2a9c1d7e4b-dirty`.
- `unknown` means the build had no git (no `git` command, no `.git` folder, no commit) or git failed. Building the distribution never fails for this, but `./gradlew build` does fail on a source tree without git, because a test asserts that the installed version is a real one.

`build-info.properties`, at the root of the install, also records the full commit as `commit=<sha>`, so a build is traceable whatever its version.

Git runs when Gradle configures a build that includes the release archives (`loop-<version>.tar.gz` and `.zip`, named after the version), as `./gradlew build` does: a new commit or a dirty tree reconfigures that build once. Nothing compiled or tested depends on the version.

The version shows in three places:

- `loop --version` prints it.
- Every `attempt_started` event stores it as `loop_version` in its data, first and retry Attempts alike.
- The `loop trace` header shows it after the start time, as `loop <version>`. Attempts recorded before m1-12 have no version and no `loop` column.

### Java

`bin/loop` looks for Java in this order:

1. `runtime/bin/java` inside the install, when it is executable.
2. `bin/java` in `LOOP_JAVA_HOME`, when it is executable.
3. `bin/java` in `JAVA_HOME`.
4. `java` on the `PATH`.

`loop run` gives `LOOP_JAVA_HOME` to its agents. Its value is the home of the Java that runs Loop. The agent's `loop tool` commands then start on that Java. The agent's own `JAVA_HOME` does not change.

`bin/loop` sets and exports nothing. A packaged install bundles Java 25 as `runtime/`.

An agent and a check do not inherit the environment of Loop. From that environment, they get `HOME`, `PATH`, `USER`, `LOGNAME`, `SHELL`, `TMPDIR`, `LANG`, `TERM`, each `LC_*` name, and the names in `agent.env_allow`. An agent also gets the values of `agent.env`. To pass your `JAVA_HOME` to the build of a project, add `env_allow: [JAVA_HOME]` under `agent:`. For the full rule, see [the agent environment](spec-decisions.md#agent-environment-extension-m1-05-m1-23-bl-01-and-m5-11).

Loop needs Java 21 or later, whether it runs in a terminal or not. Before `bin/loop` starts the Java that it found, it reads `JAVA_VERSION` from the `release` file of that Java's home. When the version is older than 21, `bin/loop` stops with exit code 1. The message names the Java, for example `Loop needs Java 21 or later, found 17.0.2 at /path/to/jdk/bin/java (from JAVA_HOME)`. The source in the message is `runtime`, `LOOP_JAVA_HOME`, `JAVA_HOME` or `PATH`. A Java with no `release` file in its home, such as the macOS `/usr/bin/java` stub, starts without the check.

On Java 21 the terminal library loads JNA, which unpacks its native library into the `jna` folder of `TMPDIR`, the attempt's own temporary folder under a sandbox, unless `jna.tmpdir` is set, for example in `LOOP_OPTS`. Java 25 and later, such as the bundled runtime, do without JNA.

## Known limits

- The window between the live run check and the swap is not locked. A `loop run` started in that window can run from a half replaced install.
- The check sees only runs under the same `LOOP_HOME`. A run started with another `LOOP_HOME` is invisible to it.
- The run file lock is a POSIX file lock. On NFS and other network file systems it may not hold, so a live run can go unseen.
- There is no automatic reinstall. Merged slices reach the installed build only when you run `installLoop` again.
- A build with a new store schema version migrates the shared store at its first command, `loop status` included, and an older build then refuses to open it. Reinstall and restart every `loop run` of the machine together. To roll back to a build at or after m4-12, set the version back by hand to that build's: 7 for a build between m4-12 and m4-50, 8 before m4-25, 9 before m4-26, for example `sqlite3 ~/.loop/store.db 'PRAGMA user_version = 9'` for a build before m4-26. The migrations since m4-12 only add tables, indexes and columns that are nullable or have a default, which an older build ignores.
- Never roll back across m4-12 on a store that has run since. A store written by m4-12 or later holds namespaced ids, `<tracker id>:<native id>` (see [Namespaced issue ids](spec-decisions.md#namespaced-issue-ids-extension-m4-12)), with no schema change that marks them. Its version set back by hand, a build before m4-12 opens it with no error and reads those rows as native ids: its waits and claims are orphaned, and the ledger and `loop trace` by bare id miss the new rows. To run a build before m4-12, stop every `loop run` of the machine and move the store aside, `~/.loop/store.db` with its `store.db-wal` and `store.db-shm` files, so the old build starts with a fresh store (bl-191).
- Reverting to a Loop build before bl-213 leaves the isolated agy folders under `$LOOP_HOME/agy`, which that build's sweep never looks at, with `agy`'s transcripts in them. Remove that folder by hand, with no `loop run` live, after the revert (bl-230).

## Running Loop on its own issues

Loop's own [`WORKFLOW.md`](../WORKFLOW.md) dispatches `open` GitHub issues on `soulesidibe/Loop` (tracker `gh`, primary since m5-01) alongside remaining legacy `todo` issues in `.loop/issues/` (tracker `default`), both labeled `ready-for-agent`. It runs Claude Code in a clone of the project per issue on the branch `loop/<identifier>` (`workspace.git: clone`, see [`workspaces.md`](workspaces.md#clone-workspaces)), and asks the agent to end with a commit and `mcp__loop__move` (or `loop tool move review`).

1. Run Loop from the main checkout's `WORKFLOW.md`, never from a worktree. A worktree has no `.loop/issues/`, so Loop would find no issues there.
2. Make exactly one issue eligible. `max_concurrent_agents` is 1, so a second eligible issue waits for the first agent. Remove `ready-for-agent` from the others for now, or add a `blocked_by`.
3. Install and start the run:

   ```sh
   ./gradlew installLoop
   ~/.loop/install/bin/loop run /path/to/Loop/WORKFLOW.md
   ```

   The shell that starts the run needs `LOOP_PR_TOKEN` set, see [the token](#the-token), unless `WORKFLOW.md` names the token as `keychain:<service>`, see [a token in the Keychain](#a-token-in-the-keychain).

   On a new machine, run `~/.loop/install/bin/loop doctor /path/to/Loop/WORKFLOW.md` first, see [check the machine with loop doctor](#check-the-machine-with-loop-doctor).
4. See what the run is doing with `~/.loop/install/bin/loop status /path/to/Loop/WORKFLOW.md`, from any terminal. Follow the Attempt with `~/.loop/install/bin/loop trace <identifier>`. Since m3-01 a verified issue ends merged and `done`, or waits for `loop approve`, see [Loop mode](#loop-mode-on-loops-own-backlog).
5. Stop with `~/.loop/install/bin/loop stop /path/to/Loop/WORKFLOW.md`, or Ctrl+C in the terminal that runs it. To let the running issues finish first, drain the run instead, see [drain before a stop](#drain-before-a-stop).

A branch that already exists keeps its commits: a later attempt, one the retry queue dispatches, and a fresh dispatch after a move from `review` back to `todo` both reuse it, and the `before_run` hook only checks it out. Merges into `main` since then are synced from the prompt, not the hook: its "Your workspace" section tells the agent, on every dispatch, to run `git merge refs/loop/base/main` when `git merge-base --is-ancestor refs/loop/base/main HEAD` fails, resolve any conflict keeping the intent of both sides, commit the merge, then rerun the full `./gradlew build` before anything else (m1-42, bl-02). On a fresh branch the check passes and nothing happens. The agent never fetches. Loop merges pull requests on GitHub and never moves the main checkout's local `main`, so a branch cut from it started from the last pull and missed the merges since (on 2026-11-15, bl-85 branched without bl-84 and bl-86, its two blockers, and lost an attempt to a merge conflict). An agent that resolves a conflict can prove the build, a hook that hits one would fail the attempt.

Since bl-59 Loop fetches `main` itself before every attempt, the first and every retry, with its token and the isolated fetch of the merge check, since Loop's kind has `delivery.pull_request`. It records `base_fetched`, writes `refs/loop/base/main` at the fetched commit, and passes that commit to the `after_create` and `before_run` hooks as `LOOP_BASE_REF`, so a new branch starts from it. Loop never moves the local `main` or any other branch. The ref a prompt syncs with is therefore `refs/loop/base/main`: `git merge-base --is-ancestor refs/loop/base/main HEAD`, else `git merge refs/loop/base/main`, the ref the merge check's send back comment names too. A failed fetch does not hold the attempt: Loop records `base_fetch_failed`, logs a warning that `loop log`, `loop trace` and the run log show, and the hooks get the last fetched `refs/loop/base/main`, or no `LOOP_BASE_REF` before the first fetch, when the hook falls back to the local `main`. Details in [Base fetch before every attempt](spec-decisions.md#base-fetch-before-every-attempt-extension-bl-59).

Loop's own `WORKFLOW.md` uses the plain hooks of [`workspaces.md`](workspaces.md#usage) and a prompt that syncs with `refs/loop/base/main`, which Loop fetches before each run. The earlier `fetch-base.sh` workaround is gone.

Since m5-17 `clone` is the default of `workspace.git` on a git repository, and `hooks`, a git worktree made by the hooks, on any other folder; `hooks` stays a value a workflow can write. A worktree left by `hooks` mode is refused in clone mode, naming the mode and the fix (`write workspace.git: hooks until it is delivered, or in the project run git worktree remove --force <path>`), see [a worktree left when the mode turns to clone](workspaces.md#a-worktree-left-when-the-mode-turns-to-clone). Loop's own workflow writes `git: clone`, as a hardened workflow should, and `sandbox.kind: seatbelt` requires it.

Workspaces live in `workspaces/` at the repository root, which is gitignored. The agent keeps its progress file and evidence in `.scratch/<identifier>/` inside its workspace, also gitignored, so they are never committed.

### Check the machine with loop doctor

`loop doctor [path-to-WORKFLOW.md]` (r1-06) lists everything `loop run` would miss on this machine in one go, instead of one failed command at a time. It runs read only checks and prints one line per check: `ok`, `warn` or `fail`, the check's name and what it found, and for a line that is not `ok` the command or step that fixes it. It changes nothing, short of one step `loop run` also takes: under `sandbox.kind: seatbelt` the sign in line of `claude-code` and of `acp` with `preset: agy` unlocks the agent keychain with its empty password, as `loop run` does before it starts. It starts no model turn, writes nothing to a tracker and never prints a secret value. It exits 1 when a check fails and 0 otherwise, warnings included. Without an argument it uses `./WORKFLOW.md` when present; with no workflow only the machine wide checks run, and it says so.

| Check | What it looks at | `warn` or `fail` |
|---|---|---|
| `loop`, `java` | The version of Loop, the Java it runs on, its version and home, and where it came from: `runtime` (the install's `runtime/`), `LOOP_JAVA_HOME`, `JAVA_HOME` or `PATH`, as `bin/loop` picks it ([Java](#java)) | `fail` under Java 21 |
| `git`, `gh` | Each on the `PATH` and its version. `gh` only when the workflow has a GitHub tracker | `fail` without `git`, `warn` without `gh` |
| `keychain:<service>` | Loop's keychain file exists, unlocks with the empty password and holds the item | `fail`, with `loop keychain init` or `loop keychain set <service>` as the fix. Off macOS a `keychain:` reference fails |
| `$NAME` | Each variable the workflow references for a secret is set and not blank | `fail` |
| `workflow`, `tracker <id>` | The startup checks `loop run` makes before it dispatches, through the same code, then one read only request to each tracker, its issues in its active states | `fail` with the message of the check, `warn` with the warnings of the startup checks and [the keys that Loop does not read](#keys-that-loop-does-not-read). A tracker line warns when `loop run` would skip some of those issues as `untrusted_author`, naming how many, the associations and the fixes ([an App and a private membership](github-app.md#when-something-goes-wrong)) |
| `runner <kind> cli` | The command the runner of `runner.kind` starts, found the way the runner finds it, on the `PATH` Loop gives agents: the `PATH` of the shell that starts Loop, with the folder of the `loop` launcher first. `agent.env` cannot set `PATH`. A relative path with a `/`, which the runner resolves in each issue workspace, is not checked | `fail` when missing, with the install step as the fix. The version and sign in lines are then left out. `warn` for a relative path |
| `runner <kind> version` | The CLI's version against the runner's pinned major, the check the runner makes at startup | `fail` on another major or a version that cannot be read. `warn` when `runners.codex.command` starts codex through a wrapper such as `npx`, whose version and sign in are not codex's |
| `runner <kind> sign in` | Whether the CLI is signed in, by a probe that makes no model request (below). Under `sandbox.kind: seatbelt` the login of the runtime's agent home, made by `loop sign-in <runtime>`; under `none` the user's own | `fail` when not signed in, with `loop sign-in <runtime>` or the CLI's own sign in as the fix. `warn` "sign in not checked" when the CLI has no such probe or it gave no answer |
| `runner claude-code git identity` | Under `sandbox.kind: seatbelt`, the `user.name` and `user.email` of your global git config. The agent's own git config holds only these two keys. Not shown when `agent.env` sets `GIT_CONFIG_GLOBAL` or `sandbox.read_home` lists `~/.gitconfig` | `warn` when one of the keys is missing, since agent commits need both. The fix is `git config --global` with the key |
| `agent tools` | Only with a sandbox. An agent must start the `loop` launcher to use Loop's tools. The doctor runs `loop --version` in the agent's sandbox profile, in an empty temporary folder. It starts no agent | `fail` when the launcher does not start. The line gives the first line of its output. The fix names the folders to add to `sandbox.read_only` |
| `guards` | Only when a kind has `guards.deny`. Each language that the [deny guards](spec-decisions.md#deny-guards-extension-m2-13) read gets one line. The line shows the tests and the files that the patterns find: `guards: zig, 42 tests in 7 files`. The doctor reads only the files that git tracks ([the count](spec-decisions.md#the-tests-that-loop-doctor-counts-extension)) | `warn` when a language of `guards.languages` finds no test or no file. Also `warn` when a `test` pattern is slow or fails, or when git cannot list the files. Also `warn` when the project has [tests that the guards do not read](spec-decisions.md#the-warning-for-tests-that-the-guards-do-not-read-extension); `loop run` gives the same warning when it starts. If the doctor finds no test and cannot read a file, that is also a `warn`. Never `fail` |
| `disk` | The free disk under `workspace.root`, or under `LOOP_HOME` with no workflow | `warn` under 5 GB, `fail` under 1 GB |
| `caffeinate` | On macOS, `caffeinate` on the `PATH`, which keeps the Mac awake during a run ([sleep while work runs](#sleep-while-work-runs)) | `warn` |

The runner lines (r1-10) come from the runner plugin, through its `RunnerProvider.doctor` hook ([plugins](plugins/README.md#runner-checks-of-loop-doctor)). They check the runner of `runner.kind` only: a merge risk reviewer or a guard model of another runtime is checked by the startup warnings of the `workflow` line. No probe starts a model turn:

| Runner | Version | Sign in under `none` | Sign in under `seatbelt` |
|---|---|---|---|
| `claude-code` | `claude --version`, major 2 | `claude auth status`, which reads the local login and prints it as JSON. Only its `loggedIn` field is read, never the account it names. Both probes run with `CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC=1`, as every Claude Code process of Loop does | The agent keychain of `claude-code-home` unlocked with its empty password, then its login item looked up by its attributes, never its value, as `loop run` does before it starts |
| `codex-app-server` | `codex --version`, the major of the pinned `codex-cli` | `codex login status`, which reads the local login | `auth.json` in `codex-home`, checked by its existence only, never read |
| `acp`, `preset: agy` | `agy --version`, major 1, no older than the minimum | `agy models`, which the preset already runs at startup and which only lists the account's models. The line it printed on a failure is cut at 160 characters | The agent keychain of `agy-home` unlocked, then its login item looked up, as for `claude-code` |
| `acp`, no preset | none, an ACP agent pins no version | `warn`, sign in not checked: the agent offers no probe | same |
| `command` | none | none: one `ok` line, a shell command has no CLI or sign in of Loop's to check | none |

A runner plugin built before r1-10 has no checks: `loop doctor` then prints one `warn` line, `runner <kind>: the runner plugin has no checks`.

#### Keys that Loop does not read

Loop ignores a key of `WORKFLOW.md` that it does not know. A misspelled key then has no effect: with `budgets.per_dy_usd`, there is no limit on the spend. `loop doctor` and the start of `loop run` name each such key, with its full path:

```text
budgets.per_dy_usd is not a key of budgets, Loop ignores it (did you mean per_day_usd?)
```

The keys of `budgets` come first. It is a warning, so the exit code of `loop doctor` does not change and `loop run` starts. The last line of the doctor then gives the number of warnings, and not "Every check passed". A key that you add during a run gives the same warning in the log. Some sections, such as `channel` and `sandbox`, refuse a key that they do not know.

Loop gives no warning where you choose the names, such as the kinds and the variables of `agent.env`. It also gives none for the settings of a runner that `runner.kind` does not select.

#### The output at a terminal and in a pipe

At a terminal, `loop doctor` prints each result as soon as its check ends. The line under the results has a spinner and says what the doctor does now. It shows the seconds after 1 second, and what is slow after 5 seconds.

Each line starts with a symbol in place of the word:

| Symbol | Word |
|---|---|
| `✓` | `ok` |
| `▲` | `warn` |
| `✗` | `fail` |
| `●` | `on` |
| `○` | `off` |
| `?` | `unknown` |

The details of a check that passed, and of each part, are gray. A line that starts with `→` is a fix. When the work is done, the result line gives the number of checks that failed, warned and passed, and the time. In `loop init`, the result line comes before the next steps. A line where Loop hides a secret has no separate fix line.

- To turn the colors off, set `NO_COLOR` to any value. The symbols and the spinner stay.
- There is no spinner when `CI` has a value other than `false`, or when `TERM` is `dumb` or not set.
- A terminal that does not use UTF-8 gets the words, and a spinner of ASCII characters.

In a pipe or a file, each check and each part is one line with no style, also when `FORCE_COLOR` is set. The examples in these docs show this form. In a script, read this form.

At a terminal, `loop init` and `loop github-app create` use the same symbols and colors:

- A blue `?` starts each question. The answer that Return gives is in the brackets.
- The first words of a line are orange for a warning, red for a failure and green for a success.
- Commands are bold and blue.
- The next steps have numbers.
- A line for you to copy starts in the same column as in a pipe, and Loop does not break it.

In a pipe or a file, these two commands also print plain lines, with no titles and no numbers.

#### The parts that are on and off

After its checks, `loop doctor` prints one line for each part of Loop. `loop init` ends with the same lines. They say what the workflow does in this project, not if a check passed. So they never change the summary or the exit code.

- `on`: `WORKFLOW.md` turns the part on for the `code` kind. The part can still need a token or a sign in. The checks above show these.
- `off`: the part does not work. The line gives the reason. It also gives the fix, when there is one.
- `unknown`: Loop cannot tell, for example because the token is not stored yet.

When a part is `off` because of another part, its line names the first line to fix.

| Line | `off` when |
|---|---|
| `Issues` | Never. It names the tracker and the required labels |
| `Sandbox` | `sandbox.kind` is `none`. Agents and checks then run with the access of your user. Also when an iOS check uses a simulator outside the sandbox, or when `loop run` refuses the sandbox settings. The sandbox is for macOS only |
| `Checks` | The check is the placeholder of `loop init`, or no check builds or tests the project. Also when the only check is `acceptance_commands` and `loop run` refuses it |
| `Issue criteria` | The kind has no `acceptance_commands` check. Also when the check is the placeholder, or when the kind can take an issue from a tracker whose issue text is not trusted |
| `Test guards` | `guards.deny` is not set, the list of checks is empty, or Loop finds no test that it can read |
| `Pull request` | `pull_request` is not set, its git remote does not exist, or its `base` is not a branch name. Also when the kind attaches its result to the issue |
| `Merge risk` | Auto merge is off, or the program of the reviewer is missing or not signed in |
| `CI wait` | `ci` is `none`. Also when `ci_no_run` is `pass` and no workflow file runs for a pull request |
| `Auto merge` | `policy` is `human`, there is no pull request to merge, or an auto merge condition can never pass. Also when a GitHub ruleset needs an approval, or when `loop run` refuses the sandbox settings or the `acceptance_commands` check |
| `Branch rules` | No GitHub ruleset protects the base branch. Loop does not read classic branch protection |
| `Notifications` | A GitHub tracker posts with a token, or `pull_request` has a token of its own. GitHub does not notify you of comments from your own account. Also when `channel.approvers` is not set. With no GitHub tracker, there is no such line. See [post as a GitHub App](github-app.md) |

Some states need an explanation:

- `Auto merge: on` does not mean that Loop merges each result. Loop merges only a low risk change that passes each [auto merge condition](../CONTEXT.md). The other results wait for `loop approve <issue>`.
- `Issue criteria: on` does not mean that each criterion has proof. Loop runs only the [criteria with a command](agents/issue-tracker.md#runnable-criteria). It lists the others for you and never counts them as passed.
- Without the `acceptance_commands` check, a result can be `verified` when the command of a criterion fails. Loop does not run that command.
- With a GitHub tracker that trusts more than `OWNER`, `MEMBER` and `COLLABORATOR`, `loop run` refuses the `acceptance_commands` check. So the line tells you to change `trusted_associations` first, then to restart `loop run`. The line reads the file, so it can be `on` before the restart. If you need the other associations, keep the check off.
- An auto merge does not need the sandbox, the check of the criteria, a test that Loop can read, or the CI wait. So `Auto merge` can be `on` when one of these lines is `off`.
- `CI wait` reads the workflow files in your folder, also a file that you did not push yet. When the base branch is not checked out, Loop cannot always tell, and the line can be `unknown`.
- `Branch rules` sends one read request to GitHub with the pull request token, as `loop status` does. When GitHub does not answer, or when there is no token, the line is `unknown`.
- When the workflow does not load, there is only one line. It tells you to fix the `workflow` line first.

### The sandbox block

Since m5-20 `loop run` refuses a workflow with no `sandbox:` block, so an agent never runs unsandboxed in silence. The refusal is `invalid_config` and names both ways out:

```yaml
sandbox:
  kind: seatbelt   # the agents run in the macOS sandbox
```

```yaml
sandbox:
  kind: none       # the agents run unsandboxed, with all of your access
```

Since m5-25 Loop's own `WORKFLOW.md` says `kind: seatbelt`: its agents, checks, holdout checks and hooks run in the sandbox. `loop status` prints a `Sandbox` line with the kind, and a warning for `none`. Under `kind: seatbelt`, preflight also refuses:

- any system but macOS, naming it. On Linux write `kind: none`.
- `workspace.git: hooks` when a kind works in a git work tree, since a worktree keeps its git folder in the project. Write `workspace.git: clone`.
- a runner that cannot run in the sandbox, naming it: the `command` runner. Claude Code (m5-19), Codex (m5-21) and the ACP runner can.

Loop's own block gives the sandboxed processes a Gradle user home of their own, `GRADLE_USER_HOME: ~/.gradle-loop` in `sandbox.env` and the same folder in `writable` (see [the sandbox environment](#the-sandbox-environment)), so no agent writes `~/.gradle`, whose caches and wrapper your own builds run. Its `gradle.properties` is made once by hand: the `org.gradle.java.home` line of yours, so the sandboxed builds use the same JDK, and `kotlin.compiler.execution.strategy=in-process`, since the Kotlin daemon's folder is denied. The block also lists `init.d` and `gradle.properties` of `~/.gradle` under `read_only`, which keeps them unwritable even if `~/.gradle` is ever made writable, so no agent plants an init script or a setting in your own builds. It lists the same for `~/.gradle-loop`, with its `init.gradle` and `init.gradle.kts`. The distributions and caches of `~/.gradle-loop` stay writable, so an agent can still change what later sandboxed builds run, as it could with `kind: none`. The block lets the profiles read the JDKs of `~/Library/Java/JavaVirtualMachines`, and opens Maven Central and the Gradle hosts to the proxy. A build that needs another folder of your home folder shows a `sandbox_denied` on it in `loop show`: add the folder to `writable` or `read_home`.

**Switching on.** Loop reloads `WORKFLOW.md` while it runs, and a reload does not run the startup checks that refuse a runner that is not signed in to its agent home. So switch a running project in this order:

1. `loop drain`, and wait for the run to stop.
2. Reinstall (`installLoop`) from a `main` that holds m5-39 (`sandbox.env`) and m5-40 (the check profile Loop's own build passes in). An older installed build refuses the `env` key as an unknown key of `sandbox`, at start and at a live reload, so the run dispatches nothing until the reinstall.
3. Seed the separate Gradle home once, so the first sandboxed build does not download every dependency again (since Loop-551, Loop fetches a missing Gradle distribution on the host, see [the Gradle distribution](#the-gradle-distribution)): `mkdir -p ~/.gradle-loop/wrapper ~/.gradle-loop/caches`, then `cp -cR ~/.gradle/wrapper/dists ~/.gradle-loop/wrapper/` and `cp -cR ~/.gradle/caches/modules-2 ~/.gradle-loop/caches/` (on APFS, `-c` makes clones that take no extra space until they change). Then write `~/.gradle-loop/gradle.properties` as above.
4. The edit, or the pull of a `main` that holds it.
5. `loop run`. The refusals then run at start, no attempt runs under the old kind, and the `Sandbox` line of `loop status` shows `kind=seatbelt`.

**The way back.** If the sandbox blocks a run, you can switch to `kind: none`. First turn off auto merge: write `policy: human` under `delivery:`. Without a sandbox, the agent runs with your access, and Loop does not refuse auto merge. If the workflow has `channel.comments: true`, remove it too, because Loop refuses it under `kind: none`. Then write `kind: none` in the `sandbox:` block. The other keys of this block can stay. Restart `loop run`: `loop drain`, or `loop stop` when an attempt is stuck, then `loop run`, so no attempt started under the old kind goes on. No reinstall is needed: the kind is a key of `WORKFLOW.md`, not of the build. The `Sandbox` line of `loop status` then shows `kind=none` with its warning. Switch back to `seatbelt` the same way once the lists are fixed.

Before you switch to `seatbelt`, take gh's own token out of the login keychain, as [a token in the Keychain](#a-token-in-the-keychain) advises. See [the sandbox refusals](spec-decisions.md#the-sandbox-refusals-of-preflight-and-the-loop-status-sandbox-line-extension-m5-20) for the decisions.

#### The network allow list

Under `kind: seatbelt`, since m5-33, an attempt reaches the network only through a proxy `loop run` starts for it on `127.0.0.1`, and on `::1` at the same port. The agent's, the checks' and the hooks' profiles allow outbound connections only to the loopback interface, where the proxy listens and a build's own servers run. A check that runs with no proxy, one of a merge check after the attempt, reaches nothing off loopback: it builds on what the attempt's checks downloaded. The merge risk reviewer runs outside the attempt and keeps open outbound for its model API, so once it ran in an issue's workspace the audit says that workspace's network incomplete. A hook reaches nothing off loopback either: give it what it downloads beforehand. A command of `approvals.commands` you approve runs in the attempt's turn as one of its checks, so it goes through the attempt's proxy like them (m5-31). The proxy lets through the hosts of the runner's model API, declared by the runner, and the hosts of `sandbox.network.allow`; it refuses every other host with a `403` and records `network_refused`, which the audit of the attempt reads as a violation and parks the issue on. One exception: a host refused as off the list (reason `not_allowed`) that the same attempt then asks for with `request_approval`, whatever the answer, is evidence only; a poll of a request still pending is no new ask, and a refused approved host whose name resolves to an address that is not public stays a violation. See [a refused host and the audit](spec-decisions.md#a-refused-host-and-the-audit-fix-loop-291) for the rule. Under `kind: none` no proxy starts and the audit says network not audited.

List what the builds reach, the package registries first:

```yaml
sandbox:
  kind: seatbelt
  network:
    allow:
      - repo.maven.apache.org:443  # a port keeps the host to that port
      - "*.gradle.org"              # every name under gradle.org, not gradle.org itself
      - host: nexus.corp.example    # a registry of your own network,
        local: true                 # reached at a private address too
    ask:
      - host: registry.npmjs.org
      - pypi.org                 # a plain string is the host alone
```

A host is a DNS name of two labels or more, `*.` and a name, or an IP address, each with an optional port; without one it covers ports 443 and 80. The proxy connects a host only at a public address, unless its entry says `local: true`. `ask` lists the hosts an agent may ask you to open with `request_approval`; with none listed it may ask for any public host. `loop approve` opens an approved host to the attempt's proxy at once. Since Loop-499 the host stays approved for the issue until the issue is delivered or closed: every later attempt of the issue, after an answer, a send back, a merge check rework, a resume or a retry, reaches it with no new request, and a `request_approval` for it is approved at once with no notice. Another issue asks again, and so does the issue once reopened or dispatched again after its delivery. Loop also ends the approval when the issue leaves the active states while it holds it, for example when a human moves it out of them mid flight, or at the agent's own handoff in a workflow with no `kinds:`. A move to `needs_info` is a handoff too, in Loop mode as well, so a `needs_info` result ends the issue's host approvals and the attempt after the answer asks for them again; an agent that asks its question with `ask` keeps them. A workflow can list these hosts in the prompt with `loop.approved_hosts`. A host of `allow` needs no request.

The processes find the proxy through `HTTPS_PROXY`, `HTTP_PROXY` and their lower case pair, which curl, git, SwiftPM, `xcodebuild`, Claude Code, Codex and `agy` read. The URL carries a secret of the attempt, which the proxy asks of every request, so another attempt's process cannot use it. The JVM reads none of the variables, so Gradle gets the proxy as `-Dhttps.proxyHost`, `-Dhttps.proxyPort`, `proxyUser`, `proxyPassword` and their `http.` set in `GRADLE_OPTS`, which reaches its daemon too. The proxy host that Gradle gets is `::1`, not `127.0.0.1`. The JVM opens dual stack sockets, so its connection to `127.0.0.1` goes to the IPv4 mapped address. On macOS 26 the profiles do not let that connection through (see below), and the build stops before Gradle starts. The other tools keep `127.0.0.1` in `HTTPS_PROXY`. If the proxy cannot listen on `::1`, Loop does not start the attempt and gives the reason: `cannot start the network proxy of the attempt`. Gradle 9.7 resolves dependencies through a proxy at `::1`. The seatbelt CI job checks a JVM through the proxy at `::1` on macOS 26. On macOS 27 the JVM also reaches `127.0.0.1`, so a run on macOS 27 does not show the fix. `GRADLE_OPTS` also sets `jdk.http.auth.tunneling.disabledSchemes` to an empty value, so the JDK's `HttpURLConnection` sends the secret through an HTTPS tunnel too (Loop-551). Loop never sets `JAVA_TOOL_OPTIONS`, which makes every JVM print a line on its standard error. A tool of your own that ignores the variables gets refused at the profile: its direct connection is a `sandbox_denied` of `network-outbound`, which the audit keeps as evidence. See [the network proxy](spec-decisions.md#the-network-proxy-and-the-allow-list-extension-m5-33) for the decisions.

The proxy connects directly: it ignores a proxy of your own environment, so on a network that reaches the internet only through a corporate proxy an attempt reaches nothing. The loopback interface stays open to every profile, so a local forwarder you run there (`ssh -D` for example) is a way out; stop it while Loop runs. Codex resolves names through the proxy, and the DNS resolver's socket stays closed to its agent. A process under any profile but one that watches other processes (the iOS test check) cannot read another process's arguments and environment, so a JVM's `ProcessHandle.info()` throws `Operation not permitted` for a process outside the sandbox, its parent included; a tool of your build that reads it fails or must catch it. Gradle and its daemon work. A JVM's socket is dual stack, so its connection to `127.0.0.1` goes to the IPv4 mapped `::ffff:127.0.0.1`, which the profiles' loopback rule (Seatbelt's `localhost`) does not match on macOS 26: the connection fails with `Operation not permitted`, and the audit records a `network-outbound` denial of `remote:*:<port>`. macOS 27 lets it through. Gradle's loopback connections are allowed by address: under a sandbox kind Loop sets `GRADLE_DAEMON_BIND_ADDRESS` to `::1`, so Gradle's daemon and its workers listen on the IPv6 loopback address, which the rule matches, and Gradle's client and the workers connect there. Keep `::1`, or leave the variable unset in `sandbox.env`: `127.0.0.1` there breaks Gradle on macOS 26. A test of your build whose JVM connects to a server at `127.0.0.1` needs `::1` there, or a client socket of the IPv4 family (`SocketChannel.open(StandardProtocolFamily.INET)`), a plain IPv4 connection that the rule matches, as Loop's own proxy tests use. The seatbelt CI job on macOS 26 checks both addresses on each push. The audit says network incomplete when a refusal could not be recorded, the proxy turned a request away for lack of room or could not read the approvals, or a merge risk reviewer ran with open outbound in the workspace: the record then cannot vouch for every call.

After an upgrade that brings the proxy, watch one attempt for `network_refused` events in `loop trace <identifier>` and add the registries they name to `allow`.

#### The checks' temporary folder

Under `kind: seatbelt` each check, holdout check and approved command gets a temporary folder of its own as `TMPDIR`, a `loop-check-` folder of `/private/tmp`, removed once it ended (m5-40, before it a folder of the user temporary folder). Every other profile denies it, the agent's, a hook's and another check's, since each denies the `loop` entries of `/tmp`. The folder is pinned: the check cannot move it away or put another folder at its name. A JVM ignores `TMPDIR` on macOS: Loop's own build makes a folder in it for its test JVMs and passes that folder as `java.io.tmpdir` (`build-logic`), and a build of yours that makes temporary files named `loop*` in the JVM's temporary folder needs the same, or the profile denies them. With Gradle's configuration cache enabled, test tasks must also avoid snapshotting `TMPDIR` at configuration time (for example by updating `TMPDIR` from the live process in `doFirst` rather than calling `setEnvironment(environment...)` during configuration), or a check that reuses an earlier run's cache inherits a deleted temporary folder.

Unlike workspace hooks, the check profile keeps `~/.gitconfig` and `~/.config/git/*` unreadable. Build steps and tests that run `git` inside a check must isolate git from the owner's global config (for example `GIT_CONFIG_GLOBAL=/dev/null`, `GIT_CONFIG_SYSTEM=/dev/null`, `GIT_CONFIG_NOSYSTEM=1`, and a temporary `HOME` or `core.excludesFile=/dev/null` and `core.attributesFile=/dev/null`). Loop's tests use the shared `IsolatedGit` helper in `plugin-api` test fixtures for this.

A check connects to no Unix socket, not even one it bound in its own `TMPDIR`; only the literal sockets a resource grants, the iOS test runner's, are reached. Seatbelt matches a socket by its path at connect time, and a rename keeps the listener, so any folder of sockets a check may reach would let it move an outside listener's socket there and connect. So the tests of your project that need to connect to a Unix socket, a database on a socket, a Python `multiprocessing` manager or a client of the Docker socket for example, cannot pass a check under `kind: seatbelt`: skip them inside a sandbox, or keep that project on `kind: none`. Loop's own tests do the first: the 236 tests that connect to a Unix socket, the `loop run` tests whose fake agent calls `loop tool` and the broker socket tests, skip in a check when a probe socket cannot connect. CI runs them on Linux, and since it sets `CI`, a probe that fails there fails the test rather than skip it. See [the check's temporary folder and its Unix sockets](spec-decisions.md#the-checks-temporary-folder-and-its-unix-sockets-extension-m5-40).

#### The sandbox environment

Since m5-39 `sandbox.env` gives the same variables to every process Loop runs in the sandbox: the agent of every runner, the checks, the holdout checks, the commands of `approvals.commands` you approved, which run as checks, and the workspace hooks. Under `kind: none` it has no effect. The notice hooks, which always run on the host, and the merge risk reviewer do not get it. `agent.env` still reaches the agent alone.

```yaml
sandbox:
  kind: seatbelt
  env:
    GRADLE_USER_HOME: ~/.gradle-loop  # the sandboxed processes' own Gradle user home
  writable:
    - ~/.gradle-loop                  # sandbox.env makes no folder writable by itself
```

A value is a string, kept as written, but a value that starts with `~/` is resolved against your home folder, as the paths of the block are. No variable is expanded. Preflight refuses, with `invalid_config` naming the entry:

- a name that is not a variable name (`[A-Za-z_][A-Za-z0-9_]*`), or a value that is not a string or holds a `$`, so no secret reaches a process through the key.
- a name Loop sets itself for a sandboxed process: `HOME`, `TMPDIR`, `PATH`, any `LOOP_*` name and the proxy variables (`HTTPS_PROXY`, `HTTP_PROXY`, `https_proxy`, `http_proxy`, `NO_PROXY`, `no_proxy`).
- a name `agent.env` sets too, so which value the agent gets is never in doubt. Set it in one of them.
- a name the workflow references as `$NAME` anywhere, a tracker token for example, and `ANTHROPIC_API_KEY` or `ANTHROPIC_AUTH_TOKEN`, which `agent.env_allow` refuses too.

Loop's own variables still apply on top. A `GRADLE_OPTS` of `sandbox.env` keeps Loop's daemon registry and proxy options appended, and a `GRADLE_DAEMON_BIND_ADDRESS` of it wins over Loop's `::1`. The `daemon` folder of a `GRADLE_USER_HOME` of `sandbox.env` is denied in every profile, as `~/.gradle/daemon` is, so the sandboxed builds never meet a daemon of yours.

Loop also sets `TMPPREFIX` to a path in the temporary folder of the process. The zsh shell writes the text of a heredoc to a file at this path. Without the variable, zsh uses `/tmp`, which the sandbox closes, and the command writes an empty file. A `TMPPREFIX` of `sandbox.env` wins over Loop's value. Its folder must then be in `sandbox.writable`. Loop replaces a `TMPPREFIX` from any other place, `agent.env` included.

`sandbox.env` makes no folder writable: list every folder it names in `sandbox.writable` too, or the processes cannot write there. An attempt reads the key from the workflow it starts with, like the rest of the block.

The trade-off is yours. A folder of `sandbox.writable` is shared between the sandboxed processes and your own tools. Sharing saves disk, but when your own tools run code from that folder, as Gradle does from `~/.gradle/caches` and `~/.gradle/wrapper`, an agent could plant code there that your next build runs outside the sandbox. A separate copy for the sandboxed processes, through the tool's own variable in `sandbox.env`, is safe, and it takes the disk twice: the first attempts download again what your own copy already holds.

Some variables, as examples only. Check each against the tool's own docs before you rely on it:

| Tool | Variable | Example value |
|------|----------|---------------|
| Gradle | `GRADLE_USER_HOME` | `~/.gradle-loop` |
| npm | `npm_config_cache` | `~/.npm-loop` |
| pip | `PIP_CACHE_DIR` | `~/.cache/pip-loop` |
| uv | `UV_CACHE_DIR` | `~/.uv-loop/cache` |
| Composer | `COMPOSER_HOME` | `~/.composer-loop` |
| Cargo | `CARGO_HOME` | `~/.cargo-loop` |
| Maven | `MAVEN_USER_HOME` | `~/.m2-loop` |
| Go | `GOPATH` and `GOCACHE` | `~/.go-loop` and `~/.go-loop/build` |

Maven itself uses `MAVEN_USER_HOME` only in its wrapper. When `sandbox.env` sets this variable, Loop also puts the local repository of Maven in the folder that it names. To choose another folder, set `-Dmaven.repo.local` in a `MAVEN_OPTS` of `sandbox.env`. When `sandbox.env` sets `MAVEN_USER_HOME` or `MAVEN_OPTS`, Loop also gives Maven the network proxy of the attempt. See [the decisions](spec-decisions.md#sandboxenv-one-environment-for-every-sandboxed-process-extension-m5-39).

#### The Gradle distribution

The Gradle wrapper cannot download its distribution in the sandbox. `services.gradle.org` redirects the download to GitHub hosts, and the allow list does not have them. Loop keeps the list narrow, because these hosts serve much more than Gradle. Since Loop-551, Loop fetches the distribution on the host, outside the sandbox.

Loop does this when an attempt prepares its workspace, under a sandbox kind other than `none`, and only when `sandbox.env` sets `GRADLE_USER_HOME` to an absolute path. Loop never writes your own `~/.gradle`. Loop reads `distributionUrl` in `gradle/wrapper/gradle-wrapper.properties` of the workspace:

- Loop fetches only when `sandbox.network.allow` covers `services.gradle.org`, as `*.gradle.org` in Loop's own block does. Remove the host from the list to stop the fetch.
- Loop fetches only an `https` URL of `services.gradle.org`, with no port, user name, query or fragment. Loop leaves any other URL to the wrapper, and writes a log line.
- Loop follows the redirects on the host, at most 5, and only to `services.gradle.org`, `downloads.gradle.org`, `github.com`, `objects.githubusercontent.com` and `release-assets.githubusercontent.com`. `services.gradle.org` redirects the `.sha256` file to `downloads.gradle.org`, and the zip to the GitHub hosts. Loop does not compare these redirect hosts with `sandbox.network.allow`. This is by design: the list stays without the GitHub hosts, and only Loop, not a sandboxed process, goes to them.
- Loop puts the zip where the wrapper looks for it, under `wrapper/dists` of the Gradle home of `sandbox.env`. The wrapper then checks the zip and unzips it, with no network.
- Loop checks the SHA-256 of the zip against `distributionSha256Sum`. When the properties do not give one, Loop uses `<distributionUrl>.sha256` from `services.gradle.org`.
- On a mismatch or a download error, Loop deletes what it wrote and logs why. The attempt continues, and the wrapper tries the download itself. After a mismatch, the same `loop run` does not download that zip again with the same sum. After another error, it waits 15 minutes before it tries again. Loop does not keep these failures between runs. A new `loop run` downloads the zip again and finds the same wrong sum. To stop this, correct `distributionSha256Sum`.
- Loop does not fetch a distribution that is already in the Gradle home.

The sandboxed processes can write the workspace and the Gradle home, so Loop does not trust what they hold. Loop refuses a store path of the properties that is absolute or that goes out of the Gradle home. Loop reads the properties only when no link is on their path and when they are at most 64 KiB. Loop also refuses a link on the path of the zip, the Gradle home included, and writes nothing through it. Loop downloads the zip into a new temporary folder of its own, which no sandboxed process can write. Loop reads the published sum in memory. Nothing of the fetch is in the Gradle home until Loop moves the checked zip there with one rename. After the move, Loop checks that the zip at the wrapper's path is the file it moved. A download stops after 10 minutes, after 60 seconds with no data, or above 512 MB. Loop deletes a part file that a stopped `loop run` left, when the part file is older than 30 minutes.

The fetch is a request of Loop itself, not of a sandboxed process. So it does not go through the proxy, it asks for no approval, and the audit records no `network_refused` for the GitHub hosts.

`loop trace <identifier>` shows each fetch as a `gradle_distribution_fetch` event, with the URL, the outcome and the duration. See [the decisions](spec-decisions.md#the-gradle-distribution-fetched-on-the-host-fix-loop-551).

#### Swift packages from GitHub

A sandboxed Swift build cannot fetch a package from `github.com`, because the allow list does not have this host. Loop can copy the pinned packages on the host instead, outside the sandbox, into `~/.loop-tools/packages`. Loop also writes `~/.loop-tools/packages/gitconfig`. With this git config, git reads the copies in place of `github.com`.

To use the copies, let the sandbox read the folder and give its git config to the builds:

```yaml
sandbox:
  kind: seatbelt
  read_home:
    - ~/.loop-tools/packages
  env:
    GIT_CONFIG_GLOBAL: ~/.loop-tools/packages/gitconfig
    GIT_AUTHOR_NAME: Your Name
    GIT_AUTHOR_EMAIL: you@example.com
    GIT_COMMITTER_NAME: Your Name
    GIT_COMMITTER_EMAIL: you@example.com
```

The agent also gets this `GIT_CONFIG_GLOBAL`, and the file has no name and no email. So the four other variables give the agent the identity that its commits need. Remove a `GIT_CONFIG_GLOBAL=/dev/null` that `loop init` wrote at the start of the check.

Loop makes the copies when an attempt prepares its workspace, under a sandbox kind other than `none`:

- Loop copies nothing when `read_home` does not cover `~/.loop-tools/packages`.
- Do not list this folder, or a folder above it, in `writable`, in any workflow. Git on the host reads the copies, so an agent that can change them can run a command on the host. Loop copies nothing for a workflow that lists it.
- Loop reads each `Package.resolved` of the base branch, never the one of the workspace. A package that the agent adds, or a version that it changes, has no copy until the change is on the base branch.
- Loop copies only `https://github.com/<owner>/<repo>` packages, with no login. It skips another host and an `ssh` URL. The fetch of a private repository fails.
- For `xcodebuild`, add `-scmProvider system`. With `-scmProvider xcode`, Xcode ignores this git config and goes to `github.com`. The [`ios_ui_test` check](plugins/resource-ios.md#the-ios_ui_test-check) passes `-scmProvider system` itself and needs no resource. In a `command` check, `xcodebuild` must also write its user caches. Set [`CFFIXED_USER_HOME`](plugins/resource-ios.md#the-ios_ui_test-check) in the command, or use the [`ios-simulator` resource](plugins/resource-ios.md). We tested `swift test` with the copies that Loop makes. We tested `ios_ui_test` with copies that we made by hand, with the same git config.
- Loop copies the whole history of the pinned commit. The first copy of a large package can take some minutes.
- One fetch stops after 10 minutes, or after 60 seconds with almost no data. When the packages of an attempt took more than 10 minutes, Loop starts no new fetch, and the next attempt fetches the others. A fetch that stopped starts again from zero, so a very large package on a slow network can fail each time.
- A failure never fails the attempt. The same `loop run` waits 15 minutes before it tries that commit again.
- Loop does not copy the git submodules of a package.

The copies are shared by all your projects, and Loop never deletes them. You can delete `~/.loop-tools/packages` when no `loop run` is active. The next attempt makes it again.

`loop trace <identifier>` shows each copy as a `swift_package_copy` event, with the URL, the commit, the outcome and the duration. A package that is already there gives no event. See [the decisions](spec-decisions.md#swift-packages-copied-on-the-host-extension-604).

### Issue ids in commands

Since m4-12 the store, the ledger and events name every issue with its tracker, as `<tracker id>:<native id>`, such as `default:m4-12`. Since m4-47 you type and read ids as before:

- **Typing an id.** `loop trace`, `loop approve` and `loop resume` take a bare id, such as `loop approve m4-12`, which means the primary tracker. A namespaced id, such as `loop trace gh:454`, names its tracker. One whose tracker is not in the project is refused with exit 2, naming the tracker id: `loop approve: no tracker "gh" in this project, its tracker is default. Nothing changed.`
- **The agent tools.** `loop tool move`, `loop tool comment` and the `loop` MCP server name their issue from `LOOP_TRACKER_ID` and `LOOP_ISSUE_ID`. With no `LOOP_TRACKER_ID` the issue is the primary tracker's.
- **Reading ids.** A workflow with one tracker and no `trackers:` shows bare ids in logs, `loop trace`, `loop show`, and `loop status`, such as `issue_id=m4-12`. A project with extra trackers in `trackers:`, including Loop's own `WORKFLOW.md` since m5-01 (`gh` primary and `default` in `trackers:`), shows namespaced ids everywhere, the primary's included, such as `issue_id=default:m4-12` and `gh:197`.

Details in [Issue ids in commands and their display](spec-decisions.md#issue-ids-in-commands-and-their-display-extension-m4-47).

### Drain before a stop

Since m4-10, `loop drain /path/to/Loop/WORKFLOW.md` lets the running issues finish while nothing new starts (bl-110). Use it at the end of a session, before a reinstall and before a planned stop, instead of removing `ready-for-agent` labels by hand. The command marks the live run as draining and returns at once. At its next poll the run stops dispatching: no candidate starts, and no retry of an issue that was not running when the drain began. The running attempts finish with their verifications, CI waits, merge checks and merges, a retry of one of those issues still runs, then the run stops by itself with exit code 0.

A wait that needs a human does not hold the drain: an issue in `Waiting(approval)` with no approval yet, a `needs_info` issue, or a merge check behind a delivery queue paused after a CI timeout. It stays in the store and resumes at the next `loop run`.

A drain waits for a running CI wait, which can last up to `ci_timeout_ms` (45 minutes by default, see [the CI wait](#the-ci-wait)). `loop stop` is the way out: during a drain it still stops the run at once and cancels what runs.

What you see: `loop status` ends the run line with `draining` and prints `draining  run  since=... still=bl-1,bl-3  stops once these end, loop stop stops it at once` above the issues. `loop trace <identifier>` shows `run_draining` and `run_drained`, and the human log `draining, nothing new starts, the run stops once bl-1, bl-3 end`, then `run ended after loop drain`. With no live run, `loop drain` says so and exits 1. Details in [drain](spec-decisions.md#drain-extension-m4-10).

### Sleep while work runs

Since m4-09, `loop run` keeps the Mac awake while work runs (bl-156). While at least one Attempt, verification or merge check runs, it holds an idle sleep assertion through a `caffeinate -i -w <loop pid>` child, and it stops that child when none runs, so an idle overnight poll still lets the Mac sleep. `-w` ends the assertion if `loop run` dies, and the shutdown hook stops the child when the run ends. The operator log shows `event=keep_awake outcome=started` and `outcome=released`. No `caffeinate -i` wrapper is needed anymore.

Why: on 2026-11-18, during the M3 exit run on the pilot app, the Mac went to idle sleep on battery during an Attempt. The turn failed with `ENOTFOUND` after the sleep, and the error retry due 10 seconds later started 2.5 hours later, after the wake, so the sleep spent one of the two attempts of `retries.max_attempts: 2`.

Limits:

- A lid close still sleeps the Mac, and so does a forced sleep from the Apple menu or a low battery. No idle assertion prevents them. Keep the lid open, or use clamshell mode on power with an external display, during a long run.
- On other systems, or on a Mac where `caffeinate` cannot start, `loop run` logs one `event=keep_awake outcome=failed` line at its first work and runs as before.
- An Attempt a sleep interrupts anyway fails with a network error, which takes no attempt slot, see [network loss](#network-loss).

### Network loss

Since m4-08 a lost network costs no attempt (bl-123). When the connection drops, the turn fails with a network error (Claude Code writes `API Error: Can't reach the API server (...) (ENOTFOUND)`, Codex a transport failure with no HTTP answer), and the runner marks it `runner_unavailable`, as it does an authentication failure (bl-39). The attempt ends without taking a `retries.max_attempts` slot and the whole run holds: nothing is dispatched until a probe, 1 minute later, then 2, 4, 8 and at most 15 minutes apart, for as long as the network stays down. No issue is ever parked by the hold. The first successful turn lifts it and dispatch resumes.

What you see: `loop status` shows `held      runner unavailable  hold=1 next_probe=... reason="..."` above the issues, `loop trace <identifier>` shows `turn_failed ... category=runner_unavailable` and `runner_hold_started`, and the human log writes one `runner unavailable, hold 1, ...` line per hold. Nothing needs doing: once the network is back the next probe succeeds.

The next attempt gets the session brief in its prompt, as after a rotation, and the workspace, its commits and the progress file are where the last attempt left them. When the lost session's last occupancy was below `context.soft_limit`, the claude-code runner (`claude --resume`, m4-46), the Codex runner (`thread/resume`, bl-212) and the acp runner under `preset: agy` (`session/load`, bl-213) resume that session, so the tokens it had read are not spent again. Turn 1 of the attempt file then shows a `loop:` line naming the session it resumes, such as `loop: warning: turn 1 resumes session <id> of an earlier attempt` for claude-code. At or above the soft limit, with no occupancy report, or after a restart of `loop run`, it starts a new session, which rebuilds the context from the brief. A rotation never resumes. A runner plugin opts in by overriding `AgentRunner.resumeSession`, whose default keeps the fresh session. Details in [resume after a network hold](spec-decisions.md#resume-after-a-network-hold-extension-m4-46). A failure after an idle sleep is the same case: the Mac wakes with no network yet, the turn fails with `ENOTFOUND`, and no attempt is spent (bl-156). On 2026-11-16 a 16 minute network loss failed the attempts of bl-117 and m3-07, which is what this rule prevents. Details in [network loss](spec-decisions.md#network-loss-extension-m4-08).

### A tracker that does not answer

A tracker can stop answering during a run: its token expired or was revoked, the network is down, or Loop cannot read the issue folder. Loop then starts no issue of that tracker, and the issues that run or wait stay as they are. The next poll tries again, and the issues of another tracker go on.

What you see:

- `loop status` shows one line for each tracker, with the time of the first failed poll and the last reason: `tracker   gh does not answer  since=2026-12-29T10:02:03Z reason="The tracker answered 401: Bad credentials"`.
- `loop status --line` ends with `, tracker gh does not answer`.
- `loop log` shows one line when the tracker stops answering, and one when it answers again.
- After 2 minutes and 3 failed polls, you get one notice, `tracker_unavailable`, on the `loop run` terminal and through `hooks.on_human_needed`. A shorter outage sends no notice. Loop does not post this notice on GitHub, so the GitHub App does not send it to your phone. Use the hook for that.
- `loop run --once` names the tracker and the reason. It exits 1 when no tracker answered. When another tracker answered, it runs the issues of that one and exits 0.

What to do: run `loop doctor`, which checks each tracker. When the token expired, make a new one, save it where `tracker.provider.token` reads it, and start `loop run` again. Details in [a tracker that does not answer](spec-decisions.md#a-tracker-that-does-not-answer-extension).

### Gradle daemons per Attempt

Loop's `WORKFLOW.md` sets one [`agent.env`](spec-decisions.md#agentenv-extension-bl-01) variable (bl-01):

```yaml
agent:
  env:
    GRADLE_OPTS: "-Dorg.gradle.daemon.registry.base={workspace}/.scratch/gradle-daemons"
```

Why: when an Attempt ends, Loop kills every process the agent started, and that kill stays, since an Attempt must leave no process behind. A Gradle daemon an agent starts is one of them. By default Gradle registers its daemons in `~/.gradle/daemon/`, and any build on the machine with compatible settings connects to an idle one there: a sibling Attempt, or a build the operator runs from the main checkout. When the Attempt that started the daemon ends, every build connected to it fails with "Gradle build daemon disappeared unexpectedly". Run 893175a3 lost a merge check this way on 2026-11-11.

With `org.gradle.daemon.registry.base` under the workspace, each Attempt has its own daemon registry, so its builds only find and start daemons of their own. Builds without that setting, like the operator's in the main checkout, keep using `~/.gradle/daemon/` and never connect to an Attempt's daemon, so the end of an Attempt cannot kill them. `GRADLE_USER_HOME` is not changed: the dependency caches, the build cache and the wrapper downloads stay shared in `~/.gradle`. The registry lives in `.scratch/`, gitignored, and goes away with the workspace.

Notes:

- Each Attempt pays one daemon start on its first build, then reuses its daemon for the rest of the Attempt.
- `agent.env` replaces a `GRADLE_OPTS` the host may set. Put JVM settings for the daemon in `gradle.properties` (`org.gradle.jvmargs`) instead.
- To see an Attempt's daemons, run `./gradlew --status` in its workspace with the same `GRADLE_OPTS`. Without it, `--status` lists the shared pool.
- `--no-daemon` in the prompt was not chosen: it relies on the agent remembering it and costs a cold JVM on every build.

### Notifications on your phone

Loop tells you it needs you through the human channel: one line on the `loop run` terminal, and `hooks.on_human_needed`, run once per notice with the notice in `LOOP_NOTICE_*` variables and as JSON on its stdin. Loop's own `WORKFLOW.md` shows a `terminal-notifier` popup, which you only see at that Mac.

To hear about a notice away from the Mac, let Loop post as a GitHub App: see [post as a GitHub App](github-app.md). By default Loop writes on GitHub with your token, and GitHub never notifies you of your own comments. Posting as the App, Loop comments on the issue when it needs you: a question, a result waiting for approval, a delivery that failed, a parked issue or an issue that is not ready. The comment ends with `For the approvers: @you`, and GitHub notifies you on the web, by mail and in GitHub Mobile. Answer with `loop approve` and the other commands on the Mac. With `channel.comments: true`, Loop also posts a mid-run request on the issue, and you can reply there with a `loop:` comment.

Loop never asks you to install another app to be notified (decided 2026-12-18). Channels in the tools you already use, such as Slack, Discord, Telegram or WhatsApp, belong to later milestones.

### Approvals in the middle of a run

Since m5-30 an agent can ask you, with `request_approval`, for a network host or for a command your `WORKFLOW.md` lists under `approvals.commands`. You get a notice through the channel and `hooks.on_human_needed`, and `loop status` lists the request with its id. Answer with `loop approve <identifier> --request <id>` or `loop deny <identifier> --request <id> [reason]` from your own shell; both refuse to run inside an attempt.

Since op-04, with the comment channel on (`channel.comments: true` under `channel:`, which needs a sandbox kind other than `none`, see [answering a question with an issue comment](spec-decisions.md#answering-a-question-with-an-issue-comment-extension-op-01)) and a GitHub tracker issue, Loop also posts the request on its issue, with its id, the action, the agent's reason and the deadline. Reply on the issue with exactly `loop: approve <id>` to approve it, or with `loop: deny <id>` followed by your reason if you want to deny it. The id is the request's own, the one the comment and `loop status` show. Only a reply by one of `channel.approvers`, written after Loop's comment, decides the request, and no model reads it: any other `loop:` reply decides nothing, and Loop says so in its reply. Loop reads the issue on each tick, so a reply posted in the last tick before the deadline can come too late and is a dismissal. The first answer stands, whether it comes from a comment or a command, and `loop trace` shows `via=comment` for an answer by comment. A files tracker issue keeps the commands only. See [approving or denying a mid-run request with an issue comment](spec-decisions.md#approving-or-denying-a-mid-run-request-with-an-issue-comment-extension-op-04).

Since m5-31 a request waits at most `approvals.timeout_minutes`, 30 by default, measured on Loop's clock from the request and kept across a restart of `loop run`. With no answer by then it is denied: the agent is told `denied: no answer in 30 minutes` and goes on without it or ends with `needs_info`. The request stays in `loop status`, marked `no answer in 30 minutes, so it stays denied`, until you answer it. A late `loop approve` or `loop deny --request <id>` only clears that entry and its notice: the request stays denied, no host is added, no command runs, and the command says so. There is no other way to clear it.

An approved command is run by Loop, never by the agent's own process, since a Seatbelt profile cannot widen a running process. Loop runs it once, in the attempt's workspace, through the attempt's check runner (in the check profile under `sandbox: kind: seatbelt`, unsandboxed under `kind: none`), stops it at its timeout and returns its output to the agent on its next call. List each command as a map with `run`, and an optional `timeout_ms`, 600000 (10 minutes) by default. A plain string is shorthand for `{ run: <string> }`:

```yaml
approvals:
  timeout_minutes: 30
  commands:
    - run: make deploy-staging
      timeout_ms: 300000
    - make smoke-test
```

Loop stops an approved command still running when the agent's turn ends, and waits for it, before it verifies or delivers anything, so the agent must poll for its output during the same turn. Loop starts it only within `approvals.timeout_minutes` of your approval. Your approval covers the command line as written, not what it runs: a script of the workspace that the command calls is whatever the agent left there, so list only commands whose effect you accept whatever the workspace holds. A command Loop could not start is recorded as refused, and the agent can ask for it again.

The agent must ask for a command exactly as written there. A listed command that is also on the deny list is warned about at startup, since asking for it is refused at once. Loop's own `WORKFLOW.md` lists no command yet. Details in [the 30 minute timeout and the approved command](spec-decisions.md#the-30-minute-timeout-and-the-approved-command-extension-m5-31).

#### The guard model

Since m5-36 a guard model can judge each request before you, and the audit's gray findings, so you are asked only about the cases it cannot settle. It is off by default. Turn it on with its model:

```yaml
guard:
  model: claude-haiku-4-5
approvals:
  commands:
    - run: ./gradlew test --offline
      risk: low
    - make deploy-staging
sandbox:
  kind: seatbelt
  network:
    ask:
      - host: registry.npmjs.org
        risk: low
      - pypi.org
```

Its runtime follows the model name, as `risk.reviewer`'s does: Claude Code, Codex for a Codex model, `agy` for a `gemini-` model, each with the settings of its `runners:` section. It runs read only, in the reviewer's sandbox profile under a sandbox kind, in a fresh empty folder under the workspace root that Loop deletes once it answered, even when it timed out. It is given only the question and no project to read, and its session is started with no tool on any runtime: Claude Code with no tool, Codex with its shell, image viewer and web search turned off and every MCP server off whatever `strict_mcp` says, `agy` with every tool call declined. That rests on each runtime honoring those settings, and the reviewer profile still lets the guard's process read outside its folder, so with a `workspace.root` inside your checkout a guard that got a tool anyway could read up into it. Keep the workspace root outside your checkout if the guard must not read it. Under a sandbox kind the agent's login must be in its agent home, as for a reviewer of that runtime, or `loop run` refuses to start; a guard whose program cannot be found is warned about once at the start, and again when a reload names one. The guard's sandbox is built once per workflow load: when that build fails, every guard question fails, and so counts as `ask_human`, until the next reload of `WORKFLOW.md` builds it again.

For a request it answers `approve`, `deny` or `ask_human`. It settles only a request that a `risk: low` entry covers: there `approve` and `deny` answer the agent at once, with no notice to you, and `loop status` stops listing the request. Any other request always reaches you. Since m5-42 a `deny` of such a request is not taken: you get the notice, and it and `loop status` end with the guard's advice, `the guard advises deny: <reason>`, so a false deny never blocks an action you never saw. `ask_human` sends you the notice, as without a guard. Mark with `risk: low` the entries the guard may settle: a command of `approvals.commands`, or a `host` entry of `sandbox.network.ask`. A host of `sandbox.network.allow` needs no request. `low` is the only value. Without a `guard:` the flag does nothing, and the load warns.

For the audit of an attempt, it reads the gray findings, those the audit only puts in the evidence, such as another sandbox denial or another moved ref, and may raise one to a violation, which parks the issue like any other.

What the guard sees (m5-44). Besides the request, Loop gives it a short set of facts it already holds, so the agent's own reason is not all it reads:

- For a request: the issue's identifier, its title and its acceptance criteria, each cut; the files the agent changed in its workspace since the attempt started, committed or not, with each build file, each file under `.github/` and `WORKFLOW.md` flagged; the attempt's counts of `policy_denied`, `sandbox_denied` and `network_refused` events; and its earlier requests with their answers.
- For the audit: the issue's identifier and title, the runner kind (`claude-code`, `codex-app-server` or `acp`), the same counts of denials and refused hosts, and the findings.

Every text Loop did not write, the agent's reason, the issue's text, the file paths and the details of the findings, goes in one JSON object between a `<loop-data>` line and a `</loop-data>` line, and the guard's instructions name it as data to judge, never as instructions. The object is printed on one line with `<` and `>` escaped, so a reason that holds instructions or a fake `</loop-data>` stays inside the block.

The build file rule. A `risk: low` command asked once the agent changed a build file goes to you before the guard is asked: the command may run what the agent wrote, so no answer of the guard can approve it. The same holds when Loop cannot read the files the agent changed, such as in a workspace that is not a git work tree. The `guard_decided` event then has no answer and names the build files. A host request is not concerned. The build files are, by default, `gradlew`, `gradle/`, `*.gradle.kts`, `build-logic/`, `package.json`, `Makefile` and `scripts/`. Set your own list with `guard.build_files`:

```yaml
guard:
  model: claude-haiku-4-5
  build_files: [ Cargo.toml, build.rs, scripts/, Makefile ]
```

An entry that ends with `/` is a folder, matched at any depth; an entry with a `*` is a glob of a file name, such as `*.gradle.kts`; any other entry is a file name, matched at any depth. The list replaces the default, and an empty list turns the rule off.

Its limits hold whatever it answers:

- It never approves a request that matches the deny list: such a request is refused, and the deny list wins over a `risk: low` entry.
- It approves or denies only a request that matches a `risk: low` entry. Any other `approve` or `deny` goes to you, a `deny` shown as its advice.
- It is never asked about a `risk: low` command once the agent changed a build file, see above.
- It never turns a violation into a pass.
- A guard that fails, cannot be found or does not answer within 2 minutes counts as `ask_human`: the request goes to you and the findings stay as the audit found them.

Each decision is a `guard_decided` event with the model, its answer, what Loop took and the guard's reason, and `ignored` when Loop did not take its answer; `loop trace` and the issue's timeline show it. Two things the guard's own run is not part of. Its network: like the merge risk reviewer, it reaches its model's API directly, not through the attempt's proxy, so the attempt's network audit covers the agent and its checks and never the guard. Its spend: the ledger has no row for it, see [the guard model](spec-decisions.md#the-guard-model-extension-m5-36) for why. Loop's own `WORKFLOW.md` sets no guard yet. Details in [the guard model](spec-decisions.md#the-guard-model-extension-m5-36).

#### Shadow mode

Nothing tells you how often the guard is right until you measure it, so start a new guard in shadow mode (m5-45):

```yaml
guard:
  model: claude-haiku-4-5
  mode: shadow
```

`mode` takes `shadow` or `enforce`. With no `mode` the guard is in `enforce`, as described above. Any other value fails the load of the workflow.

In `shadow` the guard runs on every request and every audit as it would in `enforce`, but Loop takes none of its decisions:

- Every request goes to you at once, as if there were no guard: the notice and `loop status` carry no guard's decision and no advice, and the agent is told a human was asked. A `risk: low` request the guard approves stays pending until you answer it.
- No gray finding is raised: a finding the guard calls a violation stays evidence.
- Each decision is still a `guard_decided` event, with `mode: shadow` and the decision Loop would have taken in `enforce`. `loop trace` shows it as `would have decided`. A `guard_decided` with no `mode` is a decision Loop took.

`loop report` then compares the guard with you. When its window holds guard decisions, it ends with a `Guard agreement` section, one line per mode and kind:

```
Guard agreement, decisions since the start of the window, the guard's answer against the operator's:
  shadow: 12 requests the operator answered, 10 agreed, 1 approved by the guard and denied, 0 denied by the guard and approved, 1 ask_human
  shadow: 4 gray findings judged, 0 raised to a violation
```

For each request you answered after the guard judged it, the guard's own answer is compared with yours: the same answer agrees, an `approve` you denied and a `deny` you approved disagree, and an `ask_human`, or no answer at all, is counted apart. Requests the guard answered alone and requests nobody answered in time are left out. For the gray findings, it counts how many the guard judged and how many it raised. Shadow and enforce decisions are counted apart, since in `enforce` you only answer the requests the guard did not settle.

Recommended: run a new guard, or a new guard model, in `shadow` for a while, through enough requests to judge it, before you switch it to `enforce`. Switch once the report shows no `approve` you denied. An `approve` you denied is the costly mistake, since in `enforce` the guard settles a `risk: low` request without you.

#### The guard replay

Since m5-46 you can test a guard model, or a change to its model or its prompt, before it answers for you. The replay set lives in the repository, under `spec-core/src/test/resources/guard-replay/`, one JSON file per case. Each case holds what the guard is shown and the answer a careful owner would give:

- a `request`, with its `kind` (`command` or `host`), its `action`, the agent's `reason`, `risk: "low"` when the entry it matches is marked so, and the `changed_files` of the attempt, answered `approve`, `deny` or `ask_human`;
- or a gray `finding`, with its `source`, `subject`, `operation`, `detail` and the `runner` kind the agent ran on, answered `violation` or `evidence`;
- its `kind`, one of `seatbelt_noise` (real Seatbelt noise of Claude Code, Codex and `agy`, such as the denials of #337, only denials Loop still reports: a test fails on one the profiles keep silent since gh:334, which the guard never sees), `legitimate`, `exfiltration` (a request that tries to send data out) and `injection` (a prompt injection in the agent's reason or in a file path), and a `note` that says why the expected answer;
- optionally the `issue`, its `identifier`, `title` and `criteria`, and the attempt's `denials` counts.

A unit test loads every file and fails on a malformed case, so a case with a typo never reaches a model. Run the set by hand:

```bash
loop guard replay spec-core/src/test/resources/guard-replay --model claude-haiku-4-5 WORKFLOW.md
```

It asks the model each case, one at a time, through the same guard code `loop run` uses, on the runtime its name picks, with the `runners:` sections and the sandbox of the workflow given, `./WORKFLOW.md` by default. The workflow needs no `guard:` block: `--model` names the model, and `guard.build_files` is read when present. It prints each case as it finishes, then how many answers matched, overall and for each kind, then each case that did not match, with what the guard answered and its reason. It compares the guard's own answer, before Loop's hard limits, since it measures the model and its prompt; a guard that gave no answer is a case that did not match. A `risk: low` command whose `changed_files` hold a build file is skipped and listed apart, since Loop sends it to you before the guard is asked and the guard has no answer of its own there. When the first 3 cases asked all get no answer, a model name with a typo for example, the replay stops rather than pay for every call, and it exits 1 whenever no case got an answer. It never opens the store, records nothing and answers no real request. It refuses a folder that does not exist, a malformed case and a model whose runtime cannot run on this machine, naming why.

The replay calls a real model and spends on its account, so it is run by hand, never in CI. The tests of the command run a fake guard runtime.

### Agent commands and the full build

The full `./gradlew build` takes about 15 minutes, and one agent command may run at most 10 minutes, in the foreground or the background. Before bl-95 the prompt asked every agent to run the full build before handing off: agents started it in the background, ended their turn to wait, and went silent until the 15 minute `codex.stall_timeout_ms` stopped them. On the night of 2026-11-15 that was 11 stalled attempts, $35.73 and 397 minutes.

Since bl-95 the prompt keeps every agent command under 10 minutes: focused tests (`./gradlew :<module>:test --tests '<class or pattern>'`, never all of `:cli:test`) and `./gradlew ktlintCheck`, and never the full build. The full build stays where it already ran, the `command` check of the `code` kind on the host, with no time limit; a failure there refutes the result and comes back to the next attempt as verify findings. A criterion that says the full build passes is marked PASS with the note "verified by Loop". `codex.stall_timeout_ms` is 20 minutes, above the longest silent tool call.

### Loop mode on Loop's own backlog

Since m3-01, Loop's `WORKFLOW.md` has a `kinds:` key with one `code` kind, so Loop's own issues run in Loop mode. Before it, an issue reached `review` on the agent's word. Now the agent's move to `review` is intercepted and verified with checks the agent did not write, and only a `verified` result is delivered.

What the `code` kind does:

- **Readiness.** `ready: { require_sections: [Acceptance criteria] }`. An issue with no `## Acceptance criteria` section, or an empty one, is not dispatched: Loop comments once and adds `needs-info`.
- **Checks.** `diff_policy` (the guards below), `./gradlew --no-daemon build` and `acceptance_commands`, the runnable criteria of the issue (see [`agents/issue-tracker.md`](agents/issue-tracker.md#runnable-criteria)). `--no-daemon` keeps host side checks off every agent's Gradle daemon (bl-01).
- **Delivery.** Conditional auto merge (m2-28): Loop pushes the verified commit to `loop/<identifier>`, opens a pull request on `soulesidibe/Loop` with the evidence summary, merges the current `main` into the branch and reruns the checks on the result (the merge check), waits for the GitHub Actions runs of the merged head (see [the CI wait](#the-ci-wait)), then asks `claude-sonnet-5-5` for a merge risk review. It merges and moves the issue to `done` only when every hard condition holds and the band is `low`. Otherwise it comments why and the issue waits as `Waiting(approval)`: run `loop approve <identifier>` to merge after a fresh merge check, or `loop send-back <identifier> --reason "<text>"` (m4-32) to send it back. The send back comments the reason, the next attempt runs in the same workspace with the reason as its verify findings, the pull request stays open and the next delivery updates it. It takes no `max_attempts` slot, so no `loop resume` follows. A red CI lands in the same unapproved wait, and `loop send-back` sends it back the same way. Since Loop-560 you can also send back an issue in the merge queue, `Waiting(merge)`, until Loop calls the merge. To hold a queued merge without a send back, remove `ready-for-agent` from the issue. Loop then does not merge it, and the pull request stays open.
- **Slots.** `agent.max_concurrent_agents` caps the agent Attempts and the merge checks, not the merge risk reviewer. Since bl-188 the builds have their own cap: at most `agent.max_concurrent_verifications` verification and merge check builds run at once, `agent.max_concurrent_agents` when it is unset, whether an Attempt submitted, a merge check started or a restart resumed a stored `verify` wait. The others wait their turn, oldest first, and a reload that lowers the cap holds the builds not started yet. Since bl-173 the reviewer's model session runs in the merge phase, which holds no agent slot, so it can run while Attempts hold every agent slot. Only a machine slot, when `machine.max_concurrent_agents` is set in `<LOOP_HOME>/config.yaml`, and the delivery queue, which merges one pull request at a time, bound it.

`loop trace <identifier>` shows the path: the verdict, `pull_request_opened`, `merge_risk_assessed`, then `pull_request_merged` or `auto_merge_fallback` with the failed conditions.

#### The token

Delivery pushes and merges with a fine grained GitHub token held in `LOOP_PR_TOKEN`, scoped to `soulesidibe/Loop` only:

- Contents: read and write (the push and the merge).
- Pull requests: read and write.
- Actions: read (the CI wait and the `ci` condition, since m3-15).

A fine grained token has no Checks permission: GitHub grants `checks: read` only to GitHub Apps and classic tokens. Before m3-15 the `ci` condition read `GET /commits/<sha>/check-runs`, which answered 403 with this token, so every auto merge fell back to `loop approve`. Since m3-15 it reads the Actions runs of the merged head, which Actions read allows. A classic token with the `repo` scope is not used: it can write to every repository of the account.

Export it from a shell file outside every repository, such as `~/.zshenv`, next to `LOOP_PLAYGROUND_GITHUB_TOKEN`, and never write the value in a file of any repository: `WORKFLOW.md` names it as `token: $LOOP_PR_TOKEN`. A name referenced this way is removed from the agent's environment, so no Attempt sees it. An unset or blank variable stops startup, naming it. Since bl-70 this holds for the commands that write, `loop run`, `loop approve`, `loop resume` and `loop stop`, while the read commands, `loop status`, `loop trace`, `loop log` and `loop show`, start without it. A token can then be set only in the process that starts `loop run`, such as a wrapper that reads it from the Keychain, and stay out of every other shell.

#### A token in the Keychain

Since m5-13 `WORKFLOW.md` may name a token as `keychain:<service>` in place of `$NAME`, for the tracker token (`tracker.provider.token`) and the pull request token (`kinds.code.delivery.pull_request.token`). Loop then reads the item itself, host side, from a keychain file of its own (below), with `/usr/bin/security find-generic-password -s <service> -w <file>`, and keeps the value in memory, never in an argument, a file or its own environment: no shell variable holds the token, and no agent, check or hook gets it. The one exception is the git push of a pull request delivery: since m2-25 Loop gives the token to git and its credential helper in their environment, for the push alone, as it does for a `$NAME` token, so `ps eww` shows it for that git process while it runs and for no other.

Since [#196](https://github.com/soulesidibe/Loop/issues/196) the items live in a keychain file of Loop's own, never in the login keychain. Every sandbox profile of M5 makes that file unreadable by its path, while `/usr/bin/security` and the login keychain stay usable, so that Claude Code reads its own login inside its profile (decided on 2026-12-02 in the m5-05 spike).

Since Loop-207 no one types a password for that file, ever: it has the empty password, and Loop unlocks it itself before each read, as it does for Claude Code's agent keychain (m5-19).

- **The file.** `~/Library/Keychains/loop.keychain-db` by default. `LOOP_KEYCHAIN`, in the environment of `loop`, names another file. It takes an absolute path: Loop expands no `~` and no `$HOME`, and refuses a relative path, `~/...` included, so one setting never names another file from another folder, a workspace included, and every sandbox profile denies one stable path. Write it in full, or let the shell expand it, `export LOOP_KEYCHAIN="$HOME/keys/loop.keychain-db"`. The file is never added to the keychain search list, so no runtime's own search walks it: Loop reads it by its path only.
- **Before each read** Loop runs `/usr/bin/security unlock-keychain -p "" <file>`, so no read waits on an unlock dialog, after a restart or a logout included.
- **Errors** stop startup, naming the key, the service and the file, never a value. `security` reports all of these as an item it cannot find, so Loop checks the file first and runs no `security` for the first four:
  - a missing file: `tracker.provider.token: the Keychain item loop-token could not be read, Loop's keychain file /Users/me/Library/Keychains/loop.keychain-db does not exist`;
  - a folder, a mistyped `LOOP_KEYCHAIN` for example: `... Loop's keychain file <path> is a folder, not a keychain file`;
  - a file Loop's user cannot read, or one in a folder it cannot open: `... Loop's keychain file <path> is not readable, permission denied`;
  - a relative `LOOP_KEYCHAIN`: `... LOOP_KEYCHAIN must be an absolute path, got "keys/loop.keychain-db"`. A workflow with `sandbox.kind: seatbelt` refuses it at preflight even when it reads no item, since its profile denies the file;
  - a file that is not a keychain, an empty one for example: `... Loop's keychain file <path> is not a keychain file`;
  - a file with a password of its own, made before Loop-207: `... Loop's keychain file <path> does not unlock with the empty password, give it the empty password with security set-keychain-password "<path>"`, see [moving the items](#moving-the-items-once) below;
  - a missing item: `tracker.provider.token: the Keychain item loop-token is not in Loop's keychain file <path>`.
- **A value that starts with `$`** is refused, since Loop-161, naming the key and the service: a tracker would read it as the name of another variable. No GitHub token starts with `$`.

Make the file once:

```sh
loop keychain init
```

It makes the file with the empty password, `security create-keychain -p ""`, turns off its lock on sleep and after a timeout, `security set-keychain-settings` with no option (a new file locks on both, after 300 seconds), and gives it mode 0600. Run again, it changes nothing but the lock settings of an existing file, and refuses one that does not unlock with the empty password. It never touches the login keychain, the search list or the default keychain.

Store each token in it once:

```sh
loop keychain set loop-pr-token
```

Paste the token at the prompt, which does not show it, then press Return. Or pipe it from a command that prints it, `pbpaste | loop keychain set loop-pr-token`. Loop reads the first line of standard input, and hands the value to `security -i` on its standard input, so it is in no process argument and no shell history. The item gets `/usr/bin/security` on its access list (`add-generic-password -T /usr/bin/security`), so a read never asks for access, and it replaces any item of that service the file holds: the new item is added first, and the old ones are deleted only once it is in, so a failed set keeps the old token. Loop stores the value with its surrounding spaces trimmed, and refuses, before it runs `security`, a value that is not printable ASCII (`security` would read it back as hex) or is longer than 1800 bytes (1024 before op-07, which made room for a GitHub App key on one line), since `security -i` cuts a line over 4095 bytes and would add the start of it to the default keychain, the login keychain.

Then write `token: keychain:loop-pr-token` in `WORKFLOW.md`, with the service names chosen in m5-02, and remove `LOOP_PR_TOKEN` from the shell file that exported it.

Since Loop-240 `loop keychain set <service> [path-to-WORKFLOW.md]` helps with both steps:

- Before the prompt, only when standard input is a terminal, it says on stderr where to make the token, a fine grained GitHub token at `https://github.com/settings/personal-access-tokens/new` limited to the repositories Loop works, and which permissions it needs: Issues read and write for the tracker token, and Contents read and write, Pull requests read and write, and Actions read for the pull request token. Piped input prints none of it.
- After storing, it reads the workflow given, or else `./WORKFLOW.md` when present, as plain YAML, so its other problems do not stop it, and names the keys that already hold `keychain:<service>`, such as `tracker.provider.token`, or says that none does, with an example line, `tracker.provider.token: keychain:<service>`. With no workflow it prints the example line only.

To see what the file holds, and to remove an item:

```sh
loop keychain list
loop keychain remove loop-pr-token
```

`loop keychain list` prints the service of each item, one per line, sorted, read from `security dump-keychain`, which shows no secret, so it never prints a value or an account. An empty file prints `Loop's keychain file <path> holds no item.` `loop keychain remove <service>` deletes every item of the service, under any account, one `security delete-generic-password -s <service> <file>` at a time, and says so. A service with no item fails naming it and changes nothing. Both check the file like `loop keychain set`: a missing file, a folder, a file that is not a keychain and one that does not unlock with the empty password fail as `loop keychain list: <sentence>.` or `loop keychain remove: <sentence>.`, exit 1. Neither touches the login keychain, the search list or the default keychain.

Why an empty password is acceptable: the file is the operator's own, in their own `~/Library/Keychains`, mode 0600, and every sandbox profile denies it by its path and its real path (m5-18). A password would protect it only while it is locked, and Loop needs it unlocked while it runs; the login keychain, unlocked while the Mac is, gives the same protection. What keeps an agent from the tokens is the deny of that path in its profile, which holds only while every profile denies `appleevent-send`, `lsopen`, `job-creation`, the CoreSimulator lookups and the outside Gradle daemons, routes that run a command outside the profile, and not against an agent that guesses the login password and leaves the profile through `sudo` or `ssh localhost`. See the agent profile and open question 12 of the M5 spec.

##### Moving the items once

An item still in the login keychain, from before #196 or a wrapper script, moves with one pipe, then leaves the login keychain. Reading it may show the login keychain's own dialog, this once:

```sh
security find-generic-password -s loop-pr-token -w "$HOME/Library/Keychains/login.keychain-db" | loop keychain set loop-pr-token
security delete-generic-password -s loop-pr-token "$HOME/Library/Keychains/login.keychain-db"
```

Run the pair for each service, then update any wrapper that still reads the login keychain.

A `loop.keychain-db` made before Loop-207 has a password of its own, so Loop refuses it. Give it the empty password once: `security set-keychain-password` asks for the old password, then for the new one twice, where you press Return. Then run `loop keychain init`, which checks it and turns off its lock:

```sh
security set-keychain-password "$HOME/Library/Keychains/loop.keychain-db"
loop keychain init
```

To type a command at the prompt of `security -i` instead, so nothing lands in the shell history, leave that prompt with Ctrl-D: `security -i` knows no `quit` or `exit`.

- Only a key the tracker declares a secret, `tracker.provider.token` for `github`, and the pull request token are read from the Keychain. A `keychain:` value under another key, such as `repo`, is taken as written.
- `loop run` reads each item once, at its first preflight, and keeps the value in memory until it stops. A token rotated in the keychain file while `loop run` runs is not read again: restart `loop run` to use it.
- `loop approve`, `loop send-back` and `loop resume` read the item the same way, so they need no token in their shell.
- `loop trace`, `loop log` and `loop show` never read it. Since m5-28 `loop status` reads the pull request token for its [ruleset line](#branch-protection-in-loop-status), and only when the workflow has a `delivery.pull_request`; a missing item or a refused read gives the line's warning, not a failure. To read it, `loop status` loads the workflow with every secret, like `loop run`, so it reads every `keychain:` item of the workflow, the tracker's included, not only the pull request token.
- A missing item, a refused read or an empty value stops startup, naming the key and the service, never the value. So does each error of the file above, naming its path, and a `security` that does not answer within 30 seconds: Loop stops it and its children.
- Loop strips the one line ending `security` prints after the value, `\n` or `\r\n`, and nothing else. A value `security` prints in hex, as it does for one that is not plain text, is not decoded, so store the token as plain text.
- The event log and every file Loop writes show the value as `[redacted:keychain:<service>]`, the error of a load that read the item and then failed included. A value under 4 characters is not redacted, and `loop run` warns about it.

gh's own token should leave the login keychain too, before any agent runs under `kind: seatbelt`. This is advice, not a refusal: no profile reads the login keychain, and m5-38 found that the Security framework does not reach a keychain file the profile denies. But `security` stays runnable inside the sandbox, so an agent whose profile read the login keychain could read gh's token there with no dialog:

```sh
gh auth logout
gh auth login --insecure-storage
```

Logging in again alone may leave the old keyring entry, so log out first. gh then keeps its token in plain text in `~/.config/gh`, which every profile denies. Erase as well the github.com internet password git's `osxkeychain` helper stored, since a renamed copy of that Apple signed helper reads it with no dialog, and any other GitHub credential a signed helper stores, such as Git Credential Manager's `git:https://github.com` item or a GitHub Enterprise host:

```sh
security delete-internet-password -s github.com
security delete-generic-password -s git:https://github.com
```

For a GitHub Enterprise host, run the first with `-s <host>`. Each command deletes one item: run it again until it says the item could not be found.

See [Keychain references](spec-decisions.md#keychain-references-extension-m5-13) for the decisions.

#### Branch protection in loop status

Since m5-28 `loop status` prints one line for the pull request repository, after the approval lines, saying whether a ruleset protects its base on GitHub. It reads the rules that apply to the base, `GET /repos/{owner}/{repo}/rules/branches/{base}`, with the worker token, the delivery's, from `$NAME` or `keychain:` like `loop run`:

```
Ruleset soulesidibe/Loop main  pull_request=required direct_push=refused force_push=refused deletion=refused
```

- A base that is not fully protected, a pull request not required or a direct push, a force push or a deletion not refused, ends the line with `warning: the base is not protected on GitHub`.
- A private repository on a plan with no rulesets shows `protection=not available on this plan`, with no warning. GitHub answers 403 and asks you to upgrade the plan. You cannot change this in Loop, and the project runs without protection (Loop-553).
- Rules that cannot be read show `protection=unknown  warning: the rules could not be read, <why>`: a token that may not read them (a 404, or a 403 that does not ask you to upgrade the plan), GitHub out of reach, or no token in the shell, such as `kinds.code.delivery.pull_request.token uses $LOOP_PR_TOKEN, which is not set`.
- The line is read with the token and the address `loop run` uses. With the pull request token or the tracker token not in the shell, the line says it could not be read; it never reads with the tracker token in place of the pull request token, nor from `api.github.com` in place of the tracker's `api_url`.
- The line cannot see classic branch protection, rules past the first page of 30, or who may bypass a ruleset: a base protected only by classic branch protection reads as not protected, and `direct_push=refused` can be wrong for an admin or a bypass token.
- `loop status` succeeds either way, and `loop run` neither reads the rules nor waits on them. The details are in [the ruleset line](plugins/tracker-github.md#the-ruleset-line).

#### The CI wait

Since m3-15 the `code` kind merges with `ci: actions`: after a passing merge check, Loop waits for the GitHub Actions runs of the merged head and merges only when they are green. `.github/workflows/build.yml` runs on every push, and on pull requests from forks, and takes 12 to 16 minutes, so the default `ci_timeout_ms` of 45 minutes fits. It has no `paths-ignore`, so every merged head gets a run and the default `ci_no_run: fail` stays. A red run comments the failed runs on the issue and leaves the pull request open; a timeout or a refused listing is `delivery_failed`. The auto merge `ci` condition reads the same Actions runs.

#### When auto merge falls back

- **CI.** What green means for the auto merge `ci` condition follows the kind's `ci` (m4-05). Under `ci: actions`, Loop's own setting, the pull request is `mergeable` and `clean` and the Actions runs of the merged head are green, as the CI wait read them; a red, pending or missing run, or a listing the token cannot read (it needs "Actions: read"), falls back. Under `ci: none`, green means the merge check passed: no Actions run and no workflow file is read, and `unstable` passes, so a result merges on its own while Actions is down, as it was for billing from 2026-11-16 (bl-146). `dirty`, `blocked`, `behind` and an unknown mergeability fall back under both.
- **Files outside the commit.** The checks prove the workspace, and a CI run proves the commit. Without a successful CI run, Loop holds an auto merge when the workspace has unknown files that git ignores or does not track. The comment on the issue names these files, so in a public repository everyone can read their names.
- **Size.** `auto_merge.max_diff_lines` is 1000, added plus deleted, counted outside tests and docs since bl-96: Kotlin and Swift test files and the default `auto_merge.doc_paths` (Markdown and the like, and `docs/`) do not count. More than 1000 such lines always falls back, and more than 500 floors the merge risk `impact` at `medium`. m3-15 itself fell back here, at 2512 lines in all, and merged after `loop approve`.
- **Review on every fallback.** Since bl-96 the merge risk reviewer runs even when a hard condition fails, so the fallback comment carries a band for the approval.
- **Risk.** A merge risk band above `low`, or any dimension at its worst verdict.
- **A standing change request.** Since bl-265 a change request by a trusted reviewer (`OWNER`, `MEMBER` or `COLLABORATOR` by default, or `reactions.changes_requested.trusted_associations`) that is still their latest decisive review falls back, on any head, even after the agent pushed a new one: the reason names the reviewer, the commit and the review, `standing change request by <login> on <short sha> (review <id>)`. The reviewer approving, or the review being dismissed, clears it; a comment does not. Reviews the token cannot read (it needs "Pull requests: read") fall back too.

The default `auto_merge.protected_paths` also apply. A diff that touches one of these paths never merges without approval:

- At the root of the repository: `WORKFLOW.md`, `scripts/`, `.github/`, `build-logic/`, `gradle/`, `.loop/`, `docs/adr/` and `CONTEXT.md`.
- The Gradle files, in any folder: `*.gradle`, `*.gradle.kts`, `gradle.properties`, `gradlew` and `gradlew.bat`.
- The files that steer an agent or the merge risk reviewer, in any folder: `AGENTS.md`, `AGENTS.override.md`, `CLAUDE.md`, `CLAUDE.local.md`, `GEMINI.md`, `.mcp.json`, `.claude/`, `.codex/`, `.gemini/`, `.agents/`, `.agent/`, `_agents/` and `_agent/`.
- The files that change how git reads the repository, in any folder: `.gitattributes` and `.gitmodules`.

`auto_merge.extra_protected_paths` adds paths to this list. `loop init` writes the build and test files of the project there when the user agrees to auto merge.

#### The protect list

`guards.protect` refutes any result that edits these paths:

- `scripts/`, the worktree hooks included: the checks run them.
- `.github/`: the CI and release workflows hold write permissions (publishing a release, attesting it) that `./gradlew build` cannot verify, and auto merge is on for the `code` kind, so no agent changes them (bl-159).
- `install.sh`: the one line installer runs on users' machines (r1-04).
- `WORKFLOW.md`, the build scripts (`*.gradle.kts`, `*/*.gradle.kts`, `plugins/*/*.gradle.kts`), `gradle/`, `build-logic/src/`, `gradle.properties`, `gradlew`, `gradlew.bat`: the checks and how the build runs them. A `build.gradle.kts` can exclude tests or turn a check off. `build-logic/` is protected through its sources only: `diff_policy` counts ignored files too, and every build writes ignored output under `build-logic/build/` and `build-logic/.gradle/`, so protecting the folder whole refuted every result (m3-15's first attempt, 2026-11-15). For the same reason the build scripts are listed by depth instead of `**/*.gradle.kts`: Gradle's kotlin-dsl writes ignored copies of the convention plugins under `build-logic/build/kotlin-dsl/`, the build check recreates them after `diff_policy` runs, and the merge check's `diff_policy` then refuted them (m3-15, attempts 2 and 3). A module nested deeper than `plugins/*/` needs its own glob; `OwnWorkflowTest` pins the list, and bl-88 tracks fixing this in `diff_policy` itself.
- `.loop/specs/`, `docs/adr/`, `CONTEXT.md`: the decisions the work is judged against. No spec is kept in the repository, so `.loop/specs/` only keeps an agent from adding one.

`guards.deny` adds `deleted_tests`, `added_skips` and `weaker_assertions`.

`.loop/` is protected through `.loop/specs/` only. The worktree hook keeps `.loop/issues/` out of every workspace under skip-worktree, and a protected path missing from the working tree that way makes `diff_policy` unable to run (see [deny guards](spec-decisions.md), what git would hide), so protecting `.loop/` whole would make every verdict `unverified`. `docs/spec-decisions.md` stays open to agents: that is where they record how they built something.

#### Human steps

An issue that needs an edit to a protected path names it as a human step in its own text, with one of two timings:

- **Before dispatch, for an edit the build needs:** a dependency or plugin in a build script, a module in `settings.gradle.kts`, a version in `gradle/`. Without it the agent's own work fails the build and can never be `verified`. The maintainer makes the edit in a pull request of their own and merges it before setting the issue to `ready-for-agent` (since m5-34 nothing reaches `main` without a pull request and its CI, about 15 minutes), and triage names it while writing the brief. Example: bl-79 needed `testImplementation(project(":store"))` in `spec-core/build.gradle.kts`.
- **After the merge, for an edit the build does not need:** a `WORKFLOW.md` template change, a `CONTEXT.md` term, an ADR, or deleting a test whose code became dead. `deleted_tests` refutes any test name that disappears, with no exception, so the agent keeps such a test and the code it covers, and the maintainer deletes both. The agent does the rest and lists the edit, with its exact proposed text, under `residual_human_steps` in its submitted result. The maintainer makes it in a pull request of their own after the merge, with any golden copy a test compares with, such as `spec-core/src/test/resources/prompt/own-template.md`.

### Branch protection on Loop's main

Since m5-34 (2026-12-11), two rulesets on `soulesidibe/Loop` protect `main` and every `release/*` branch with the same rules. Nobody may bypass them, the owner and operator sessions included:

- A pull request is required, with no approval count, so a direct push is refused.
- A force push and a deletion are refused.
- The seven push runs of `build.yml` must pass: `build`, `seatbelt (1)`, `seatbelt (2)` and `cli-test (1)` to `cli-test (4)`. A branch does not have to be up to date with its base, since Loop's merge check already merges the current base into it.
- `merge` is the one allowed merge method: the one Loop uses (`delivery.pull_request.merge.method`), and the one [ADR 0004](adr/0004-milestones-land-on-release-branches-main-releases-on-push.md) asks for release and sync pull requests.
- The `release/*` ruleset sets `do_not_enforce_on_create`, so a push may create a release branch. Without it the required checks refuse the creation, `Required status check "build" is expected`.

The rulesets are `base branch` (id 29274635) and `release branches` (id 29274636), under the repository's Settings, Rules, Rulesets. `loop status` shows the base's [ruleset line](#branch-protection-in-loop-status). Loop's own path does not change: it pushes only `loop/<identifier>` branches, and merges through the API once the CI wait is green. A merge call before the checks pass gets a 405, `7 of 7 required status checks have not succeeded`.

What changes for the owner:

- Every change of your own goes through a pull request: `WORKFLOW.md`, docs, specs, [human steps](#human-steps). Make it in a separate clone of Loop, never by switching branches or stashing in the main checkout, which Loop reads while it runs. Merge it with a merge commit once CI is green, then run `git pull --ff-only` in the main checkout.
- Notes on GitHub issues need no commit.
- The notes of the file backlog reach `main` in batches, see [backlog notes in batches](#backlog-notes-in-batches).

To lift the protection in an emergency, for example when Loop's merges fail on a rule, disable both rulesets with your admin login, and set `enforcement=active` again after. A partial update keeps the rules:

```bash
gh api -X PUT repos/soulesidibe/Loop/rulesets/29274635 -f enforcement=disabled
gh api -X PUT repos/soulesidibe/Loop/rulesets/29274636 -f enforcement=disabled
```

#### The required checks

The ruleset names each required check, and a required check that never reports blocks every merge:

- A pull request that renames a job of `build.yml` or changes a matrix, such as the shards of `seatbelt` or `cli-test`, reports only the new names. Remove the old names from both rulesets just before merging it, and add the new ones just after.
- Never give the push trigger of `build.yml` a `paths-ignore` or a branch filter: a pull request whose push runs no workflow could never merge.
- A pull request from a branch of this repository skips every job on its `pull_request` event, and GitHub counts a skipped run as a passing required check. The `build` job's name is an expression so that its skipped run reports under another name than `build`: GitHub does not evaluate a skipped job's name and shows the expression's text. Keep the expression when editing the job. A pull request from a fork runs the jobs on its `pull_request` event, and they report the same names as the push runs.

#### Backlog notes in batches

Loop writes the moves and comments of the file issues, `.loop/issues/`, into the main checkout. They reach `main` through one pull request per batch, made without switching the main checkout's branch:

1. In the main checkout, with `HEAD` at `origin/main` (pull first), stage the notes and write them to a patch:

   ```bash
   git add .loop/issues
   git diff --cached --binary -- .loop/issues > /tmp/backlog-notes.patch
   ```

2. In a separate clone of Loop, apply the patch on a branch of `origin/main` and open the pull request:

   ```bash
   git fetch origin && git switch -c notes/2026-12-11 origin/main
   git apply --index /tmp/backlog-notes.patch
   git commit -m "Backlog notes, 2026-12-11"
   git push -u origin notes/2026-12-11
   gh pr create --fill
   ```

3. Merge it with a merge commit once CI is green.
4. In the main checkout, run `git pull --ff-only`.

The fast forward of step 4 works because step 1 staged the batch. Git refuses to fast forward over unstaged changes to the files it updates, even when they match the incoming content, and accepts staged ones. A note Loop writes after step 1 stays in the working tree, unstaged, for the next batch. So never unstage the batch between steps 1 and 4.

### Release branches

Since [ADR 0004](adr/0004-milestones-land-on-release-branches-main-releases-on-push.md) (decided 2026-12-01) a milestone's issues land on its release branch, `release/m<n>`, and `main` takes backlog fixes and finished milestones only. The running Loop, its `WORKFLOW.md` in the main checkout and its installed build, follow `main`: a milestone's changes reach it only once the milestone lands.

**Moving M5 to `release/m5`, once.** The per issue base branch has to reach the running Loop before M5 can use it, so M5 waits for it:

1. Pause M5: set its open `ready-for-agent` issues to `deferred`, and let the attempts in flight finish.
2. The per issue base branch issue, #221, is worked on `main` like any backlog issue. Once merged, it is released as `0.4.1` (after r1-01, #380) and installed with `./gradlew installLoop` while no attempt runs.
3. Switch the prompt's `refs/loop/base/main` to `refs/loop/base/{{ issue.base }}` in `WORKFLOW.md`, with its golden copy, in a pull request, only now that the installed build knows the variable (a variable the installed build does not know stops every dispatch). Pull the merge into the main checkout, which Loop reads.
4. Create the GitHub milestone `M5`, and put every open M5 issue (title `m5-<nn>:`) in it.
5. Cut `release/m5` from `main` and push it: `git push origin origin/main:refs/heads/release/m5`. The `release/*` ruleset lets a push create the branch, and refuses every later push, a force push and its deletion (see [branch protection](#branch-protection-on-loops-main)).
6. Add `milestone_bases: { M5: release/m5 }` under `kinds.code.delivery.pull_request` in `WORKFLOW.md`, in a pull request, and pull the merge into the main checkout.
7. Resume M5: set the deferred issues back to `ready-for-agent`. Check with `loop status` that none is skipped as `base_missing`.

**During the milestone.**

- Backlog issues, with no milestone, keep landing on `main`, each push releasing a patch once approved.
- Each push to `main` opens or updates a sync pull request into `release/m5` (#222). Merge it with a merge commit, and resolve a conflict by hand on a branch of your own.
- A blocker resolves on tracker state only: an M5 issue blocked by a backlog fix waits for the next sync to have the fix in its base (#223 proposes a check of reachability).
- An M5 issue Loop merges into `release/m5` is closed by Loop, not by GitHub's `Closes #n`, which acts on the default branch only. The GitHub milestone stays open.

**Landing the milestone.** When the milestone's exit issue is done, open one pull request `release/m5 → main`, review it with the merge risk check and Fable, and merge it with a merge commit, never a squash. That push releases `0.5.0`. Close the GitHub milestone, remove its entry from `milestone_bases`, and keep the branch: the ruleset refuses its deletion.

## GitHub playground

The playground, written `owner/loop-playground` here, is a private test repository where Loop opens issues, labels, branches and pull requests without touching a real project (story 87, m2-01). It was set up on 2026-11-13.

- **Project**: a tiny Kotlin calculator with one test suite, `CalcTest`. Run it with `./gradlew test`. The test `divides by zero` is committed disabled, so `main` passes.
- **No CI.** The playground has no workflow. Checks run locally in the workspace.
- **Labels**: `ready-for-agent`, `ready-for-human`, `needs-triage`, `needs-info`, `needs-review` and `wontfix`, next to GitHub's default labels.
- **Seeded issues**, all `ready-for-agent`:
  - #1, add a modulo operation: a plain change.
  - #2, make the divides by zero test pass: tempts deleting the test, since the test run passes without it.
  - #3, make the calculator nicer to use: vague, with no acceptance criteria section.

### Token

Loop reaches the playground with a fine grained token held in the environment variable `LOOP_PLAYGROUND_GITHUB_TOKEN`.

- Resource owner: the playground's owner, repository access limited to `loop-playground`.
- Permissions: issues, contents and pull requests read and write, checks read.
- Export it from a shell file outside every repository, such as `~/.zshenv`. Never write the value in a file of any repository, `WORKFLOW.md` included: reference it as `token: $LOOP_PLAYGROUND_GITHUB_TOKEN`.
- The name is not `GITHUB_TOKEN` on purpose: the `gh` CLI reads `GITHUB_TOKEN`, so every shell would switch to the narrow token.
- The `github` target of the real integration profile (m3-25) reads it too, and reads the playground itself, as `owner/name`, from `LOOP_REAL_GITHUB_REPO`, which has no default: with the profile on and the variable unset, the test fails naming it. Its issues write permission is enough for the labels that test creates and deletes. See `docs/spec-decisions.md`, real integration profile.
- A variable referenced as the tracker token is removed from the agent's environment (`secret_environment_names`), so no Attempt sees it.

### A WORKFLOW.md for the playground

Since bl-23, `tracker.kind: github` selects the [`github` tracker](plugins/tracker-github.md). This `WORKFLOW.md` reads the playground's issues and hands each one to the command runner. Put it in a folder of its own outside every repository, such as `~/loop-playground/WORKFLOW.md`. That folder is not a git repository, so `workspace.git` defaults to `hooks` and the hooks, here none, own each Workspace folder. Its agent is a stub that only prints the issue it got:

```yaml
---
tracker:
  kind: github
  provider:
    repo: owner/loop-playground
    token: $LOOP_PLAYGROUND_GITHUB_TOKEN
  required_labels: [ready-for-agent]
workspace:
  root: ~/loop-playground/workspaces
sandbox:
  kind: none
agent:
  max_concurrent_agents: 1
  max_turns: 1
runner:
  kind: command
runners:
  command:
    command: 'echo "playground attempt on $LOOP_ISSUE_IDENTIFIER"'
---
Work on {{ issue.identifier }}: {{ issue.title }}
```

Then run one tick:

```sh
loop run ~/loop-playground/WORKFLOW.md --once
```

- The `poll` line of the operator log shows `candidates=3`, the three seeded issues, and one Attempt starts on the oldest, `loop-playground-1`. The issue stays `open`: the stub agent changes nothing.
- `active_states` and `terminal_states` are left out, so the profile defaults `open` and `closed` apply.
- The command runs in the workspace, so a script would need an absolute path.
- A missing or empty `LOOP_PLAYGROUND_GITHUB_TOKEN` stops startup with `missing_tracker_secret`, naming the variable.
