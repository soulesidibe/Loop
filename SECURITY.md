# Security policy

## Reporting a vulnerability

Please do not open a public issue for a security problem. Report it privately with GitHub's private vulnerability reporting. Open the **Security** tab of this repository, then select **Report a vulnerability**.

Include what you found, how to reproduce it, and the impact you expect. You will get an answer as soon as possible. One person maintains Loop, so there is no fixed response time.

## Scope

Loop runs coding agents unattended on your machine. The security boundaries depend on the `sandbox:` configuration of the workflow. These are known limits, not vulnerabilities:

- `sandbox.kind: none` is the opt-out, required on Linux or with the `command` runner. Under this mode, agents run with their permission prompts off and without an operating system sandbox. They can run anything that your user can run. This includes a git filter or merge driver in the config of a workspace. Loop's own git then runs that filter or driver as you. Loop removes tracker credentials from the environment of the agent and blocks some commands, but this is a guardrail, not isolation.

  An agent can also run `loop approve` as you, so your approval is not a barrier in this mode. Loop does not refuse auto merge in this mode.
- `sandbox.kind: seatbelt` is for macOS. Under this mode, agents, checks, holdout checks, workspace hooks, and the git that Loop runs for itself in a workspace run in Seatbelt profiles. So a filter or merge driver that an agent writes in the config of its clone never runs as you. An `ios_ui_test` check with `sandbox_mode: unconfined` is an exception, see the simulator limit below.

  The profiles come with isolated agent homes, Loop's own unreadable keychain file, and a network allow-list proxy for each attempt. The sandbox and runner profiles document most of these known limits. They stay out of scope:
  - Loopback services that you leave running on the host.
  - Apple's deprecation of `sandbox-exec`.
  - The iOS simulator. What runs outside the Seatbelt profiles depends on the check:
    - A `command` check with `resource: ios-simulator`: the commands of the check can run on the host through `simctl spawn`.
    - An `ios_ui_test` check with `sandbox_mode: unconfined`: the app and the tests run on a normal simulator. They can read your home folder and reach the network. The agent can start such a run in its turn with the `run_ui_tests` tool.
    - An `ios_ui_test` check with `sandbox_mode: sandboxed`, the default: only `xcodebuild test-without-building`, the test driver of Apple, runs on the host. The app and the test runner run in a confined simulator.
  - An agent that calls the allowed model API hosts of its own runner with its agent login.
  - Terminal input. A sandboxed process can read from your open terminal windows, so it can get text that you type there.
  - The network proxy checks only the host name of a `CONNECT` request. It does not check a name that the client sends inside the connection.

A way for an agent, an issue or anyone outside the project to get past Loop's guards or Seatbelt sandbox boundaries is in scope:

- Reading a secret that Loop hides, such as Loop's keychain file or host credentials.
- Writing to the tracker without Loop's tools.
- Going around the network proxy to reach a host that is not on the list.
- Delivering a result that was not verified.
- Getting text into the prompt of an agent, when only maintainers should be able to write that text.

## Supported versions

Loop is pre 1.0. Only the latest release is supported. A security fix comes in a new release, and older releases get no fix. Before you report, upgrade to the latest release. Then check your version with `loop --version`.
