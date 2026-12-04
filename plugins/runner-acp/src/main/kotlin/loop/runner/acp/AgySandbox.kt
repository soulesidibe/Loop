package loop.runner.acp

import loop.api.AttemptContext
import loop.api.RunnerEvent
import loop.api.RunnerProcess
import loop.api.RunnerSandbox
import loop.api.SandboxNeeds
import loop.api.SessionId
import loop.api.TurnId
import loop.runner.process.ProcessEvent
import loop.runner.process.SandboxLaunch
import java.io.IOException
import java.io.UncheckedIOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.SecureDirectoryStream
import java.nio.file.attribute.BasicFileAttributeView
import java.nio.file.attribute.PosixFilePermissions

/**
 * How `agy acp` runs in the host's sandbox (m5-22a): every process of a session, or of the Gemini merge risk reviewer,
 * starts wrapped by [runnerSandbox] in the agent's profile, or in the reviewer's read only one for a [reviewer] session.
 *
 * What the runtime needs ([needs]): the attempt's own `--gemini-dir` ([AgyIsolationDir]) is its home, readable and
 * writable, an exception to the deny on `LOOP_HOME` that holds it, so the `agy/` root and the folders of the other
 * attempts stay denied. Nothing else of the home folder is writable, `~/.gemini` included. The folder is per attempt:
 * a later attempt of the same issue loads a session from it only after [AgyIsolationDir.checkBeforeLoad], which
 * refuses anything `agy` and Loop do not write there, hooks and MCP servers included, and rewrites its settings.
 *
 * Each process also gets a temporary folder of its own ([Process.temp]), `loop-agy-<pid>-` in the host's temporary
 * folder, `<pid>` Loop's, so under the `loop` prefix every profile denies but the attempt's own. It is removed when the
 * process ends, without following the links the process may have planted there ([Process.delete]), and the folders of a
 * Loop process that died before are swept when a runner starts ([sweepStale]).
 *
 * `agy acp --sandbox` is dropped under `kind: seatbelt` ([dropsAgySandbox]): it applies a Seatbelt profile of its own,
 * which fails nested in Loop's (the m5-05 spike's finding 1, the spec's open question 3).
 */
internal class AgySandbox(
    private val runnerSandbox: RunnerSandbox,
    private val reviewer: Boolean,
    /** Where the temporary folders go, the host's temporary folder. */
    private val tempRoot: Path = Path.of(System.getProperty("java.io.tmpdir")),
) {
    /** The temporary folder of one process, given as `TMPDIR`. */
    class Process(
        val temp: Path,
    ) {
        /**
         * Removes the folder without following a link: the process can write there, so a link it planted is removed,
         * never what it points to, and a link in place of the folder itself is refused, only the link removed. Null when
         * done, else why it could not.
         */
        fun delete(): String? = deleteTree(temp, "could not remove the temporary folder $temp")
    }

    /** True when `--sandbox` is left out of `agy acp`: under Seatbelt, where agy's own profile fails nested. */
    val dropsAgySandbox: Boolean get() = runnerSandbox.sandbox.kind == SEATBELT

    /** A fresh temporary folder for one process, mode 0700, named after this Loop process (see [sweepStale]). */
    fun process(): Process =
        Process(
            Files.createTempDirectory(
                tempRoot,
                "$TEMP_PREFIX${ProcessHandle.current().pid()}-",
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString(FOLDER_MODE)),
            ),
        )

    /** Removes the temporary folders that dead Loop processes left in [tempRoot]; why some could not go. */
    fun sweepStale(): List<String> = sweepStale(tempRoot)

    /**
     * The environment of a process of [ctx] in [process], from the agent environment [env]: what the host's sandbox adds
     * for an agent ([RunnerSandbox.environment], `TMPDIR` among it), and only `TMPDIR` for the reviewer.
     */
    fun environment(
        ctx: AttemptContext,
        env: Map<String, String>,
        process: Process,
    ): Map<String, String> =
        if (reviewer) {
            env + (TMPDIR to process.temp.toString())
        } else {
            runnerSandbox.environment(ctx, env, process.temp)
        }

    /**
     * The launch of a process of [ctx] in [process] whose `--gemini-dir` is [geminiDir], null for an ACP agent of
     * another preset, which declares no needs: the agent's profile, or the reviewer's in the workspace. Throws when the
     * profile cannot be built.
     */
    fun launch(
        ctx: AttemptContext,
        process: Process,
        geminiDir: Path?,
    ): SandboxLaunch {
        val declared = RunnerProcess(process.temp, geminiDir?.let(::needs) ?: SandboxNeeds.NONE)
        val profile = if (reviewer) runnerSandbox.reviewer(ctx.workspace, declared) else runnerSandbox.agent(ctx, declared)
        return SandboxLaunch(runnerSandbox.sandbox, profile)
    }

    companion object {
        /** The `sandbox.kind` of macOS Seatbelt. */
        const val SEATBELT = "seatbelt"

        /** Under the `loop` prefix that every profile denies, but the attempt's own temporary folder. */
        const val TEMP_PREFIX = "loop-agy-"

        /**
         * The hosts `agy` reaches, declared for the proxy (m5-33): its model API, `cloudcode-pa.googleapis.com`, which
         * its quota errors name, and Google's token endpoint, `oauth2.googleapis.com`, which a refresh of its login calls.
         */
        val HOSTS: List<String> = listOf("cloudcode-pa.googleapis.com", "oauth2.googleapis.com")

        /**
         * Removes the temporary folders of `agy` processes in [tempRoot] whose Loop process, the PID after
         * [TEMP_PREFIX] in the name, is no longer alive, or whose name holds none, so a crash leaves none behind for
         * long. Never follows a link: a link with that name is left alone. Why some could not go.
         */
        fun sweepStale(
            tempRoot: Path,
            isPidAlive: (Long) -> Boolean = { pid -> ProcessHandle.of(pid).map { it.isAlive }.orElse(false) },
        ): List<String> {
            val stale =
                try {
                    Files.newDirectoryStream(tempRoot, "$TEMP_PREFIX*").use { entries ->
                        entries.filter { Files.isDirectory(it, LinkOption.NOFOLLOW_LINKS) }.filter { folder ->
                            val pid =
                                folder.fileName
                                    .toString()
                                    .removePrefix(TEMP_PREFIX)
                                    .substringBefore('-', "")
                            pid.toLongOrNull()?.let { !isPidAlive(it) } ?: true
                        }
                    }
                } catch (e: IOException) {
                    return listOf("could not list $tempRoot: ${e.message}")
                }
            return stale.mapNotNull { deleteTree(it, "could not remove the stale temporary folder $it") }
        }

        /**
         * Removes [dir] and what it holds without following a link, through a [SecureDirectoryStream] where the
         * platform has one, so a folder swapped for a link during the walk is not entered either. A link in place of
         * [dir] is removed alone and reported. Null when done, else why not, after [prefix].
         */
        internal fun deleteTree(
            dir: Path,
            prefix: String,
        ): String? {
            val absolute = dir.toAbsolutePath()
            return try {
                if (!Files.exists(absolute, LinkOption.NOFOLLOW_LINKS)) return null
                if (Files.isSymbolicLink(absolute)) {
                    Files.deleteIfExists(absolute)
                    return "$prefix: it is a link, only the link was removed"
                }
                val parent = absolute.parent ?: return "$prefix: it has no parent folder"
                Files.newDirectoryStream(parent).use { stream ->
                    if (stream is SecureDirectoryStream<Path>) {
                        deleteEntry(stream, absolute.fileName)
                    } else {
                        Files.walk(absolute).use { paths -> paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) } }
                    }
                }
                null
            } catch (ignored: NoSuchFileException) {
                null
            } catch (e: IOException) {
                "$prefix: ${e.message}"
            } catch (e: UncheckedIOException) {
                if (e.cause is NoSuchFileException) null else "$prefix: ${e.cause?.message ?: e.message}"
            } catch (e: StackOverflowError) {
                "$prefix: its folders are nested too deep"
            }
        }

        /** Removes [name] of [parent], a folder with what it holds, never following a link. */
        private fun deleteEntry(
            parent: SecureDirectoryStream<Path>,
            name: Path,
        ) {
            val attributes =
                parent
                    .getFileAttributeView(
                        name,
                        BasicFileAttributeView::class.java,
                        LinkOption.NOFOLLOW_LINKS,
                    ).readAttributes()
            if (attributes.isDirectory) {
                parent.newDirectoryStream(name, LinkOption.NOFOLLOW_LINKS).use { folder ->
                    folder.map { it.fileName }.toList().forEach { deleteEntry(folder, it) }
                }
                parent.deleteDirectory(name)
            } else {
                parent.deleteFile(name)
            }
        }

        private const val TMPDIR = "TMPDIR"
        private const val FOLDER_MODE = "rwx------"

        /** What `agy` needs whose `--gemini-dir` is [geminiDir]: that folder as its home, readable and writable whole. */
        fun needs(geminiDir: Path): SandboxNeeds = SandboxNeeds(home = geminiDir, stateFolders = listOf(geminiDir), hosts = HOSTS)

        /**
         * The events of what the sandbox denied an `agy` process that [exited]: one [RunnerEvent.SandboxDenied] per
         * denial, then a [RunnerEvent.SandboxDenialsIncomplete] when the denials are not all known, all of the turn
         * [sessionId] and [turnId].
         */
        fun denials(
            exited: ProcessEvent.Exited,
            sessionId: SessionId,
            turnId: TurnId,
        ): List<RunnerEvent> =
            exited.denials.map { RunnerEvent.SandboxDenied(sessionId, turnId, it.operation, it.target) } +
                listOfNotNull(exited.incomplete?.let { RunnerEvent.SandboxDenialsIncomplete(sessionId, turnId, it.dropped, it.reason) })
    }
}
