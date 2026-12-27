package loop.cli

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Verifies that [LoopFixture] passes `java.io.tmpdir` as `TMPDIR` to spawned and in-process commands unless the caller
 * overrides it, so a stale `TMPDIR` never makes `loop run` fall back to `/tmp/loop`.
 */
class LoopFixtureTest {
    @TempDir
    lateinit var root: Path

    /** Not in [root]: `loop run` puts its broker socket here, and the path must fit the macOS cap in Loop's own check. */
    private val customTmp: Path = Files.createTempDirectory(ShortTemp.base, "lf").toRealPath()

    @AfterEach
    fun removeCustomTmp() {
        customTmp.toFile().deleteRecursively()
    }

    @Test
    fun `LoopFixture passes java io tmpdir as TMPDIR to spawned processes and honors explicit overrides`() {
        val fixture = LoopFixture(root)
        val defaultOut = root.resolve("default-tmpdir.txt")
        val overrideOut = root.resolve("override-tmpdir.txt")

        fixture.agentScript.writeText(
            """
            |#!/bin/sh
            |printf '%s' "${'$'}TMPDIR" > "${'$'}TEST_TMPDIR_OUT"
            |
            """.trimMargin(),
        )
        Files.setPosixFilePermissions(fixture.agentScript, PosixFilePermissions.fromString("rwxr-xr-x"))
        fixture.writeWorkflow(extra = "agent:\n  env_allow: [TEST_TMPDIR_OUT]\n")
        fixture.issue("t-1")

        val defaultRun =
            fixture.loop(
                "run",
                fixture.workflow.toString(),
                "--once",
                env = mapOf("TEST_TMPDIR_OUT" to defaultOut.toString()),
            )
        assertEquals(0, defaultRun.exitCode, defaultRun.toString())
        assertEquals(System.getProperty("java.io.tmpdir"), defaultOut.readText())

        fixture.issue("t-2")
        val overrideRun =
            fixture.loop(
                "run",
                fixture.workflow.toString(),
                "--once",
                env = mapOf("TEST_TMPDIR_OUT" to overrideOut.toString(), "TMPDIR" to customTmp.toString()),
            )
        assertEquals(0, overrideRun.exitCode, overrideRun.toString())
        assertEquals(customTmp.toString(), overrideOut.readText())
    }
}
