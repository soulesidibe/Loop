package loop.runner.codex

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import loop.runner.process.ProcessGroupLauncher
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.createTempDirectory
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Loop-160: a `release_resource` call waits for the broker and the resource's read only check, up to 120 s in
 * `loop tool`, so the Codex runner gives it a timeout of its own above that wait, and keeps the shorter one for the
 * other tools.
 *
 * m5-32: a new `request_approval` answers once `loop run` told the human, its `on_human_needed` hook included, up to
 * 120 s in `loop tool`, so it gets a timeout of its own too, and its timeout says the request stands and a repeat call
 * with the same action only polls it.
 */
class LoopToolCallTimeoutTest {
    private val root: Path = createTempDirectory("loop-tool-call-timeout")

    /** A launcher that answers nothing for [sleepSeconds], then exits. */
    private fun launcher(sleepSeconds: Int): Path {
        val script = root.resolve("loop")
        script.writeText("#!/bin/sh\nsleep $sleepSeconds\n")
        Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwx------"))
        return script
    }

    private fun call(
        tool: String,
        launcher: Path,
        approvalTimeout: Duration = 10.seconds,
    ): LoopToolCall.Reply =
        runBlocking {
            val scope = CoroutineScope(Dispatchers.IO)
            val runner =
                LoopToolCall(
                    launcher,
                    scope,
                    ProcessGroupLauncher()::launch,
                    "test",
                    timeout = 300.milliseconds,
                    releaseTimeout = 10.seconds,
                    approvalTimeout = approvalTimeout,
                )
            runner.call(runner.start(root, emptyMap()), tool, buildJsonObject {}).also { scope.cancel() }
        }

    @Test
    fun `the release wait has a timeout of its own, so a slow release check is not cut at the timeout of the other tools`() {
        val reply = call(LoopClientTools.RELEASE_RESOURCE, launcher(sleepSeconds = 1))

        assertFalse(reply.success)
        assertFalse("did not answer within" in reply.text, reply.text)
    }

    @Test
    fun `the other tools keep the shorter timeout`() {
        val reply = call("comment", launcher(sleepSeconds = 1))

        assertFalse(reply.success)
        assertTrue("did not answer within 0 s" in reply.text, reply.text)
    }

    @Test
    fun `the release timeout covers the 120 s release wait of loop tool, its start included`() {
        assertTrue(LoopToolCall.RELEASE_TIMEOUT > 120.seconds, "${LoopToolCall.RELEASE_TIMEOUT}")
        assertTrue(LoopToolCall.TIMEOUT < LoopToolCall.RELEASE_TIMEOUT)
    }

    @Test
    fun `m5-32 a request_approval slow with its notice is not cut at the timeout of the other tools`() {
        val reply = call(LoopClientTools.REQUEST_APPROVAL, launcher(sleepSeconds = 1))

        assertFalse(reply.success)
        assertFalse("did not answer within" in reply.text, reply.text)
    }

    @Test
    fun `m5-32 a request_approval past its own timeout says the request stands and a repeat call only polls`() {
        val reply = call(LoopClientTools.REQUEST_APPROVAL, launcher(sleepSeconds = 2), approvalTimeout = 300.milliseconds)

        assertFalse(reply.success)
        assertEquals(
            "Loop could not run request_approval: loop tool mcp did not answer within 0 s. A request Loop recorded stands, " +
                "and calling request_approval again with the same action only polls it, so it never asks twice.",
            reply.text,
        )
    }

    @Test
    fun `m5-32 the approval timeout covers the 120 s approval wait of loop tool, its start included`() {
        assertTrue(LoopToolCall.APPROVAL_TIMEOUT > 120.seconds, "${LoopToolCall.APPROVAL_TIMEOUT}")
        assertTrue(LoopToolCall.TIMEOUT < LoopToolCall.APPROVAL_TIMEOUT)
    }
}
