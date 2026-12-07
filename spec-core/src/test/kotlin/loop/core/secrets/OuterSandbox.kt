package loop.core.secrets

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit

/**
 * Whether this JVM runs inside an outer Seatbelt sandbox, Loop's own check profile for example, where `sandbox-exec`
 * cannot apply a profile and the keychain server, `com.apple.SecurityServer`, is out of reach.
 */
internal object OuterSandbox {
    val inside: Boolean by lazy {
        val exec = Path.of("/usr/bin/sandbox-exec")
        if (!Files.isExecutable(exec)) return@lazy false
        val process = ProcessBuilder(exec.toString(), "-p", "(version 1)(allow default)", "/usr/bin/true").redirectErrorStream(true).start()
        val said = process.inputStream.readAllBytes().decodeToString()
        process.waitFor(30, TimeUnit.SECONDS) && process.exitValue() != 0 && "sandbox_apply: Operation not permitted" in said
    }
}
