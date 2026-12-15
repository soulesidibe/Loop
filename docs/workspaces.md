# Workspaces and Loop's own worktree hooks

Loop gives each Issue a Workspace, a folder under `workspace.root` named after the workspace key. With `workspace.git: clone`, the default on a git repository since m5-17 and required under `sandbox.kind: seatbelt`, Loop clones the project repository into each Workspace before the hooks run, see [clone workspaces](#clone-workspaces). In `hooks` mode (`workspace.git: hooks`), the hooks in `WORKFLOW.md` fill and clean the Workspace. This page documents both clone mode and the hook scripts Loop's own Project uses (which work in both `clone` and `hooks` modes).

Policies live in [`spec-decisions.md`](spec-decisions.md), not here:

- How hooks run (shell, working directory, timeout, environment, `hook_finished` event, log lines): the hook shell row of [implementation defined behaviors](spec-decisions.md#implementation-defined-behaviors).
- A file already at the Workspace path, and what happens to a new Workspace when `after_create` fails: the non-directory and workspace population rows of the same table.
- The `LOOP_` variables: [hook environment variables](spec-decisions.md#hook-environment-variables-extension-m1-04).
- The allow listed environment of a hook, `hooks.env_allow` and the git pins: [hook environment](spec-decisions.md#hook-environment-extension-m5-12).
- The sandbox profile of the workspace hooks, their `sandbox_denied` events and the notice hooks left host side: [the hook profile](spec-decisions.md#the-hook-profile-extension-m5-24).
- Workspace removal on a terminal retry: [answer 4](spec-decisions.md#4-cleanup-on-a-terminal-retry).
- Workspace removal when a running Issue turns terminal, and at startup for every terminal Issue: [reconciliation and startup cleanup](spec-decisions.md#reconciliation-and-startup-cleanup-clarification-of-85-86-and-163-m1-16).

Added 2026-11-07 in issue m1-04.

## Usage

Add the hooks to `WORKFLOW.md`. The paths resolve from the folder of `WORKFLOW.md` through `LOOP_WORKFLOW`, so they work wherever the Project is checked out:

```yaml
hooks:
  after_create: sh "$(dirname "$LOOP_WORKFLOW")/scripts/hooks/worktree-after-create.sh"
  before_run: sh "$(dirname "$LOOP_WORKFLOW")/scripts/hooks/worktree-before-run.sh"
  before_remove: sh "$(dirname "$LOOP_WORKFLOW")/scripts/hooks/worktree-before-remove.sh"
```

The repository is the folder of `$LOOP_WORKFLOW`. Keep `workspace.root` out of version control, for example with `workspaces/` in `.gitignore`.

### The hooks' environment and git pins

Since m5-12 a hook gets of the host environment only the basic names (`HOME`, `PATH`, `USER`, `LOGNAME`, `SHELL`, `TMPDIR`, `LANG`, `TERM` and every `LC_*` name) and the names `hooks.env_allow` lists, plus the `LOOP_` variables Loop sets. The tracker token, `SSH_AUTH_SOCK` and every other host variable stay out. So do the broker's `LOOP_BROKER_SOCKET` and `LOOP_BROKER_TOKEN`, since Loop-160: a hook that calls `loop tool` fails with `not inside an attempt` and exit 4, so a hook cannot move, comment on or hand off the issue. The scripts need nothing more than `PATH`, `HOME` and the `LOOP_` variables. To give them a host value, such as `LOOP_HOOK_LOCK_TIMEOUT` (see [how parallel hooks share the repository](#how-parallel-hooks-share-the-repository)), list it:

```yaml
hooks:
  env_allow: [LOOP_HOOK_LOCK_TIMEOUT]
```

Every git the scripts run, in a worktree or the repository, gets Loop's hook pins through the environment: `GIT_CONFIG_COUNT` sets `core.hooksPath=/dev/null` and `core.fsmonitor=false`, which win over the repository's config, so no git hook and no fsmonitor program of the repository runs, and `GIT_NO_LAZY_FETCH=1` turns lazy fetch off. The scripts run no git in a clone since Loop-304, see [hooks in a clone](#hooks-in-a-clone). The full rule is in [hook environment](spec-decisions.md#hook-environment-extension-m5-12).

### The hook profile

Since m5-24, a workflow with a `sandbox:` block whose `kind` is not `none` runs `after_create`, `before_run`, `after_run` and `before_remove` in the hook profile, built from the agent's profile. What a hook may do there:

- **Write** its Workspace, its own temporary folder (`TMPDIR`) and, in the project's git folder (`.git` beside `WORKFLOW.md`, or the common git folder when the project is itself a linked worktree), only the lock of [how parallel hooks share the repository](#how-parallel-hooks-share-the-repository), the one thing the clone hooks write there. No ref is writable, the issue branches `loop/<key>` included: Loop's own git writes those host side between two hooks, so a link a hook planted under them would carry that write elsewhere. Every other path of the project stays unwritable, `WORKFLOW.md`, `scripts/`, the other Workspaces, every branch, `refs/loop/`, `packed-refs` and the objects included.
- **Never write** what git runs or takes its orders from, whatever `sandbox.writable` says: the git folder's `hooks/`, `info/`, `modules/`, `config`, `config.worktree` and the whole of `worktrees/`. So a hook cannot plant a git hook, a `core.fsmonitor`, or a worktree record whose `config.worktree` the operator's own git would read once `git worktree repair` points a folder of theirs at it. The worktree hooks above (`workspace.git: hooks`) cannot run in the hook profile, since they write worktree records and the shared `config`; preflight refuses them with a sandbox (only clone Workspaces run under one). So the `git worktree prune` of a sandboxed `before_remove` does nothing: git prints `Operation not permitted` and the hook still exits 0. The stale worktree record stays in place, and Loop prunes it host side when a clone needs the path again.
- **Read** the project, so `sh "$(dirname "$LOOP_WORKFLOW")/scripts/hooks/..."` finds its script. The whole project is readable, `.loop/issues/` and the project's `.git/config` included, so never write a token in a remote URL there. That is more than the agent reads: the untracked and ignored files of the main checkout (local settings, a `.env`, build outputs), the project's `.git/config` and reflogs, and the owner's global git config. So since Loop-304 the clone hooks run no git in a clone, whose config is the agent's: a filter it names would run here and could copy those files into the Workspace, which stays writable. Loop's own git checks the clone out instead, in the git profile, see [hooks in a clone](#hooks-in-a-clone). For a project outside the home folder this reads nothing the agent does not, it reads that project already. Also git's global config files, `~/.gitconfig` and `~/.config/git/config`, `ignore` and `attributes`, which git refuses to run without. `~/.config/git/credentials` stays unreadable. The secrets of the home folder (`~/.ssh`, `~/.config/gh` and the rest), Loop's keychain file, the login keychain, `LOOP_HOME` and `~/.profile` stay unreadable. So a sandboxed hook runs with `sh -c`, not as a login shell, and gets its `PATH` from the hook environment.
- **Never** send an Apple Event, run `open` or submit a `launchctl` job, as in every profile built from the agent's.
- **Never move its Workspace away.** As in every profile of an Attempt since m5-23, the Workspace is pinned: a hook cannot delete, rename or make the Workspace's own entry, so it cannot leave a link in its place, and Loop refuses to build the profile of a Workspace that is a link or sits in one.
- **Never swap a writable folder for a link.** Each folder of `sandbox.writable` is pinned the same way, in every profile, so a hook cannot move it away and leave a link to a folder of the home, which the next hook's profile would make writable. Loop refuses to build a profile while one of them is a symbolic link, so name its real path in `WORKFLOW.md`. It refuses too while any link on the way to one is not owned by root, since a hook, or another process of the run such as another issue's hook, could have made it or could change what it leads to, and the refusal names the link; the system's links, `/tmp` and `/var`, are root's and fine. The same holds for the paths of `sandbox.read_only` and `sandbox.deny_read`. A folder of `sandbox.writable` in another issue's Workspace gets no rule at all. A folder of `sandbox.writable` inside a folder the profile already writes, the Workspace or the user temporary folder for example, gets no rule of its own, since a hook could move the folder that holds it. A folder of `sandbox.writable` that does not exist yet is made by Loop before the hook starts, with the missing folders above it, readable and writable by its owner only, since the pin keeps the hook from making it. `loop run` makes them itself, outside any sandbox, never through a link.
- **Never plant a link** that opens something to the next hook. The rule of the git folder names the lock by its text under the git folder, never through a link, and Loop refuses to start a hook while an entry of the lock, or a path inside one, is a symbolic link, while it cannot list them, or while they hold more than 100 paths or a path more than 4 levels deep, naming the path in the hook's `hook_finished`. Loop's scripts never make one, so remove it and run again. Nor can a hook give a read only file a writable second name: Seatbelt checks the source of a hard link against the write rules too, so `ln` of `WORKFLOW.md` or `.git/config` into the Workspace fails.

Each sandboxed hook gets a temporary folder `loop-hook-p<pid>-*` in the user temporary folder (`DARWIN_USER_TEMP_DIR`), whatever `TMPDIR` Loop runs with, removed once the hook ended. One Loop could not remove is said on a `loop:` line, and the next `loop run` sweeps the folders a gone Loop left; what that sweep cannot delete is said on one `loop:` line too.

A hook script that writes anywhere else, a file of the project or a folder of the home, fails under the sandbox. Each denial is a `sandbox_denied` event of the process kind `hook` after the hook's `hook_finished`. `sh` and the tools it starts look up `com.apple.system.notification_center` and `com.apple.system.opendirectoryd.libinfo` as they start, and the hook does without them. They stay reported: #334 (2026-12-10) made only high volume noise a [silent denial](plugins/sandbox-seatbelt.md#silent-denials). A hook may write `/dev/tty`, as a check may: it runs in a session of its own, with no terminal, so that open reaches none. With `kind: none`, or no `sandbox:` block, the hooks run as before. The notice hooks, `on_human_needed` (which runs `terminal-notifier`), `on_token_threshold` and `on_budget_warning`, always run on the host, in the project folder. Since Loop-304 `on_token_threshold` and `on_budget_warning` no longer start in the Workspace: they get its path in `LOOP_WORKSPACE`, so a git or any tool they run reads no file of the agent's from its current folder as the operator. A script that needs the Workspace reads it from that variable, knowing its files are the agent's.

**What it costs.** Seatbelt hands back a hook's denials from the unified log once the hook exits, so each sandboxed hook takes about 1 to 2 seconds more, and since #334 (2026-12-10) about 1 to 2 more for a second read of the log, up to about 10 more while its denials keep arriving. An Attempt runs `before_run` and `after_run`, and a new Workspace `after_create`, so an Attempt pays about 4 to 8 seconds.

## Branch

Each Workspace is a worktree on the branch `loop/<workspace key>`, from `LOOP_WORKSPACE_KEY`. For Loop's ids the key equals the Issue identifier, so the branch of Issue `m1-04` is `loop/m1-04`.

A new branch starts from `$LOOP_BASE_REF` when it is set, else from `main` if it exists, else from `origin/HEAD`, else from `HEAD`. An existing branch is reused as it is: the scripts never recreate, reset or move it.

### The base of a pull request kind

With pull request delivery, Loop merges on GitHub and the local `main` falls behind until someone pulls. Since bl-59 Loop fetches the base itself before every Attempt of a kind with `delivery.pull_request`, the first and every retry, through the same isolated, token bearing fetch as the merge check, and passes the fetched commit to the hooks of the Attempt as `LOOP_BASE_REF`. The plain hooks of [usage](#usage) then cut a new branch from the fresh base with nothing more to configure. The details are in [Base fetch before every attempt](spec-decisions.md#base-fetch-before-every-attempt-extension-bl-59).

- **The ref the prompt names.** The fetch also writes `refs/loop/base/<base>` (`refs/loop/base/main` by default) in the project repository at the same commit, and a worktree shares the project's refs, so the prompt tells the agent to sync with that ref: run `git merge-base --is-ancestor refs/loop/base/main HEAD`, and `git merge refs/loop/base/main` when it fails. It is the ref the merge check's send back text names too. The agent never fetches.
- **No local branch moves.** Loop never moves the operator's `main` or any other branch, so the main checkout's `main` stays where the operator left it.
- **A failed fetch** (offline, a rate limit, a refused token) never holds the Attempt. Loop records `base_fetch_failed` and logs a warning, visible in `loop log`, `loop trace` and the run log, then the hooks get the last fetched `refs/loop/base/<base>` as `LOOP_BASE_REF`. With no earlier fetch, `LOOP_BASE_REF` is unset and the scripts fall back to `main`, except for a release branch issue, whose Attempt fails instead (see [the base of each issue](#the-base-of-each-issue)).
- **Without pull request delivery** Loop fetches nothing and sets no `LOOP_BASE_REF`: new branches start from the local `main`, and the operator pulls after each merge.

### The base of each issue

Since Loop-221 ([ADR 0004](adr/0004-milestones-land-on-release-branches-main-releases-on-push.md)) the base is per issue. `delivery.pull_request.milestone_bases` maps a tracker milestone's title to a release branch, `milestone_bases: { M5: release/m5 }`. An issue in a mapped milestone has that branch as its base; an issue with no milestone, or in one the map does not name, has `delivery.pull_request.base`. The files tracker reads the milestone from the `milestone` front matter field, the GitHub tracker from the issue's native milestone.

- **Everything above reads the issue's base.** The fetch before each Attempt writes `refs/loop/base/release/m5` and passes its tip as `LOOP_BASE_REF`, so the branch starts from the release branch. The session brief diffs against it, the pull request targets it, and the merge check merges `refs/loop/base/release/m5` (its commit reads `merge release/m5 at <sha> for the merge check`) and lands on it.
- **The prompt names it** with `{{ issue.base }}`: `git merge-base --is-ancestor refs/loop/base/{{ issue.base }} HEAD`, else `git merge refs/loop/base/{{ issue.base }}`. A template that uses the variable needs a build that knows it: an older one stops every dispatch on an unknown variable.
- **A missing release branch holds the issue.** Before dispatch Loop checks that a mapped branch exists on the remote. When it does not, the issue is not dispatched: `candidate_skipped` records `base_missing release/m5` and `loop status` shows a `skipped` line until the branch exists or the issue leaves the candidates. Loop never works a mapped milestone from the default base in its place.
- **A release branch issue starts from its fetched base only.** In clone mode the clone of a release branch issue starts from the issue's base, never from `verify.guards.base`. In every mode, clone or hooks, the Attempt starts only from `refs/loop/base/release/m5`, fetched now or by an earlier fetch. When the fetch fails and the project holds no earlier `refs/loop/base/release/m5`, the Attempt fails before any workspace is made, with a reason naming `release/m5` and the fetch error, and is retried. It never runs with `LOOP_BASE_REF` unset, which would let the hooks start the worktree from `main`, and never starts from a local `release/m5` branch of the project, which may be stale.
- **The base is kept.** It is read at the first dispatch and kept with the claim and in every wait of the issue. When the issue later resolves to another base, its milestone moved or remapped, and it holds an open pull request against the kept one, Loop parks it with `base_changed <old> <new>` and changes nothing on GitHub: retarget or close the pull request, then `loop resume` the issue. With no open pull request but a workspace, which was started from the old base, or the project's branch `loop/<key>`, which holds work started from it (a new clone starts at that branch, and the worktree hooks reuse it), it parks the same way, the reason saying so: remove the workspace and the branch `loop/<key>` of the project, or put the milestone back, then `loop resume`. With none of the three it moves to the new base. In clone mode a clone is also checked at each Attempt, before its workspace is prepared, when the workspace exists or the project holds `loop/<key>`: when the base Loop last gave it, its base keep ref `refs/loop/workspace-base/<key>`, is not in the fetched base, such as after a restart that lost the kept base, the Attempt parks with `base_changed` naming both, before the agent runs, and writes nothing, so it parks again after `loop resume` until the workspace and the branch are removed or the milestone is put back. A new clone that does not start at the project's `loop/<key>` deletes the base keep ref a removed clone left. Its start commit is not compared, since a clone that started at the project's `loop/<key>` starts at the issue's own work. In hooks mode nothing checks a reused worktree after such a restart.
- **No `verify.guards.base` beside the map.** A workflow that sets both is refused at load: one guards base would diff a release branch issue against `main`.

Details in [The per issue base branch](spec-decisions.md#the-per-issue-base-branch-extension-loop-221).

Loop's own `WORKFLOW.md` and the pilot app's use the plain hooks above, and Loop's prompt syncs with `refs/loop/base/main`. Before bl-59 both worked around the stale `main` with `scripts/hooks/fetch-base.sh` and `LOOP_BASE_REF=origin/main` in each hook. That fetch read the repository config an agent can write, unlike Loop's own fetch, which is why it went.

## Scripts

All three scripts are POSIX `sh`, live in `scripts/hooks/`, and are idempotent: running one twice leaves the same end state and keeps the commits on the branch. They source `worktree-lock.sh`, a fourth file in the same folder, so a copy of the scripts takes all four. See [How parallel hooks share the repository](#how-parallel-hooks-share-the-repository).

### `worktree-after-create.sh`

Runs once, when Loop creates the Workspace folder.

1. With `workspace.git: clone`, Loop sets `LOOP_WORKSPACE_GIT=clone`, so the hook exits 0 right away with no `.git` inspection, no git run in it and no lock: Loop's own git already checked it out on `loop/<key>` with the sparse pattern (Loop-304). When run standalone without `LOOP_WORKSPACE_GIT`, `is_clone` checks it and exits 0.
2. Exits 0 if the Workspace is already a worktree of the repository (its `.git` is a file naming a git folder of its own); fails on any other `.git`, a `gitdir: <repository>/.git` file included, before git writes in it.
3. Takes the lock of the repository.
4. Runs `git worktree prune` in the repository, which clears a stale entry left by an earlier failed Attempt.
5. Runs `git worktree add --no-checkout`: with `-b loop/<key> <path> <base>` when the branch does not exist, else `<path> loop/<key>`.
6. Sets a non-cone sparse checkout, `sparse-checkout set --no-cone '/*' '!/.loop/issues/'`, so the Workspace has every file except `.loop/issues/`.
7. Releases the lock and checks the files out with `read-tree -mu HEAD`.

If the Workspace is already a worktree with an empty checkout (for example after Loop was killed mid creation), it fills the checkout again. It sets the sparse pattern under the lock only while the repository does not have `extensions.worktreeConfig` yet.

The agent therefore does not get the Issue files in its Workspace; it moves its Issue through `loop tool move`. The main checkout is still reachable by absolute path, so this is not a sandbox.

Note: sparse checkout in a worktree turns on `extensions.worktreeConfig` in the main repository's config, so that the sparse pattern stays local to the worktree. The main checkout keeps all its files.

Both calls to `sparse-checkout set` (step 5 and the refill of an empty checkout) are tried up to 5 times, with a short pause between tries, and the hook fails only after the last try, with git's own error. On a repository that does not have `extensions.worktreeConfig` yet, git writes that setting to the shared `.git/config` on the first `sparse-checkout set`, and two hooks doing it at once collide on the config lock (`could not lock config file`, then `failed to initialize worktree config`). Added in bl-08, the retry was the normal path until bl-239 put the call under the lock; it stays as a safety net. The script writes no config of its own.

### `worktree-before-run.sh`

Runs before every Attempt.

1. With `workspace.git: clone`, Loop sets `LOOP_WORKSPACE_GIT=clone`, so the hook exits 0 right away with no `.git` inspection and no git run in the clone: Loop's own git checked out `loop/<key>` and set the sparse pattern before the hook (Loop-304). Otherwise it calls `worktree-after-create.sh` first, so a Workspace that lost its worktree heals itself, and for a standalone clone call stops after `is_clone` (refusing any non-file or symlink `.git` instead of falling through to the worktree checkout).
2. Checks out `loop/<key>` if another branch is checked out, under the lock, and sets the sparse pattern again if it is missing. A switch that would lose local changes fails the hook, and with it the Attempt.

It never resets or cleans the Workspace, so work from an earlier Attempt stays.

### `worktree-before-remove.sh`

Runs before Loop deletes the Workspace.

1. Fails if it runs in the main checkout, or if the Workspace's `.git` is a folder or a symlink that is not a clone of the repository, before git runs in it (see [hooks in a clone](#hooks-in-a-clone)).
2. If the Workspace is a clone of the repository, takes the lock, runs `git worktree prune` in the repository and exits 0: nothing is registered for the clone, and Loop deletes the folder and its keep refs.
3. If the Workspace is a linked worktree that git will remove (with a git folder of its own, not the main working tree, not locked with `git worktree lock`), deletes its files except `.git`, outside the lock, since a large tree with build output takes seconds to delete.
4. Takes the lock and runs `git worktree remove --force <workspace>` in the repository if the Workspace is a registered worktree.
5. Runs `git worktree prune`.

It never deletes the branch `loop/<key>`, so removing a Workspace never loses committed work. Uncommitted changes in the Workspace are lost.

### How parallel hooks share the repository

Loop runs Attempts in parallel, so the hooks of several Workspaces run at the same time against one repository. Their worktrees share the repository's common git folder: the list of worktrees in `.git/worktrees/`, the refs and `.git/config`. Git takes no lock for readers of `.git/worktrees/`. `git worktree add` writes `.git/worktrees/<name>/commondir` with a plain create then write, and a git that lists the worktrees in between (another hook's `worktree add`, `worktree remove` or branch checkout) dies with `failed to read .git/worktrees/<name>/commondir` (bl-239). The first `sparse-checkout set` also writes `.git/config`, see above.

So the hooks take turns through one lock, `worktree-lock.sh`:

- **What it covers.** In `after_create`: `worktree prune`, `worktree add` and the first `sparse-checkout set`. In `before_run`: the branch checkout. In `before_remove`: `worktree remove` and `worktree prune`. A clone Workspace takes it only for the `worktree prune` of `before_remove`, which runs in the repository: it shares no worktree metadata or config with the repository. Everything that only touches one worktree, the `read-tree` checkout of the files above all, runs outside it, so parallel checkouts still overlap. A locked span takes well under a second.
- **How it works.** The lock is the folder `loop-worktree-hooks.lock` in the common git folder, made with `mkdir`, which only one process can win, with the holder's PID in a `pid` file inside. A hook waits for it up to `LOOP_HOOK_LOCK_TIMEOUT` seconds, 20 by default, under Loop's hook timeout (a host value reaches the hook only when `hooks.env_allow` lists it, m5-12), then fails with `could not take the lock <path> within 20 s, held by pid <n>`. It releases the lock on exit, even when a step fails, and keeps the step's exit code.
- **A stale lock.** A hook killed with SIGKILL, as Loop does after the hook timeout, leaves the lock behind. The next hook takes it over when the PID is dead, when the `pid` file is older than 2 minutes (up to 3 with GNU `find`, which rounds down), or when the same lock folder has had no PID for 5 seconds. Takeovers go one at a time behind a second folder, `loop-worktree-hooks.lock.takeover`: under it the waiter reads the lock again and moves it aside only if it still holds the PID it judged stale, or for a lock with no PID is still the same folder. So a waiter never moves a lock another hook has just taken, whether the stale judgement came from a killed hook or from a holder that released between two reads. A hook that took the lock checks that the `pid` file reads back its own PID, and waits again otherwise. A takeover guard left by a hook killed in those few milliseconds is cleared when its PID is dead or it has had no PID for 5 seconds.
- **Not covered.** Git commands outside the hooks are not locked: the worktrees of `loop replay --verify` (`ReplaySites.kt`) and an agent running git in its own Workspace can still read a half written `commondir` while a hook runs `worktree add`. A hook running as another user, or a holder's PID reused by an unrelated live process, is outside what the lock handles: Loop runs every hook as one user, and the 2 minute rule ends a reused PID. Never take the lock around a call of another hook: `before_run` takes it only after `worktree-after-create.sh` returns, since a child waiting on its live parent would time out.

## Clone workspaces

Added in bl-28. A worktree shares with the project repository everything but `HEAD`, the index and a few per worktree refs: every branch and tag, `refs/loop/base/*`, `.git/config`, `info/exclude`, `info/attributes`, the hooks and the objects. So an agent in a worktree can run `git update-ref refs/heads/main HEAD` and move the operator's `main`, delete a tag, or set `core.hooksPath` in the shared config. With `workspace.git: clone` each Workspace is a clone of the project instead, and none of that reaches the project through git. Since m5-17 `clone` is the default on a git repository. The policy is in [Clone workspaces](spec-decisions.md#clone-workspaces-extension-bl-28).

### Usage

```yaml
workspace:
  root: ./workspaces
  git: clone
```

`workspace.git` takes `clone` or `hooks`; any other value fails preflight with `workspace.git must be clone or hooks, got "<value>"`. Without the key (m5-17):

- on a git repository, a folder of `WORKFLOW.md` with a `.git` folder or file right in it, the mode is `clone`;
- on any other folder, the mode is `hooks`, and a kind runs as before: the hooks own the folder. A `WORKFLOW.md` in a subfolder of a repository is such a folder, since `git clone` of a path needs the repository at that path.

`hooks` leaves the folder to the hooks, a git worktree with the scripts above, and is the choice to write where the hooks need a worktree. In clone mode, when Loop creates a Workspace folder, before `after_create`, it runs `git clone --shared --no-checkout --no-tags` of the project repository (the folder of `WORKFLOW.md`), then:

1. removes the clone's `origin` remote, so `git push origin ...` from the Workspace fails instead of writing the project's refs;
2. copies the project's repository local `user.name` and `user.email` into the clone's config, when set;
3. writes the keep ref `refs/loop/workspace/<key>` in the project at the start commit;
4. creates or resets and checks out `loop/<key>`, from the project's `refs/heads/loop/<key>` when it exists, else from `LOOP_BASE_REF` (the base Loop fetched), else from the base resolved in the project, else from the project's `HEAD`, which Loop logs as a `clone_start` warning. Since bl-246 it is reset, so the creation works even when the project has `loop/<key>` checked out and `git clone` already made that branch.

When a worktree of the project, the main checkout or a linked one, has `loop/<key>` checked out as a new clone is made, Loop logs a `clone_branch_checked_out` warning naming the branch and that worktree's path: delivery will refuse to move that branch until the operator switches that worktree to another branch, see [import](#import-before-push).

Clone mode needs git 2.45 or later. Every git command Loop runs in a clone, and in the project for the clone steps, runs with lazy fetch off (`GIT_NO_LAZY_FETCH=1`), so a promisor an agent configures in its clone (`extensions.partialClone` set to an `ext::` URL, with a ref at a missing object) never runs its program as the operator. An older git ignores that variable, so in clone mode `loop run` refuses to start on it, and `loop doctor` fails its git and workflow lines, each naming the version found, the minimum and the fix: install git 2.45 or later. Creating or reusing a clone checks it too. Worktree mode keeps working on an older git, and gets the same variable. Since clone is the default on a git repository, a workflow there that must run on an older git writes `workspace.git: hooks`.

Since m5-17 preflight checks, in clone mode, that the folder of `WORKFLOW.md` is the top of a usable git repository, since a `.git` there, even an empty folder or a stale file, makes `clone` the default. One that is not fails preflight with `workspace.git is clone, the default when the folder of WORKFLOW.md has a .git, and <folder> is not a usable git repository: <what git said>; repair it, or write workspace.git: hooks`.

The clone is built in the sibling folder `.loop-clone-<key>` and moved into place once every step is done, so a run killed half way leaves no half made clone in the Workspace. A failed or cancelled creation, or a failed or cancelled `after_create`, deletes the folder and the keep refs.

Since Loop-304 Loop sets the sparse pattern itself, `sparse-checkout set --no-cone '/*' '!/.loop/issues/'`, right after the checkout of a new clone, so `.loop/issues/` is left out before `after_create` runs. The scripts of [usage](#usage) accept a clone and leave it as it is, see [hooks in a clone](#hooks-in-a-clone), so a workflow that clones keeps the same three hooks.

A Workspace that already is a clone of the project (its `.git/objects/info/alternates` names the project's object folder, in the [layout Loop requires](#the-layout-of-a-clones-git)) is reused as it is on a retry or a restart, never reset. Loop first removes any remote the clone has and fails the Attempt if the clone has no `loop/<key>` branch. Since Loop-304 it then checks `loop/<key>` out again if `HEAD` left it, and sets the sparse pattern again if it is missing, before writing back a missing keep ref and before `before_run`: this is Loop's own git, pinned to the clone, in the git profile under a sandbox and host side under `kind: none`. A switch back that would lose local changes fails the Attempt, as the hook's did. A folder whose `.git` is anything else, a worktree's `.git` file included, fails the Attempt with `cannot prepare workspace <key>: not a clone of the project, ...`. Since bl-253 the reason names what Loop refused: `<path>/.git/commondir is there, ...`, `<path> is a symbolic link, ...`, `<path> is hard linked (<n> links), ...`, or `extensions.refStorage in <path>/.git/config is "<value>", ...`.

### The layout of a clone's `.git`

Added in bl-253. Git finds the repository, the ref store and the work tree from files inside the clone's `.git`, which the agent owns, and some of them sent Loop's own git to the operator's project: reuse removed the project's remotes, the base ref was written in the project, and the merge check's `git merge` moved the project's `main`. So Loop requires of a clone's `.git`:

- it is a real folder, not a symbolic link and not a file;
- it holds no `commondir` entry, of any type;
- it holds no symbolic link at its top level or anywhere under `refs/`, `logs/` and (since Loop-304, because `sparse-checkout set` writes `info/sparse-checkout`) `info/` (links under `objects/` are allowed: they only add objects the clone sees);
- it holds no hard linked regular file (more than one link) at its top level or under `logs/`, since git rewrites some of those in place, such as `MERGE_MSG`;
- its `.git/config`, read with `git config --file` run outside the Workspace, has no `extensions.refStorage` value naming a path (one with `://`).

Loop checks this at reuse, and again right before every git process it runs in the clone, since the agent can change its `.git` between turns: the fingerprint, the workspace facts, the session brief, the merge check, the auto merge gate, the base ref write and the import. A failed check runs no git and fails that call with the reason. In clone mode a `.git` that became a file, a link or went missing is refused the same way: the mode comes from `workspace.git`, never from what `.git` looks like.

Every git process Loop runs in a clone also gets `GIT_DIR` and `GIT_COMMON_DIR` set to the clone's `.git` and `GIT_WORK_TREE` set to the clone, real paths, after any variable a caller passes, beside `GIT_NO_LAZY_FETCH=1`. `core.worktree` is config the agent can set at any time, and only `GIT_WORK_TREE` wins over it, so the merge check never writes the operator's files and `status` never reads them. The two rules work together: git's ref store reads `commondir` and `extensions.refStorage` whatever the three variables say. Git Loop runs in the project and in the import's temporary repository gets neither (`git clone` fails with `GIT_DIR` and `GIT_WORK_TREE` set), and `hooks` mode keeps its behavior.

Since bl-254 the core checks and the protected roots check follow the same rule: the git of `diff_policy` and `changed_line_coverage`, and the git of the ACP runner's protected roots check under `preset: agy`, check the clone's layout before every process and get the three pins. A refusal runs no git: the core check could not run, so the verdict is `unverified`, and the protected roots check refuses the turn, both naming the path or the key. In clone mode the protected roots check takes the Workspace itself as the repository and never walks up to the folder above it, so a clone whose `.git` went missing is refused instead of judged against the project. The runner learns the mode from the attempt context the orchestrator builds from `workspace.git`, never from what `.git` looks like.

The Gemini merge risk reviewer runs the same protected roots check in the issue's clone, so the auto merge gate hands it the project's base commit the merge was checked against and the clone mode, and it passes both to the runner. In clone mode the check refuses when no base is given: a clone's `main`, `master` and `origin/HEAD` are refs the agent owns, so the base is always the project's commit. The Codex and Claude Code reviewers keep the defaults, since their runners start no git of their own in the Workspace. The check compares the customization files on disk with the merge base of that commit and `HEAD`, not with the commit itself: a branch behind the base would otherwise be refused before its first turn for a file only the operator changed upstream, and the merge base is an ancestor of the project's commit, so its files are always ones the operator committed. An agent that moves `HEAD` back can at most bring back an older version the operator committed.

A Workspace is a clone workspace by its name, a folder right under `workspace.root` that is not the project, and the folder itself is never resolved to decide it. A Workspace that is a symbolic link to the project, or that resolves to the project through another name, is therefore still a clone workspace, and Loop refuses it instead of running its git unpinned in the project.

### Hooks in a clone

The three scripts tell a clone Loop made from a worktree with Loop's own test plus four refusals. Loop's test: the Workspace's `.git` is a folder, not a symlink, and its `objects/info/alternates`, a regular file, names the repository's object folder on a line that is not a `#` comment, spaces trimmed. The refusals: a `commondir` file in `.git`; a symlink at the top of `.git` (`config`, `refs`, `packed-refs`, `HEAD`, `index` and the rest) or anywhere under `refs/`, `logs/` or `info/`; an `extensions.refStorage` other than `files` or `reftable` in `.git/config` (a regular file, never a link), read with `git config --file --no-includes`, as git reads extensions, since a value such as `files://<repository>/.git` puts the ref store in the repository; and a regular file with more than one link at the top of `.git` or under `logs/`, since git appends to a reflog in place. A clone with any of them fails all three scripts before git runs in it. Since Loop-304 each refusal prints its reason on stderr, `loop: <folder> is not a clone of <repository>: <reason>`, which the hook's `hook_finished` keeps; a folder with no `.git`, or with the `.git` file of a linked worktree, is no clone and takes the worktree path without a word. Loop's own check of a reused clone enforces the same layout (see [the layout of a clone's `.git`](#the-layout-of-a-clones-git)). The main checkout and a clone of another repository are not clones of the repository.

- `after_create` exits 0 without touching `.git` when `LOOP_WORKSPACE_GIT=clone` (set by Loop in clone mode), or right after `is_clone` when run standalone. Before Loop-304 it checked out `loop/<key>` and set the sparse pattern with the clone's config, in the hook profile, so a smudge filter the agent wrote ran there at its next Attempt and read what the hook profile reads. Loop's own git now does both, when it makes the clone and when it reuses it (see [clone workspaces](#clone-workspaces)), in the git profile under a sandbox (which reads the Workspace, the project's objects and git's global config files, never the project's untracked files or `.git/config`). The sparse pattern writes `extensions.worktreeConfig` and the pattern to the clone's own config; the repository's config is untouched.
- `before_run` exits 0 right away when `LOOP_WORKSPACE_GIT=clone`, with no `.git` inspection and no git run in the clone. When run standalone without `LOOP_WORKSPACE_GIT`, it runs `after_create`, stops after `is_clone`, and refuses any non-file or symlink `.git` rather than falling through to `git checkout`.
- `before_remove` runs no git in the clone. When `LOOP_WORKSPACE_GIT=clone` and `.git` is not a linked worktree's regular file (or `is_clone` passes standalone), it skips inspecting the clone's `.git` and runs `git worktree prune` in the repository under the lock, which clears the entry of a worktree removed without its hook, such as one from before the switch to clones, so that entry no longer holds its branch; a linked worktree `.git` file left from before the switch to clones still runs the worktree removal path. Under a sandbox the prune does nothing, since [the hook profile](#the-hook-profile) never writes `worktrees/`. Loop then deletes the folder and the keep refs.

The worktree path runs git only with Loop's hook pins (no hook, no fsmonitor, no lazy fetch, see [the hooks' environment and git pins](#the-hooks-environment-and-git-pins)), so it takes only a Workspace whose `.git` is a file naming a git folder of its own, as a linked worktree's is. A `.git` file naming the repository's own git folder (`gitdir: <repository>/.git`) fails `after_create` and `before_run`, which would otherwise write the sparse pattern and the index of the repository itself, and `before_remove` only prunes for it. Any other `.git`, a folder that is not a clone of the repository (a refused clone included) or a symlink, fails `after_create` and `before_run` with `has a .git entry but is neither a worktree nor a clone of <repository>`, and `before_remove` with `has a .git folder that is not a clone of <repository>`, before git runs in it. `before_remove` run in the main checkout fails too. Loop still deletes the Workspace folder after a failed `before_remove`.

The clone's config is the agent's, and git has no switch for its filters (`filter.<name>.clean`, `smudge` and `process`), its lfs transfer agents, `core.sshCommand` or its includes, so no pin and no list of refused keys makes a git there safe: the hook's own `sparse-checkout set` turned on `extensions.worktreeConfig`, so git also read `.git/config.worktree`, and a process the agent left could rewrite the config between a check and the checkout. So since Loop-304 the scripts run no git with the clone as its repository, and `clone_git` is gone. Under Loop in clone mode (`LOOP_WORKSPACE_GIT=clone`), `after_create` and `before_run` run no git at all and never inspect `.git`, and `before_remove` only prunes the repository's worktrees. When run standalone without `LOOP_WORKSPACE_GIT`, `is_clone` reads `extensions.refStorage` from the clone's config file with `git config --file --no-includes`, which runs no filter.

#### What the hooks do not cover

- Clean and smudge filters in the clone's config run on Loop's own git in the clone (`status`, `diff`, the restore, the merge check, the checkout and sparse pattern of a new or reused clone), under `sandbox.kind: none` as the operator, under any other kind in the git profile, with no network, none of Loop's secrets and no read of the project's untracked files (Loop-302, Loop-304). The hooks run no git in a clone since Loop-304. See the [threat model](#threat-model).
- The agent's own git in its clone follows a `commondir`, a symlink or hard link in `.git`, an `extensions.refStorage` or a `core.worktree` it wrote there, so under `sandbox.kind: none` it can reach the project's refs and config, like any write by absolute path; under a sandbox the agent profile blocks writes outside the Workspace. Loop's own git refuses those shapes and pins itself to the clone ([the layout of a clone's `.git`](#the-layout-of-a-clones-git)).

To switch a workflow to `clone`, first reinstall a Loop build that knows `workspace.git`, and check that no worktree Workspace is left under `workspace.root`: `git worktree list` shows nothing under it. A Workspace left as a worktree fails its Attempt in clone mode, and while a worktree has `loop/<key>` checked out the import refuses to move that branch, so a verified commit of a clone made beside it would never reach the project. Removing one in clone mode still runs the worktree path of `before_remove`, which unregisters it and keeps its branch.

#### A worktree left when the mode turns to clone

Upgrading to m5-17 does this switch for every workflow on a git repository that writes no `workspace.git`. A Workspace made in `hooks` mode and still in flight, waiting for approval, a merge, CI or a retry, is a worktree, and Loop never reads the mode from what `.git` looks like (an agent could turn its clone's `.git` into a file). So in clone mode its reuse fails the Attempt, and its delivery or merge fails with the issue back to waiting for approval, both naming the mode and the fix before the path, so a reason the logs cut at 200 characters still says what to do:

```text
Cannot import <sha> from the workspace <key>, nothing was pushed: not a clone of the project, a worktree of workspace.git: hooks; write workspace.git: hooks until it is delivered, or in the project run git worktree remove --force <path>, then Loop makes a clone; its .git is a file
```

There are two fixes:

- Write `workspace.git: hooks` until those issues are delivered, then drop it. The worktree is delivered or merged in the mode it was made in.
- Run `git worktree remove --force <path>` in the project. It deletes the folder and unregisters the worktree, and keeps `loop/<key>` at the worktree's last commit. The next Attempt makes a clone at the same path, starting from that branch, and its verified commit is imported onto it. An issue waiting for approval keeps its verified commit on that branch, and once approved again it is delivered from it, with no Workspace to import from.

Deleting the folder by hand is not enough on its own: the project still registers the worktree, with `loop/<key>` checked out, and the import would refuse to move that branch. So when Loop makes a clone at a path the project registers as a worktree, it first runs `git worktree prune`, which drops a registration whose folder is gone. A locked registration survives the prune and fails the creation with `a worktree of workspace.git: hooks is still registered at <path>, locked; run git worktree unlock <path>, then git worktree prune, in the project, and Loop makes the clone`.

A live reload may change `workspace.git` either way, with no restart: Attempts that start after it use the new mode, and a Workspace of the other mode is refused as above until the mode matches it again or it is removed. The `run` line of the operator log names the mode in effect at run start (`workspace_git=clone`), and a reload that changes it says so in `config_reloaded` and in the logs (`workspace.git now hooks`).

Write `workspace.git: hooks` before the upgrade on a workflow whose hooks need a worktree. Hooks that run `git worktree add` into a clone fail, and in clone mode a failed `after_create` says so first: `cannot prepare workspace <key> in clone mode, where after_create runs in the clone Loop made; hooks that make a git worktree need workspace.git: hooks: <the hook's reason>`.

A kind with `workspace: plain` and the default `populate: hooks` follows the mode too. In clone mode Loop makes its folder a clone of the project, without `.loop/issues/` since Loop-304, before its hooks run. A plain Workspace from before the upgrade whose hooks made no worktree is a folder with no `.git`, which Loop does not clone into: its Attempts fail with `workspace.git is clone, and Loop clones into an empty folder only; write workspace.git: hooks for a folder the hooks fill, or populate: empty on a plain kind, or remove the folder; <path> is not empty and has no .git`. A plain kind whose hooks fill the folder themselves writes `workspace.git: hooks`.

A hardened workflow writes `workspace.git: clone` rather than relying on the default. The default reads the `.git` of the folder of `WORKFLOW.md`, which the agent's user can create or delete until the sandbox (m5-18) keeps the agent out of the project; a written `clone` does not move with it.

### What stays shared

The objects only, read only: the clone borrows the project's object folder through `objects/info/alternates` and writes its own objects in its own folder. Its refs, config, hooks and `info/` are its own. The commits an agent makes live in the clone, so Loop imports a verified commit into the project, see [import](#import-before-push).

### The base ref

Before the hooks and the agent run, and again at each base fetch of a verification or a merge check, Loop writes `refs/loop/base/<base>` in the clone at the commit it fetched in the project, so the prompt's `git merge-base --is-ancestor refs/loop/base/main HEAD` and `git merge refs/loop/base/main` work as in a worktree. Loop never reads a ref of the clone to choose a base, a diff base or a push target: moving `main` or `refs/loop/base/main` in the clone changes nothing Loop checks. `diff_policy` and `changed_line_coverage` resolve their base in the project, for every kind, with or without pull request delivery; a base the project does not have makes the check unable to run, so the verdict is `unverified`.

### Import before push

On a verified verdict on a clean committed fingerprint, and again before every push of a Workspace commit (the pull request push, the merge check's push of the merged head), Loop imports that commit into the project by its id: a fetch from the clone with `transfer.fsckObjects` into a temporary repository with no config file, then a plain copy of the objects into the project's object folder, then `refs/heads/loop/<key>` written in the project at that commit, with no old value check, since in clone mode Loop is that ref's only writer. The fetch tells the clone which commits the project already has (the keep refs, `loop/<key>`, `refs/loop/base/*`), so only the new objects are copied. The push then runs as without clones. A commit that fails the object check is never imported or pushed.

The import never moves `loop/<key>` while a worktree of the project has it checked out (bl-246): that would leave the operator's index and files disagreeing with their branch. It fails naming the branch and the worktree, and tells the operator to switch away, with no project ref changed. The pull request push and the merge check then end as a rejected delivery with that reason, and the import at verification logs its warning. Once the operator switches that worktree to another branch, the next import works.

In the project Loop writes these refs and no other: `refs/heads/loop/<key>`, `refs/loop/base/*`, `refs/loop/workspace/<key>` and `refs/loop/workspace-base/<key>`.

### The keep ref

The clone borrows objects it does not own. If the operator deletes the branch the clone started from and runs `git gc --prune=now`, those objects would go and the clone would break with `bad object HEAD`. `refs/loop/workspace/<key>` keeps the start commit reachable while the Workspace lives, and `refs/loop/workspace-base/<key>` the last base Loop wrote in the clone. Loop deletes both when it removes the Workspace; the imported `loop/<key>` branch stays.

Switching a workflow from `clone` back to the worktree hooks leaves the keep refs of the clones that still exist. Delete them with `git for-each-ref --format='delete %(refname)' refs/loop/workspace/ refs/loop/workspace-base/ | git update-ref --stdin`.

### What is lost compared with a worktree

- The operator's git hooks, such as husky or a lint hook, do not run on agent commits: the clone has no hooks.
- The project's `info/exclude` and `info/attributes` are not shared. Ignore rules belong in `.gitignore`.
- LFS objects, submodules and git-crypt keys are not shared.
- `branch.loop/<key>.merge` is unset: the clone has no remote to track.

### Threat model

Clones protect the operator's repository against mistakes and casual misuse by an agent, not against a hostile agent. Two hostile paths are closed: Loop's own git runs with lazy fetch off, so a promisor the agent configures never runs from it (bl-246), and Loop's own git never follows the clone's `.git` to the project, through the layout check and the three pins above (bl-253), the git of the core checks and of the protected roots check included (bl-254). Verification still runs the agent's build code unsandboxed as the operator, and any write by absolute path, `git push /abs/path/to/project` included, stays possible until the OS sandbox of M5. Under a sandbox, the agent's profile leaves the project unwritable and the hooks run in [the hook profile](#the-hook-profile), so the agent can no longer change the project between a check of Loop's and the git process that relies on it. A hook still may take or clear the hook lock, but never a branch, the issue branches included, the objects, the git config, the git hooks or a worktree record: see [what a hook still may do](spec-decisions.md#the-hook-profile-extension-m5-24). Under a sandbox, Loop's own git in a workspace, or in a folder inside one, runs in the git profile (Loop-302), so a filter, a `process` filter or a merge driver the agent writes in its clone's config runs there, never as the operator. The import's fetch stays host side, since `upload-pack` runs no program the clone's config names, and so does git in the project. Since the checkout of a new clone runs in the git profile too, a git lfs smudge reaches neither the network nor the project's `.git/lfs` when the clone is made, and lfs files stay pointers until the agent fetches them. See [Loop's own git in the git profile](spec-decisions.md#loops-own-git-in-the-git-profile-extension-loop-302). The decision and the options set aside are in [ADR 0002](adr/0002-clone-workspaces-isolate-the-operators-refs.md).
