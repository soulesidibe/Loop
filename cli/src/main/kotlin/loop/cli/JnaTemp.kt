package loop.cli

import java.io.File

/** The system property naming the folder JNA unpacks its native library into. */
internal const val JNA_TMPDIR = "jna.tmpdir"

/**
 * The folder JNA should unpack its native library into (Loop-416): `jna` in `TMPDIR`, or null to leave JNA as it is,
 * when [jnaTmpdir] is already set or [env] has no `TMPDIR`. On Java 21 Mordant's FFM backend declines the runtime and
 * Mordant loads JNA. Left alone, JNA unpacks into `~/Library/Caches/JNA/temp`, which every Seatbelt profile closes, falls
 * back to `java.io.tmpdir`, lists it, slow on a crowded user temporary folder, and warns on stderr with a stack trace
 * where that folder is not writable, as under the reviewer's profile. Every sandboxed process gets the attempt's own
 * temporary folder as `TMPDIR`, writable in every profile, and a terminal gets the user's.
 */
internal fun jnaTempDir(
    env: Map<String, String>,
    jnaTmpdir: String?,
): String? {
    if (jnaTmpdir != null) return null
    val temp = env["TMPDIR"]?.takeIf { it.isNotBlank() } ?: return null
    return File(temp, "jna").path
}

/** Sets [JNA_TMPDIR] from [jnaTempDir], before anything prints through Clikt and Mordant loads JNA. */
internal fun configureJnaTempDir(env: Map<String, String>) {
    jnaTempDir(env, System.getProperty(JNA_TMPDIR))?.let { System.setProperty(JNA_TMPDIR, it) }
}
