# iOS projects in Loop

Loop builds and tests iOS Xcode projects on macOS while the coding agent stays inside the Seatbelt sandbox. The agent never gets access to `CoreSimulatorService` or `simctl`.

This page covers how `loop init` sets up an iOS project, the three UI test modes, Swift package copies, protected paths, and current limits. For the full key reference of `ios_ui_test`, see [`docs/plugins/resource-ios.md`](plugins/resource-ios.md#the-ios_ui_test-check).

## What `loop init` writes

When you run `loop init` in an iOS repository on macOS, Loop reads `project.pbxproj`, shared `.xcscheme` files, `.xcconfig` files, and `Package.resolved`. It does not run `xcodebuild` during `loop init`.

From those files, `loop init` detects:

- The primary `.xcworkspace` or `.xcodeproj` and its default scheme.
- Whether the scheme runs unit tests, UI tests, or no tests.
- Whether the project uses Xcode 16 synchronized folders or classic groups in `project.pbxproj`.
- Whether pinned remote Swift packages come from public `https://github.com/` repositories.
- Whether an installed iOS simulator runtime on this Mac meets the project deployment target.

If the project has one default scheme and tests, `loop init` writes an `ios_ui_test` check in `WORKFLOW.md`. Sometimes Loop cannot tell the scheme, for example with several app targets, or with several shared schemes for one app. Then `loop init` asks you to choose a scheme. With `--yes`, it writes a placeholder check instead, and you set the scheme in `WORKFLOW.md`.

Add `.build/` to `.gitignore` so `.build/DerivedData` stays out of git diffs.

Some projects come from XcodeGen, and git ignores their `.xcodeproj`. For such a project, `loop init` writes `hooks.after_create: "xcodegen generate"`. Loop then makes the Xcode project in each new workspace. The prompt tells the agent to run `xcodegen generate` after it adds or renames a Swift file.

## Three UI test modes

When `loop init` finds an enabled UI test target, it prints the tradeoffs and asks you to choose one of three modes. With `--yes`, it picks `sandboxed`.

| Mode | `WORKFLOW.md` setting | What runs locally | Auto merge | Tradeoffs |
|---|---|---|---|---|
| `sandboxed` (default) | `type: ios_ui_test`, `sandbox_mode: sandboxed` | Closed build, then unit and UI tests on a confined ephemeral simulator | Allowed | The app and the test runner cannot read your home folder or reach the internet. They can write the data, the logs and the sockets of the simulator, but not your files. This mode uses an undocumented macOS system call. If a macOS update breaks the call, the check fails and runs no test. |
| `unconfined` | `type: ios_ui_test`, `sandbox_mode: unconfined` | Closed build, then tests on a normal ephemeral simulator without app confinement | Forced off | Works for apps that need unconfined simulator services. Agent code in the app or UI tests can read your home folder and reach the network before you review the PR. |
| `none` | Unit tests only (`only_testing`), or closed build-only command | Unit tests in `sandboxed` mode if present, else a closed `xcodebuild build-for-testing` check | Allowed with unit tests; off for build-only | The check runs no UI test. Run the UI tests in CI instead. |

`only_testing` takes a target name of letters, digits and the signs `_`, `.`, `/` and `-`. If a unit test target has another name, for example a name with a space, `none` writes the build-only check.

When `sandbox_mode` is `unconfined`, Loop's merge gate refuses auto merge even if `policy: auto` is set in `WORKFLOW.md`. The same rule blocks auto merge for any `command` check that holds `resource: ios-simulator`.

The last lines of `loop init` and `loop doctor` show the effect of the mode:

| Mode | `Sandbox` | `Checks` | `Auto merge` |
|---|---|---|---|
| `sandboxed` | `on` | `on` | Can be `on` |
| `unconfined` | `off` | `on` | `off` |
| `none`, with unit tests | `on` | `on`, and the line says that the other tests are not run | Can be `on` |
| `none`, build only | `on` | `on`, and the line says that the check runs no test | `off` |
| Placeholder check | `on` | `off` | `off` |

[The parts that are on and off](self-hosting.md#the-parts-that-are-on-and-off) explains the other lines.

## How `ios_ui_test` and `run_ui_tests` work

Each `ios_ui_test` run follows five steps:

1. Loop runs `xcodebuild build-for-testing` inside the closed check Seatbelt profile, with no access to `CoreSimulatorService` or `simctl`. The build keeps its user caches in a temporary folder, not in your home folder.
2. Loop copies the built bundles into a folder of its own. In `sandboxed` mode, Loop also audits the symlinks and the Mach-O binaries of the copies. Loop then injects a Seatbelt dylib that has no imports (`@rpath/s.dylib`).
3. Loop creates a fresh ephemeral simulator and boots it. In `sandboxed` mode, Loop also confines `launchd_sim` so simulator helper daemons cannot read your home folder or reach the network.
4. Loop writes a sanitized `.xctestrun` file and runs only `xcodebuild test-without-building`. Loop then reads from the result bundle how many tests ran. A run with no test does not pass.
5. Loop shuts down and deletes the ephemeral simulator and the staging folder. The staging folder also holds the logs and the result bundle of `xcodebuild`, so a run leaves nothing in your DerivedData.

Some schemes have more than one test plan. Loop runs the default plan of the scheme. To run another plan, set `test_plan` in the check.

During a turn, the agent can run the same check with the `run_ui_tests` MCP tool, or with `loop tool run-ui-tests --only-testing <Target/Class/testMethod>`. Loop runs the tests on the host, outside the sandbox of the agent. Loop runs one test job at a time for each attempt. When the turn ends, Loop stops a job that still runs.

## Swift packages from GitHub

Loop keeps `github.com` closed in the Seatbelt sandbox, so an agent cannot contact arbitrary repositories. Thus a sandboxed build cannot fetch a Swift package from GitHub.

Loop copies the packages on the host instead. Before an attempt starts, Loop copies each public `https://github.com/` package that `Package.resolved` pins into `~/.loop-tools/packages`. Loop also writes a git config in this folder, `~/.loop-tools/packages/gitconfig`. With this git config, git reads the copies in place of `github.com`.

When the project has such packages, `loop init` writes the two settings that turn on the copies:

- `~/.loop-tools/packages` in `sandbox.read_home`. Loop makes the copies only when the sandbox can read this folder.
- `GIT_CONFIG_GLOBAL` in `sandbox.env`, with the path of the git config. `ios_ui_test` passes `-scmProvider system` to `xcodebuild`, so Xcode uses git with this config.

The agent gets the same git config, and this config has no name and no email. So `loop init` also writes `GIT_AUTHOR_NAME`, `GIT_AUTHOR_EMAIL`, `GIT_COMMITTER_NAME` and `GIT_COMMITTER_EMAIL` in `sandbox.env`, with the name and the email of your git config. If your git config has no name or no email, `loop init` writes these four lines as comments. Set them before the first run, because the commits of the agent need them.

Commit `Package.resolved` to git, so that Loop can copy the pinned commits. Loop does not copy private repositories, SSH URLs, package registries, or packages from other hosts. For the details, see [Swift packages from GitHub](self-hosting.md#swift-packages-from-github).

## Protected paths and `project.pbxproj`

When you turn on auto merge for an iOS project, `loop init` adds the iOS build and signing files to `auto_merge.extra_protected_paths`. These paths include `**/*.xcodeproj/`, `**/*.xcworkspace/`, `**/*.xctestplan`, `**/*.xcconfig`, `**/*.entitlements`, `**/*Info.plist`, `**/PrivacyInfo.xcprivacy`, `**/Package.swift`, `**/Package.resolved`, `**/project.yml`, `**/Podfile`, `**/Podfile.lock`, `**/Pods/`, `**/Carthage/`, and `**/fastlane/`.

If your project uses Xcode 16 file-system synchronized folders, the agent can add or rename Swift files without editing `project.pbxproj`. If your project uses classic Xcode groups, adding or renaming a Swift file edits `project.pbxproj`, so that change waits for `loop approve`.

## Mixed repositories

In some repositories, another build tool owns the main check. Examples are Kotlin Multiplatform, React Native, Flutter, and Gradle with an `ios/` folder. There, `loop init` keeps that tool as the main check. The last lines tell you that the main check does not build iOS. With auto merge, Loop also adds the iOS subfolder to `auto_merge.extra_protected_paths`. Any change inside the iOS folder then waits for your approval. `loop init` does this for each project type that it knows, such as Rust or Go. It also does this when it does not know the type.

## Limits

- **macOS and Xcode required.** `ios_ui_test` runs only on macOS with Xcode 16 or later and an installed iOS simulator runtime. On Linux, `loop init` writes a placeholder check.
- **Tests outside the scheme.** With no shared scheme, `loop init` takes each test target of the project as a test of the scheme. The automatic scheme of Xcode runs only the test targets that depend on its app. If the check says that no test ran, share the scheme in Xcode and add the test targets to its Test action. Then run `loop init --force`.
- **App extensions.** Apps with extensions run in `sandboxed` mode. Loop finds an extension in the `PlugIns` or `Extensions` folder of its app. In another place, the audit can refuse the extension.
- **Entitlements.** Loop builds with no code signing, so the app has no entitlements. An app that stops at launch without one, such as an App Group, cannot run its tests in this check.
- **Tuist and uncommitted Pods.** `loop init` writes a placeholder check when Tuist generates the project or when `Podfile` is present without committed `Pods/` and `.xcworkspace`.
- **A Swift package alone.** For a `Package.swift` with no Xcode project, the check is `swift test --disable-sandbox` in the closed check profile. This check needs no simulator. `loop init` does not turn on the package copies for it.
