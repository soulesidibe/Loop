package loop.resource.ios

import org.junit.jupiter.api.io.TempDir
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Unit tests for [MachO] binary auditing, `LC_LOAD_DYLIB` injection, and bundle symlink checks. */
class MachOTest {
    @TempDir
    lateinit var root: Path

    /** Builds a minimal valid 64-bit little-endian Mach-O with one `__TEXT` segment, optional sections, dylibs, and rpaths. */
    private fun syntheticMachO(
        sections: List<Pair<String, String>> = listOf("__TEXT" to "__text"),
        dylibs: List<String> = listOf("/usr/lib/libSystem.B.dylib"),
        rpaths: List<String> = listOf("@executable_path/Frameworks"),
        sectionFileOffset: Int = 4096,
        totalSize: Int = 8192,
    ): ByteArray {
        val bytes = ByteArray(totalSize)
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)

        // Build load commands starting at offset 32.
        var off = 32
        var ncmds = 0

        // LC_SEGMENT_64 (0x19)
        val segCmdSize = 72 + sections.size * 80
        buf.putInt(off, 0x19)
        buf.putInt(off + 4, segCmdSize)
        writeFixed(bytes, off + 8, "__TEXT", 16)
        buf.putInt(off + 64, sections.size)
        sections.forEachIndexed { idx, (seg, sect) ->
            val secOff = off + 72 + idx * 80
            writeFixed(bytes, secOff, sect, 16)
            writeFixed(bytes, secOff + 16, seg, 16)
            buf.putInt(secOff + 48, sectionFileOffset + idx * 16)
        }
        off += segCmdSize
        ncmds++

        // LC_LOAD_DYLIB (0x0C)
        for (dylib in dylibs) {
            val nameBytes = dylib.toByteArray(Charsets.US_ASCII)
            val cmdSize = (24 + nameBytes.size + 1 + 7) and 7.inv()
            buf.putInt(off, 0x0C)
            buf.putInt(off + 4, cmdSize)
            buf.putInt(off + 8, 24)
            buf.putInt(off + 12, 2)
            buf.putInt(off + 16, 0x00010000)
            buf.putInt(off + 20, 0x00010000)
            System.arraycopy(nameBytes, 0, bytes, off + 24, nameBytes.size)
            off += cmdSize
            ncmds++
        }

        // LC_RPATH (0x8000001C)
        for (rpath in rpaths) {
            val pathBytes = rpath.toByteArray(Charsets.US_ASCII)
            val cmdSize = (12 + pathBytes.size + 1 + 7) and 7.inv()
            buf.putInt(off, 0x8000001C.toInt())
            buf.putInt(off + 4, cmdSize)
            buf.putInt(off + 8, 12)
            System.arraycopy(pathBytes, 0, bytes, off + 12, pathBytes.size)
            off += cmdSize
            ncmds++
        }

        // Write mach_header_64
        buf.putInt(0, 0xFEEDFACF.toInt()) // MH_MAGIC_64
        buf.putInt(4, 0x0100000C) // CPU_TYPE_ARM64
        buf.putInt(16, ncmds)
        buf.putInt(20, off - 32)
        return bytes
    }

    private fun writeFixed(
        bytes: ByteArray,
        offset: Int,
        text: String,
        maxLen: Int,
    ) {
        val raw = text.toByteArray(Charsets.US_ASCII)
        System.arraycopy(raw, 0, bytes, offset, minOf(raw.size, maxLen))
    }

    @Test
    fun `audits a clean 64-bit Mach-O and appends LC_LOAD_DYLIB preserving existing dylib order`() {
        val raw =
            syntheticMachO(
                dylibs =
                    listOf(
                        "/usr/lib/libSystem.B.dylib",
                        "/System/Library/Frameworks/Foundation.framework/Foundation",
                        "/Developer/Library/Frameworks/StoreKitTest.framework/StoreKitTest",
                        "@rpath/SomeKit.framework/SomeKit",
                    ),
            )
        val file = root.resolve("App").also { it.writeBytes(raw) }

        assertTrue(MachO.isMachO(file))
        assertFalse(MachO.isUniversal(file))

        val before = MachO.audit(file).getOrThrow()
        assertEquals(4, before.dylibs.size)

        MachO.injectLoadDylib(file, MachO.SIMBOX_INSTALL_NAME).getOrThrow()
        val after = MachO.audit(file).getOrThrow()
        assertEquals(before.ncmds + 1, after.ncmds)
        // Appended at the end so 1-based two-level namespace ordinals do not shift.
        assertEquals(before.dylibs + MachO.SIMBOX_INSTALL_NAME, after.dylibs)

        // Second injection is a no-op (idempotent).
        MachO.injectLoadDylib(file, MachO.SIMBOX_INSTALL_NAME).getOrThrow()
        assertEquals(after.ncmds, MachO.audit(file).getOrThrow().ncmds)
    }

    @Test
    fun `rejects universal fat Mach-O binaries before thinning`() {
        val fat = ByteArray(64)
        ByteBuffer.wrap(fat).order(ByteOrder.LITTLE_ENDIAN).putInt(0, 0xBEBAFECA.toInt())
        val file = root.resolve("FatApp").also { it.writeBytes(fat) }

        assertTrue(MachO.isMachO(file))
        assertTrue(MachO.isUniversal(file))
        val result = MachO.audit(file)
        assertTrue(result.isFailure)
        assertTrue("universal" in result.exceptionOrNull()?.message.orEmpty())
    }

    @Test
    fun `rejects interpose sections`() {
        val evil = syntheticMachO(sections = listOf("__TEXT" to "__text", "__DATA_CONST" to "__interpose"))
        val result = MachO.auditBytes(evil, "EvilApp")
        assertTrue(result.isFailure)
        assertTrue("interpose" in result.exceptionOrNull()?.message.orEmpty())
    }

    @Test
    fun `rejects disallowed dylib paths and traversal`() {
        for (bad in listOf("/Users/attacker/evil.dylib", "/tmp/evil.dylib", "@rpath/../../evil.dylib", "/opt/homebrew/lib/x.dylib")) {
            val bytes = syntheticMachO(dylibs = listOf("/usr/lib/libSystem.B.dylib", bad))
            val result = MachO.auditBytes(bytes, "BadDylib")
            assertTrue(result.isFailure, "expected rejection for $bad")
            assertTrue("disallowed dylib" in result.exceptionOrNull()?.message.orEmpty(), bad)
        }
    }

    @Test
    fun `rejects disallowed LC_RPATH entries`() {
        for (bad in listOf("/Users/attacker/lib", "/tmp", "@executable_path/../../outside")) {
            val bytes = syntheticMachO(rpaths = listOf(bad))
            val result = MachO.auditBytes(bytes, "BadRpath")
            assertTrue(result.isFailure, "expected rejection for $bad")
            assertTrue("LC_RPATH" in result.exceptionOrNull()?.message.orEmpty(), bad)
        }
    }

    @Test
    fun `fails closed when header pad is insufficient for LC_LOAD_DYLIB`() {
        val tight = syntheticMachO(sectionFileOffset = 260, totalSize = 512)
        val info = MachO.auditBytes(tight).getOrThrow()
        assertTrue(info.cmdsEnd + 40 > info.minSectionOffset)

        val result = MachO.injectLoadDylibBytes(tight, MachO.SIMBOX_INSTALL_NAME, "TightApp")
        assertTrue(result.isFailure)
        assertTrue("insufficient header pad" in result.exceptionOrNull()?.message.orEmpty())
    }

    @Test
    fun `auditBundleSymlinks allows internal symlinks and rejects symlinks escaping the bundle`() {
        val bundle = root.resolve("Sample.app").createDirectories()
        val targetInside = bundle.resolve("Frameworks/Foo.framework/Versions/A").createDirectories()
        targetInside.resolve("Foo").writeText("ok")
        Files.createSymbolicLink(bundle.resolve("Frameworks/Foo.framework/Versions/Current"), Path.of("A"))
        assertTrue(MachO.auditBundleSymlinks(bundle).isSuccess)

        val outside = root.resolve("secret.txt").also { it.writeText("secret") }
        Files.createSymbolicLink(bundle.resolve("escape"), outside)
        val failed = MachO.auditBundleSymlinks(bundle)
        assertTrue(failed.isFailure)
        assertTrue("escapes" in failed.exceptionOrNull()?.message.orEmpty())
    }
}
