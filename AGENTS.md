# Loop

Loop runs Claude Code, Codex, or Gemini on issues in a sandbox. Loop verifies each result against the issue and the project's rules. It merges only low risk work by itself, and brings the rest to a human. Loop is written in Kotlin. The glossary is in `CONTEXT.md`, the decisions in `docs/adr/` and `docs/spec-decisions.md`.

## Agent skills

### Issue tracker

Two trackers since m5-01. New issues, backlog ones included, are GitHub issues of `soulesidibe/Loop` (tracker `gh`, the primary). The backlog left in files, `.loop/issues/` (tracker `default`, issue ids such as `default:bl-47`), only shrinks. Specs are kept outside this repository. See `docs/agents/issue-tracker.md`.

### Triage labels

The five default labels plus `deferred`: GitHub labels on `gh`, the `labels` front matter field on `default`. See `docs/agents/triage-labels.md`.

### Domain docs

Single-context: `CONTEXT.md` at the root and `docs/adr/`. See `docs/agents/domain.md`.

### Writing the docs

The docs use a light form of Simplified Technical English. CLI messages, code comments and commit messages do not. See `docs/agents/writing.md`.
