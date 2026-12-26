package loop.resource.ios

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.setPosixFilePermissions
import kotlin.io.path.writeText

/** Whether this process can confine another: not off macOS, nor in a sandbox, such as that of one of Loop's own checks. */
internal val canConfine: Boolean by lazy {
    runCatching {
        ProcessBuilder("${BuildProducts.SANDBOX_EXEC}", "-p", "(version 1)(allow default)", "/usr/bin/true").start().waitFor() == 0
    }.getOrDefault(false)
}

/** The real `sandbox-exec`, else a script in [folder] that only runs the command, for the tests of other things. */
internal fun testSandboxExec(folder: Path): Path {
    if (canConfine) return BuildProducts.SANDBOX_EXEC
    val script = folder.resolve("sandbox-exec")
    if (!Files.exists(script)) {
        script.writeText("#!/bin/sh\nwhile [ \"\$1\" != \"-p\" ]; do shift; done\nshift 2\nexec \"\$@\"\n")
        script.setPosixFilePermissions(PosixFilePermissions.fromString("rwxr-xr-x"))
    }
    return script
}
