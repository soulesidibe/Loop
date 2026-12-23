package loop.cli.starter

import loop.cli.InitCommandFixture
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.assertEquals

/** The files of a project and the check that `loop init` writes for them, for the tests of one project type. */
internal abstract class ProjectTypeFixture : InitCommandFixture() {
    protected fun file(
        path: String,
        text: String = "\n",
    ) = project.resolve(path).also { it.parent.createDirectories() }.writeText(text)

    /** The command written, or the placeholder's. */
    protected fun check(
        osName: String = MAC,
        toolPaths: Map<String, Path> = emptyMap(),
    ): String {
        val result = init("--force", "--yes", osName = osName, toolPaths = toolPaths)
        assertEquals(0, result.statusCode, result.output)
        assertLoads(osName)
        return checkNotNull(Regex("""run: "(.+)" }""").find(written())).groupValues[1]
    }
}
