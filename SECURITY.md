# Security policy

## Reporting a vulnerability

Please do not open a public issue for a security problem. Report it privately through GitHub's private vulnerability reporting: the **Security** tab of this repository, then **Report a vulnerability**.

Include what you found, how to reproduce it, and the impact you expect. You will get an answer as soon as possible. Loop is maintained by one person, so there is no fixed response time.

## Scope

Loop runs coding agents unattended on your machine. Security boundaries depend on the workflow's `sandbox:` configuration. These are known limits, not vulnerabilities:

- Under `sandbox.kind: none` (the opt-out, required on Linux or with the `command` runner), agents run with their permission prompts off and without an operating system sandbox, and can run anything your user can, including through a git filter or merge driver in a workspace's config, which Loop's own git then runs as you. Loop removes tracker credentials from the agent's environment and blocks some commands, which is a guardrail rather than isolation.
- Under `sandbox.kind: seatbelt` (macOS), agents, checks, holdout checks, workspace hooks, and the git Loop runs for itself in a workspace (so a filter or merge driver an agent writes in its clone's config never runs as you) run in Seatbelt profiles with isolated agent homes, Loop's own unreadable keychain file, and a per-attempt network allow-list proxy. Known limits documented in the sandbox and runner profiles remain out of scope: loopback services you leave running on the host, Apple's deprecation of `sandbox-exec`, host execution via `simctl spawn` during checks granted an iOS simulator resource, and an agent calling its own runner's allowed model API hosts with its agent login.

A way for an agent, an issue or anyone outside the project to get past Loop's guards or Seatbelt sandbox boundaries is in scope: reading a secret Loop hides (such as Loop's keychain file or host credentials), writing to the tracker without Loop's tools, bypassing the network proxy to reach an unlisted host, delivering a result that was not verified, or getting text into an agent's prompt that only maintainers should be able to write.

## Supported versions

Loop is pre 1.0. Only the latest commit on `main` is supported.
