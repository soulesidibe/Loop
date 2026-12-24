package loop.core.verify

import loop.core.workflow.CheckConfig
import java.nio.file.Path

/**
 * Runs one build command (`xcodebuild build-for-testing`) inside Loop's closed Seatbelt check profile, with
 * `resource = null` so `CoreSimulatorService` and `simctl` are never reachable during the build.
 */
fun interface ClosedBuildRunner {
    suspend fun run(
        argv: List<String>,
        cwd: Path,
        env: Map<String, String>,
        timeoutMs: Long,
    ): CheckResult
}

/**
 * Seam for executing [CheckConfig.IosUiTest] checks without coupling `spec-core` to `plugins:resource-ios`.
 *
 * Implementations call [closedBuild] for Step 1 (`xcodebuild build-for-testing`), stage and confine binaries on the
 * host when `sandbox_mode: sandboxed`, and run `xcodebuild test-without-building` on an ephemeral simulator.
 */
fun interface IosUiTestRunner {
    suspend fun run(
        check: CheckConfig.IosUiTest,
        workspace: Path,
        env: Map<String, String>,
        closedBuild: ClosedBuildRunner,
    ): CheckResult
}
