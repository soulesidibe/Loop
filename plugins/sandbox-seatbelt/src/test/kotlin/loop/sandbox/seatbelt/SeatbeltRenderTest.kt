package loop.sandbox.seatbelt

import loop.api.SandboxException
import loop.api.SandboxNetwork
import loop.api.SandboxPath
import loop.api.SandboxPath.Match
import loop.api.SandboxProfile
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * m5-38: the SBPL the Seatbelt provider writes for each kind of profile entry. Text only, so it runs anywhere; the real
 * `sandbox-exec` runs are `ProviderContractSeatbeltTest` and `loop.cli.AgentProfileSeatbeltTest`.
 */
class SeatbeltRenderTest {
    private val tag = "loop-0123456789abcdef0123456789abcdef"
    private val with = "(with message \"$tag\")"

    private val denyTerminals = "(deny file-read-data file-write* (regex #\"^/dev/[pt]ty[p-w][0-9a-f]+$\") $with)"

    private fun render(profile: SandboxProfile): List<String> = SeatbeltRender.render(profile, tag).lines()

    private fun List<String>.indexOfRule(rule: String): Int {
        val index = indexOf(rule)
        assertTrue(index >= 0, "no line $rule in\n${joinToString("\n")}")
        return index
    }

    @Test
    fun `the profile starts from allow default and denies every write but under the writable paths`() {
        val lines = render(SandboxProfile(writable = listOf(SandboxPath("/w"), SandboxPath("/dev/null", Match.Literal))))

        assertEquals("(version 1)", lines.first())
        val denyAll = lines.indexOfRule("(deny file-write* $with)")
        val allow = lines.indexOfRule("(allow file-write* (subpath \"/w\") (literal \"/dev/null\"))")
        assertTrue(lines.indexOfRule("(allow default)") < denyAll && denyAll < allow, "the write allow must follow the deny")
    }

    @Test
    fun `a read only path stays unwritable inside a writable one and after the exceptions`() {
        val lines =
            render(
                SandboxProfile(
                    writable = listOf(SandboxPath("/h/.gradle")),
                    readOnly = listOf(SandboxPath("/h/.gradle/init.d")),
                    denied = listOf(SandboxPath("/h/.gradle/daemon")),
                    exceptions = listOf(SandboxPath("/h/.gradle/daemon/mine")),
                ),
            )

        val reopened =
            lines.indexOfRule(
                "(allow file-write* (require-all (require-any (subpath \"/h/.gradle/daemon/mine\")) " +
                    "(require-any (subpath \"/h/.gradle\"))))",
            )
        val readOnly = lines.indexOfRule("(deny file-write* (subpath \"/h/.gradle/init.d\") $with)")
        assertTrue(reopened < readOnly, "a read only path must win over an exception")
        assertContains(lines.single { it.startsWith("(allow file-read* ") && "init.d" in it }, "(subpath \"/h/.gradle/init.d\")")
    }

    @Test
    fun `the home folder is closed but for its allow list, and every ancestor gives its metadata`() {
        val lines =
            render(
                SandboxProfile(
                    writable = listOf(SandboxPath("/Users/me/work")),
                    readable = listOf(SandboxPath("/Users/me/.m2"), SandboxPath("/Users/me/.claude.json", Match.Literal)),
                    readOnly = listOf(SandboxPath("/Users/me/.gradle/init.d")),
                    closed = listOf(SandboxPath("/Users/me")),
                    metadata = listOf("/", "/Users", "/Users/me"),
                ),
            )

        val closed = lines.indexOfRule("(deny file-read* (subpath \"/Users/me\") $with)")
        val reads =
            lines.indexOfRule(
                "(allow file-read* (subpath \"/Users/me/work\") (subpath \"/Users/me/.m2\") (literal \"/Users/me/.claude.json\") " +
                    "(subpath \"/Users/me/.gradle/init.d\"))",
            )
        val metadata = lines.indexOfRule("(allow file-read-metadata (literal \"/\") (literal \"/Users\") (literal \"/Users/me\"))")
        assertTrue(closed < reads && reads < metadata)
    }

    @Test
    fun `a denied folder is unreadable and unwritable but for the exceptions, and a secret whatever any rule says`() {
        val lines =
            render(
                SandboxProfile(
                    writable = listOf(SandboxPath("/T")),
                    denied = listOf(SandboxPath("/T/loop", Match.Prefix), SandboxPath("/ws")),
                    exceptions = listOf(SandboxPath("/ws/Loop-1"), SandboxPath("/T/loop-s/settings.json", Match.Literal)),
                    secrets = listOf(SandboxPath("/Users/me/.ssh"), SandboxPath("/Users/me/.netrc", Match.Literal)),
                ),
            )

        val denied = lines.indexOfRule("(deny file-read* file-write* (prefix \"/T/loop\") (subpath \"/ws\") $with)")
        val exceptions = lines.indexOfRule("(allow file-read* (subpath \"/ws/Loop-1\") (literal \"/T/loop-s/settings.json\"))")
        val secrets = lines.indexOfRule("(deny file-read* file-write* (subpath \"/Users/me/.ssh\") (literal \"/Users/me/.netrc\") $with)")
        assertTrue(denied < exceptions && exceptions < secrets, "the secrets come last of the path rules")
        assertTrue(lines.drop(secrets + 1).none { it.startsWith("(allow file-") }, "no file rule after the secrets reopens one")
    }

    @Test
    fun `an unwritable path is denied every write after the exceptions and opens no read (Loop-252)`() {
        val lines =
            render(
                SandboxProfile(
                    writable = listOf(SandboxPath("/T/session")),
                    closed = listOf(SandboxPath("/Users/me")),
                    denied = listOf(SandboxPath("/T/loop")),
                    exceptions = listOf(SandboxPath("/T/session")),
                    unwritable = listOf(SandboxPath("/T/session/config/rules"), SandboxPath("/Users/me/Documents")),
                ),
            )

        val reopened =
            lines.indexOfRule(
                "(allow file-write* (require-all (require-any (subpath \"/T/session\")) (require-any (subpath \"/T/session\"))))",
            )
        val unwritable =
            lines.indexOfRule("(deny file-write* (subpath \"/T/session/config/rules\") (subpath \"/Users/me/Documents\") $with)")
        assertTrue(reopened < unwritable, "an unwritable path must win over an exception")
        assertTrue(lines.drop(unwritable + 1).none { it.startsWith("(allow file-write") }, "no write rule after it reopens one")
        assertTrue(lines.filter { it.startsWith("(allow file-read") }.none { "Documents" in it || "rules" in it }, "it opens no read")
    }

    @Test
    fun `a pinned workspace is neither deleted, renamed nor made again, after every rule that allows a write (m5-23)`() {
        val lines =
            render(
                SandboxProfile(
                    writable = listOf(SandboxPath("/ws/Loop-1"), SandboxPath("/T")),
                    denied = listOf(SandboxPath("/ws")),
                    exceptions = listOf(SandboxPath("/ws/Loop-1")),
                    secrets = listOf(SandboxPath("/Users/me/.ssh")),
                    pinned = listOf(SandboxPath("/ws/Loop-1", Match.Literal)),
                ),
            )

        val pinned = lines.indexOfRule("(deny file-write-unlink file-write-create (literal \"/ws/Loop-1\") $with)")
        val secrets = lines.indexOfRule("(deny file-read* file-write* (subpath \"/Users/me/.ssh\") $with)")
        assertTrue(secrets < pinned, "the pin comes after the path rules")
        assertTrue(lines.drop(pinned + 1).none { it.startsWith("(allow file-") }, "no file rule after the pin reopens the entry")
    }

    @Test
    fun `Loop-300 of a lock entry only the making, removal, renaming and dates are allowed, after every rule that allows a write`() {
        val lock = SandboxPath("/home/.claude/.storage-write.lock", Match.Literal)
        val lines = render(SandboxProfile(writable = listOf(lock, SandboxPath("/T")), locks = listOf(lock)))

        val denied =
            lines.indexOfRule(
                "(deny file-write-acl file-write-flags file-write-mode file-write-owner file-write-setugid file-write-xattr " +
                    "file-write-data (literal \"/home/.claude/.storage-write.lock\") $with)",
            )
        assertTrue(lines.drop(denied + 1).none { it.startsWith("(allow file-") }, "no file rule after it reopens the entry")
        assertTrue(render(SandboxProfile(writable = listOf(lock))).none { "file-write-acl" in it }, "no lock, no rule")
    }

    @Test
    fun `a denied executable is refused by its literal path or by a prefix`() {
        val lines =
            render(
                SandboxProfile(
                    deniedExecutables =
                        listOf(
                            SandboxPath("/opt/homebrew/bin/gh", Match.Literal),
                            SandboxPath("/usr/libexec/git-core/git-credential-", Match.Prefix),
                        ),
                ),
            )

        lines.indexOfRule(
            "(deny process-exec* (literal \"/opt/homebrew/bin/gh\") (prefix \"/usr/libexec/git-core/git-credential-\") $with)",
        )
    }

    @Test
    fun `the denied operations, the mach services, the signals and the information of other processes`() {
        val lines =
            render(
                SandboxProfile(
                    deniedOperations = listOf("appleevent-send", "lsopen", "job-creation"),
                    machServices = listOf("com.apple.SecurityServer", "com.apple.trustd.agent"),
                ),
            )

        lines.indexOfRule("(deny appleevent-send lsopen job-creation $with)")
        val denyMach = lines.indexOfRule("(deny mach-lookup $with)")
        val allowMach =
            lines.indexOfRule(
                "(allow mach-lookup (global-name \"com.apple.SecurityServer\") (global-name \"com.apple.trustd.agent\"))",
            )
        assertTrue(denyMach < allowMach)
        assertTrue(lines.indexOfRule("(deny signal $with)") < lines.indexOfRule("(allow signal (target same-sandbox))"))
        assertTrue(lines.indexOfRule("(deny process-info* $with)") < lines.indexOfRule("(allow process-info* (target same-sandbox))"))
        // Review round 2 of #277: the arguments and environment of another process are a sysctl, not a process-info read.
        lines.indexOfRule("(deny sysctl-read (sysctl-name-prefix \"kern.procargs\") $with)")
        assertTrue(
            lines.none { it == "(allow signal (target others))" || it == "(allow process-info*)" },
            "a profile watches other processes",
        )
    }

    @Test
    fun `m5-26 a profile with other processes signals and inspects every process, after the denies`() {
        val lines = render(SandboxProfile(otherProcesses = true))

        assertTrue(lines.indexOfRule("(deny signal $with)") < lines.indexOfRule("(allow signal (target others))"))
        assertTrue(lines.indexOfRule("(deny process-info* $with)") < lines.indexOfRule("(allow process-info*)"))
        assertTrue(lines.none { it.startsWith("(deny sysctl-read") }, "a profile with other processes cannot read their arguments")
    }

    @Test
    fun `no mach service means every lookup denied`() {
        val lines = render(SandboxProfile())

        lines.indexOfRule("(deny mach-lookup $with)")
        assertTrue(lines.none { it.startsWith("(allow mach-lookup") }, "an empty allow would allow every lookup")
    }

    @Test
    fun `the network before the proxy is open with loopback, and only the listed unix sockets connect`() {
        val lines = render(SandboxProfile(network = SandboxNetwork.BEFORE_PROXY, unixSockets = listOf("/T/loop/a1b2.sock")))

        val outbound = lines.indexOfRule("(allow network-outbound (remote ip))")
        lines.indexOfRule("(allow network* (remote ip \"localhost:*\"))")
        lines.indexOfRule("(allow network* (local ip \"localhost:*\"))")
        val denySockets = lines.indexOfRule("(deny network-outbound (remote unix-socket) $with)")
        val allowSocket = lines.indexOfRule("(allow network-outbound (remote unix-socket (path-literal \"/T/loop/a1b2.sock\")))")
        assertTrue(outbound < denySockets && denySockets < allowSocket, "the socket deny must follow the open network")
    }

    @Test
    fun `behind the proxy every outbound ip is denied but loopback, where the proxy listens`() {
        val lines = render(SandboxProfile(network = SandboxNetwork.PROXY, unixSockets = listOf("/T/loop/a1b2.sock")))

        val deny = lines.indexOfRule("(deny network-outbound (remote ip) $with)")
        lines.indexOfRule("(allow network* (remote ip \"localhost:*\"))")
        val denySockets = lines.indexOfRule("(deny network-outbound (remote unix-socket) $with)")
        lines.indexOfRule("(allow network-outbound (remote unix-socket (path-literal \"/T/loop/a1b2.sock\")))")
        val loopback = lines.indexOfRule("(allow network-outbound (remote ip \"localhost:*\"))")
        // Seatbelt lets a later deny of network-outbound, the unix sockets' too, deny loopback again: its allow comes last.
        assertTrue(deny < loopback && denySockets < loopback, "the loopback allow must follow every network-outbound deny")
        assertTrue(lines.none { it == "(allow network-outbound (remote ip))" })
    }

    @Test
    fun `loopback off is denied`() {
        val lines = render(SandboxProfile(network = SandboxNetwork(SandboxNetwork.Outbound.Open, loopback = false)))

        lines.indexOfRule("(deny network* (remote ip \"localhost:*\") $with)")
        assertTrue(lines.none { it == "(allow network* (remote ip \"localhost:*\"))" })
    }

    @Test
    fun `no profile reads or writes a terminal device, whatever it makes writable`() {
        val profile = SandboxProfile(writable = listOf(SandboxPath("/dev")), exceptions = listOf(SandboxPath("/dev")))
        for (each in listOf(SandboxProfile(), profile, profile.copy(pseudoTerminal = true))) {
            val lines = render(each)

            val deny = lines.indexOfRule(denyTerminals)
            val allows = lines.indices.filter { lines[it].startsWith("(allow file-") && "com.apple.sandbox.pty" !in lines[it] }
            assertTrue(allows.filter { "/dev/ptmx" !in lines[it] }.all { it < deny }, "an allow after the terminals' deny: $lines")
        }
    }

    @Test
    fun `only the sandbox's own pseudo terminals are open again when the profile says so, by the operations of the deny`() {
        val own =
            "(allow file-read-data file-write* " +
                "(require-all (regex #\"^/dev/ttys[0-9]+$\") (extension \"com.apple.sandbox.pty\")))"
        val maker = "(allow file-write* (literal \"/dev/ptmx\"))"

        val lines = render(SandboxProfile(pseudoTerminal = true))
        lines.indexOfRule(maker)
        assertTrue(lines.indexOfRule(denyTerminals) < lines.indexOfRule(own), "the last rule that matches wins")
        assertTrue(lines.none { it == "(allow pseudo-tty)" })
        assertTrue(render(SandboxProfile()).none { it == own || it == maker })
    }

    @Test
    fun `the controlling terminal is unreadable but for a profile that writes it or makes pseudo terminals`() {
        val terminal = listOf(SandboxPath("/dev/tty", Match.Literal))
        val deny = "(deny file-read-data (literal \"/dev/tty\")"

        assertTrue("$deny $with)" in render(SandboxProfile()))
        assertTrue("$deny (with no-report))" in render(SandboxProfile(silentWrite = terminal)), "silent as its write")
        assertTrue(render(SandboxProfile(writable = terminal, silentWrite = terminal)).none { it.startsWith(deny) })
        assertTrue(render(SandboxProfile(pseudoTerminal = true, silentWrite = terminal)).none { it.startsWith(deny) })
    }

    @Test
    fun `an empty list renders no rule, so nothing is allowed or denied whole by mistake`() {
        val lines = render(SandboxProfile())

        assertTrue(lines.none { it == "(allow file-write*)" || it == "(allow file-read*)" || it == "(deny process-exec* $with)" })
        assertTrue(lines.none { it.startsWith("(allow file-read-metadata") || it.startsWith("(deny file-read* file-write*") })
    }

    @Test
    fun `silent reads, writes and mach services render as no-report denies right after their broad deny and before the allows`() {
        val lines =
            render(
                SandboxProfile(
                    writable = listOf(SandboxPath("/w"), SandboxPath("/dev/tty", Match.Literal)),
                    readable = listOf(SandboxPath("/Users/me/.m2")),
                    closed = listOf(SandboxPath("/Users/me")),
                    machServices = listOf("com.apple.system.notification_center"),
                    silentRead =
                        listOf(
                            SandboxPath("/Users/me/.CFUserTextEncoding", Match.Literal),
                            SandboxPath("/Users/me/Library/Preferences/ByHost/.GlobalPreferences.", Match.Prefix),
                        ),
                    silentWrite = listOf(SandboxPath("/dev/tty", Match.Literal)),
                    silentMachServices = listOf("com.apple.system.notification_center", "com.apple.analyticsd"),
                ),
            )

        val denyWrites = lines.indexOfRule("(deny file-write* $with)")
        val silentWrite = lines.indexOfRule("(deny file-write* (literal \"/dev/tty\") (with no-report))")
        val allowWrites = lines.indexOfRule("(allow file-write* (subpath \"/w\") (literal \"/dev/tty\"))")
        assertEquals(listOf(denyWrites + 1, denyWrites + 2), listOf(silentWrite, allowWrites), "silent write order")

        val closed = lines.indexOfRule("(deny file-read* (subpath \"/Users/me\") $with)")
        val silentRead =
            lines.indexOfRule(
                "(deny file-read* (require-all (require-any (subpath \"/Users/me\")) " +
                    "(require-any (literal \"/Users/me/.CFUserTextEncoding\") " +
                    "(prefix \"/Users/me/Library/Preferences/ByHost/.GlobalPreferences.\"))) (with no-report))",
            )
        val allowReads =
            lines.indexOfRule("(allow file-read* (subpath \"/w\") (literal \"/dev/tty\") (subpath \"/Users/me/.m2\"))")
        assertEquals(listOf(closed + 1, closed + 2), listOf(silentRead, allowReads), "silent read order")
        assertTrue(allowWrites < closed)

        val denyMach = lines.indexOfRule("(deny mach-lookup $with)")
        val silentMach =
            lines.indexOfRule(
                "(deny mach-lookup (global-name \"com.apple.system.notification_center\") " +
                    "(global-name \"com.apple.analyticsd\") (with no-report))",
            )
        val allowMach = lines.indexOfRule("(allow mach-lookup (global-name \"com.apple.system.notification_center\"))")
        assertEquals(listOf(denyMach + 1, denyMach + 2), listOf(silentMach, allowMach), "silent mach order")
        assertTrue(lines.filter { "no-report" in it }.none { "message" in it }, "a silent rule carries no tag")
    }

    @Test
    fun `a path both silent and secret is denied with the tag later, so it stays reported`() {
        val path = SandboxPath("/Users/me/Library/Preferences", Match.Subpath)
        val lines =
            render(
                SandboxProfile(
                    closed = listOf(SandboxPath("/Users/me")),
                    silentRead = listOf(SandboxPath("/Users/me/Library/Preferences/.GlobalPreferences.plist", Match.Literal)),
                    secrets = listOf(path),
                ),
            )

        val silent =
            lines.indexOfRule(
                "(deny file-read* (require-all (require-any (subpath \"/Users/me\")) " +
                    "(require-any (literal \"/Users/me/Library/Preferences/.GlobalPreferences.plist\"))) (with no-report))",
            )
        val secret = lines.indexOfRule("(deny file-read* file-write* (subpath \"/Users/me/Library/Preferences\") $with)")
        assertTrue(silent < secret, "the reported secrets deny must win over the silent one")
    }

    @Test
    fun `review of 338 a silent read applies only where a closed folder matches, and with none closed it renders nothing`() {
        val silent = listOf(SandboxPath("/Users/me/.CFUserTextEncoding", Match.Literal))
        val open = render(SandboxProfile(silentRead = silent, silentWrite = listOf(SandboxPath("/dev/tty", Match.Literal))))
        assertTrue(open.none { it.startsWith("(deny file-read*") && "no-report" in it }, "a silent read with nothing closed: $open")
        assertTrue(open.any { it == "(deny file-write* (literal \"/dev/tty\") (with no-report))" }, "the silent write stays")

        val closed = render(SandboxProfile(closed = listOf(SandboxPath("/Users/other")), silentRead = silent))
        assertEquals(
            listOf(
                "(deny file-read* (require-all (require-any (subpath \"/Users/other\")) " +
                    "(require-any (literal \"/Users/me/.CFUserTextEncoding\"))) (with no-report))",
            ),
            closed.filter { "no-report" in it },
            "Seatbelt matches the silent read only where the closed folder matches too",
        )
    }

    @Test
    fun `empty silent lists render no no-report rule`() {
        val lines = render(SandboxProfile(closed = listOf(SandboxPath("/Users/me")), machServices = listOf("com.apple.logd")))

        assertTrue(lines.none { "no-report" in it }, lines.joinToString("\n"))
    }

    @Test
    fun `a quote or a backslash in a path is escaped`() {
        val lines = render(SandboxProfile(writable = listOf(SandboxPath("/w/a \"b\" \\c"))))

        lines.indexOfRule("(allow file-write* (subpath \"/w/a \\\"b\\\" \\\\c\"))")
    }

    @Test
    fun `a control character in a path, an operation that is not a word or a bad tag fail the render`() {
        assertFailsWith<SandboxException> { SeatbeltRender.render(SandboxProfile(writable = listOf(SandboxPath("/w/a\nb"))), tag) }
        assertFailsWith<SandboxException> {
            SeatbeltRender.render(SandboxProfile(deniedOperations = listOf("lsopen) (allow default")), tag)
        }
        assertFailsWith<SandboxException> { SeatbeltRender.render(SandboxProfile(machServices = listOf("a\u0000b")), tag) }
        assertFailsWith<SandboxException> { SeatbeltRender.render(SandboxProfile(), "x\" (allow default") }
    }

    @Test
    fun `every deny rule carries the tag, so its denials are found in the unified log`() {
        val text =
            SeatbeltRender.render(
                SandboxProfile(
                    writable = listOf(SandboxPath("/w")),
                    closed = listOf(SandboxPath("/h")),
                    denied = listOf(SandboxPath("/d")),
                    readOnly = listOf(SandboxPath("/w/r")),
                    secrets = listOf(SandboxPath("/s")),
                    deniedExecutables = listOf(SandboxPath("/gh", Match.Literal)),
                    deniedOperations = listOf("lsopen"),
                    unixSockets = listOf("/sock"),
                ),
                tag,
            )

        val denies = text.lines().filter { it.startsWith("(deny ") }
        assertEquals(14, denies.size, text)
        assertTrue(denies.all { it.endsWith(" $with)") }, text)
    }
}
