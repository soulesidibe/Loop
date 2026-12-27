package loop.buildlogic

import loop.buildlogic.testtemp.TestRunFolder
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.logging.Logging
import org.gradle.api.services.BuildService
import org.gradle.api.services.BuildServiceParameters
import java.io.IOException
import java.nio.file.Path

/**
 * The [TestRunFolder] of a build, made when its first test task starts and deleted when the build ends, after a failure
 * too. One service for all modules, so one folder for each run.
 */
abstract class TestRunFolderService :
    BuildService<TestRunFolderService.Parameters>,
    AutoCloseable {
    interface Parameters : BuildServiceParameters {
        val records: DirectoryProperty
    }

    private val run =
        lazy {
            // The environment of this build, not of the build that wrote the configuration cache.
            TestRunFolder.open(TestRunFolder.base(System.getenv("TMPDIR")), parameters.records.get().asFile.toPath())
        }

    val path: Path get() = run.value.path

    /** A folder that cannot be deleted does not fail the build: its record stays, and the next run tries again. */
    override fun close() {
        if (!run.isInitialized()) return
        try {
            run.value.close()
        } catch (e: IOException) {
            Logging.getLogger(TestRunFolderService::class.java).warn("the temporary folder {} of the tests stays: {}", path, e.toString())
        }
    }
}
