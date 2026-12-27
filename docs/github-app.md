# Post as a GitHub App

By default Loop writes on GitHub with your token, so its comments and pull requests carry your name. GitHub never notifies you of your own comments, so you miss the ones that wait for you.

With a GitHub App, Loop posts as a bot of its own, such as `loop-octocat[bot]`. Its comments name you, and its pull requests ask for your review, so GitHub notifies you like it would for any teammate.

Each user makes their own App. It belongs to your account, or to your organization, and only you install it. For a new project, `loop init` makes the App and writes its settings. For a project that has a `WORKFLOW.md`, one command makes it.

Written 2026-12-16 in op-07 ([#258](https://github.com/soulesidibe/Loop/issues/258)). The reference is in the [github tracker profile](plugins/tracker-github.md#posting-as-a-github-app).

## Contents

1. [Set it up with loop init](#set-it-up-with-loop-init)
2. [Make the App](#make-the-app)
3. [Tell Loop to use it](#tell-loop-to-use-it)
4. [What changes](#what-changes)
5. [When something goes wrong](#when-something-goes-wrong)
6. [Make the App by hand](#make-the-app-by-hand)

## Set it up with loop init

With the `github` tracker and at a terminal, `loop init` asks this question last:

```text
Let GitHub notify you when Loop needs you, yes, no or existing [yes]:
```

| Your answer | What `loop init` does |
|---|---|
| `yes` | It explains each step first, and opens GitHub only when you press Enter. Then it waits up to 2 minutes for you to install the App. At the end, it writes the App and your login in `WORKFLOW.md`, with no token. |
| `no` | It writes the token. GitHub does not notify you of what Loop writes. |
| `existing` | It asks for the client ID of an App that you already have. Use this answer on a second machine, or when an owner of your organization made the App. |

- **The permissions.** You set none. Loop asks GitHub for the permissions that it needs, and shows them before the page opens.
- **The repository.** On the page that installs the App, choose **Only select repositories** and select your repository. If your account already has the App, for another repository, add the new repository and click **Save**.
- **Your login.** When the App belongs to your account, Loop notifies you. When it belongs to an organization, `loop init` asks for your GitHub login. The default is the login of `gh`.
- **The key of an existing App.** Loop first looks for the key on this machine. If it is not there, make a new private key on the page of the App, and give the path of the `.pem` file. One App can have several keys. Loop checks the key, the owner and the permissions with GitHub before it stores the key. Then delete the `.pem` file.
- **An App that you made before.** Loop notes each App in `~/.loop/github-apps/<name>.json`. The note says where the key is, and holds no secret. On yes, `loop init` offers an App of the same owner again.
- **A failure.** When the App is not made, `loop init` offers to try again, or to go on with your token. It keeps your other answers.
- **No question.** `loop init --yes`, and `loop init` with no terminal, do not ask. `--no-github-app` keeps the token. `--no-browser` prints the links.

`loop init --force` keeps the App of the file that it replaces, when the App is of the same owner on github.com. To go back to the token, answer no, or use `--no-github-app`. The App stays on GitHub. `loop init` never copies a key that is written in `WORKFLOW.md` itself.

On Linux, the last lines of `loop init` print one `export` line. Run it in the shell that starts `loop run`.

The `Notifications` line at the end of `loop doctor` and `loop init` says if GitHub notifies you.

## Make the App

In the folder of your project, where `WORKFLOW.md` is, run:

```sh
loop github-app create
```

Loop opens a page in your browser. Then:

1. Check the name GitHub shows, `loop-<owner>` by default, and click **Create GitHub App**.
2. GitHub then asks where to install it. Pick **Only select repositories**, choose your project's repository, and click **Install**.

That's all you do on GitHub. Loop keeps the App's private key for you:

- **On macOS** it goes in Loop's keychain file, as `github-app-<name>`.
- **On Linux** it goes in a file only you can read, `~/.loop/github-apps/<name>.pem`. Loop prints the line that gives it to Loop.

Loop also writes the note `~/.loop/github-apps/<name>.json`, so that `loop init` can offer the App again.

GitHub shows the key once, so before the browser opens Loop checks that it can write `~/.loop/github-apps`, on macOS too: a key the keychain file does not take goes there.

The App can only do what Loop needs on the repositories you install it on:

| Permission | Access | Why |
|---|---|---|
| Issues | read and write | Comments, labels, moves |
| Pull requests | read and write | Open, update and merge pull requests |
| Contents | read and write | Push branches, merge |
| Actions | read | Wait for CI |
| Metadata | read | GitHub requires it |

Useful options:

- `--name <name>`: another name for the App, at most 34 characters.
- `--org <org>`: the organization to make it in. You rarely need it: when the repository belongs to an organization, Loop sees it and makes the App there. Its owners must let you make Apps.
- `--no-browser`: print the link instead of opening the browser.
- `--port <port>`: the port of the page on your machine. Over SSH, Loop prints an `ssh -L` line that forwards it, so you can open the page on your own computer.

## Tell Loop to use it

`loop github-app create` ends by printing the lines to write. In `WORKFLOW.md`:

1. Under `tracker.provider`, replace `token` with the two lines it printed.
2. Under `channel`, list the GitHub logins whose comments count. Loop requires this once it posts as an App.
3. If `kinds.code.delivery.pull_request` has a `token`, remove it too, so pull requests also come from the App.

On macOS it looks like this:

```yaml
tracker:
  kind: github
  provider:
    repo: octocat/widgets
    app_client_id: Iv23liExample
    app_private_key: keychain:github-app-loop-octocat
channel:
  approvers: [octocat]
```

On Linux, `app_private_key: $LOOP_GITHUB_APP_KEY`, and set the variable before `loop run`, as Loop printed:

```sh
export LOOP_GITHUB_APP_KEY="$(cat "/home/me/.loop/github-apps/loop-octocat.pem")"
```

Then start `loop run` as usual. Once it runs, you can delete the old token on GitHub, unless something else uses it.

## What changes

- **Comments and pull requests** show the App, `loop-octocat[bot]`, not you.
- **Notifications.** When an issue needs you, Loop writes a comment on it that ends with `For the approvers: @octocat.` GitHub notifies everyone it mentions. You get this comment when:
  - the agent asks a question;
  - a verified result waits for your approval, also after a delivery or a merge that failed;
  - Loop parks the issue, with the reason and the command that resumes it;
  - the issue is not ready, because it has no acceptance criteria for example.
- **Reviews.** Each pull request Loop opens asks the approvers for a review, and so does each new commit Loop pushes to it, after a send back for example. A pull request that Loop goes on to merge by itself asks nobody.
- **Trust.** Loop trusts the issues, the comments and the pull request reviews of each login in `channel.approvers`, also when their membership in the organization is private. So list only people you trust: when your workflow has `acceptance_commands`, an issue they write can give shell commands that Loop runs on your machine.
- **Answers.** Loop never reads the App's own comments as an answer, so it can't answer itself. By default you answer on the machine where Loop runs, with `loop answer`, `loop approve` and the other commands. With `channel.comments: true`, your comments on the issue count too when your login is in `channel.approvers`. Loop posts a request in the middle of a run on the issue only with this setting.
- **Tokens.** Loop gets a new token from GitHub every hour by itself, valid for the workflow's repository only, even when the App is installed on others. You never handle one. When GitHub refuses a token, after a reinstall of the App for example, Loop gets a new one and tries once more, and `loop log` says so.

## When something goes wrong

- **The page timed out, or you closed it.** Run the command again. If GitHub made the App anyway, delete it first in your [App settings](https://github.com/settings/apps), or keep it and [add a key by hand](#make-the-app-by-hand).
- **`already names the GitHub App`.** Your workflow already has `app_client_id`. Pass `--force` to make another App.
- **`channel.approvers is required`.** Add your login under `channel.approvers`, as above.
- **A push refused for a workflow file.** The App can't change files under `.github/workflows` unless you allow it. Open the App's settings, then **Permissions and events**, set **Workflows** to read and write, and save. GitHub then asks you to accept the new permission on the installation. Loop's error message says the same.
- **GitHub Enterprise.** The command makes Apps on github.com only. On Enterprise, make the App by hand.
- **`loop run` dispatches nothing, and `loop log` shows `skipped, untrusted_author (CONTRIBUTOR)`.** Your repository belongs to an organization and your membership in it is private. With your own token GitHub reports your issues as `MEMBER`, but an App cannot see a private membership, so GitHub reports you as `CONTRIBUTOR`. Loop trusts `OWNER`, `MEMBER` and `COLLABORATOR` by default, so it skips your issues and leaves your comments out of what the agent reads. `loop doctor` warns about it on the tracker's line. Three fixes, pick one:
  - Add your login to `channel.approvers`. Loop trusts the approvers by login when it posts as an App. They can also approve results.
  - Make your membership public, on the organization's **People** page.
  - Or add `CONTRIBUTOR` to `trusted_associations` under `tracker.provider` in `WORKFLOW.md`. It trusts anyone who has committed to the repository before, and the tracker's issue text is then no longer trusted to give `acceptance_commands`, so prefer the first fix on a public repository or with `acceptance_commands`.

  Then restart `loop run`: a change under `tracker.provider` waits for a restart, and a live reload keeps the old value and says so in a warning. The same is true for the trust that `channel.approvers` gives to an author. The mentions and the approvals use the new list at once.

## Make the App by hand

If you'd rather not use the command:

1. Make a new App in your [App settings](https://github.com/settings/apps/new), with the permissions in the table above. Webhooks can stay off.
2. Install it on your repository.
3. On the App's page, generate a private key. GitHub downloads a `.pem` file.
4. On macOS, store it on one line, then delete the file:

   ```sh
   grep -v -- ----- ~/Downloads/<file>.pem | tr -d '\n' | loop keychain set github-app-<name>
   ```

5. Write `app_client_id`, the Client ID on the App's page, and `app_private_key: keychain:github-app-<name>` in `WORKFLOW.md`, as above.
