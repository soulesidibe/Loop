package loop.runner.process

import java.io.File
import java.nio.file.Files
import java.nio.file.Path

private const val PATH_ENV = "PATH"

/**
 * Resolves [program] as the spawned process will find it in [cwd] with [env]'s `PATH`: a path with `/` is resolved
 * against [cwd], and a bare name is looked up across absolute entries of `env["PATH"]`. Returns both the matched path
 * and its `toRealPath()` (deduplicated) so a symlinked binary and its target are both allowed, or an empty list when no
 * executable regular file matches.
 */
fun resolveExecutable(
    program: String,
    env: Map<String, String>,
    cwd: Path,
): List<Path> {
    if (program.isBlank()) return emptyList()
    val runnable = { path: Path -> Files.isRegularFile(path) && Files.isExecutable(path) }
    val found =
        if ('/' in program) {
            runCatching { cwd.resolve(program).toAbsolutePath().normalize() }.getOrNull()?.takeIf(runnable)
        } else {
            env[PATH_ENV]
                .orEmpty()
                .split(File.pathSeparatorChar)
                .asSequence()
                .filter { it.isNotEmpty() }
                .mapNotNull { dir -> runCatching { Path.of(dir) }.getOrNull()?.takeIf { it.isAbsolute } }
                .firstNotNullOfOrNull { dir ->
                    runCatching { dir.resolve(program).normalize() }.getOrNull()?.takeIf(runnable)
                }
        } ?: return emptyList()
    val real = runCatching { found.toRealPath() }.getOrNull()
    return listOfNotNull(found, real).distinct()
}
