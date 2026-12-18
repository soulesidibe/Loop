---
id: spec-loop-v1
title: Loop, visible and easy to try (V1)
labels: [ready-for-human]
---

## Problem statement

Loop works, but almost nobody knows it exists, and a developer who finds it has a long road to a first result.

- **Nobody sees it.** On 2026-12-18 the repository had 2 stars, 0 forks and no homepage. Loop's name is shared with other products, so a search for it finds them first.
- **The first run is long and fails in silence.** From the README, a new developer reaches a first pull request in about ten steps: install, git 2.45 or later, `loop sign-in`, `loop init`, `loop keychain init`, a fine grained GitHub token made by hand on github.com, `loop keychain set`, the labels on the repository, an issue with the `ready-for-agent` label, then `loop run`. Some of these fail with no message a newcomer would see: an issue without that label never starts, and nothing says why. Once Loop posts as a GitHub App, every issue of a private organization member is skipped as untrusted, and since #497 only `loop doctor` says so.
- **No outside developer has tried it.** Every run so far is the owner's, on the owner's projects. Nothing says how long a stranger takes to get a first verified pull request, or where they stop.
- **The R1 exit never ran.** The ten R1 issues are done and 0.5.3 is released, but nobody has installed Loop on a clean Mac and a clean Linux machine and recorded the result.

## Solution

Make Loop easy to find and easy to try, prove it with outside developers, then launch it in public.

- **Fix the first run before anyone is invited.** Time a fresh install to a first verified pull request on a clean Mac and on Linux, log every point of friction, and fix it, until a newcomer gets there in under 15 minutes without help. This run is also the R1 exit.
- **Then a small group of testers.** Five to ten developers who already run Claude Code or Codex on real repositories try Loop on a demo project, then on their own code. Their time to a first pull request, where they stop and whether they keep using Loop after a week decide what is fixed before the launch.
- **Then a public face.** A name that can be found, a site and docs on Loop's own domain, a public page of Loop's own numbers from its ledger, articles and comparison pages, listings, and a launch.
- **Measure it.** The milestone ends with numbers, not a feeling: installs, stars, testers who kept using Loop, and sign ups on the site's waitlist for a hosted version.

V1 is a milestone name. It is not version 1.0 of Loop.

## User stories

1. As a developer who runs Claude Code or Codex, I want to understand in one minute on Loop's site what it does that my agent does not, so that I know whether to try it.
2. As a developer trying Loop, I want to reach a first verified pull request in under 15 minutes from the install, so that I see it work before I give up.
3. As a developer trying Loop, I want every issue Loop skips to say why, so that I never wait for a run that will not start.
4. As a developer trying Loop, I want a demo repository with ready issues, so that I see a full run before I point Loop at my own code.
5. As a tester, I want one place to report what stopped me, so that my feedback reaches the owner and I see what happened to it.
6. As a developer comparing tools, I want honest numbers from Loop's own runs (verified, refuted, sent back, cost per merged pull request), so that I can judge it on evidence.
7. As the owner, I want to know after 30 days how many people installed Loop, kept using it and asked for a hosted version, so that the next milestone is chosen on data.

## Implementation decisions

### The name comes first

Nothing goes on a site, a social card or a domain before the name is settled. v1-01 checks whether "Loop" can be found in search, which domains and handles are free, and whether a basic trademark search shows a conflict, then keeps the name, keeps it with a qualifier, or proposes a new one. The owner decides. A new name changes the command and the repository only if the owner says so; the binary can stay `loop`.

### Developer experience before outreach

- **The audit is a fresh run, timed.** The owner, or a developer who has never run Loop, starts from a clean Mac and a clean Linux machine with the one line installer and a new GitHub repository, and writes down every step, every wait and every error until the first verified pull request. That record is the R1 exit and the input of v1-04.
- **The fixes are agent work.** v1-04 is split into one issue per friction point, each with its own acceptance criteria, filed as `ready-for-agent` once the audit is in. Likely candidates, to confirm with the audit: `loop init` creates the labels and writes a sample issue; `loop status` says why each issue it does not start was left out; whether the token hints of `loop keychain set` and `loop doctor` are enough; and #214, the pull request body, which is what an outsider reads of Loop's work.
- **The goal is a number.** Under 15 minutes from the installer to a first verified pull request, with no help, on the demo repository. v1-03 records the starting time, and the tester round records it again.

### Testers

- **Who.** Five to ten developers who already run Claude Code or Codex on a real repository, reached through the owner's own network and the communities around these tools. No paid outreach.
- **How.** The demo repository first, then their own code. Feedback goes to GitHub Discussions on Loop's repository. A short survey at the end of the first week.
- **Data stays theirs.** Loop sends no telemetry. A tester who wants to share numbers pastes the output of `loop report` by hand. Any opt in telemetry is a later decision, outside V1.

### The public face

- **Site and docs.** A landing page and the docs on Loop's own domain, with the technical basics of search: a sitemap, structured data, social cards and an `llms.txt` for AI search. The docs in `docs/` stay the source; the site is built from them.
- **Proof in public.** A page of Loop's own numbers, built from `loop report` on Loop's own runs: issues verified and refuted, send backs, cost per merged pull request, over time.
- **Content.** Articles on what Loop does that others do not (holdout checks, merge risk, budgets per issue, the 25 percent context rule, the Seatbelt sandbox) and honest comparison pages. Loop's `content` and `research` kinds may draft them; the owner reviews and publishes.
- **Listings.** Lists of agent tools, Symphony implementations, MCP server directories and Claude Code directories.
- **Launch.** Only after the testers' fixes have landed: a Show HN post and posts on X and LinkedIn in the owner's name.

### Where it lands

V1 is a milestone of its own, outside the M numbering like R1 and Op, so M6 to M10 keep their numbers. Its code fixes land on `main` as patches (ADR 0004) and ship as `0.5.x` releases. The site, the demo repository and the content live outside this repository; their repositories are chosen in v1-06 and v1-05.

### Lanes

- Human lane: v1-00 to v1-03 and v1-05 to v1-13. Most of V1 is the owner's work.
- Agent lane: the friction fixes of v1-04, any change to `loop report` that the numbers page of v1-09 needs (filed as its own agent issue), and drafts of v1-10 through the `content` and `research` kinds.

## Issues

In the order they block each other. GitHub issues whose titles open with `v1-NN:` are filed once this spec is on `main`.

- v1-00, #508 (ready-for-human): this spec and the milestone in `docs/PLAN.md`.
- v1-01 (ready-for-human): the name check. No blocker.
- v1-02 (ready-for-human): positioning and the message: who Loop is for, the one line claim, the proof. No blocker.
- v1-03 (ready-for-human): the developer experience audit on a clean Mac and on Linux, timed, which is also the R1 exit. No blocker.
- v1-04: the friction fixes, one `ready-for-agent` issue per point found in v1-03, after v1-03.
- v1-05 (ready-for-human): a public demo repository with ready issues, after v1-04.
- v1-06 (ready-for-human): visual identity, the site and the docs on Loop's domain, submitted to Google Search Console with its sitemap, after v1-01 and v1-02.
- v1-07 (ready-for-human): the repository's front page: a short demo video, the quick start first, an updated contributing guide that says whether outside pull requests are accepted, issue templates and GitHub Discussions, after v1-04.
- v1-08 (ready-for-human): the tester round, after v1-04, v1-05 and v1-07.
- v1-09 (ready-for-human): the public numbers page from `loop report`, after v1-06.
- v1-10 (ready-for-human): articles, comparison pages and listings, after v1-06.
- v1-11 (ready-for-human): the waitlist for a hosted version on the site, after v1-06.
- v1-12 (ready-for-human): measurement: site visits, installs, stars, testers still active, waitlist sign ups and whether the site is indexed, written down each week, after v1-06. The numbers 30 days after the launch are the ones the exit records.
- v1-13 (ready-for-human): the launch, after v1-08's fixes, v1-09, v1-10, v1-11 and v1-12. It ends 30 days later with the exit.

## Exit

At least five testers outside the owner reach a first verified pull request on the demo repository in under 15 minutes from the installer, without the owner's help, and at least one of them runs Loop on their own repository. The site is live on Loop's domain and indexed by Google. The launch is done. Thirty days after it, the numbers of v1-12 are written into `docs/spec-decisions.md`, and the owner chooses the next milestone with them.

## Testing decisions

- Each friction fix of v1-04 has its own tests, as any agent issue does. The audit itself is a record, not a test.
- The 15 minute goal is measured twice: by v1-03 before the fixes and by the testers after them.
- The numbers page is checked against `loop report` on the same store before it is published.

## Out of scope

- Telemetry of any kind, opt in included.
- Paid ads and paid outreach.
- Building a hosted version. V1 only measures interest in one; the build belongs to M8.
- Windows (#417).
- Views of Loop beyond the operator MCP server and the status line (#443).

## Further notes

- The order after V1 was decided on 2026-12-18: M8 (Remote) next, as the base of a hosted version, then M6, M9 and M7. M10 stays optional.
- V1's open questions (the name, what the waitlist offers, telemetry) are in `docs/PLAN.md` section 20, each with its default.
