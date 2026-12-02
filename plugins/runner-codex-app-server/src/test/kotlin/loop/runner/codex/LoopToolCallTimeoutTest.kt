package loop.runner.codex

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.createTempDirectory
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Loop-160: a `release_resource` call waits for the broker and the resource's read only check, up to 120 s in
 * `loop tool`, so the Codex runner gives it a timeout of its own above that wait, and keeps the shorter one for the
 * other tools.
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
    ): LoopToolCall.Reply =
        runBlocking {
            LoopToolCall(launcher, "test", timeout = 300.milliseconds, releaseTimeout = 10.seconds)
                .call(tool, buildJsonObject {}, root, emptyMap())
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
}
