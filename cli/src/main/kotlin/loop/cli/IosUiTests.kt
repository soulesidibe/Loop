package loop.cli

import loop.core.sandbox.CheckDenials
import loop.core.verify.CheckResult
import loop.core.verify.IosUiTestRunner
import loop.core.workflow.IosSandboxMode
import loop.resource.ios.ClosedBuildExecutor
import loop.resource.ios.ConfinedIosTestRunner
import loop.resource.ios.IosBuildOutcome
import loop.resource.ios.IosTestSpec

/**
 * Adapts [ConfinedIosTestRunner] (from `:plugins:resource-ios`) to `spec-core`'s [IosUiTestRunner], delegating Step 1
 * (`xcodebuild build-for-testing`) back to `CoreCheckRunner`'s closed check sandbox (`resource = null`).
 */
internal fun iosUiTestRunnerOf(host: Host): IosUiTestRunner {
    val runner =
        ConfinedIosTestRunner(hostHome = host.home, hostEnv = host.rawEnv, hidden = listOf(host.loopHome, host.keychain.file))
    return IosUiTestRunner { check, workspace, env, closedBuild ->
        val spec =
            IosTestSpec(
                project = check.project,
                workspace = check.workspace,
                scheme = check.scheme,
                testPlan = check.testPlan,
                sandboxed = check.sandboxMode == IosSandboxMode.Sandboxed,
                deviceType = check.deviceType,
                runtime = check.runtime,
                onlyTesting = check.onlyTesting,
                allowLocalhost = check.allowLocalhost,
                timeoutMs = check.timeoutMs,
            )
        var buildDenials: CheckDenials? = null
        val buildExecutor =
            ClosedBuildExecutor { argv, cwd, buildEnv, timeoutMs ->
                val result = closedBuild.run(argv, cwd, buildEnv, timeoutMs)
                buildDenials = result.sandbox
                IosBuildOutcome(result.exitCode, result.output, result.timedOut, result.startError)
            }
        val outcome = runner.run(spec, workspace, env, buildExecutor)
        CheckResult(
            exitCode = outcome.exitCode,
            timedOut = outcome.timedOut,
            durationMs = outcome.durationMs,
            output = outcome.output,
            startError = outcome.startError,
            sandbox = buildDenials,
        )
    }
}
