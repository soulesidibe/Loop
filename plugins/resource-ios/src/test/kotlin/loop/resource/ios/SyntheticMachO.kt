package loop.resource.ios

import java.nio.ByteBuffer
import java.nio.ByteOrder

internal const val MH_EXECUTE = 2
internal const val MH_DYLIB = 6
internal const val MH_BUNDLE = 8

/** What Xcode gives an app extension, to load the frameworks of its app. */
internal const val EXTENSION_RPATH = "@executable_path/../../Frameworks"

/** Builds a minimal valid 64-bit little-endian Mach-O with one `__TEXT` segment, optional sections, dylibs, and rpaths. */
internal fun syntheticMachO(
    sections: List<Pair<String, String>> = listOf("__TEXT" to "__text"),
    sectionFlags: Int = 0,
    installName: String? = null,
    dylibs: List<String> = listOf("/usr/lib/libSystem.B.dylib"),
    rpaths: List<String> = listOf("@executable_path/Frameworks"),
    sectionFileOffset: Int = 4096,
    totalSize: Int = 8192,
    dylibCmd: Int = 0x0C,
    extraCommand: Pair<Int, String>? = null,
    slack: Int = 0,
    fileType: Int = MH_EXECUTE,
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
        buf.putInt(secOff + 64, sectionFlags)
    }
    off += segCmdSize
    ncmds++

    // LC_ID_DYLIB (0x0D), then LC_LOAD_DYLIB (0x0C)
    for ((idx, dylib) in (listOfNotNull(installName) + dylibs).withIndex()) {
        val nameBytes = dylib.toByteArray(Charsets.US_ASCII)
        val cmdSize = (24 + nameBytes.size + 1 + 7) and 7.inv()
        buf.putInt(
            off,
            when {
                idx == 0 && installName != null -> 0x0D
                dylib == MachO.SIMBOX_INSTALL_NAME -> dylibCmd
                else -> 0x0C
            },
        )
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

    // A command holding one string at offset 12, such as LC_LOAD_DYLINKER or LC_DYLD_ENVIRONMENT.
    extraCommand?.let { (cmd, text) ->
        val textBytes = text.toByteArray(Charsets.US_ASCII)
        val cmdSize = (12 + textBytes.size + 1 + 7) and 7.inv()
        buf.putInt(off, cmd)
        buf.putInt(off + 4, cmdSize)
        buf.putInt(off + 8, 12)
        System.arraycopy(textBytes, 0, bytes, off + 12, textBytes.size)
        off += cmdSize
        ncmds++
    }
    off += slack

    // Write mach_header_64
    buf.putInt(0, 0xFEEDFACF.toInt()) // MH_MAGIC_64
    buf.putInt(4, 0x0100000C) // CPU_TYPE_ARM64
    buf.putInt(12, fileType)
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
