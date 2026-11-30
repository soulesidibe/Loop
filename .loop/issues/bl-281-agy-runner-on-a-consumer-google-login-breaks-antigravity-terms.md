---
id: bl-281
title: "The agy runner on a consumer Google login breaks the Antigravity terms, warn and offer the API key path"
state: canceled
priority: 1
labels: [needs-triage]
blocked_by: []
area: [plugins/runner-acp, docs]
---

## Parent

None. Backlog, not scheduled in a milestone.

## What

Filed on 2026-11-30 after a wave of Google account bans tied to Antigravity and Gemini Neon use.

What Google's own pages say, read on 2026-11-30:

- Antigravity Additional Terms, section 6 (https://antigravity.google/terms): using third party software, tools or services to access the service is a breach of the agreement, and may be grounds for suspension or termination of the Antigravity and Gemini CLI accounts.
- Antigravity FAQ (https://antigravity.google/docs/faq): headless mode (`agy -p`) is intended for direct scripting and CI. Wrapping agy inside third party coding agents or applications, or automating account rotation, is not supported under consumer plans. For a third party coding agent, Google recommends a Gemini Enterprise login or a Google AI Studio API key.
- The Gemini CLI maintainers' post (https://github.com/google-gemini/gemini-cli/discussions/20632): the February bans also cut access to Gemini CLI and Gemini Code Assist, and a second violation is a permanent ban.

Loop runs the unmodified `agy` binary over ACP and never touches its tokens, but it is a third party application that drives agy in automated runs, and the Gemini risk reviewer has one agent hand work to agy. Both match what the FAQ calls unsupported on consumer plans. No official answer covers ACP mode yet.

Today Loop pushes users onto the risky path by default: under `preset: agy` it strips `GEMINI_API_KEY`, `GOOGLE_API_KEY`, `GOOGLE_APPLICATION_CREDENTIALS` and `GOOGLE_GENAI_USE_VERTEXAI` so agy runs on the operator's personal Google login (`docs/plugins/runner-acp.md`, "The runner has no secret key"). A key in `agent.env` opts in to API billing.

Questions for triage:

1. Keep stripping the keys by default, or flip the default so a key in the host environment is used, and the personal login is the opt in?
2. Should preflight warn, or refuse to start, when agy runs on a consumer login with no key? Can Loop tell a consumer login from an Enterprise one, through `agy models` or another documented command?
3. Does agy actually honor `GEMINI_API_KEY` (AI Studio) and the Vertex variables? Verify on the pinned version before the docs promise it.
4. Does the Gemini risk reviewer need its own gate, since it is the "another AI delegates to Antigravity" case?
5. Should the README and `docs/gemini-skills.md` stop presenting the personal login as the normal setup?

## Acceptance criteria

- [ ] Triage settled the five questions and recorded the answers in this issue's comments (judgment).
- [ ] `docs/plugins/runner-acp.md` states the terms risk of a consumer login, links the terms and the FAQ, and shows how to run agy with an API key or an Enterprise login (judgment).
- [ ] `README.md` and `docs/gemini-skills.md` carry the same warning where they introduce agy (judgment).
- [ ] Preflight under `preset: agy` reports the consumer login risk as triage decided, with a test in `AgyPreflightTest` (judgment until triage names the test).
- [ ] `./gradlew --no-daemon build` passes.

## Comments

2026-11-30 soule: filed as high priority after the ban reports.

2026-11-30 soule: moved to M5 as m5-37, GitHub issue #150 (https://github.com/soulesidibe/Loop/issues/150), so agy users are alerted when they run it with Loop. Story 166 and slice 38 added to the M5 spec. Canceled here as moved; the work and its triage continue on GitHub.
