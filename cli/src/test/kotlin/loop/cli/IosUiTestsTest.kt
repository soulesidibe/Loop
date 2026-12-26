package loop.cli

import kotlinx.coroutines.runBlocking
import loop.core.verify.CheckResult
import loop.core.workflow.CheckConfig
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals

class IosUiTestsTest {
    @TempDir
    lateinit var root: Path

    @Test
    fun `the build gets the scheme and the test plan of the check`() {
        val check = CheckConfig.IosUiTest(project = "App.xcodeproj", scheme = "App", testPlan = "Smoke tests")
        val runner = iosUiTestRunnerOf(Host(env = emptyMap(), launcherProperty = null, userHome = root.toString()))
        val builds = mutableListOf<List<String>>()

        runBlocking {
            runner.run(check, root, emptyMap()) { argv, _, _, _ ->
                builds += argv
                CheckResult(exitCode = 65, timedOut = false, durationMs = 1, output = "failed")
            }
        }

        val argv = builds.single()
        assertEquals("App", argv[argv.indexOf("-scheme") + 1])
        assertEquals("Smoke tests", argv[argv.indexOf("-testPlan") + 1])
    }
}
