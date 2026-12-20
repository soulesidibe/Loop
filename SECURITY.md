# Security policy

## Reporting a vulnerability

Please do not open a public issue for a security problem. Report it privately with GitHub's private vulnerability reporting. Open the **Security** tab of this repository, then select **Report a vulnerability**.

Include what you found, how to reproduce it, and the impact you expect. You will get an answer as soon as possible. One person maintains Loop, so there is no fixed response time.

## Scope

Loop runs coding agents unattended on your machine. The security boundaries depend on the `sandbox:` configuration of the workflow. These are known limits, not vulnerabilities:

- `sandbox.kind: none` is the opt-out, required on Linux or with the `command` runner. Under this mode, agents run with their permission prompts off and without an operating system sandbox. They can run anything that your user can run. This includes a git filter or merge driver in the config of a workspace. Loop's own git then runs that filter or driver as you. Loop removes tracker credentials from the environment of the agent and blocks some commands, but this is a guardrail, not isolation.
- `sandbox.kind: seatbelt` is for macOS. Under this mode, agents, checks, holdout checks, workspace hooks, and the git that Loop runs for itself in a workspace run in Seatbelt profiles. So a filter or merge driver that an agent writes in the config of its clone never runs as you. The profiles come with isolated agent homes, Loop's own unreadable keychain file, and a network allow-list proxy for each attempt. The sandbox and runner profiles document some known limits. These limits stay out of scope:
  - Loopback services that you leave running on the host.
  - Apple's deprecation of `sandbox-exec`.
  - Host execution through `simctl spawn` during checks that get an iOS simulator resource.
  - An agent that calls the allowed model API hosts of its own runner with its agent login.

A way for an agent, an issue or anyone outside the project to get past Loop's guards or Seatbelt sandbox boundaries is in scope:

- Reading a secret that Loop hides, such as Loop's keychain file or host credentials.
- Writing to the tracker without Loop's tools.
- Going around the network proxy to reach a host that is not on the list.
- Delivering a result that was not verified.
- Getting text into the prompt of an agent, when only maintainers should be able to write that text.

## Supported versions

Loop is pre 1.0. Only the latest commit on `main` is supported.
