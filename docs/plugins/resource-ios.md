# `ios-simulator` resource provider profile

The iOS simulator provider makes each resource of kind `ios-simulator` a self managed simulator: Loop creates it, or clones it from a base, boots it and waits for it when the resource is granted, then shuts it down and deletes it when the resource is released. The agent gets its UDID and installs and launches the app itself. This page is its plugin profile, the keys, defaults, limits and timeouts plan section 12 asks every plugin to publish. The implementation is `IosSimulatorProvider` in `plugins/resource-ios` (`loop.resource.ios`), registered in `META-INF/services/loop.api.ResourceProvider`.

Written 2026-11-25 in issue m4-27, the checks under a sandbox added in m5-26. Terms follow [`CONTEXT.md`](../../CONTEXT.md); Loop's readings of the spec are in [`spec-decisions.md`](../spec-decisions.md), this provider's in [iOS simulator provider](../spec-decisions.md#ios-simulator-provider-extension-m4-27).

## Contents

1. [Configuration](#configuration)
2. [Profile](#profile)
3. [Checks of the settings](#checks-of-the-settings)
4. [How it runs](#how-it-runs)
5. [Checks under a sandbox](#checks-under-a-sandbox)
6. [Limits](#limits)

## Configuration

An entry of `resources:` in `WORKFLOW.md` with `kind: ios-simulator` selects it. Its settings are the entry's `provider` map, either a device type with an optional runtime:

```yaml
resources:
  - kind: ios-simulator
    id: iphone-16
    can: [ui tests, deep links]
    cannot: [push notifications]
    provider:
      device_type: iPhone 16
      runtime: iOS 18.2
```

or a base simulator to clone, by name or UDID, which Loop never boots, changes or deletes:

```yaml
resources:
  - kind: ios-simulator
    id: iphone-seeded
    provider:
      base: Pilot base iPhone
      prepare_timeout_seconds: 600
```

The device type and the runtime are the names or identifiers `xcrun simctl list devicetypes` and `xcrun simctl list runtimes` print. A base must be shut down when it is cloned.

## Profile

| Key | Type | Required or default | Secret | Limits |
|---|---|---|---|---|
| `resources[].provider.device_type` | string | required unless `base` is set | no | none |
| `resources[].provider.runtime` | string | none, the newest runtime for the device type, as `simctl create` picks it | no | none |
| `resources[].provider.base` | string | none | no | none |
| `resources[].provider.prepare_timeout_seconds` | integer | 300 | no | 1 to 3600 |
| `resources[].provider.derived_data_path` | string | none | no | no `..` segment, `~/` or no `~` at all |

The provider has no secret. Set exactly one of `device_type` and `base`, and `runtime` only with `device_type`: a clone keeps the runtime of its base. `derived_data_path` is the check's, never the simulator's: the folder its checks pass to `-derivedDataPath`, which a sandboxed check may write ([checks under a sandbox](#checks-under-a-sandbox)).

## Checks of the settings

The provider checks the `provider` map when it prepares the resource, before any `xcrun` call, so a wrong setting is a failed prepare, the `prepare_failed` answer of `request_resource`, which names the resource and the key:

| Problem | Message |
|---|---|
| neither `device_type` nor `base` | `iphone-16 needs provider.device_type, such as "iPhone 16", or provider.base, a simulator to clone` |
| both `device_type` and `base` | `iphone-16 sets both provider.device_type and provider.base, keep one` |
| `runtime` with `base` | `iphone-16 sets provider.runtime with provider.base, a clone keeps the runtime of its base` |
| a key the profile does not list | `provider.<key> of iphone-16 is not a key of the ios-simulator provider, use one of device_type, runtime, base, prepare_timeout_seconds, derived_data_path` |
| a timeout out of its limits | `provider.prepare_timeout_seconds of iphone-16 must be an integer from 1 to 3600, not "0"` |
| a base not on the machine | `the base simulator "Pilot base iPhone" of iphone-16 is not on the machine` |
| a base not shut down | `the base simulator Pilot base iPhone (<udid>) of iphone-16 is Booted, a clone needs it shut down` |

A wrong `derived_data_path` is found when a check holding the resource starts under a sandbox, and that check could not run, with the message:

| Problem | Message |
|---|---|
| a `..` segment, which could climb into another workspace | `provider.derived_data_path of iphone-16 holds a .. segment, name the folder without one, not "../Loop-140/DerivedData"` |
| `~user` | `provider.derived_data_path of iphone-16 starts with ~ but not ~/, name the owner's home as ~/ or the folder in full, not "~other/DerivedData"` |

The preflight of `WORKFLOW.md` only checks that `provider` is a map of scalars (`resources[0].provider must be a map`, `resources[0].provider.runtime must be a string`).

## How it runs

Every call runs in `loop run`, so a booted simulator is a child of the run, never of the agent's tool process.

- **prepare.** Lists the simulators, deletes a stale one of the same resource, such as the one a prepare of the same attempt made before its outcome was lost, then runs `xcrun simctl create <name> <device_type> [<runtime>]`, or `xcrun simctl clone <base udid> <name>`, then `xcrun simctl boot <udid>` and `xcrun simctl bootstatus <udid> -b`, then reads the test runner's socket with `xcrun simctl getenv <udid> TESTMANAGERD_SIM_SOCK` for the checks under a sandbox, and returns `{"udid": "<udid>"}`. The agent reads it in the `granted` answer of `request_resource`, and a check holding the resource gets it as `LOOP_RESOURCE_UDID`.
- **release.** Shuts the simulator down, unless it is already, and deletes it.
- **The read only check.** After each release the provider reports a simulator of the resource still on the machine and, for a clone, a base that is gone or not shut down. Release never boots or shuts down the base, so a base a holder left booted is reported and the resource is marked dirty.
- **recover.** At the startup of `loop run`, deletes the simulators of the provider's name whose resource no live `ios-simulator` lock holds, and leaves every other simulator alone. On a host with no `xcrun` on the `PATH` it does nothing.
- **Names.** The simulator is named `loop-sim-<resource id>-<pid>@<attempt>`, the pid of the `loop run` that prepared it and the attempt that holds the lock, which `prepare` receives since bl-208, each character of it but a letter, a digit, `.`, `_` and `-` replaced by `_`, such as `loop-sim-iphone-16-4242@check-1f0e`. The provider only shuts down or deletes a simulator of that shape whose process is the current one or no longer alive, so a run of another Loop home of the machine, such as one of Loop's own tests, never removes the simulator of a live run, and a simulator a person made, whatever its name, is never touched.
- **Environment.** `xcrun` is the one on the `PATH` of `loop run`, run with the environment of `loop run`, in its own process group through the shared launcher of `plugins/runner-process`, which needs `perl` on the `PATH`.

## Checks under a sandbox

Under `sandbox: { kind: seatbelt }` a `command` check runs in the check profile of m5-23 ([check and holdout profiles](../spec-decisions.md#check-and-holdout-profiles-extension-m5-23)), which keeps the home folder closed and denies almost every mach service. A check that declares `resource: ios-simulator` gets what this provider declares for it on top (`IosSimulatorProvider.sandboxNeeds`), and a check holding no simulator gets none of it. The provider answers with no `xcrun` call, from the workflow's entries and what `prepare` read. Since the lock picks the entry, a check gets what every `ios-simulator` entry of `resources:` declares.

- **The mach services.** The 34 that `xcodebuild`, SwiftPM and `simctl` looked up in the m5-05 spike ([finding 5](https://github.com/soulesidibe/Loop/issues/118#issuecomment-7362208315)), `com.apple.CoreSimulator.CoreSimulatorService`, `com.apple.testmanagerd.control` and the two `com.apple.dt.instruments` services among them, then `com.apple.CoreSimulator.SimLaunchHost-x86_64`, the Intel name of the spike's `SimLaunchHost-arm64`. The list is `IosSimulatorProvider.CHECK_MACH_SERVICES`.
- **The folders it writes.** SwiftPM's cache, `~/Library/Caches/org.swift.swiftpm`, which `xcodebuild` writes its manifest cache to whatever its flags, and the entry's `derived_data_path`. Loop makes each before the profile and pins it like the workspace, so no check swaps one for a link that the next profile would follow. A folder inside one the check already writes, the workspace, its temporary folder, the user temporary and cache folders or `sandbox.writable`, gets no rule of its own.
- **What `xcodebuild test` needs of the booted simulator.** The test runner's Unix socket, which launchd_sim makes at boot under `/private/var/tmp/com.apple.launchd.<random>/` and `prepare` reads, by its literal path; a pseudo terminal (`/dev/ptmx` and only the `/dev/ttys*` devices carrying the sandbox's own `com.apple.sandbox.pty` extension, narrowed in #405 and verified with `xcodebuild test` on a booted simulator); and the information of and signals to processes outside the profile, since `xcodebuild` watches and stops the test host launchd_sim starts. Found by running the spike's pass one again on an app with a test target and a booted iOS 27 simulator: without them `xcodebuild test` fails, with them it passes. When `prepare` cannot read the socket the simulator is still granted, and a test run reports the denied connect.

### The workflow

Name the DerivedData path in the entry, and pass the same path and the flags that turn off Xcode's and SwiftPM's own sandboxes, which fail nested in Loop's, on every `xcodebuild` call of a check:

```yaml
sandbox:
  kind: seatbelt
resources:
  - kind: ios-simulator
    id: iphone-16
    provider:
      device_type: iPhone 16
      derived_data_path: .build/DerivedData
```

```sh
xcodebuild test -scheme App -destination "id=$LOOP_RESOURCE_UDID" \
  -derivedDataPath .build/DerivedData \
  -IDEPackageSupportDisableManifestSandbox=YES \
  -IDEPackageSupportDisablePluginExecutionSandbox=YES
```

`swift build` and `swift test` take `--disable-sandbox` for the same reason. A cache a check writes outside these folders goes in `sandbox.writable`.

- **Use a per workspace DerivedData path.** A relative `derived_data_path` resolves against each check's workspace, so two attempts in parallel never build into one folder and a check never writes a folder another attempt reads. Keep it out of the diff with `.gitignore`. A `~/` path, such as Xcode's default `~/Library/Developer/Xcode/DerivedData`, is shared by every attempt of the machine: one attempt's build can then change what the next one runs. The profile reads no other DerivedData folder, so a build that leaves out `-derivedDataPath` fails on Xcode's default.
- **Denials it tolerates.** `job-creation`, which `xcodebuild` asks for and the check profile refuses with `appleevent-send` and `lsopen`, and reads of `~/Library/Developer` files Xcode looks for, such as `XcodeToMetalToolchainIndexMapping.plist`. Both appear as `sandbox_denied` and the build passes.

### What stays outside the profile

- **The simulator.** CoreSimulator starts and runs it, outside every profile. `prepare`, `release`, the read only check and `recover` run in `loop run`, unsandboxed (m4-25).
- **An agent granted a simulator through `request_resource`** cannot use it from its own process under `seatbelt`: the agent's profile gets none of the above. Only a check holding the resource does.
- **A holdout check** with `resource: ios-simulator` gets the holdout profile with the same additions, and the same cost.

### The cost of this profile

The check must look up `com.apple.CoreSimulator.CoreSimulatorService`, and `xcrun simctl spawn <udid> <host binary>` asks CoreSimulator to run any host command, with no dialog, outside the profile. So the commands an iOS check runs, the agent's build scripts and tests included, are not inside the boundary: they run outside every rule of the profile, so they can read, write and run anything as the owner. They can read the holdout folder, `~/.ssh`, `~/.config/gh` and Loop's keychain file. The access to processes outside the profile adds nothing to that: `simctl spawn` can already signal them. Running only the simulator steps host side would not close it, since the app and the test bundle are agent written. How to close it is open question 11 of the M5 spec, not decided. Until it is, a kind whose checks hold an iOS simulator is not sandboxed against the agent's code in any sense that matters for secrets, whatever `sandbox.kind` says.

Because those checks run outside the sandbox, `policy: auto` never merges when any visible or holdout check holds `resource: ios-simulator`. The auto merge gate fails the `unconfined_simulator` condition and falls back to human approval with the reason in the comment.

## Limits

- **Timeouts.** The create or clone, the boot and the wait for the boot share `prepare_timeout_seconds`, 300 seconds by default. Every other `xcrun` call, the list, the shutdown and the delete, has 60 seconds. A call past its timeout has its process group killed and fails with `xcrun simctl bootstatus <udid> -b timed out after 5m`; a call that exits other than 0 fails with the command, its exit code and its last line of stderr, such as `xcrun simctl create loop-sim-iphone-16-4242@a-1 "iPhone 16" "iOS 18.2" exited 3: ...`.
- **How many.** Loop lends at most 2 self managed iOS simulators at once across the machine, the `ios-simulator` pool of [the resource limits](../spec-decisions.md#resource-limits-the-read-only-check-after-release-and-resources-for-checks-extension-m4-26). More entries are valid and wait their turn.
- **Pid reuse.** A simulator whose `loop run` died while its pid went to another live process is kept until a later `recover` finds the pid free.
- **macOS only.** Simulators need Xcode. On another host `recover` does nothing, and a prepare fails with the exit code of the missing `xcrun`.
- **Proof.** The tests run against a fake `xcrun` script (`src/test/resources/fake-xcrun/xcrun`) that records its arguments and answers like `simctl`. The real proof is the pilot app wave of m4-43. Under a sandbox, `loop.cli.IosCheckSeatbeltTest` runs a fake `xcrun` as a check under the real check profile with `sandbox-exec`: it writes its DerivedData path and SwiftPM's cache, and a write to another workspace's DerivedData folder or a folder of the home fails. `loop.cli.IosCheckSimctlTest` runs the real `simctl` under the same profile, and is denied CoreSimulator without the resource; it reaches CoreSimulator, so it is not a `*SeatbeltTest` and runs in the nightly simulator workflow, not per push.
