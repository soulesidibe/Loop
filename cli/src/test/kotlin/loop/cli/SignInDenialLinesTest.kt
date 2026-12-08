package loop.cli

import loop.api.IncompleteDenialsException
import loop.api.SandboxDenial
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * m5-19, send back 6 of PR #218: `loop sign-in claude-code` says what the sandbox denied `claude auth login`, and says
 * so when the read of its denials was incomplete or failed, instead of dropping it.
 */
class SignInDenialLinesTest {
    private val tty = SandboxDenial("file-write-data", "/dev/tty")

    @Test
    fun `a complete read gives a line per denial`() {
        assertEquals(
            listOf("loop sign-in claude-code: the sandbox denied file-write-data on /dev/tty."),
            signInDenialLines(Result.success(listOf(tty))),
        )
    }

    @Test
    fun `an incomplete read gives the denials read, then says the list may miss some`() {
        val lines = signInDenialLines(Result.failure(IncompleteDenialsException("the log dropped 3 lines", listOf(tty))))

        assertEquals(
            listOf(
                "loop sign-in claude-code: the sandbox denied file-write-data on /dev/tty.",
                "loop sign-in claude-code: the sandbox's denials could not all be read, so this list may miss some: the log dropped 3 lines.",
            ),
            lines,
        )
    }

    @Test
    fun `a failed read says so`() {
        assertEquals(
            listOf("loop sign-in claude-code: the sandbox's denials could not all be read, so this list may miss some: log show failed."),
            signInDenialLines(Result.failure(IllegalStateException("log show failed"))),
        )
    }

    @Test
    fun `repeated denials are collapsed with counts and runtime denials come before macOS noise`() {
        val cfEncoding = SandboxDenial("file-read-data", "/Users/me/.CFUserTextEncoding")
        val analytics = SandboxDenial("mach-lookup", "com.apple.analyticsd")
        val globalPrefs = SandboxDenial("file-read-data", "/Users/me/Library/Preferences/.GlobalPreferences.plist")
        val launchServices = SandboxDenial("mach-lookup", "com.apple.lsd.mapdb")
        val backupDir = SandboxDenial("file-write-create", "/Users/me/.loop/claude-code-home/.claude/backups")

        val lines =
            signInDenialLines(
                Result.success(
                    listOf(
                        cfEncoding,
                        analytics,
                        cfEncoding,
                        globalPrefs,
                        backupDir,
                        launchServices,
                        tty,
                        cfEncoding,
                        backupDir,
                    ),
                ),
            )

        assertEquals(
            listOf(
                "loop sign-in claude-code: the sandbox denied file-write-create on /Users/me/.loop/claude-code-home/.claude/backups (2 times).",
                "loop sign-in claude-code: the sandbox denied file-write-data on /dev/tty.",
                "loop sign-in claude-code: the sandbox denied file-read-data on /Users/me/.CFUserTextEncoding (3 times).",
                "loop sign-in claude-code: the sandbox denied mach-lookup on com.apple.analyticsd.",
                "loop sign-in claude-code: the sandbox denied file-read-data on /Users/me/Library/Preferences/.GlobalPreferences.plist.",
                "loop sign-in claude-code: the sandbox denied mach-lookup on com.apple.lsd.mapdb.",
            ),
            lines,
        )
    }

    @Test
    fun `all routine macOS LaunchServices and preference probes sort after runtime denials`() {
        val lsopen = SandboxDenial("lsopen", "/Applications/Safari.app")
        val coreServices = SandboxDenial("mach-lookup", "com.apple.CoreServices.coreservicesd")
        val diskArb = SandboxDenial("mach-lookup", "com.apple.DiskArbitration.diskarbitrationd")
        val byHostPrefs = SandboxDenial("file-read-data", "/Users/me/Library/Preferences/ByHost/.GlobalPreferences.ABC.plist")
        val launchServicesMeta =
            SandboxDenial(
                "file-read-metadata",
                "/Users/me/Library/Preferences/com.apple.LaunchServices/com.apple.launchservices.secure.plist",
            )
        val lockWrite = SandboxDenial("file-write-create", "/Users/me/.loop/claude-code-home/.claude/.storage-write.lock")

        val lines =
            signInDenialLines(
                Result.success(listOf(lsopen, coreServices, diskArb, byHostPrefs, launchServicesMeta, lockWrite)),
            )

        assertEquals(
            "loop sign-in claude-code: the sandbox denied file-write-create on /Users/me/.loop/claude-code-home/.claude/.storage-write.lock.",
            lines.first(),
        )
        assertEquals(6, lines.size)
    }
}
