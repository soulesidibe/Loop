package loop.cli

import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.parameters.options.multiple
import com.github.ajalt.clikt.parameters.options.option
import kotlinx.coroutines.runBlocking
import loop.core.broker.BrokerRequest
import loop.core.broker.BrokerTools
import loop.core.broker.BrokerUiTests
import loop.mcp.ToolReply
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * `loop tool run-ui-tests [--only-testing <id>]`: triggers the workflow's `ios_ui_test` check on the host over Loop's
 * broker without giving the sandboxed agent access to `CoreSimulatorService` or `simctl`.
 */
class ToolRunUiTestsCommand(
    private val host: Host,
) : GuardedCommand("run-ui-tests", host) {
    private val onlyTesting by option(
        "--only-testing",
        help = "Optional Xcode test identifier to run (repeatable, e.g. AppUITests/LoginTests/testSignIn)",
    ).multiple()

    override fun help(context: Context): String = "Run the workflow's iOS tests on an ephemeral simulator through Loop's broker"

    override fun body(scope: RedactorScope) {
        val tool = AttemptTool(NAME, host, scope) { echo(it, err = true) }
        val env = tool.env()
        val reply = runBlocking { tool.runUiTests(env, onlyTesting) }
        echo(reply.text)
        if (reply.isError) {
            throw com.github.ajalt.clikt.core
                .ProgramResult(AttemptTool.EXIT_FAILURE)
        }
    }

    private companion object {
        const val NAME = "run-ui-tests"
    }
}

/** Sends one `run_ui_tests` call to Loop's broker, waiting slightly past [BrokerUiTests.DEFAULT_WAIT_WINDOW]. */
internal suspend fun AttemptTool.runUiTests(
    env: AttemptTool.Env,
    onlyTesting: List<String> = emptyList(),
    timeout: Duration = UiTestTool.TIMEOUT,
): ToolReply =
    answer(
        env,
        BrokerRequest(
            token = "",
            tool = BrokerTools.RUN_UI_TESTS,
            onlyTesting = onlyTesting.ifEmpty { null },
        ),
        timeout,
        UiTestTool.LOST_REPLY,
    )

internal object UiTestTool {
    val TIMEOUT: Duration = BrokerUiTests.DEFAULT_WAIT_WINDOW + 20.seconds
    const val LOST_REPLY =
        "The test run may still be in progress on the host. Call run_ui_tests again with the same filters to poll it."
}
