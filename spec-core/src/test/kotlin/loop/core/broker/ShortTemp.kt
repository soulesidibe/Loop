package loop.core.broker

import java.nio.file.Files
import java.nio.file.Path

/**
 * A short folder for Unix socket paths: `/tmp`, or the JVM's temporary folder when `/tmp` cannot be written, as inside
 * Loop's own check sandbox, where the JVM's temporary folder is the check's own short folder.
 */
internal object ShortTemp {
    val base: Path by lazy {
        runCatching {
            Files.delete(Files.createTempDirectory(Path.of("/tmp"), "lp"))
            Path.of("/tmp")
        }.getOrElse { Path.of(System.getProperty("java.io.tmpdir")) }
    }
}
