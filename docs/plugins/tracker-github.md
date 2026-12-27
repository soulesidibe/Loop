# `github` tracker adapter profile

The `github` tracker reads the issues of one GitHub repository through the GitHub REST API. This page is the adapter profile that section 11.2 of the spec asks every adapter to publish. The implementation is `GitHubTracker` in `plugins/tracker-github` (`loop.tracker.github`).

Written 2026-11-12 in issue m2-22, the read side, and wired into the host on 2026-11-13 in bl-23. The write side (moves as label changes, comments, label writes) came on 2026-11-13 in m2-23, pull request delivery in m2-25, and the base fetch and the merge in m2-26. Trusted authors came on 2026-11-20 in bl-157, blockers on 2026-11-21 in bl-158, and the rate limit hold shared with delivery on 2026-11-24 in m4-48. Terms follow [`CONTEXT.md`](../../CONTEXT.md); spec section numbers refer to [`symphony/SPEC.md`](../symphony/SPEC.md); Loop's readings of the spec are in [`spec-decisions.md`](../spec-decisions.md#github-tracker-read-side-extension-m2-22).

## Contents

1. [Configuration](#configuration)
2. [Profile](#profile)
3. [Scope](#scope)
4. [Pagination](#pagination)
5. [Rate limits](#rate-limits)
6. [Normalization](#normalization)
7. [Comments](#comments)
8. [Trusted authors](#trusted-authors)
9. [Acceptance commands](#acceptance-commands)
10. [Blockers](#blockers)
11. [States](#states)
12. [Writes](#writes)
13. [Pull request delivery](#pull-request-delivery)
14. [The token check](#the-token-check)
15. [Posting as a GitHub App](#posting-as-a-github-app)
16. [The ruleset line](#the-ruleset-line)
17. [Errors](#errors)
18. [Known gaps](#known-gaps)

## Configuration

| Key | Value | Default | Notes |
|---|---|---|---|
| `tracker.kind` | `github` | required | Selects the `github` tracker plugin, `GitHubTrackerProvider` (m3-05). `WORKFLOW.md` loading checks `tracker.provider` against its [profile](#profile), then hands it to `GitHubTrackerSettings.parse`, and `loop run` builds `GitHubTracker` from the result. |
| `tracker.provider.repo` | `owner/name` | required | Letters, digits, `-`, `_` and `.` on each side of one `/`, such as `acme/example-app`. |
| `tracker.provider.token` | a GitHub token, or `$NAME` | required, unless the App keys are set | The secret key. A whole value `$NAME` is read from the environment, see below. Refused beside `app_client_id`. |
| `tracker.provider.app_client_id` | the Client ID of a GitHub App | none | With `app_private_key`, Loop posts as that GitHub App instead of with a token (op-07), see [posting as a GitHub App](#posting-as-a-github-app). Letters and digits only. |
| `tracker.provider.app_private_key` | the App's private key, `$NAME` or `keychain:<service>` | none | Required beside `app_client_id`. A PEM, PKCS#1 or PKCS#8, or its base64 body on one line. A secret, like `token`. |
| `tracker.provider.api_url` | an `https` address | `https://api.github.com` | For GitHub Enterprise Server, `https://<host>/api/v3`. A trailing `/` is dropped; a query or fragment is refused. Plain `http` is refused unless the host is a loopback host (`localhost`, `127.0.0.0/8`, `::1`), the escape for a test's fake server (m2-25), since the token goes to this address. |
| `tracker.provider.labels` | list of labels | empty | Scope labels: only issues that carry every one are in scope, see [scope](#scope). |
| `tracker.provider.handoff_labels` | map of `review` and `needs_info` to a label | `review: needs-review`, `needs_info: needs-info` | The label a move to each handoff state adds, see [states](#states). A state left out keeps its default; any other key is refused. |
| `tracker.provider.allow_classic_token` | `true` or `false` | `false` | Lets the [token check](#the-token-check) of the preflight accept a token that is neither fine grained nor a GitHub App installation token (m5-14). |
| `tracker.provider.trusted_associations` | list of GitHub author associations | `OWNER`, `MEMBER`, `COLLABORATOR` | Whose issues are dispatched and whose comments reach the agent, see [trusted authors](#trusted-authors). Compared case insensitively. Each value is one of `OWNER`, `MEMBER`, `COLLABORATOR`, `CONTRIBUTOR`, `FIRST_TIME_CONTRIBUTOR`, `FIRST_TIMER`, `MANNEQUIN` and `NONE`; an empty list is refused. |
| `tracker.active_states` | list of states | `open` | Profile default, see [states](#states). Preflight refuses a handoff state here. |
| `tracker.terminal_states` | list of states | `closed` | Profile default, see [states](#states). Preflight refuses a handoff state here. |
| `tracker.required_labels` | list of labels | empty | Applied by the orchestrator after normalization, compared case insensitively. A move to a handoff state removes every one, so it must not be empty: preflight refuses an empty list (bl-46), see [states](#states). Loop never creates these labels: `loop doctor` asks for each one, `GET /repos/{owner}/{repo}/labels/{name}`, and warns for a label the repository does not have, naming the fix (Loop-518). |

Unknown `tracker.provider` keys are ignored, with a startup warning naming each (m3-05), see [profile](#profile).

**The token.** A fine grained personal access token with read and write access to the repository's issues ("Issues: Read and write"); read access alone is enough for a run that never writes, and every write then fails with a 403. Only `token` supports `$NAME`:

- The value must be exactly `$NAME` (a letter or `_`, then letters, digits or `_`), such as `token: $GITHUB_TOKEN`. A `$` inside a longer value is kept as written, and the value is then a literal token.
- An unset variable fails with `missing_tracker_secret` and the message `tracker.provider.token uses $GITHUB_TOKEN, which is not set`; an empty or blank one with `which is empty`. A missing or blank `token` key fails with `missing_tracker_secret` and `tracker.provider.token is required`. Messages name the key and the variable, never a value.
- A literal token in `WORKFLOW.md` works, but it is readable by any agent with access to the repository (spec 10.5), and it is copied into the tool config snapshot like any other literal value. Only a `$NAME` reference keeps the token out of the agent's reach; keeping a literal token away from the agent is out of scope. Use `$NAME`.
- A variable that holds whitespace or a control character inside, after trimming, fails with `invalid_tracker_config` and `tracker.provider.token uses $GITHUB_TOKEN, whose value holds whitespace or a control character`; a literal token like that with `tracker.provider.token must not hold whitespace or a control character`. No valid token holds one, and the message never quotes the value.
- Preflight reports these failures with their category as its code, such as `missing_tracker_secret`, on startup and on every tick, so `loop run` never starts with an unusable token.
- Since m5-14 the preflight of `loop run` also refuses a token that is neither fine grained (`github_pat_`) nor a GitHub App installation token (`ghs_`), unless `tracker.provider.allow_classic_token: true`, see [the token check](#the-token-check).
- Loop already treats every `$NAME` under `tracker.provider` as a [secret](../spec-decisions.md#secret-redaction-extension-of-153-and-131-m1-11): it is redacted before anything is written, removed from the agent environment and left out of the tool config snapshot. The settings never print the token either. The agent acts on GitHub only through `loop tool move` and `loop tool comment`, which queue a request that Loop applies host side with the token when the turn ends (m2-23).

**Validation errors.** The [profile](#profile) check runs first, then `GitHubTrackerSettings.parse` returns a `GitHubConfigError`, each with its spec 11.4 category:

| Category | When | Message |
|---|---|---|
| `invalid_tracker_config` | `repo` missing | `tracker.provider.repo is required` |
| `invalid_tracker_config` | `repo`, `api_url` not a string, `labels` or `trusted_associations` not a list, `handoff_labels` not a map (profile check, m3-05) | `tracker.provider.<key> must be a string`, `must be a list`, `must be a map` |
| `invalid_tracker_config` | `repo` not `owner/name` | `tracker.provider.repo must be owner/name, got "<value>"` |
| `invalid_tracker_config` | `api_url` not an http or https address | `tracker.provider.api_url must be an http or https address, got "<value>"` |
| `invalid_tracker_config` | `api_url` over `http` to a host that is not a loopback host (m2-25) | `tracker.provider.api_url must be an https address, http is allowed only for a loopback host, got "<value>"` |
| `invalid_tracker_config` | `labels` a list holding something other than a string | `tracker.provider.labels must be a list of labels` |
| `invalid_tracker_config` | `handoff_labels` with a key other than `review` and `needs_info` | `tracker.provider.handoff_labels has "<key>", only review and needs_info have a handoff label` |
| `invalid_tracker_config` | a `handoff_labels` value that is not a non blank string | `tracker.provider.handoff_labels.<state> must be a label` |
| `invalid_tracker_config` | `trusted_associations` not a list, or a list holding something other than a string (bl-157) | `tracker.provider.trusted_associations must be a list of author associations, got "<value>"` |
| `invalid_tracker_config` | `trusted_associations` an empty list | `tracker.provider.trusted_associations must not be empty, list the author associations to trust` |
| `invalid_tracker_config` | a `trusted_associations` value that is not one of the eight author associations | `tracker.provider.trusted_associations has "<value>", which is not a GitHub author association, use OWNER, MEMBER, COLLABORATOR, CONTRIBUTOR, FIRST_TIME_CONTRIBUTOR, FIRST_TIMER, MANNEQUIN or NONE` |
| `invalid_tracker_config` | `token`, or the value of its `$NAME`, holds whitespace or a control character | see above |
| `invalid_tracker_config` | `allow_classic_token` neither `true` nor `false` in any case, bare or quoted (m5-14, profile check) | `tracker.provider.allow_classic_token must be a boolean` |
| `missing_tracker_secret` | `token` missing or blank, or its `$NAME` unset or empty | see above; with no App keys either, `tracker.provider.token is required, or app_client_id and app_private_key to post as a GitHub App` |
| `invalid_tracker_config` | `token` and `app_client_id` both set (op-07) | `tracker.provider.token and tracker.provider.app_client_id are both set, keep the token to post with it or the App keys to post as a GitHub App` |
| `invalid_tracker_config` | `app_private_key` without `app_client_id`, or a client id that is not letters and digits (op-07) | `tracker.provider.app_client_id is required beside app_private_key, give the client id of the GitHub App`, `tracker.provider.app_client_id must hold only letters and digits, got "<value>"` |
| `missing_tracker_secret` | `app_client_id` without `app_private_key`, or its `$NAME` unset or empty (op-07) | `tracker.provider.app_private_key is required beside app_client_id, give the private key of the GitHub App`, `tracker.provider.app_private_key uses $NAME, which is not set` |
| `invalid_tracker_config` | an `app_private_key` that holds no RSA private key (op-07), checked only once Loop has read the key: `loop status`, `loop trace`, `loop operator mcp` and `loop doctor` load a `keychain:` key or one whose `$NAME` is unset without it (Loop-493) | `tracker.provider.app_private_key holds no RSA private key, give the key GitHub made for the App`, never quoting the value |
| `missing_tracker_secret` | `token` not a string (profile check, m3-05) | `tracker.provider.token must be a string` |

Preflight also fails with `invalid_config` when a move to a handoff state could never take an issue out of the active set. It runs at startup and on every tick, so a reload that would cause one of these is rejected like any invalid edit, and Loop keeps the last good workflow:

| Problem | Message |
|---|---|
| A handoff state, `review` or `needs_info`, in `tracker.active_states` or `tracker.terminal_states` (bl-46) | `tracker.active_states has "review", a handoff state of the github tracker. A handoff state matches no issue, and a move to it would not stop the worker, so list only open and closed there` |
| `tracker.required_labels` empty, or only blank labels (bl-46) | `tracker.required_labels is empty, so every move to review or needs_info would be refused: the move removes the required labels to take the issue out of the active set. Add the label that routes an issue to Loop, for example ready-for-agent` |
| A handoff label that is one of `tracker.required_labels`, compared case insensitively (m2-23) | `tracker.provider.handoff_labels.<state> is "<label>", which is also in tracker.required_labels, so a move to <state> would remove it` |
| A token that is neither fine grained nor an installation token, without `allow_classic_token: true` (m5-14) | `tracker.provider.token is a token with the prefix ghp_, which is neither fine grained (github_pat_) nor a GitHub App installation token (ghs_), so a leaked copy could reach every repository of its owner. Give a fine grained token, or set tracker.provider.allow_classic_token: true`, see [the token check](#the-token-check) |

Minimal example:

```yaml
tracker:
  kind: github
  provider:
    repo: acme/example-app
    token: $GITHUB_TOKEN
    handoff_labels:        # optional, these are the defaults
      review: needs-review
      needs_info: needs-info
    trusted_associations: [OWNER, MEMBER, COLLABORATOR]   # optional, the default
  active_states: [open]
  terminal_states: [closed]
  required_labels: [ready-for-agent]
```

## Profile

Since m3-05 the tracker is a plugin, `GitHubTrackerProvider`, registered in `META-INF/services/loop.api.TrackerProvider` and selected by `tracker.kind: github` (see [plugin profiles](../spec-decisions.md#plugin-profiles-extension-m3-05)). Its profile declares the keys of `tracker.provider`:

| Key | Type | Required or default | Secret | Limits |
|---|---|---|---|---|
| `tracker.provider.repo` | string | required | no | none |
| `tracker.provider.token` | string | none | yes | none |
| `tracker.provider.app_client_id` | string | none | no | none |
| `tracker.provider.app_private_key` | string | none | yes | none |
| `tracker.provider.api_url` | string | `https://api.github.com` | no | none |
| `tracker.provider.labels` | list | empty | no | none |
| `tracker.provider.handoff_labels` | map | `review: needs-review`, `needs_info: needs-info` | no | none |
| `tracker.provider.trusted_associations` | list | `OWNER`, `MEMBER`, `COLLABORATOR` | no | none |
| `tracker.provider.allow_classic_token` | boolean | `false` | no | none |

Loop checks `tracker.provider` against it on every load of `WORKFLOW.md`, at startup, in the preflight of every tick and on every reload, before `GitHubTrackerSettings.parse` reads it. A failure keeps the spec 11.4 categories of the [validation errors](#configuration): a missing or wrongly typed key fails with `invalid_tracker_config` naming it, the secret `token` missing or written `$NAME` with the variable unset or blank fails with `missing_tracker_secret` naming the variable, never a value. A literal token is left to the settings reader. A key the profile does not list is a startup warning, `tracker.provider.<key> is not a key of the github tracker, Loop ignores it`, never a failure, for forward compatibility. Its profile defaults for the states are `open` and `closed`.

Since m5-13 `token` may also be `keychain:<service>`: Loop reads the item from the Keychain host side and gives the tracker the value in its place, see [a token in the Keychain](../self-hosting.md#a-token-in-the-keychain). Loop reads a reference only under a key the profile lists as a secret, `token` here, so a `keychain:` value under any other key, such as `repo` or `api_url`, reaches the tracker as written. A plugin author lists in the profile's `secrets` every key that may hold a token, see [plugin profiles](../spec-decisions.md#plugin-profiles-extension-m3-05).

## Scope

- The scope is the issues of `tracker.provider.repo` that carry every label of `tracker.provider.labels`. With no scope label, it is every issue of the repository.
- A scope label should stay on an issue for its whole life, such as `loop`. Do not use the routing label `ready-for-agent` as a scope label: the write side removes it on a move, and the issue would leave the scope, so it would never be cleaned up when it closes.
- Pull requests are never issues. The issues API returns them too; the adapter drops every item with a `pull_request` key, in lists and by id.
- **Fetch by states** asks `GET /repos/{owner}/{repo}/issues?state=<state>[&labels=<scope labels>]&sort=created&direction=asc&per_page=100`. GitHub filters by state and labels. The state is `open` or `closed`, or `all` when both are requested. Requested states are compared case insensitively; a list with neither `open` nor `closed`, the empty list included, returns no issue without a request (17.3).
- **Fetch by ids** asks `GET /repos/{owner}/{repo}/issues/{number}` once per distinct id, one after the other. An id that is not an issue number (digits, not starting with `0`) is omitted without a request, so an arbitrary text never reaches a request path. A 404 or 410 answer (not found or hidden, deleted) omits the issue only when the repository itself answers: the adapter then asks `GET /repos/{owner}/{repo}` once per call, and any failure of that request fails the call with its own error. So a token that lost access, or a repository that is gone, never reads as every running issue gone, which would cancel their Attempts. A 301 (a renamed repository, an issue transferred to another one) fails the call with `Status`, for the same reason. A pull request and an issue without every scope label: each is no longer visible in the scope (11.1). An empty list returns no issue without a request.
- Requests carry `Authorization: Bearer <token>`, `Accept: application/vnd.github+json`, `X-GitHub-Api-Version: 2022-11-28` and `User-Agent: loop`. Redirects are never followed, and each request times out after 30 seconds.

## Pagination

- A list follows the `rel="next"` URL of each answer's `Link` header, as given: GitHub pages issues with a cursor (`after=`), not only with `page=`. Issues are returned in GitHub's order, oldest first, page after page (17.3 item 4).
- The call is atomic: any failure on any page fails the whole call, and no partial list is returned (11.1).
- Integrity checks, each a `Pagination` error (`tracker_pagination`):
  - a next page URL on another origin (scheme, host or port) than `api_url`, so the token is never sent anywhere else;
  - a next page URL already read in this call;
  - more than 100 pages (10,000 issues at 100 a page), the request limit of one call;
  - an issue number on two pages, which means the list changed while it was read and may have skipped an issue. The next poll reads it again.

## Rate limits

GitHub's REST limit is 5,000 requests an hour for a token. A poll costs one request per page of the list, plus one per candidate that has a blocker (see [blockers](#blockers)), a refresh one request per running issue, plus one when it has a blocker, a dispatch one request when the issue has comments (see [comments](#comments)), and a write one request per call it makes (see [writes](#writes)).

- A rate limit answer is a 429, or a 403 with `x-ratelimit-remaining: 0` or a `retry-after` header. The call fails with `RateLimited`, whose `retryAt` is, in this order: now plus `retry-after` seconds, the `x-ratelimit-reset` time when the remaining count is 0, or now plus one minute, as GitHub asks for a secondary limit that names no time.
- Until `retryAt`, the adapter sends no request: every call fails at once with the same `RateLimited`, writes included. GitHub may block an integration that keeps sending requests while limited. A write answered with a rate limit holds the reads the same way.
- A successful answer with `x-ratelimit-remaining: 0` also holds every request until its `x-ratelimit-reset` time. That call still succeeds.
- **One hold per API origin and token** (m4-48, bl-50). GitHub counts the limit per token, so `loop run` keeps one hold for each API origin (scheme, host and port, the default port filled in, so `https://api.github.com` and `https://api.github.com:443` are one origin) and token, for the life of the process. Every GitHub tracker of that origin and token and the [pull request delivery](#pull-request-delivery) share it, the CI wait's polls of the Actions runs and jobs included. A request any of them spends holds the others: a tracker read answered with `x-ratelimit-remaining: 0` makes the next pull request step fail as `DeliveryError.Unavailable` with nothing sent, a step or a CI poll that spends the last request makes the next tracker read fail with `RateLimited`, writes included, and all of them send again at the reset time. Two tokens, or two origins, never hold each other. The hold lives in memory only: a restart starts with none, and the first answer sets it again.
- **A clear never ends a newer hold** (bl-22). An answer with requests to spare ends the hold, but only when no hold was set after its request was sent: a slow answer to a request sent before a rate limit answer never lifts that limit. Of two holds, the later end time is kept.
- The adapter never sleeps inside a call, and never retries a request inside a call, a write least of all. The orchestrator's handling of a failed call (11.4) is the retry: a failed candidate fetch skips dispatch for that tick, a failed refresh keeps running workers running, a failed write is a `tool_request_failed` the next turn's guidance names.
- A 403 without these headers is a permission error, `Status`.

## Normalization

| Field | Source | Rule |
|---|---|---|
| `id` | `number` | The issue number as text, such as `454`. Required: a positive integer. |
| `identifier` | `tracker.provider.repo` and `number` | `<repo name>-<number>`, such as `example-app-454`, in the spelling of the configured repo name. Unique in the scope, and safe in shell commands, branch names and workspace keys. |
| `native_ref` | the issue | Non secret GitHub ids for provider native tools: `repo` (`owner/name`), `number`, `node_id` (the GraphQL id), `database_id` (the REST `id`) and `url` (`html_url`). A field GitHub does not give in the expected type is left out. |
| `title` | `title` | Trimmed, required, non empty. |
| `state` | `state` | Trimmed, required, non empty, as GitHub spells it (`open`, `closed`). |
| `priority` | labels | GitHub has no priority. A label `priority:<n>` (any case, spaces allowed after the colon, `n` digits) gives the priority; with several, the lowest `n` wins. Null when there is none. |
| `labels` | `labels` | Label names, trimmed, lowercased, blanks dropped, duplicates removed. A `priority:<n>` label is read into `priority` and not repeated here, so it cannot be a required label. A value that is not a list gives an empty list. |
| `blocked_by` | `issue_dependencies_summary` and the blocked_by list | The blockers of a candidate as GitHub lists them: `12` for an issue of the same repository, `owner/repo#12` for one in another. Empty when it has none, and for an issue that is not a candidate, see [blockers](#blockers). |
| `blocked_reason` | `author_association`, then the blockers | `untrusted_author (<ASSOCIATION>)`, or `untrusted_author (missing)` when GitHub gives none, when the issue's author is outside `tracker.provider.trusted_associations`, see [trusted authors](#trusted-authors). Otherwise the first blocker that holds it, such as `blocked_by #12 (open)`, or why its blockers cannot be read, see [blockers](#blockers). Null when nothing blocks it. |
| `dispatchable` | `blocked_reason` | True when `blocked_reason` is null. |
| `description` | `body` | Trimmed; empty or null is null. Comments are added at dispatch only, see [comments](#comments). |
| `area` | `body` | The comma separated paths of the column 0 `Area:` lines of the body, outside fenced code blocks and HTML comments, normalized like the `files` tracker's `area` (m4-17, see [area lock](../spec-decisions.md#minimal-area-lock-extension-m4-17)). Empty when there is none. A malformed line, a prose one included, drops every `Area:` line of the body: the issue has no area and gets one warning, naming the line number and quoting none of the body, again after an edit to the line; it is never a malformed record. Issue comments never carry it. |
| `milestone` | `milestone.title` | Since Loop-221: the title of the issue's native milestone, trimmed. Null when the issue is in no milestone, or the title is blank or not text. A title `delivery.pull_request.milestone_bases` maps gives the issue its base branch ([the per issue base branch](../spec-decisions.md#the-per-issue-base-branch-extension-loop-221)). |
| `created_at` | `created_at` | Parsed as an RFC 3339 instant; an unusable value is null. |
| `updated_at` | none | Not provided. |

A record is malformed when it has no positive integer `number`, or no non empty `title` or `state`, or is not a JSON object. **Fetch by states** skips it and reports it to the `onMalformed` callback, so Loop logs the omission and dispatches the others. **Fetch by ids** fails the whole call on a requested issue that is malformed, because an omission would read as "no longer visible" (11.1).

## Comments

Written in bl-06. Loop puts nothing in the prompt on its own: the prompt template renders `issue.description`, and a human's answer to an agent's question is a comment. So, once per dispatch, just before the prompt is rendered, the orchestrator calls `completeIssue`, and the adapter appends the issue's comments to its description, in the shape of a `files` tracker issue:

```
<body>

## Comments

2026-11-08 16:00Z soule: Yes, include the archived items.
  A second line of the same comment.
```

- **One request, never on a poll.** `GET /repos/{owner}/{repo}/issues/{number}/comments?per_page=100`. A list or a by id read records GitHub's `comments` count of each issue; when the latest read counted none, no request is sent and the issue is returned as is. An issue the adapter never read is asked for anyway, so no answer is missed. A comment Loop writes adds one to the count it holds (m2-23), so the next dispatch asks for the comments, on the last page past 100, even before a read counts the new one.
- **Newest last, newest kept.** Comments are sorted by `created_at`, oldest first. Past 100 comments the request asks for the last page (`&page=<n>`), and the section opens with `<k> older comments are not shown.`, so the newest answers always survive.
- **Trusted authors only.** A comment whose `author_association` is missing or outside `tracker.provider.trusted_associations` is left out, see [trusted authors](#trusted-authors). When any was left out, the section opens with one line that counts them, `3 comments from outside tracker.provider.trusted_associations are not shown.` (`1 comment ... is not shown.` for one), before the `older comments` line when both appear. Nothing of their text or author is shown. An issue whose comments are all left out gets the heading and that line only.
- **Each comment** is one block: `YYYY-MM-DD HH:MMZ <login>: <first line>` in UTC, then its other lines indented two spaces, so a heading inside a comment never opens a section. Line ends are normalized and blank lines dropped, like a `files` tracker comment. A deleted account is `ghost`. Blank comments are left out; with no other comment the issue is returned as is.
- **Failures.** Any error of the request is the call's error, with the categories of [errors](#errors); a body that is not a list, or a comment that is not an object or has no usable `created_at`, is `Malformed`. A rate limit holds this request like any other. The orchestrator then starts no agent: the attempt fails with `tracker error: <message>` and is retried with the normal backoff, so a prompt is never rendered without the answers.

## Trusted authors

Written in bl-157. On a public repository anyone with a GitHub account can open an issue and comment on any issue, and the author of an issue can edit its title and body at any time. Loop puts the issue text and its comments in the prompt of an agent that runs commands and pushes branches, so outside text there is a prompt injection: a stranger could ask the agent to leak what it can read or push something it should not. `tracker.required_labels` stops a stranger from starting an attempt, since only people with triage access can label, but not from adding text to an attempt a maintainer started.

GitHub gives each issue and each comment an `author_association`, the relation of its author to the repository: `OWNER`, `MEMBER` (of the owning organization), `COLLABORATOR`, `CONTRIBUTOR` (has a merged commit), `FIRST_TIME_CONTRIBUTOR`, `FIRST_TIMER`, `MANNEQUIN` or `NONE`. `tracker.provider.trusted_associations` lists the ones Loop trusts, by default `OWNER`, `MEMBER` and `COLLABORATOR`: the repository's owner, the members of its organization and its collaborators.

- **Issues.** An issue whose author is outside the list, or that has no `author_association`, keeps its labels and state but gets `blocked_reason` `untrusted_author (<ASSOCIATION>)`, such as `untrusted_author (NONE)`, or `untrusted_author (missing)`. It is never dispatched: the orchestrator records `candidate_skipped` with that reason, so `loop trace <number>` shows why it waits, and a running attempt of such an issue ends at its next turn boundary, like that of any blocked issue.
- **Why the author check covers body edits.** Only the author of an issue and people with triage access to the repository can edit its title and body. A trusted author means every possible editor is trusted too, so a maintainer who labels an outside issue `ready-for-agent` after reading it cannot have the body rewritten under them: that issue is blocked whatever its labels. Loop does not read the edit history. To work on an outside report, a maintainer opens a new issue in their own words.
- **Comments.** Only the comments of trusted authors reach the agent; the others are counted in one line, see [comments](#comments). Loop's own comments are written with the configured token, whose owner is the repository owner or a collaborator, so they stay in. A GitHub App's bot has no such association, so since op-07 the issues and comments of Loop's own App, by its login `<slug>[bot]`, are trusted too.
- **Approvers, when Loop posts as a GitHub App.** Since Loop-640, the issues and comments of each login in `channel.approvers` are trusted whatever their association. GitHub does not show a private organization membership to an App, so it reports such a member as `CONTRIBUTOR` or `NONE`. The reviews of these logins on a pull request count too, for the reactions and for the auto merge condition `no_change_request`. With a token, only the association counts. The adapter keeps the approvers `loop run` started with, so a reload that changes them warns that this trust waits for a restart.
- **Widening and narrowing.** A private repository whose contributors are all trusted can add `CONTRIBUTOR`; a solo project can keep only `OWNER`. Adding `NONE` trusts every GitHub account and brings the risk back.

The tracker reads no pull request comments, so no check applies to them.

## Acceptance commands

Written in m5-00. A kind that declares `{ type: acceptance_commands }` runs the commands of an issue's [runnable criteria](../agents/issue-tracker.md#runnable-criteria) as checks, on the host, with `sh -lc`. So only issue text Loop trusts may give them: whoever can edit an issue body that Loop runs commands from can run a command on the operator's machine. Each tracker plugin declares whether the issue text it hands over is trusted (`TrackerProvider.issueTextTrust`), and the core reads that declaration, never the tracker's kind name.

**The rule.** The `github` tracker declares its issue text trusted only when `tracker.provider.trusted_associations` holds nothing broader than `OWNER`, `MEMBER` and `COLLABORATOR`. The default list does, and so does `[OWNER]`. Adding `CONTRIBUTOR`, `NONE` or any other association makes it untrusted, and preflight then refuses every kind with `acceptance_commands` that can take this tracker's issues, with `invalid_config`: `kinds.code.verify.checks[2] acceptance_commands needs a tracker whose issue text is trusted, and tracker "gh" trusts CONTRIBUTOR`. A kind whose `match` names a trusted tracker alone passes beside it.

**The reason.** An issue whose author is outside `trusted_associations` is never dispatched, see [trusted authors](#trusted-authors). Only the author of an issue, or someone with triage access or more, can edit its title and body. So with no association broader than `OWNER`, `MEMBER` and `COLLABORATOR` in the list, a dispatched issue was written by a trusted author, and every human who can edit it holds triage access or more on the repository.

**Approvers can give commands.** When Loop posts as a GitHub App, it also dispatches the issues of each login in `channel.approvers`, see [trusted authors](#trusted-authors). The tracker stays trusted, because you name these people one by one. So each login in `channel.approvers` can give shell commands that Loop runs on your machine, also a person with no write access to the repository. List only people you trust with that.

**What Loop does with it.**

- **Frozen at the first dispatch.** The command list of a GitHub issue is frozen at its first dispatch, as a `files` issue's is. When the body later holds other commands, the next verification runs none of them and parks the issue `unverified` with `acceptance commands changed`, and `loop resume <number>` prints the list the issue parked on with its digest, such as `sha256:3f2a...`, and changes nothing. `loop resume <number> --accept-commands <digest>` accepts that list and resumes the issue, only while the body still holds it. When the body no longer holds the list it parked on, `loop resume <number>` says so and resumes the issue with nothing accepted, so its next verification compares the body with the frozen list again. `loop resume` on an issue of an extra tracker comes with bl-273.
- **Keyed by the namespaced id.** The frozen list belongs to the namespaced issue id (m4-12), such as `gh:26`, so a GitHub issue and a `files` issue with the same number never share a list. A row a Loop before m4-12 wrote under a bare id is renamed to the namespaced id of the primary tracker's issue when `loop run`, or any other command that writes the store, opens the project, so an edit made since that dispatch still parks the issue. A bare row whose namespaced id already has a list keeps its bare id and is never read.
- **The body only.** The criteria are read from the issue body like those of a `files` issue. The `## Comments` section the tracker appends never adds a criterion: only the first section whose heading opens with `Acceptance criteria` counts, and a comment's first line is prefixed by its date and login and its other lines are indented, so a heading in a comment opens no section.
- **The issue's own tracker.** The freeze and the verification read the declaration of the tracker the issue's id names. An issue id that names a tracker the workflow no longer has is refused, never read as the primary tracker's, even when no extra tracker is left.
- **Bound by the tracker `loop run` started with.** The adapter is built once per run and keeps the `trusted_associations` it started with, so a reload of `WORKFLOW.md` never makes a tracker trusted: it is trusted only when the file `loop run` started with and the reloaded one both declare it, and a tracker id added by a reload is untrusted until a restart. The commands of an issue also run only when the adapter that read it, the one `loop run` routes its id to, is the adapter of the issue's own tracker and was built from a trusted entry.
- **Outside an attempt.** A restored verify wait, the merge check and `loop replay --verify` read the frozen list and never freeze one: an issue with no frozen list runs none of its commands there. They also refuse the commands of an issue the tracker now blocks as `untrusted_author`, whatever the tracker declares.

**The limits.** An association is not a permission, and Loop does not read the edit history, so the rule leaves these open:

- **A read only collaborator counts as `COLLABORATOR`.** Their issue is dispatched under the default list. With `[OWNER]` alone, a collaborator with triage access can still edit an owner's issue.
- **An organization member counts as `MEMBER`.** A member of the organization that owns the repository has the association `MEMBER` whatever their access to the repository, read only or none on a public repository. Their issue is dispatched under the default list.
- **A narrowed list waits for a restart.** A reload that removes an association from a trusted list keeps the tracker trusted, but the running adapter still dispatches the issues of the removed association until `loop run` restarts.
- **The author can edit between labeling and the first dispatch.** The frozen list starts at the first dispatch, so an edit made after a maintainer reads and labels the issue, and before Loop takes it, runs.
- **Apps and Actions with issues write can edit.** A GitHub App or a workflow token with `issues: write` on the repository can rewrite a body, whoever wrote it.
- **The tracker token can edit.** An agent can still reach the token until the M5 sandbox, so it can rewrite the body of an issue not yet dispatched. This is the same hole the `files` tracker has, where an agent can edit `.loop/issues/` through the main checkout, see [Trust](../spec-decisions.md#acceptance-commands-extension-m2-09) in the spec decisions (m2-09).
- **A transferred issue** keeps its author and association but may carry edits made in another repository, by people with no access to this one.

After the first dispatch, the frozen list makes any of these edits park the issue instead of running.

## Blockers

Written in bl-158. GitHub has native issue dependencies: an issue can be marked "blocked by" other issues, of the same repository or of another. The adapter reads them, so an issue waits for its blockers like a `files` tracker issue waits for its `blocked_by`. It reads nothing else: a `Blocked by: #12` line in the body is plain text, since the body is text people edit, and one source of truth is enough. Writing dependencies and the `blocking` direction are out of scope.

- **Which issues.** Blockers are read for a candidate only: an `open` issue, in scope, by a [trusted author](#trusted-authors), carrying every label of `tracker.required_labels`. Any other issue is never dispatched, so it costs no request and keeps an empty `blocked_by`. An untrusted issue keeps its `untrusted_author` reason and its blockers are not asked for.
- **No blocker, no request.** Every issue object carries `issue_dependencies_summary`. When its `total_blocked_by` is 0 the issue has no blocker and nothing more is sent.
- **One request otherwise.** `GET /repos/{owner}/{repo}/issues/{number}/dependencies/blocked_by?per_page=100` lists the blockers as issue objects. A list reads them once every page of the list is read, so a list that fails on a page sends none. `blocked_by` gets their references in GitHub's order: `12` for an issue of the same repository, compared case insensitively, `owner/repo#12` for one in another, taken from the blocker's `repository_url`.
- **What resolves a blocker.** Only `state: closed` with `state_reason: completed`, compared case insensitively. An open blocker, one closed as `not_planned` or `duplicate`, and one closed with a missing or unknown `state_reason` keep the issue blocked. The first blocker that holds it, in GitHub's order, gives `blocked_reason`: `blocked_by #12 (open)`, `blocked_by #12 (closed, not_planned)`, `blocked_by #12 (closed)` for a closed blocker with no reason, or `blocked_by owner/repo#3 (open)`.
- **Fail closed.** Each case blocks that issue only, never the whole call, so one bad issue does not stop the poll:
  - the list holds fewer blockers than `total_blocked_by`, such as a blocker in a private repository the token cannot see, or more than 100 blockers: `blocked_by <n> unreadable`, even when every listed blocker resolved. A listed blocker that holds the issue names it first;
  - a summary that is present but not an object with a non negative integer `total_blocked_by`, `null` included: `blocked_by unreadable summary`, with no request;
  - an error answer to the blocker request, such as a 404 or a 500: `blocked_by unreadable (<status>)`;
  - a body that is not a list of issues, or a blocker with no positive `number`, no `state` or no `repository_url` ending in `/repos/<owner>/<repo>`: `blocked_by unreadable (malformed)`.
- **What does not block.** An issue with no `issue_dependencies_summary` field counts as having no blocker, since older GitHub Enterprise servers do not send it. A rate limit answer to the blocker request fails the call and holds requests like any other, see [rate limits](#rate-limits), and an unreachable GitHub fails the call with `Unavailable`. A failed call keeps running workers running, where a blocked running issue would be stopped.
- **A running issue.** A refresh reads the blockers of a running candidate the same way. When one appears or reopens, the attempt ends at its next turn boundary, like that of any blocked issue.
- **What the REST docs say about the two counts.** Read on 2026-11-21: "REST API endpoints for issues" gives `issue_dependencies_summary` four required integers, `blocked_by`, `blocking`, `total_blocked_by` and `total_blocking`, with no description, so the docs do not say which count is open only. "REST API endpoints for issue dependencies" documents the blocked_by list with `per_page` (default 30, max 100) and `page`, an array of issues as the answer, the statuses 200, 301, 404 and 410, and no state filter. Those pages are written for API version 2026-03-10; Loop sends 2022-11-28, which carries the same field. Checked against the live API the same day on three public issues: `total_blocked_by` counts every blocker, `blocked_by` only the open ones, and the list shows the closed blockers too, with their `state_reason`. The adapter relies only on `total_blocked_by` and the list, so it fails closed if GitHub ever lists only open blockers.

## States

| State | Role | Effect |
|---|---|---|
| `open` | active | Eligible for dispatch when the other rules pass. A move to `open` patches the issue state. |
| `closed` | terminal | Never dispatched; the workspace is cleaned up. A move to `closed` patches the issue state. |
| `review` | handoff | Made of labels on an `open` issue: a move adds `handoff_labels.review` (default `needs-review`) and removes every required label. |
| `needs_info` | handoff | The same with `handoff_labels.needs_info` (default `needs-info`). |

These four are the tracker's `definedStates`, so `loop tool move review` and `loop tool move needs_info` are accepted. GitHub itself has only `open` and `closed`: default `active_states` are `open`, default `terminal_states` are `closed`, the defaults 5.3.1 lets a profile document. An issue keeps GitHub's state when it is read, so an issue handed off is still `open`; a list reads issues by GitHub's state only, so a handoff state in `active_states` or `terminal_states` would match no issue, and the orchestrator would not count a move to it as a handoff. Preflight refuses one there, at startup and on reload (bl-46).

**A move to a handoff state** is a label change (plan 6.6, story 80):

1. The handoff label is added first, `POST /repos/{owner}/{repo}/issues/{number}/labels` with `{"labels":["needs-review"]}`. A label already there stays once.
2. Then every `tracker.required_labels` label is removed, one `DELETE /repos/{owner}/{repo}/issues/{number}/labels/{name}` each, the name escaped as a path segment. A 404 means the issue does not carry the label, and counts as success.
3. The issue leaves the required labels, so it leaves the active set and is no longer dispatched. The orchestrator sees its own move as a handoff although the issue is still `open`: the worker stops, the workspace is kept, the counters reset and no continuation turn runs, as with the `files` tracker ([spec decisions](../spec-decisions.md#github-tracker-write-side-extension-m2-23)).

The required labels are those of the effective workflow, read at each move, so a reload of `tracker.required_labels` reaches the next move. A move is refused, with nothing sent, when `tracker.required_labels` is empty, which preflight already refuses at startup and on reload (bl-46), (`Cannot move to review: tracker.required_labels is empty, so the issue would never leave the active states. Nothing was moved`) or holds the handoff label (`Cannot move to review: its label needs-review is also in tracker.required_labels, so the move would remove it. Nothing was moved`).

**Partial failure.** Both calls are idempotent. A failure after the add leaves the issue with the handoff label and a required label still on: the move fails, the issue is still eligible, and the next move attempt repeats both calls.

**Return path.** A human sends an issue back to Loop by restoring `ready-for-agent` (the required labels). Removing `needs-review` or `needs-info` is the human's job too: Loop never removes a handoff label, so an issue sent back with it still on is eligible again and keeps the label until a human removes it.

Agents never move to `open` or `closed` (Loop's prompt forbids it), but the tracker supports both: `PATCH /repos/{owner}/{repo}/issues/{number}` with `{"state":"closed"}` or `{"state":"open"}`. GitHub answers 422 `This issue was closed by another request. Reload it and try again.` to a PATCH that lands while it closes the issue itself, as `Closes #n` does about a second after a merge, reproduced on the playground in bl-68. So a 422 to the PATCH reads the issue once, `GET .../issues/{number}`: shown in the target state, the move succeeds; in another state, or when the read fails, the move fails with the 422.

## Writes

Every write sends the read headers plus `Content-Type: application/json`, once: a write is never retried inside a call, and a write respects the [rate limit](#rate-limits) hold of the read side. An id that is not an issue number fails with `NotFound` without a request.

| Write | Request | Notes |
|---|---|---|
| `moveIssue` to `open` or `closed` | `PATCH .../issues/{number}` with `{"state":...}` | See [states](#states). A 422 reads the issue once and succeeds when it shows the target state (bl-68). |
| `moveIssue` to `review` or `needs_info` | `POST .../issues/{number}/labels`, then one `DELETE .../issues/{number}/labels/{name}` per required label | See [states](#states). A state outside the four fails with `UndefinedState` without a request. |
| `addComment` | `POST .../issues/{number}/comments` with `{"body":...}` | The text as given, already redacted by the orchestrator, then Loop's marker `<!-- loop:posted -->` after a blank line (op-01), so every comment Loop posts carries it. A blank text fails with `BlankComment`; a marked text over GitHub's limit of 65,536 characters, counted as code points like GitHub, fails with `Rejected` and is never cut: `The comment has <n> characters with Loop's marker, over GitHub's limit of 65536. Nothing was posted, shorten it and comment again`. Returns the comment's `id` and GitHub's `created_at`, and keeps the id so the comment channel never reads it. |
| `updateLabels` | one `POST .../labels` for the labels to add, then one `DELETE` per label to remove | Labels are trimmed, blanks ignored; a label given twice, or both added and removed, compared case insensitively, is added once and not removed. A removal 404 is success. |
| `commentThread` | `GET .../issues/{number}/comments?per_page=100`, every page, and `GET /user` once for the token's owner | op-01, read by the comment channel only: every comment with its `id`, author, `created_at` and `updated_at`, and whether Loop posted it (an id it posted, or the marker). A comment with no id or no readable `created_at` fails the read. Not a write. |
| `createIssue` | `POST .../issues` with `{"title":...,"body":...,"labels":[...]}` | m4-33, for `file_followup`. The labels given plus the `scope_labels`, so the tracker reads the issue back, trimmed and kept once compared case insensitively. The issue is read from GitHub's answer. A blank title, and a body over GitHub's limit of 65,536 characters, fail with `Rejected` without a request. |

`loop tool move` and `loop tool comment` queue their request in the attempt directory; Loop applies it host side through this tracker when the turn ends. A write that fails is recorded as `tool_request_failed` with the error message as its `reason`, and the next turn's guidance names it (m2-07).

## Pull request delivery

Written 2026-11-13 in m2-25, extended 2026-11-14 in m2-26. `GitHubDelivery` is the `DeliveryExecutor` of a GitHub repository: the orchestrator calls its `findPullRequest`, then its `push`, then its `openPullRequest` or `updatePullRequest`, then comments and moves the issue through the tracker. For the merge check of m2-26 it also calls `fetchBase`, `baseTip` and `mergePullRequest`; `fetchBase` also runs before the `diff_policy` checks of a verification (bl-32) and before the hooks of every attempt (bl-59). This section is the module's side; the delivery flow itself belongs to the host.

**The shared client.** `GitHubClient` holds what the tracker and delivery share: the read and write headers, the single send that is never retried, the [rate limit](#rate-limits) hold and the mapping of answers to `TrackerError`. Since m4-48 (bl-50), `loop run` builds one `GitHubClients` for the run: one client per API URL and token, and one `RateLimitHold` per API origin and token, which every client of that origin and token sends through. The host hands it to every GitHub tracker it builds (`trackerRegistryFor`, through `GitHubTrackerProvider.create` with the clients) and to the delivery executors it keeps per settings (`DeliveryExecutors`, m3-15), so the tracker, the pull request steps, the merge and the CI wait's polls share one hold. The registry keys its clients and holds by a SHA-256 of the token, and no `toString` of it, of a client or of a hold shows the token. A tracker built outside `loop run`, such as by `loop approve`, gets its own clients.

**The pull request.** `GitHubPullRequests` looks up, creates and updates, so a delivery replayed after a crash opens no second pull request:

1. `GET /repos/{owner}/{repo}/pulls?head={owner}:{branch}&base={base}&state=all&per_page=100`, the head and base encoded. The answer is filtered again by `head.ref` and `base.ref`. The open one wins, else the merged one (`merged_at` set) with the highest number, else the closed one with the highest number; the result carries its state and `head.sha`. The delivery patches an open one, counts one merged at the verified commit as delivered, and opens a new one otherwise.
2. `PATCH /repos/{owner}/{repo}/pulls/{number}` with `{"title":...,"body":...}`, and the result says it was updated (`created` false).
3. `POST /repos/{owner}/{repo}/pulls` with `{"title":...,"head":"<branch>","base":"<base>","body":...}`, `created` true. The base defaults to `main`.
4. A 422 to the create whose `message` or an `errors[].message` says `A pull request already exists for ...` (another delivery won the race) looks up exactly once more: an open one found is patched; none, the delivery fails for good. Any other 422, such as `No commits between main and <branch>`, fails for good with GitHub's messages joined.

A body over 65,536 characters, counted as code points like a comment, fails before any request. The result's number is `number` and its url `html_url`; a success without them, or that is not JSON, fails for good.

**The push.** `GitPush` pushes a commit of the project repository, the folder of `WORKFLOW.md`, to an explicit URL, `https://<host>/<owner>/<repo>.git`: the host comes from the API URL (below), the owner and name from `repo`. No remote name is read; the `remote` key of `delivery.pull_request` is only checked by the preflight. The project's `.git/config` is shared with every worktree and an agent can write it (`remote.origin.receivepack`, `pushurl`, `url.*.insteadOf`, `core.sshCommand`, `core.askPass`, `http.proxy`, `http.<url>.sslVerify` and the like), so the push never reads it:

1. In the project repository, `refs/heads/<branch>` must be at the verified commit (`git rev-parse --verify -q`): missing or elsewhere, nothing is pushed (`The branch loop/x is at <tip>, not the verified commit <sha>. Nothing was pushed`). `git rev-parse --git-common-dir` then gives its object folder, shared by its worktrees.
2. Loop creates a temporary bare repository (`git init --bare --template=`), whose `objects/info/alternates` names that object folder, so it holds the verified commit and nothing else of the project. The push and its checks run there with `GIT_CONFIG_NOSYSTEM=1`, `GIT_CONFIG_SYSTEM=/dev/null` and `GIT_CONFIG_GLOBAL=/dev/null`: no config file of the project, the user or the system applies. The folder is deleted afterwards.
3. With the same settings, git's resolved push URL (`git remote get-url --push --all` of a remote defined there with the URL) must be the URL itself, so no `url.*.insteadOf` or `pushInsteadOf` can redirect it: otherwise `git would push to <url>, not <url>. Nothing was pushed`.
4. Then it pushes, never forced and never with a `+` refspec, with Loop's settings pinned on the command line:

```
git --git-dir=<temporary> -c protocol.allow=never -c protocol.https.allow=always -c core.askPass= -c core.sshCommand=
  -c http.proxy= -c http.sslVerify=true -c push.followTags=false -c core.hooksPath=/dev/null
  -c credential.helper= -c credential.helper=<helper> push --no-verify --porcelain <url> <sha>:refs/heads/<branch>
```

- The URL must be `https`, with a plain host name and an optional port, no user, query or fragment, and the path `/<owner>/<repo>.git`; `http` only for a loopback host, the fake server of a test, and then `protocol.http.allow=always` instead.
- The token reaches git only through the credential helper, which answers `get` with `username=x-access-token` and `password=$LOOP_DELIVERY_TOKEN`. Of the git processes Loop runs, only the push gets that variable, and the processes git starts for it, such as the helper and `git-remote-https`, inherit it; every other one gets the minimal environment below without it. The token is never in an argument, a URL or a git config file. The first, empty `credential.helper=` clears every other helper.
- The helper answers only when git asks with the scheme of the URL (`protocol=https`) and its host, and answers nothing otherwise, so git finds no credential for another host or protocol. The host comes from the API URL: `https://api.github.com` gives `github.com`, an Enterprise server `https://<host>/api/v3` gives `<host>`, `https://api.<name>.ghe.com` gives `<name>.ghe.com`, with the port when the URL has one. A host that is not a plain host name with an optional port is refused before git starts.
- Every git process Loop runs for delivery, the push, `rev-parse`, `git init`, `git remote` and the preflight's `git remote get-url`, gets a minimal environment: `PATH`, `HOME` and the locale (`LANG`, `LANGUAGE`, `LC_*`) of the host, plus `GIT_TERMINAL_PROMPT=0`, so git never waits for a password. The token under its configured `$NAME`, the Anthropic keys and every `GIT_` variable of the host are left out. Each process is stopped after 5 minutes. No hook runs.
- Pushing a commit the remote branch already holds succeeds, git says it is up to date.
- A proxy, a custom certificate authority or any other git setting of the user does not apply to the push.

**The base check.** Since Loop-221 `baseExists` asks `GET /repos/{owner}/{repo}/git/ref/heads/{base}` whether the base exists on the remote, with the delivery's token: an answer is true, a 404 false, any other failure an error. Loop asks it before dispatching an issue whose base is a release branch of `milestone_bases`, and skips the issue with `base_missing <branch>` when the branch is missing. A base that is not a branch name Loop reads sends no request.

**The base fetch.** `GitPush.fetch(base)`, called by `fetchBase`, brings the tip of the base (`delivery.pull_request.base`, default `main`, or since Loop-221 the issue's release branch of `milestone_bases`, the host building one executor per base) into the project repository, from the same explicit URL and with the same isolation as the push:

1. `base` must be a safe branch name (`loop.api.BranchName`, the rule `milestone_bases` is read with too), by git's rules for a ref name and a little stricter: not empty, at most 255 characters, no whitespace, control character or any of `` ~^:?*[\ ``, no `..`, `@{` or `//`, not `@`, not starting with `-` or `/`, not ending with `/` or `.`, and no part that starts with `.` or ends with `.lock`. Otherwise nothing starts.
2. In the project repository, without the token and with `-c core.hooksPath=/dev/null -c core.fsmonitor=false`, git gives the object folder, the object format and the project's own tips of the base (`refs/loop/base/<base>` and `refs/heads/<base>`, when they exist).
3. Loop creates a temporary bare repository like the push's, borrowing the project's objects through `objects/info/alternates`, with no config file of the project, the user or the system. The project's tips of the base become refs there, so only missing objects travel. Git's resolved fetch URL (`git remote get-url --all`) must be the URL itself: otherwise `git would fetch from <url>, not <url>. Nothing was fetched`.
4. Then it fetches, the token in this process alone, through the same scoped credential helper:

```
git --git-dir=<temporary> <the pins of the push> -c credential.helper= -c credential.helper=<helper>
  -c fetch.unpackLimit=1 -c core.alternateRefsCommand=true -c fetch.writeCommitGraph=false -c gc.auto=0
  -c maintenance.auto=false fetch --quiet --no-tags --no-recurse-submodules --no-write-fetch-head
  <url> +refs/heads/<base>:refs/heads/loop-fetched
```

`fetch.unpackLimit=1` keeps what arrives a pack. `core.alternateRefsCommand=true` matters: by default git lists the refs of a borrowed repository by starting `git --git-dir=<project>/.git for-each-ref`, a git process that reads the project's config with the token in its environment; with it, no such process starts. `git rev-parse` in the temporary repository then reads the fetched commit id: that id, never a ref read back from the project, is what `fetchBase` returns.
5. The objects reach the project's object folder by plain file copy, never by a git process holding the token: each `objects/pack/*.pack`, then `*.rev`, then `*.idx`, so git never sees an index without its pack, and any loose object, each copied to a temporary name in the target folder and then moved into place at once. A file the project already has is left alone. The temporary repository is deleted afterwards.
6. Last, in the project repository, without the token and with no hook or fsmonitor: `git cat-file -t <sha>` must say `commit`, then `git update-ref refs/loop/base/<base> <sha>`.

So no git process that reads the project's config, the user's or the system's ever holds the token, and every git process of the fetch gets the minimal environment of the push. A fetch with nothing new still succeeds and proves the tip.

**The fetch mutex.** Since m4-49 (bl-67), the base fetches of one repository run one at a time. Two verifications at once used to fetch and write `refs/loop/base/<base>` together, and git's ref lock could fail one of them, which recorded `diff_base_unpinned` and blocked its auto merge. Everything after the read of the object folder in step 2, through step 6, now runs under one mutex per repository, held in the Loop process. Repositories are told apart by the real path of their object folder, the one step 2 reads (`git rev-parse --git-common-dir`), so two workspaces of one repository share a mutex and wait on each other, and two repositories never do. A second fetch waits until the first ends, which the 5 minute limit of each of its git processes bounds. Only the base fetch takes the mutex: the push and a git process an agent starts in its workspace do not.

**The base tip and the merge.** `GitHubPullRequests` reads the base and merges, through the shared client:

- `baseTip`: `GET /repos/{owner}/{repo}/git/ref/heads/{base}`, each part of the base encoded and its slashes kept, read right before a merge. The result is `object.sha`; an answer whose `ref` is not `refs/heads/<base>` or without a full commit id fails for good, a missing base is a 404.
- `mergePullRequest`: `PUT /repos/{owner}/{repo}/pulls/{number}/merge` with `{"sha":"<head sha>","merge_method":"merge"}` or `"squash"`, never `rebase`, which rewrites the commits that were checked. The `sha` is GitHub's guard: GitHub refuses the merge when the head of the pull request is no longer that commit. A sha that is not a full commit id is refused before any request. The result is the `sha` of the commit the merge made; a success without one fails for good.
- A 403 to the merge says the token may not merge and needs the contents write and the pull requests write permissions, with GitHub's message; a 405 says the pull request is not mergeable; a 409 says the head moved and the sha guard refused the merge. 401, 403, 404, 405, 409 and 422 are permanent, so the host records `delivery_failed` naming the reason. A 405 whose message says "Base branch was modified" and a 409 whose message says "Head branch was modified" are still `Rejected` but marked `retryOnce`: GitHub answers so when a branch moved while it merged, which its delayed update of a just pushed head can cause, and the host tries once more at the next tick before it counts the refusal as permanent; a 5xx answer, a rate limit or its hold (a 403 or 429 with `x-ratelimit-remaining: 0` or `retry-after`) and an unreachable GitHub are tried again at the next tick.

**The reads of the audit.** Since m5-29 the remote part of the audit reads GitHub through the same delivery and client, with the same token, the worker token `keychain:` resolves (m5-13). `readsAncestry` is true, so the merge check fails closed on a read that fails:

- `reachable`: `GET /repos/{owner}/{repo}/compare/{branch}...{sha}`, each part of the branch encoded. `behind` or `identical` means the branch holds the commit, `ahead` or `diverged` that it does not; any other status fails for good. A 404 is a commit GitHub does not know, so not reachable; a 404 for a base that is gone is never read that way, since the audit reads the base tip (`baseTip`) before any compare. A sha that is not a full commit id, or a branch Loop does not read, is refused before any request.
- `releaseBranches`: `GET /repos/{owner}/{repo}/git/matching-refs/heads/release/?per_page=100`, every page, the names under `refs/heads/release/`; none is an empty list.
- `pullRequest`: `GET /repos/{owner}/{repo}/pulls/{number}`, its state and head. A `state` that is neither `open` nor `closed`, or missing, fails as malformed, never read as open.

Their failures are those of `baseTip`. Tests: `GitHubAncestryTest.kt`, on the compare answers m5-06 recorded (`compare-reachable`, `compare-not-reachable`, `compare-release-reachable`), the matching refs answer written after GitHub's documented shape, and the pull request recordings.

**Token permissions.** The delivery token needs, on the repository: contents write, for the push, the base fetch and the merge; pull requests write, to open, update and merge pull requests; issues write, for the comment and the label moves. Since m3-15, Actions read, to list the Actions runs of a merged head for the CI wait and the `ci` condition of an auto merge (`GET /repos/<repo>/actions/runs?head_sha=<sha>&per_page=100`), and since m4-07 to read the jobs of a failed run, at most 10 per poll, to tell a run GitHub refused to start, every job with zero steps, from a red one (`GET /repos/<repo>/actions/runs/<id>/jobs?per_page=100`); a 403 or 404 on either records `delivery_failed` naming "Actions: read". No Checks permission is needed. The preflight does not probe them: a fine grained token cannot be asked which permissions it has, so a missing one shows at the step that needs it. A 403 to the merge records `delivery_failed` with the message naming the missing permissions.

**Exposure in the workspace merge.** The fetch and the merge request above run nothing the repository names. When Loop merges the base into the work in the workspace, its git runs with hooks, fsmonitor, signature checks, gpg programs, automatic gc and maintenance and replace refs switched off on the command line, but git still applies the filters (`filter.<name>.clean`, `smudge`, `process`) and merge drivers (`merge.<name>.driver`) that `.gitattributes` names and a config defines, and they run as Loop's user, without the token. Disarming them is left to bl-55 and M5.

**Failures.** Delivery never throws, cancellation aside: a step returns a failed result with a `DeliveryError`. `Rejected` is permanent, the delivery waits for a new approval; `Unavailable` is tried again at the next tick.

| `DeliveryError` | When |
|---|---|
| `Rejected` | A branch missing or not at the verified commit; a resolved push or fetch URL that is not the URL; a base that is not a safe branch name or that the remote does not have; a fetched tip that is not a commit; a push the remote refuses (a porcelain line flagged `!`: not a fast forward, a protected branch); an authentication failure (git says authentication failed, could not read Username, terminal prompts disabled, permission denied, or 403); a GitHub answer such as 401, 403, 404, 405, 409 or 422; a success that cannot be read; a body over 65,536 characters; a merge sha that is not a full commit id |
| `Unavailable` | GitHub unreachable, a rate limit or its hold, a 5xx answer; any other git failure, such as a host that cannot be reached, a temporary repository that cannot be prepared, fetched objects that cannot be copied or are missing after the copy, a timeout, or a git that cannot start |

Messages quote GitHub's message or git's first five lines, each cut at 200 characters, and never the token: git's output is scrubbed of it.

## The token check

Written 2026-12-01 in m5-14, story 157, decided 2026-11-28. Every GitHub token Loop writes with must be scoped to the repositories it was given, so a leaked copy cannot lift a protection or edit CI elsewhere. The preflight of `loop run`, at startup and on every tick, so a reload too, refuses a tracker or pull request token that is neither:

- a fine grained personal access token, whose value starts with `github_pat_`, nor
- a GitHub App installation token, whose value starts with `ghs_`,

unless `allow_classic_token: true` sits beside it. So a classic token (`ghp_`), the gh CLI's own OAuth token (`gho_`, the one `gh auth token` gives, m4-43), a user to server or refresh token (`ghu_`, `ghr_`) and a value with no GitHub prefix are refused.

- **The tokens checked.** `tracker.provider.token` of a github tracker, the token of each github tracker of `trackers:` (`trackers[<i>].provider.token`), and `kinds.code.delivery.pull_request.token` when the pull request has a token of its own. A pull request with no token of its own writes with the tracker's, which the tracker's check covers.
- **As resolved.** The check reads the value Loop will send: the value of a `$NAME` from the environment, or of a `keychain:<service>` reference from the Keychain (m5-13), or a literal token, never the reference as written.
- **The way out.** `allow_classic_token: true` sits beside each token, never once per workflow, so allowing a broad tracker token never allows a broad pull request token too: `tracker.provider.allow_classic_token` (a key of the [profile](#profile), also under each `trackers:` entry's `provider`) and `kinds.code.delivery.pull_request.allow_classic_token`. Each is `false` by default and must be `true` or `false`. Say why in a comment beside it, such as a project whose owner cannot create a fine grained token.
- **The failure.** `invalid_config`, with a message that names the setting and the prefix found, never any other part of the value: `kinds.code.delivery.pull_request.token is a token with the prefix gho_, which is neither fine grained (github_pat_) nor a GitHub App installation token (ghs_), so a leaked copy could reach every repository of its owner. Give a fine grained token, or set kinds.code.delivery.pull_request.allow_classic_token: true`. A value with no GitHub prefix is named `a token with no GitHub prefix`. A refused workflow at startup stops `loop run`; on a reload Loop keeps the last good workflow, like any invalid edit.
- **The scope stays a human step.** The check only reads the shape of the value. Loop cannot read a fine grained token's repositories or permissions (GitHub has no API for it), so a `github_pat_` token with access to every repository of its owner, or with more permissions than [delivery needs](#pull-request-delivery), passes. Giving it only the project's repository and only the permissions listed under "Token permissions" stays the human step of m5-02.
- **Out of the check.** Commands other than `loop run`, such as `loop approve` and `loop status`, run no preflight, and the token check does not run there.

## Posting as a GitHub App

Written 2026-12-16 in op-07. The guide for users is [post as a GitHub App](../github-app.md); this section is the reference.

With `app_client_id` and `app_private_key` in place of `token`, everything Loop writes on GitHub comes from the App's bot, `<slug>[bot]`, so GitHub notifies the people it mentions and asks for review. Each user makes their own App, with `loop github-app create` or by hand.

- **Tokens.** `GitHubAppAuth` signs a JSON web token with the key (RS256, valid 9 minutes), finds the installation of the App on the repository (`GET /repos/{owner}/{repo}/installation`, kept), and gets an installation token (`POST /app/installations/{id}/access_tokens`). A token lasts an hour; a new one is fetched 5 minutes before it ends. The tracker, the pull request steps, the merge, the CI wait and git push all ask for the current token right before each request or git run, and `loop run`'s redactor learns each new one. A token GitHub refuses, a 401 or a git authentication failure, is dropped, so the next request gets a new one, after a reinstall for example. A 5xx answer or a rate limit while getting a token passes with time: a push or fetch is then unavailable and retried, never refused for good. An installation token starts with `ghs_`, which the [token check](#the-token-check) accepts.
- **Not installed.** `the GitHub App <client id> is not installed on <owner>/<repo>, install it on that repository`, as a refused request.
- **Pull requests.** A `kinds.code.delivery.pull_request` with no token of its own uses the tracker's App. One with a token of its own posts with that token.
- **The bot login.** Read once from `GET /app`, as `<slug>[bot]`. The comment reader never reads a comment by that login as an answer or an approval, beside the `<!-- loop:posted -->` marker and the ids Loop posted. Issues and comments by that login are [trusted](#trusted-authors).
- **Approvers.** An App token has no user, so the default approver, the token's owner, does not exist: the preflight of `loop run` refuses an App with no `channel.approvers`, `channel.approvers is required when tracker.provider.app_client_id is set: ...`, and the comment channel refuses to read without them.
- **Notifications.** With an App, a comment that waits for an approver ends with `For the approvers: @a, @b.` (`CommentThread.postsAsBot`); a comment posted with a token mentions no one, as before. Since Loop-640 the mention does not need `channel.comments`. It is on a question, a result that waits for approval, a merge that falls back, a failed delivery, a park and an issue that is not ready. A mid run request is on the issue only with `channel.comments`. Loop also asks the approvers to review each pull request it opens as an App (`POST /pulls/{n}/requested_reviewers`), except one that it goes on to merge by itself. A failed review request is a warning in the log, never a failed delivery.
- **Workflow files.** An App with no Workflows permission cannot push a change under `.github/workflows`. GitHub refuses the push, and Loop's message ends with what to do: `give it Workflows read and write in its settings, Permissions and events, then accept the new permission on its installation`, and drops the token, so the next push gets one with the new permission. `loop github-app create` does not ask for that permission.
- **`loop init`.** Since Loop-641, `loop init` asks about the App and writes these keys, see [the guide](../github-app.md#set-it-up-with-loop-init). It asks `GET /repos/{owner}/{repo}/installation` every 3 seconds until the App is installed, and makes no installation token. For an App that the user has, it checks the key, the owner and the permissions with `GET /app`.
- **The keychain.** An App key on one line is about 1600 bytes, so since op-07 Loop's keychain file takes values up to 1800 bytes, 1024 before.

### loop github-app create

Makes the user's App through [GitHub's manifest flow](https://docs.github.com/en/apps/sharing-github-apps/registering-a-github-app-from-a-manifest) and stores its key. It reads the workflow, `./WORKFLOW.md` by default, as plain YAML, its GitHub tracker under `tracker.provider` or under `trackers:`, and refuses, before the browser opens:

- an `api_url` other than `https://api.github.com`, GitHub Enterprise;
- a workflow that already sets `app_client_id`, unless `--force`;
- an `--org` that does not own the workflow's repository, since a private App installs only on its owner's account;
- a name over 34 characters, GitHub's limit;
- GitHub trackers of several owners;
- on Linux, a key folder it cannot write.

When the repository's owner is an organization (`GET /users/{owner}`), the App is made in it. Then Loop serves one page on `127.0.0.1`, on a free port or `--port`, which posts the manifest to GitHub: the name, `loop-<owner>` by default, a private App with the permissions of [the guide](../github-app.md#make-the-app), no webhook, and the page's own address to come back to. The page answers only for its own host, serves the form once at a random path, and takes one callback with the random state it sent; a connection that sends nothing holds it 2 seconds at most. Loop then exchanges the code (`POST /app-manifests/{code}/conversions`), refuses an App with another owner, a permission it asked for missing or lower, or a write permission it did not ask for (an extra read is kept), keeps the private key, and only then sends the browser on to install the App. The client secret and webhook secret are dropped.

- **macOS.** The key, on one line, goes into Loop's keychain file as `github-app-<slug>`, and the workflow line is `app_private_key: keychain:github-app-<slug>`. Loop checks the file takes a key that long before it opens the browser, since GitHub gives the key only once.
- **Linux, or a keychain that refuses it.** The key goes to `<LOOP_HOME>/github-apps/<slug>.pem`, the folder made with mode 0700 and the file with 0600, and Loop prints `export LOOP_GITHUB_APP_KEY="$(cat <file>)"` and `app_private_key: $LOOP_GITHUB_APP_KEY`.
- **The end.** Loop prints the App's page, where the key is, the install link and the lines to write, and warns when the workflow still sets `token` or has no `channel.approvers`.
- **Over SSH** (`SSH_CONNECTION` set), it prints an `ssh -L` line to forward the port and the link to open. `--no-browser` prints the link only.
- **No answer** within 10 minutes stops with the link to the App settings, to delete an App GitHub made anyway.
- **The note.** Since Loop-641, Loop writes `<LOOP_HOME>/github-apps/<slug>.json`, mode 0600: the slug, the client id, the owner, and the keychain service or the path of the key. It holds no secret. `loop init` reads it to offer the App again.
- **A key it cannot save** after GitHub gave it stops with the App's page, where a new private key can be generated or the App deleted.

## The ruleset line

Written 2026-12-03 in m5-28, story 158. `loop status` says, for the pull request repository of the workflow, whether a ruleset protects its base on GitHub, and warns when it does not or when it cannot tell. The code is `GitHubRulesets` (`loop.tracker.github`), and the line is printed by `StatusCommand` in `cli`.

- **The request.** `GET /repos/{owner}/{repo}/rules/branches/{base}`, once per `loop status`, with the base of `kinds.code.delivery.pull_request` (`main` by default) in the path as written, `release/1.0` included. GitHub answers with every rule that applies to the branch, whatever ruleset it comes from. A base that is not a branch name Loop reads sends no request.
- **The token.** The worker token, the one the delivery pushes and merges with: `kinds.code.delivery.pull_request.token`, else the tracker's, read from its `$NAME` or its `keychain:<service>` (m5-13). `loop status` loads `WORKFLOW.md` without its secrets (bl-70), so when that load did not read the token, it loads it again with them, like `loop run`, which reads a `keychain:` item with `security`. Since Loop-201 it loads again whenever the first load deferred the pull request token or a secret of the tracker, even when another token could stand in: the line is read with the token and the address `loop run` uses, never the tracker's token in place of an unread pull request token, and never `https://api.github.com` in place of the tracker's `api_url`. When the second load fails, such as a tracker token not set in the shell, the line says so. That load reads every secret of the workflow, not only the worker token: each `keychain:` item, the runner's and the extra trackers' included, is read with `security`, and the first secret missing gives the warning, naming it. A workflow with no `delivery.pull_request` gets no line, needs no token and runs no `security`. The read needs only the token's metadata read permission (`x-accepted-github-permissions: metadata=read`), which every fine grained token holds.
- **What the line reads.** `pull_request` required when a `pull_request` rule applies. GitHub has no rule for a direct push: a required pull request is what refuses one, and so does `update`, so `direct_push` is refused when either applies. `force_push` is refused by `non_fast_forward`, `deletion` by `deletion`. Other rules, such as required status checks, are not shown.

The line comes after the approval lines, one of three forms:

| Answer | Line |
|---|---|
| A ruleset requires a pull request and refuses a direct push, a force push and a deletion (the playground's base, recording `rules-branch-main`) | `Ruleset owner/playground main  pull_request=required direct_push=refused force_push=refused deletion=refused` |
| Any of the four missing, no ruleset at all for example (`rules-branch-none`, 200 `[]`) | `Ruleset owner/playground main  pull_request=not_required direct_push=allowed force_push=allowed deletion=allowed  warning: the base is not protected on GitHub` |
| The rules cannot be read: a 403 for a private repository on a plan with no rulesets (`rules-branch-unavailable`), a 404 for a token with no access (`rules-branch-not-found`), any other error answer, a 5xx included, a rate limit, an unreachable GitHub, an answer that is not a list of rules, a token no header accepts, such as one ending in a carriage return from a CRLF file, or no token | `Ruleset owner/playground main  protection=unknown  warning: the rules could not be read, GitHub answered 403: Upgrade to GitHub Pro or make this repository public to enable this feature.` |

With no token, the reason names the setting and the variable or the Keychain item, never a value, such as `kinds.code.delivery.pull_request.token uses $LOOP_PR_TOKEN, which is not set`. GitHub's message is shown on one printable line. A repository Loop cannot name, a tracker `repo` that is not `owner/name` with its token unread, is shown as `kinds.code.delivery.pull_request`.

- **What the line cannot see.** Each of these is a limit of the rules endpoint as Loop reads it:
  - Classic branch protection. The endpoint returns rules of rulesets only, so a base protected by classic branch protection alone reads as not protected and gets the warning.
  - Rules past the first page. Loop reads one page, 30 rules by default, so a rule past it is not seen, and the base may read as not protected and get the warning.
  - Bypass actors. The endpoint does not say who may bypass a ruleset, so `direct_push=refused` can be wrong for an admin or a token in the bypass list, which push to the base anyway. This one errs toward no warning.
- **How long it waits.** The lines above the ruleset line are printed before the read starts. The read waits at most 10 seconds for GitHub, and a second load that reads a `keychain:` item waits up to 30 seconds for each `security`, such as one at the prompt of a locked Keychain.
- **Never a failure.** Every answer gives a line and `loop status` exits as it would without it. A private project that cannot have a ruleset runs with the warning (the decision "private projects get it when they can"), and `loop run` does not read the rules.
- **Redaction.** The line goes through the project's redactor, which learns every value the second load read, whether it passed or failed.

## Errors

Every call returns a result whose failure is a `TrackerError`. The adapter does not throw for expected failures; cancellation still propagates.

| `TrackerError` | When | Spec category (11.4) | Message |
|---|---|---|---|
| `Unavailable` | GitHub cannot be reached, the connection fails, or no answer within 30 seconds | `tracker_request` | The I/O error's message, such as `GitHub did not answer within 30s` |
| `Status` | Any non success answer that is not a rate limit, and not a 404 or 410 of fetch by ids while the repository answers, nor a 404 of a label removal, nor an answer to a blocker request, which blocks its issue instead (see [blockers](#blockers)). A write answered 403 (a token without write access), 404 or 422 (a value GitHub refuses) is one too | `tracker_status` | `The tracker answered <status>: <GitHub's message>`, followed by each `errors[].message` joined with `: ` (bl-68), cut at 200 characters |
| `Malformed` | A body that is not JSON, a list body that is not an array, an issue body that is not an object, a requested issue that cannot be normalized | `tracker_response` | `Malformed issue at <url>` |
| `Pagination` | A next page link on another origin, a repeated link, more than 100 pages, an issue on two pages | `tracker_pagination` | `The tracker pages are inconsistent: <detail>` |
| `RateLimited` | A rate limit answer, or any call while requests are held | `tracker_rate_limited` | `The tracker rate limit is exhausted, requests resume at <time>` |
| `Rejected` | A comment over 65,536 characters, a move to a handoff state with no required label or whose label is a required label | None: no request is made | See [states](#states) and [writes](#writes) |
| `UndefinedState` | A move to a state other than the four defined ones | None: no request is made | `"<state>" is not a state of the tracker. Valid states: open, closed, review, needs_info` |
| `NotFound` | A write to an id that is not an issue number | None: no request is made | `No issue "<id>" in the tracker` |
| `BlankComment` | A comment with nothing in it once trimmed | None: no request is made | `The comment is empty` |

Configuration errors are `GitHubConfigError` with the categories `invalid_tracker_config` and `missing_tracker_secret`, see [configuration](#configuration). Preflight reports them with the category as its code. A `tracker.kind` the build does not know is the host's `invalid_config`, `tracker.kind "<kind>" is not supported, use files or github`.

No message carries the token: errors quote GitHub's `message` field, URLs and header values, never request headers.

## Known gaps

Recorded so later issues close them.

- **No real write run yet.** The writes are tested against responses written by hand after GitHub's documented shapes, since no agent sees a token with write access. The run against the playground repository is bl-40, done by a human.
- **The comment author is the token's account.** GitHub sets it; the author Loop gives a comment (`agent <id>`, `loop`) is not written, so an agent's comment reads as the token owner's in GitHub and under `## Comments`, or as the App's bot when Loop [posts as a GitHub App](#posting-as-a-github-app).
- **A human's return is not a human touch.** The ledger records a `human_touch` when an issue is dispatched again after its last attempt left it outside the active states (m2-19). An issue handed off by labels stays `open`, so restoring `ready-for-agent` is not counted.
- **`loop trace` takes the issue number**, such as `loop trace 26`, not the identifier `Hello-World-26`: it looks the issue up by id.
- **Blockers past 100.** The blocked_by list is read in one page of 100. An issue with more blockers stays blocked with `blocked_by <n> unreadable`.
- **Blockers only for candidates.** An issue that is closed or lacks a required label has an empty `blocked_by`, so `blocked_by` alone does not tell an issue with no blocker from one that was not asked.
- **Requests in a refresh are sequential**, one per running issue. With Loop's concurrency limits that is a handful of requests a tick.
- **No conditional requests.** The adapter does not send `If-None-Match`, so an unchanged list still costs its requests against the rate limit.
