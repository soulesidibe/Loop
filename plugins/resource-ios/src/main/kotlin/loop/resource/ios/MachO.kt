package loop.resource.ios

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import kotlin.io.path.fileSize
import kotlin.io.path.name

/**
 * Pure-Kotlin 64-bit Mach-O auditor and `LC_LOAD_DYLIB` injector for staged iOS simulator bundles.
 *
 * Security invariants:
 * - Rejects universal/fat binaries (must be thinned to the host arch first so unaudited slices cannot execute).
 * - Rejects any `__interpose` section, by name or by type (blocks dyld interposing attacks on constructors or libc).
 * - Rejects any `LC_LOAD_DYLIB` / `LC_LOAD_WEAK_DYLIB` / `LC_REEXPORT_DYLIB` / `LC_LAZY_LOAD_DYLIB` /
 *   `LC_LOAD_UPWARD_DYLIB` pointing outside Apple system paths or bundle-relative paths, or containing `..`.
 * - Rejects any `LC_RPATH` pointing outside bundle-relative or Apple system paths, or containing `..`, except the one of an
 *   app extension's executable that climbs to a folder of its own `.app`, whose binaries the audit reads too.
 * - Removes two runpaths Xcode adds, before the audit of the bytes that are staged: the absolute `PackageFrameworks` of Swift
 *   packages, a folder of the build the agent can write, and the one of a watch extension that leaves its watch app.
 * - Rejects a library that calls itself by the name of Loop's dylib: dyld would give it to every binary that asks for Loop's.
 * - Rejects what would let code run before Loop's dylib: `LC_DYLD_ENVIRONMENT` (search paths that shadow it), a dynamic
 *   linker other than dyld, a static executable, and load commands that do not fill `sizeofcmds`, whose slack dyld would
 *   read in place of the appended command.
 * - Appends `LC_LOAD_DYLIB @rpath/s.dylib` at `cmds_end` (never prepending, so 1-based two-level namespace
 *   ordinals in existing symbol bindings remain intact), failing closed if header pad is insufficient.
 * - Rejects any symlink inside a staged bundle whose resolved target escapes the bundle, or the `.app` that holds the link.
 */
public object MachO {
    /** Default install name for Loop's injected self-confining dylib. */
    public const val SIMBOX_INSTALL_NAME: String = "@rpath/s.dylib"
    private val SIMBOX_NAME = SIMBOX_INSTALL_NAME.substringAfterLast('/')

    private const val MH_MAGIC_64: Int = 0xFEEDFACF.toInt()
    private const val FAT_MAGIC: Int = 0xCAFEBABE.toInt()
    private const val FAT_CIGAM: Int = 0xBEBAFECA.toInt()
    private const val FAT_MAGIC_64: Int = 0xCAFEBABF.toInt()
    private const val FAT_CIGAM_64: Int = 0xBFBAFECA.toInt()

    private const val LC_REQ_DYLD: Int = 0x80000000.toInt()
    private const val LC_SEGMENT_64: Int = 0x19
    private const val LC_LOAD_DYLIB: Int = 0x0C
    private const val LC_ID_DYLIB: Int = 0x0D
    private const val LC_LOAD_WEAK_DYLIB: Int = 0x18 or LC_REQ_DYLD
    private const val LC_REEXPORT_DYLIB: Int = 0x1F or LC_REQ_DYLD
    private const val LC_LAZY_LOAD_DYLIB: Int = 0x20
    private const val LC_LOAD_UPWARD_DYLIB: Int = 0x23 or LC_REQ_DYLD
    private const val LC_RPATH: Int = 0x1C or LC_REQ_DYLD
    private const val LC_THREAD: Int = 0x04
    private const val LC_UNIXTHREAD: Int = 0x05
    private const val LC_LOAD_DYLINKER: Int = 0x0E
    private const val LC_DYLD_ENVIRONMENT: Int = 0x27

    /** In place of the timestamp, marks a `dylib_use_command`, whose flags can make a plain load weak, upward or delayed. */
    private const val DYLIB_USE_MARKER: Int = 0x1A741800
    private const val DYLINKER = "/usr/lib/dyld"

    private const val MH_EXECUTE = 2
    private const val EXECUTABLE_PATH = "@executable_path/"
    private const val PACKAGE_FRAMEWORKS = "/PackageFrameworks"
    private const val WATCH_EXTENSION_RPATH = "@executable_path/../../../../Frameworks"

    private const val HEADER_64_SIZE = 32
    private const val LOAD_CMD_HEADER_SIZE = 8
    private const val SEGMENT_64_SIZE = 72
    private const val SECTION_64_SIZE = 80
    private const val SECTION_TYPE_MASK = 0xFF
    private const val S_INTERPOSING = 0x0D
    private const val DYLIB_CMD_SIZE = 24
    private const val RPATH_CMD_SIZE = 12

    private val DYLIB_LOAD_CMDS =
        setOf(
            LC_LOAD_DYLIB,
            LC_LOAD_WEAK_DYLIB,
            LC_REEXPORT_DYLIB,
            LC_LAZY_LOAD_DYLIB,
            LC_LOAD_UPWARD_DYLIB,
        )

    private val ALLOWED_DYLIB_PREFIXES =
        listOf(
            "/System/",
            "/usr/lib/",
            "/Developer/Library/Frameworks/",
            "/Developer/usr/lib/",
            "@rpath/",
            "@executable_path/",
            "@loader_path/",
        )

    private val ALLOWED_RPATH_PREFIXES =
        listOf(
            "@executable_path/",
            "@loader_path/",
            "/System/",
            "/usr/lib/",
            "/Developer/",
        )

    private val ALLOWED_RPATH_EXACT = setOf("@executable_path", "@loader_path")

    /** Result of auditing one 64-bit thin Mach-O binary. */
    public data class AuditInfo(
        val ncmds: Int,
        val sizeofcmds: Int,
        val minSectionOffset: Int,
        val dylibs: List<String>,
        val rpaths: List<String>,
        /** The part of [dylibs] dyld must load before any code of the image runs: not weak, lazy or upward. */
        val strongDylibs: List<String> = dylibs,
    ) {
        val cmdsEnd: Int get() = HEADER_64_SIZE + sizeofcmds
    }

    /** True when [file] starts with a 64-bit thin or universal Mach-O magic number. */
    public fun isMachO(file: Path): Boolean {
        val magic = readMagic(file) ?: return false
        return magic == MH_MAGIC_64 || magic == FAT_MAGIC || magic == FAT_CIGAM || magic == FAT_MAGIC_64 || magic == FAT_CIGAM_64
    }

    /** True when [file] is a universal/fat Mach-O binary (including 1-arch universal wrappers like `*-Runner`). */
    public fun isUniversal(file: Path): Boolean {
        val magic = readMagic(file) ?: return false
        return magic == FAT_MAGIC || magic == FAT_CIGAM || magic == FAT_MAGIC_64 || magic == FAT_CIGAM_64
    }

    private fun readMagic(file: Path): Int? {
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return null
        if (runCatching { file.fileSize() }.getOrDefault(0L) < 4L) return null
        val four = ByteArray(4)
        val n = runCatching { Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS).use { it.read(four) } }.getOrDefault(0)
        if (n < 4) return null
        return ByteBuffer.wrap(four).order(ByteOrder.LITTLE_ENDIAN).int
    }

    /**
     * Audits a 64-bit thin Mach-O byte array for security invariants. [location] is its path from the folder that holds the
     * staged bundles, such as `App.app/PlugIns/W.appex/W`; with none, no runpath may climb.
     */
    public fun auditBytes(
        bytes: ByteArray,
        label: String = "<macho>",
        location: Path? = null,
    ): Result<AuditInfo> {
        if (bytes.size < HEADER_64_SIZE) {
            return Result.failure(IOException("$label is too small to be a 64-bit Mach-O (${bytes.size} bytes)"))
        }
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val magic = buf.getInt(0)
        if (magic == FAT_MAGIC || magic == FAT_CIGAM || magic == FAT_MAGIC_64 || magic == FAT_CIGAM_64) {
            return Result.failure(IOException("$label is a universal/fat Mach-O; thin to native arch before auditing"))
        }
        if (magic != MH_MAGIC_64) {
            return Result.failure(IOException("$label is not a 64-bit little-endian Mach-O (magic=0x${magic.toUInt().toString(16)})"))
        }
        val ncmds = buf.getInt(16)
        val sizeofcmds = buf.getInt(20)
        if (ncmds < 0 || sizeofcmds < 0 || HEADER_64_SIZE.toLong() + sizeofcmds.toLong() > bytes.size.toLong()) {
            return Result.failure(IOException("$label has out-of-bounds load commands (ncmds=$ncmds, sizeofcmds=$sizeofcmds)"))
        }

        var off = HEADER_64_SIZE
        val cmdsEnd = HEADER_64_SIZE + sizeofcmds
        var minSecOff = bytes.size
        val dylibs = mutableListOf<String>()
        val strongDylibs = mutableListOf<String>()
        val rpaths = mutableListOf<String>()
        // `@executable_path` is the folder of the process's executable: a library cannot tell where it leads. An executable can,
        // as dyld links no library to one. A process may still `dlopen` it, by when Loop's dylib has confined that process.
        val executable = location.takeIf { buf.getInt(12) == MH_EXECUTE }

        for (i in 0 until ncmds) {
            if (off + LOAD_CMD_HEADER_SIZE > cmdsEnd) {
                return Result.failure(IOException("$label load command $i exceeds sizeofcmds"))
            }
            val cmd = buf.getInt(off)
            val cmdsize = buf.getInt(off + 4)
            if (cmdsize < LOAD_CMD_HEADER_SIZE || off.toLong() + cmdsize.toLong() > cmdsEnd.toLong()) {
                return Result.failure(IOException("$label load command $i has invalid cmdsize=$cmdsize"))
            }

            when {
                cmd == LC_SEGMENT_64 -> {
                    if (cmdsize < SEGMENT_64_SIZE) {
                        return Result.failure(IOException("$label has truncated LC_SEGMENT_64"))
                    }
                    val nsects = buf.getInt(off + 64)
                    val needed = SEGMENT_64_SIZE.toLong() + nsects.toLong() * SECTION_64_SIZE.toLong()
                    if (nsects < 0 || needed > cmdsize.toLong()) {
                        return Result.failure(IOException("$label has out-of-bounds sections in LC_SEGMENT_64"))
                    }
                    for (s in 0 until nsects) {
                        val secOff = off + SEGMENT_64_SIZE + s * SECTION_64_SIZE
                        val sectName = readFixedString(bytes, secOff, 16)
                        val segName = readFixedString(bytes, secOff + 16, 16)
                        val type = buf.getInt(secOff + 64) and SECTION_TYPE_MASK
                        if (type == S_INTERPOSING || "interpose" in sectName.lowercase()) {
                            return Result.failure(
                                IOException("Mach-O audit rejected $label: contains interpose section $segName,$sectName"),
                            )
                        }
                        val fileOff = buf.getInt(secOff + 48)
                        if (fileOff > 0 && fileOff < minSecOff) {
                            minSecOff = fileOff
                        }
                    }
                }
                cmd == LC_ID_DYLIB -> {
                    val name = if (cmdsize < DYLIB_CMD_SIZE) null else readCString(bytes, off, cmdsize, buf.getInt(off + 8))
                    if (name == null || name.substringAfterLast('/').equals(SIMBOX_NAME, ignoreCase = true)) {
                        return Result.failure(IOException("Mach-O audit rejected $label: disallowed library name \"$name\""))
                    }
                }
                cmd in DYLIB_LOAD_CMDS -> {
                    if (cmdsize < DYLIB_CMD_SIZE) {
                        return Result.failure(IOException("$label has truncated dylib load command"))
                    }
                    val nameOff = buf.getInt(off + 8)
                    val path =
                        readCString(bytes, off, cmdsize, nameOff)
                            ?: return Result.failure(IOException("$label has malformed dylib path"))
                    if (!isAllowedDylibPath(path)) {
                        return Result.failure(IOException("Mach-O audit rejected $label: disallowed dylib path \"$path\""))
                    }
                    dylibs += path
                    if (cmd == LC_LOAD_DYLIB && buf.getInt(off + 12) != DYLIB_USE_MARKER) strongDylibs += path
                }
                cmd == LC_RPATH -> {
                    if (cmdsize < RPATH_CMD_SIZE) {
                        return Result.failure(IOException("$label has truncated LC_RPATH"))
                    }
                    val pathOff = buf.getInt(off + 8)
                    val rpath =
                        readCString(bytes, off, cmdsize, pathOff)
                            ?: return Result.failure(IOException("$label has malformed LC_RPATH"))
                    if (!isAllowedRpath(rpath) && (executable == null || !climbsInsideApp(rpath, executable))) {
                        return Result.failure(IOException("Mach-O audit rejected $label: disallowed LC_RPATH \"$rpath\""))
                    }
                    rpaths += rpath
                }
                cmd == LC_DYLD_ENVIRONMENT ->
                    return Result.failure(IOException("Mach-O audit rejected $label: contains LC_DYLD_ENVIRONMENT"))
                cmd == LC_THREAD || cmd == LC_UNIXTHREAD ->
                    return Result.failure(IOException("Mach-O audit rejected $label: static executables start without dyld"))
                cmd == LC_LOAD_DYLINKER -> {
                    val linker = if (cmdsize < RPATH_CMD_SIZE) null else readCString(bytes, off, cmdsize, buf.getInt(off + 8))
                    if (linker != DYLINKER) {
                        return Result.failure(IOException("Mach-O audit rejected $label: disallowed dynamic linker \"$linker\""))
                    }
                }
            }
            off += cmdsize
        }

        // dyld walks ncmds commands, so an appended one is read only where the last of them ends.
        if (off != cmdsEnd) {
            return Result.failure(IOException("Mach-O audit rejected $label: load commands end at $off, sizeofcmds says $cmdsEnd"))
        }

        return Result.success(AuditInfo(ncmds, sizeofcmds, minSecOff, dylibs, rpaths, strongDylibs))
    }

    /** Audits [file] on disk, see [auditBytes] for [location]. */
    public fun audit(
        file: Path,
        location: Path? = null,
    ): Result<AuditInfo> =
        runCatching { Files.readAllBytes(file) }.fold(
            onSuccess = { auditBytes(it, file.toString(), location) },
            onFailure = { Result.failure(it) },
        )

    /**
     * [bytes] without the `LC_RPATH` commands [isRemovedRpath] names, or [bytes] itself when it has none or does not parse. It
     * decides nothing: the audit reads what it returns.
     */
    private fun withoutRemovedRpaths(bytes: ByteArray): ByteArray {
        if (bytes.size < HEADER_64_SIZE) return bytes
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val ncmds = buf.getInt(16)
        val cmdsEnd = HEADER_64_SIZE.toLong() + buf.getInt(20)
        if (cmdsEnd > bytes.size) return bytes

        val dropped = mutableListOf<IntRange>()
        var off = HEADER_64_SIZE
        repeat(maxOf(ncmds, 0)) {
            if (off + LOAD_CMD_HEADER_SIZE > cmdsEnd) return bytes
            val cmdsize = buf.getInt(off + 4)
            if (cmdsize < LOAD_CMD_HEADER_SIZE || off.toLong() + cmdsize > cmdsEnd) return bytes
            if (buf.getInt(off) == LC_RPATH && cmdsize >= RPATH_CMD_SIZE) {
                val path = readCString(bytes, off, cmdsize, buf.getInt(off + 8)).orEmpty()
                if (isRemovedRpath(path)) dropped += off until off + cmdsize
            }
            off += cmdsize
        }
        if (dropped.isEmpty()) return bytes

        // The commands between dropped ones move up, in order: only dylib commands have ordinals, and none is dropped. Each byte
        // moves once: the file is the agent's, and may hold a very large number of these commands.
        val updated = bytes.copyOf()
        val end = cmdsEnd.toInt()
        var keptEnd = dropped.first().first
        dropped.forEachIndexed { index, range ->
            val from = range.last + 1
            val length = (dropped.getOrNull(index + 1)?.first ?: end) - from
            System.arraycopy(bytes, from, updated, keptEnd, length)
            keptEnd += length
        }
        updated.fill(0, keptEnd, end)
        ByteBuffer.wrap(updated).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(16, ncmds - dropped.size)
            putInt(20, keptEnd - HEADER_64_SIZE)
        }
        return updated
    }

    /**
     * Removes the runpaths [isRemovedRpath] names from [original], audits the rest with its [location], see [auditBytes], and appends
     * `LC_LOAD_DYLIB` for [installName] at `cmds_end`, returning the modified bytes.
     * Idempotent when [installName] is already loaded by a plain `LC_LOAD_DYLIB`: a weak, lazy or upward load of it does
     * not run it first. Fails closed if header pad space is insufficient.
     */
    public fun injectLoadDylibBytes(
        original: ByteArray,
        installName: String = SIMBOX_INSTALL_NAME,
        label: String = "<macho>",
        location: Path? = null,
    ): Result<ByteArray> {
        val bytes = withoutRemovedRpaths(original)
        val info = auditBytes(bytes, label, location).getOrElse { return Result.failure(it) }
        if (installName in info.strongDylibs) return Result.success(bytes)
        if (!isAllowedDylibPath(installName)) {
            return Result.failure(IllegalArgumentException("install name \"$installName\" is not an allowed dylib path"))
        }

        val nameBytes = installName.toByteArray(Charsets.US_ASCII)
        val cmdsize = align8(DYLIB_CMD_SIZE + nameBytes.size + 1)
        val cmdsEnd = info.cmdsEnd
        if (cmdsEnd.toLong() + cmdsize.toLong() > info.minSectionOffset.toLong()) {
            return Result.failure(
                IOException(
                    "Mach-O injection failed for $label: insufficient header pad " +
                        "(cmdsEnd=$cmdsEnd, needed=$cmdsize, minSectionOffset=${info.minSectionOffset}); " +
                        "build with ENABLE_DEBUG_DYLIB=NO and OTHER_LDFLAGS='$(inherited) -Wl,-headerpad,0x400'",
                ),
            )
        }

        val updated = bytes.copyOf()
        val buf = ByteBuffer.wrap(updated).order(ByteOrder.LITTLE_ENDIAN)
        // Zero-fill new load command slot at cmdsEnd (preserving all earlier dylib ordinals).
        for (i in cmdsEnd until cmdsEnd + cmdsize) updated[i] = 0
        buf.putInt(cmdsEnd, LC_LOAD_DYLIB)
        buf.putInt(cmdsEnd + 4, cmdsize)
        buf.putInt(cmdsEnd + 8, DYLIB_CMD_SIZE) // dylib.name.offset
        buf.putInt(cmdsEnd + 12, 2) // timestamp
        buf.putInt(cmdsEnd + 16, 0x00010000) // current_version
        buf.putInt(cmdsEnd + 20, 0x00010000) // compatibility_version
        System.arraycopy(nameBytes, 0, updated, cmdsEnd + DYLIB_CMD_SIZE, nameBytes.size)
        updated[cmdsEnd + DYLIB_CMD_SIZE + nameBytes.size] = 0

        buf.putInt(16, info.ncmds + 1)
        buf.putInt(20, info.sizeofcmds + cmdsize)
        return Result.success(updated)
    }

    /** Audits [file] and injects `LC_LOAD_DYLIB` [installName] in place atomically, see [injectLoadDylibBytes]. */
    public fun injectLoadDylib(
        file: Path,
        installName: String = SIMBOX_INSTALL_NAME,
        location: Path? = null,
    ): Result<Unit> {
        val original = runCatching { Files.readAllBytes(file) }.getOrElse { return Result.failure(it) }
        val updated = injectLoadDylibBytes(original, installName, file.toString(), location).getOrElse { return Result.failure(it) }
        if (updated === original) return Result.success(Unit)
        return runCatching {
            val tmp = file.resolveSibling(".${file.fileName}.loop-inject.tmp")
            try {
                Files.write(tmp, updated)
                runCatching { Files.setPosixFilePermissions(tmp, Files.getPosixFilePermissions(file, LinkOption.NOFOLLOW_LINKS)) }
                Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (e: Exception) {
                runCatching { Files.deleteIfExists(tmp) }
                throw e
            }
        }.map { }
    }

    /**
     * Rejects any entry named [name] under [root], which an `LC_RPATH` of the build could resolve in place of Loop's dylib.
     * The file system answers, so a name that differs only in case is found where the volume ignores case.
     */
    public fun auditNameUnused(
        root: Path,
        name: String,
    ): Result<Unit> =
        runCatching {
            Files.walkFileTree(
                root,
                object : SimpleFileVisitor<Path>() {
                    override fun preVisitDirectory(
                        dir: Path,
                        attrs: BasicFileAttributes,
                    ): FileVisitResult {
                        val taken = dir.resolve(name)
                        if (Files.exists(taken, LinkOption.NOFOLLOW_LINKS)) {
                            throw IOException("Bundle audit rejected $taken: the name $name is reserved for Loop's confinement dylib")
                        }
                        return FileVisitResult.CONTINUE
                    }
                },
            )
        }.map { }

    /**
     * Rejects any symbolic link inside [bundleRoot] whose target is missing or outside [bundleRoot], or outside the innermost
     * `.app` that holds the link: a nested app can be installed without the one around it.
     */
    public fun auditBundleSymlinks(bundleRoot: Path): Result<Unit> =
        runCatching {
            val realRoot = bundleRoot.toRealPath()
            Files.walkFileTree(
                realRoot,
                object : SimpleFileVisitor<Path>() {
                    override fun preVisitDirectory(
                        dir: Path,
                        attrs: BasicFileAttributes,
                    ): FileVisitResult {
                        if (attrs.isSymbolicLink) verifyLinkInside(dir, realRoot)
                        return FileVisitResult.CONTINUE
                    }

                    override fun visitFile(
                        file: Path,
                        attrs: BasicFileAttributes,
                    ): FileVisitResult {
                        if (attrs.isSymbolicLink) verifyLinkInside(file, realRoot)
                        return FileVisitResult.CONTINUE
                    }
                },
            )
        }.map { }

    private fun verifyLinkInside(
        link: Path,
        realRoot: Path,
    ) {
        val rawTarget = Files.readSymbolicLink(link)
        // The system resolves it: `a/..` is not the folder of `a` when `a` is a link too.
        val target =
            runCatching { link.toRealPath() }.getOrElse {
                throw IOException("Bundle symlink audit rejected $link: target $rawTarget cannot be resolved", it)
            }
        val boundary = generateSequence(link.parent) { it.parent }.takeWhile { it != realRoot }.firstOrNull { it.name.endsWith(".app") }
        if (!target.startsWith(boundary ?: realRoot)) {
            throw IOException("Bundle symlink audit rejected $link: target $rawTarget escapes ${boundary ?: realRoot}")
        }
    }

    internal fun isAllowedDylibPath(path: String): Boolean {
        if (path.isEmpty() || path.any { it.code < 0x20 || it.code > 0x7e }) return false
        if (!isPlainPath(path)) return false
        return ALLOWED_DYLIB_PREFIXES.any { path.startsWith(it) }
    }

    internal fun isAllowedRpath(path: String): Boolean {
        if (path.isEmpty() || path.any { it.code < 0x20 || it.code > 0x7e }) return false
        if (!isPlainPath(path.removeSuffix("/"))) return false
        return path in ALLOWED_RPATH_EXACT || ALLOWED_RPATH_PREFIXES.any { path.startsWith(it) }
    }

    /** True for a runpath Xcode adds that a staged bundle does not need and the audit does not accept. */
    private fun isRemovedRpath(path: String): Boolean =
        path == WATCH_EXTENSION_RPATH || (path.startsWith("/") && path.removeSuffix("/").endsWith(PACKAGE_FRAMEWORKS))

    /**
     * True when [path] climbs from the folder of [executable] with leading `..` segments only, and leads to a folder inside the
     * innermost `.app` of that executable, which can be installed without the one around it. Only an executable right in an
     * `.appex` may climb: Xcode gives an extension `@executable_path/../../Frameworks`, the frameworks of its app.
     */
    private fun climbsInsideApp(
        path: String,
        executable: Path,
    ): Boolean {
        if (!path.startsWith(EXECUTABLE_PATH) || path.any { it.code < 0x20 || it.code > 0x7e }) return false
        if (executable.isAbsolute || executable != executable.normalize()) return false
        val folder = executable.parent ?: return false
        if (!folder.first().toString().endsWith(".app") || !folder.last().toString().endsWith(".appex")) return false

        val app = folder.indexOfLast { it.toString().endsWith(".app") }
        val segments = path.removePrefix(EXECUTABLE_PATH).removeSuffix("/").split('/')
        val climbed = segments.takeWhile { it == ".." }.size
        val rest = segments.drop(climbed)
        // At least the `.app` stays under the climb.
        return climbed < folder.nameCount - app && rest.isNotEmpty() && rest.none { it.isEmpty() || it == "." || it == ".." }
    }

    /**
     * True when [path] has no `..`, `.` or empty segment and does not reach the data volume: `/System/Volumes/Data` holds
     * every file the user can write. The system volume ignores case, so the comparison does too.
     */
    private fun isPlainPath(path: String): Boolean {
        val segments = path.removePrefix("/").split('/')
        if (segments.any { it.isEmpty() || it == "." || it == ".." }) return false
        return !path.startsWith("/System/Volumes", ignoreCase = true)
    }

    private fun align8(value: Int): Int = (value + 7) and 7.inv()

    private fun readFixedString(
        bytes: ByteArray,
        offset: Int,
        maxLen: Int,
    ): String {
        var len = 0
        while (len < maxLen && offset + len < bytes.size && bytes[offset + len] != 0.toByte()) len++
        return String(bytes, offset, len, Charsets.US_ASCII)
    }

    private fun readCString(
        bytes: ByteArray,
        cmdOff: Int,
        cmdSize: Int,
        relOff: Int,
    ): String? {
        if (relOff < LOAD_CMD_HEADER_SIZE || relOff >= cmdSize) return null
        val start = cmdOff + relOff
        val limit = cmdOff + cmdSize
        var end = start
        while (end < limit && bytes[end] != 0.toByte()) end++
        if (end >= limit) return null
        return String(bytes, start, end - start, Charsets.US_ASCII)
    }
}
