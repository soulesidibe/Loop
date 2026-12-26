package loop.resource.ios

import org.junit.jupiter.api.assertTimeoutPreemptively
import org.junit.jupiter.api.io.TempDir
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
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
    fun `rejects an interposing section under another name`() {
        for (flags in listOf(0x0D, 0x1000000D)) {
            val result = MachO.auditBytes(syntheticMachO(sections = listOf("__DATA" to "__foo"), sectionFlags = flags), "EvilApp")
            assertTrue("interpose" in result.exceptionOrNull()?.message.orEmpty(), result.toString())
        }
        assertTrue(MachO.auditBytes(syntheticMachO(sectionFlags = 0x80000400.toInt())).isSuccess)
    }

    @Test
    fun `rejects a library that takes the name of the confinement dylib`() {
        for (name in listOf("@rpath/s.dylib", "@rpath/S.dylib", "/usr/lib/s.dylib", "s.dylib")) {
            val result = MachO.auditBytes(syntheticMachO(installName = name, fileType = MH_DYLIB), "Impostor")
            assertTrue("disallowed library name" in result.exceptionOrNull()?.message.orEmpty(), "$name: $result")
        }
        assertTrue(MachO.auditBytes(syntheticMachO(installName = "@rpath/Kit.framework/Kit", fileType = MH_DYLIB)).isSuccess)
    }

    @Test
    fun `rejects disallowed dylib paths and traversal`() {
        for (bad in listOf("/Users/attacker/evil.dylib", "/tmp/evil.dylib", "@rpath/../../evil.dylib", "/opt/homebrew/lib/x.dylib") +
            DATA_VOLUME) {
            val bytes = syntheticMachO(dylibs = listOf("/usr/lib/libSystem.B.dylib", bad))
            val result = MachO.auditBytes(bytes, "BadDylib")
            assertTrue(result.isFailure, "expected rejection for $bad")
            assertTrue("disallowed dylib" in result.exceptionOrNull()?.message.orEmpty(), bad)
        }
    }

    @Test
    fun `rejects disallowed LC_RPATH entries`() {
        for (bad in listOf("/Users/attacker/lib", "/tmp", "@executable_path/../../outside") + DATA_VOLUME) {
            val bytes = syntheticMachO(rpaths = listOf(bad))
            val result = MachO.auditBytes(bytes, "BadRpath")
            assertTrue(result.isFailure, "expected rejection for $bad")
            assertTrue("LC_RPATH" in result.exceptionOrNull()?.message.orEmpty(), bad)
        }
    }

    @Test
    fun `accepts the runpath of an extension's executable that climbs to the frameworks of its app`() {
        val extension = syntheticMachO(rpaths = listOf("@executable_path/Frameworks", EXTENSION_RPATH))
        for (location in listOf("App.app/PlugIns/W.appex/W", "App.app/Extensions/W.appex/W", "App.app/AppClips/C.app/PlugIns/W.appex/W")) {
            val info = MachO.auditBytes(extension, "Widget", Path.of(location)).getOrThrow()
            assertEquals(listOf("@executable_path/Frameworks", EXTENSION_RPATH), info.rpaths, location)
            MachO.auditBytes(syntheticMachO(rpaths = listOf("$EXTENSION_RPATH/")), "Widget", Path.of(location)).getOrThrow()
        }
    }

    @Test
    fun `rejects a climbing runpath that leaves the app or is not of an extension's executable`() {
        val inWidget = "App.app/PlugIns/W.appex/W"
        val refused =
            listOf(
                // Out of the app, where the bundle is installed next to files the audit never read.
                Triple("App.app/W.appex/W", EXTENSION_RPATH, MH_EXECUTE),
                Triple("W.appex/W", EXTENSION_RPATH, MH_EXECUTE),
                Triple(inWidget, "@executable_path/../../../Frameworks", MH_EXECUTE),
                Triple(inWidget, "@executable_path/../../../App.app/Frameworks", MH_EXECUTE),
                // Up again after a folder, which a link could be.
                Triple(inWidget, "@executable_path/../../Frameworks/../../..", MH_EXECUTE),
                Triple(inWidget, "@executable_path/x/../../../Frameworks", MH_EXECUTE),
                Triple(inWidget, "@executable_path/../../Frameworks/./x", MH_EXECUTE),
                Triple(inWidget, "@executable_path/../..//Frameworks", MH_EXECUTE),
                Triple(inWidget, "@executable_path/../..", MH_EXECUTE),
                Triple(inWidget, "@executable_path/../../", MH_EXECUTE),
                Triple(inWidget, "@executable_path/../../Frameworks//", MH_EXECUTE),
                Triple(inWidget, "@loader_path/../../Frameworks", MH_EXECUTE),
                Triple(inWidget, "/usr/lib/../../private/tmp", MH_EXECUTE),
                Triple(inWidget, "../../Frameworks", MH_EXECUTE),
                // A library runs under the executable of its host, so its own place says nothing.
                Triple(inWidget, EXTENSION_RPATH, MH_DYLIB),
                Triple("App.app/PlugIns/W.appex/Frameworks/K.framework/K", EXTENSION_RPATH, MH_DYLIB),
                Triple("App.app/PlugIns/T.xctest/T", EXTENSION_RPATH, MH_BUNDLE),
                // Not an extension.
                Triple("App.app/App", EXTENSION_RPATH, MH_EXECUTE),
                Triple("App.app/PlugIns/T.xctest/T", EXTENSION_RPATH, MH_EXECUTE),
                Triple("App.app/PlugIns/W.appex/sub/W", EXTENSION_RPATH, MH_EXECUTE),
                // An app clip is installed without the app around it.
                Triple("App.app/AppClips/C.app/PlugIns/W.appex/W", "@executable_path/../../../Frameworks", MH_EXECUTE),
                Triple("App.app/AppClips/C.app/PlugIns/W.appex/W", "@executable_path/../../../../../Frameworks", MH_EXECUTE),
                Triple("K.framework/PlugIns/W.appex/W", EXTENSION_RPATH, MH_EXECUTE),
                Triple("App.app/../PlugIns/W.appex/W", EXTENSION_RPATH, MH_EXECUTE),
                Triple("/App.app/PlugIns/W.appex/W", EXTENSION_RPATH, MH_EXECUTE),
            )
        for ((location, rpath, fileType) in refused) {
            val bytes = syntheticMachO(rpaths = listOf(rpath), fileType = fileType)
            val result = MachO.auditBytes(bytes, "Escape", Path.of(location))
            assertTrue("LC_RPATH" in result.exceptionOrNull()?.message.orEmpty(), "$rpath of $location: $result")
        }
        // With no place in a bundle, no climb is accepted.
        assertTrue(MachO.auditBytes(syntheticMachO(rpaths = listOf(EXTENSION_RPATH))).isFailure)
    }

    @Test
    fun `injecting removes the PackageFrameworks runpath Xcode adds and keeps every other command`() {
        val xcode = "/private/tmp/ws/.build/DerivedData/Build/Products/Debug-iphonesimulator/PackageFrameworks"
        val dylibs = listOf("/usr/lib/libSystem.B.dylib", "@rpath/Kit.framework/Kit")
        val rpaths = listOf(xcode, "@executable_path/Frameworks", "$xcode/", "@loader_path/Frameworks")
        val raw = syntheticMachO(dylibs = dylibs, rpaths = rpaths)
        assertTrue(MachO.auditBytes(raw).isFailure)

        val file = root.resolve("App").also { it.writeBytes(raw) }
        MachO.injectLoadDylib(file).getOrThrow()

        val after = MachO.audit(file).getOrThrow()
        assertEquals(listOf("@executable_path/Frameworks", "@loader_path/Frameworks"), after.rpaths)
        assertEquals(dylibs + MachO.SIMBOX_INSTALL_NAME, after.dylibs)
        assertEquals(6, after.ncmds)
        assertFalse(xcode in String(Files.readAllBytes(file), Charsets.ISO_8859_1))
    }

    @Test
    fun `injecting removes the runpath of a watch extension that leaves its watch app`() {
        val watch = "@executable_path/../../../../Frameworks"
        val location = Path.of("App.app/Watch/W.app/PlugIns/X.appex/X")
        val raw = syntheticMachO(rpaths = listOf("@executable_path/Frameworks", EXTENSION_RPATH, watch))
        assertTrue(MachO.auditBytes(raw, "Watch", location).isFailure)

        val injected = MachO.injectLoadDylibBytes(raw, label = "Watch", location = location).getOrThrow()
        val after = MachO.auditBytes(injected, "Watch", location).getOrThrow()
        assertEquals(listOf("@executable_path/Frameworks", EXTENSION_RPATH), after.rpaths)
    }

    @Test
    fun `injecting removes many runpaths in one pass and keeps the others in order`() {
        val removed = List(120_000) { "/b/PackageFrameworks" }
        val rpaths = listOf("@executable_path/A") + removed + "@executable_path/B" + removed + "@executable_path/C"
        val raw = syntheticMachO(rpaths = rpaths, sectionFileOffset = 10_000_000, totalSize = 10_004_096)

        // One move of the rest for each removed command takes much longer than this limit, and nothing can interrupt it.
        val injected = assertTimeoutPreemptively<ByteArray>(Duration.ofSeconds(10)) { MachO.injectLoadDylibBytes(raw).getOrThrow() }
        val after = MachO.auditBytes(injected).getOrThrow()
        assertEquals(listOf("@executable_path/A", "@executable_path/B", "@executable_path/C"), after.rpaths)
        assertEquals(listOf("/usr/lib/libSystem.B.dylib", MachO.SIMBOX_INSTALL_NAME), after.dylibs)
    }

    @Test
    fun `injecting removes no other absolute runpath`() {
        val refused = listOf("/tmp/PackageFrameworks/x", "/tmp/NotPackageFrameworks", "@executable_path/../PackageFrameworks")
        for (bad in refused) {
            val result = MachO.injectLoadDylibBytes(syntheticMachO(rpaths = listOf(bad)))
            assertTrue("LC_RPATH" in result.exceptionOrNull()?.message.orEmpty(), "$bad: $result")
        }
    }

    @Test
    fun `a file whose commands do not parse is refused, with a PackageFrameworks runpath too`() {
        val raw = syntheticMachO(rpaths = listOf("/x/PackageFrameworks", "@executable_path/Frameworks"))
        val buf = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
        val commandsSize = buf.getInt(20)
        for (size in listOf(commandsSize - 8, commandsSize + 8, Int.MAX_VALUE, -1)) {
            buf.putInt(20, size)
            assertTrue(MachO.injectLoadDylibBytes(raw).isFailure, "sizeofcmds $size")
        }
        buf.putInt(20, commandsSize)
        for (count in listOf(1, 100, -1)) {
            buf.putInt(16, count)
            assertTrue(MachO.injectLoadDylibBytes(raw).isFailure, "ncmds $count")
        }
    }

    @Test
    fun `rejects slack after the last load command, which dyld would read in place of the injected one`() {
        val result = MachO.auditBytes(syntheticMachO(slack = 40), "SlackApp")
        assertTrue("load commands end at" in result.exceptionOrNull()?.message.orEmpty(), result.toString())
    }

    @Test
    fun `rejects dyld environment commands, static executables and other dynamic linkers`() {
        val bad =
            listOf(
                (0x27 to "DYLD_LIBRARY_PATH=@executable_path/evil") to "LC_DYLD_ENVIRONMENT",
                (0x05 to "") to "static executables",
                (0x0E to "/private/tmp/dyld") to "disallowed dynamic linker",
            )
        for ((command, reason) in bad) {
            val result = MachO.auditBytes(syntheticMachO(extraCommand = command), "EarlyCode")
            assertTrue(reason in result.exceptionOrNull()?.message.orEmpty(), "$reason: $result")
        }
        assertTrue(MachO.auditBytes(syntheticMachO(extraCommand = 0x0E to "/usr/lib/dyld")).isSuccess)
    }

    @Test
    fun `a weak or lazy load of the confinement dylib does not stand for the injected one`() {
        for (cmd in listOf(0x80000018.toInt(), 0x20)) {
            val raw = syntheticMachO(dylibs = listOf("/usr/lib/libSystem.B.dylib", MachO.SIMBOX_INSTALL_NAME), dylibCmd = cmd)
            val injected = MachO.auditBytes(MachO.injectLoadDylibBytes(raw).getOrThrow()).getOrThrow()
            assertEquals(MachO.SIMBOX_INSTALL_NAME, injected.strongDylibs.last())
            assertEquals(2, injected.dylibs.count { it == MachO.SIMBOX_INSTALL_NAME })
        }
    }

    @Test
    fun `auditNameUnused finds a planted dylib in a nested folder, a link included`() {
        val products = root.resolve("Debug-iphonesimulator").createDirectories()
        val nested = products.resolve("App.app/PlugIns/T.xctest/evil").createDirectories()
        assertTrue(MachO.auditNameUnused(products, "s.dylib").isSuccess)

        Files.createSymbolicLink(nested.resolve("s.dylib"), Path.of("other.dylib"))
        val failed = MachO.auditNameUnused(products, "s.dylib")
        assertTrue("reserved" in failed.exceptionOrNull()?.message.orEmpty(), failed.toString())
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

    private fun linkRefusal(bundle: Path): String {
        val failure = MachO.auditBundleSymlinks(bundle).exceptionOrNull()
        return failure?.message.orEmpty()
    }

    @Test
    fun `auditBundleSymlinks resolves a link as the system does`() {
        val app = root.resolve("App.app").createDirectories()
        root.resolve("outside").createDirectories()
        // As text, `d/hop/../outside` is `d/outside`. The system follows `hop` to the app first, then goes up out of it.
        app.resolve("d").createDirectories()
        Files.createSymbolicLink(app.resolve("d/hop"), Path.of(".."))
        Files.createSymbolicLink(app.resolve("Frameworks"), Path.of("d/hop/../outside"))
        assertTrue(
            "escapes" in
                MachO
                    .auditBundleSymlinks(app)
                    .exceptionOrNull()
                    ?.message
                    .orEmpty(),
        )
        Files.delete(app.resolve("Frameworks"))
        assertTrue(MachO.auditBundleSymlinks(app).isSuccess)

        Files.createSymbolicLink(app.resolve("Frameworks"), Path.of("missing"))
        assertTrue(
            "cannot be resolved" in
                MachO
                    .auditBundleSymlinks(app)
                    .exceptionOrNull()
                    ?.message
                    .orEmpty(),
        )
    }

    @Test
    fun `auditBundleSymlinks keeps the links of a nested app inside it`() {
        val clip = root.resolve("App.app/AppClips/C.app").createDirectories()
        clip.resolve("K").createDirectories()
        Files.createSymbolicLink(clip.resolve("inside"), Path.of("K"))
        assertTrue(MachO.auditBundleSymlinks(root.resolve("App.app")).isSuccess)

        Files.createSymbolicLink(clip.resolve("Frameworks"), Path.of("../.."))
        assertTrue(
            "escapes" in
                MachO
                    .auditBundleSymlinks(root.resolve("App.app"))
                    .exceptionOrNull()
                    ?.message
                    .orEmpty(),
        )
    }

    private companion object {
        /** Spellings of the data volume, where the user can write, that start like an Apple system path. */
        val DATA_VOLUME =
            listOf("/System/Volumes/Data/private/tmp/x", "/System/volumes/data/x", "/System/./Volumes/Data/x", "/System//Volumes/x")
    }
}
