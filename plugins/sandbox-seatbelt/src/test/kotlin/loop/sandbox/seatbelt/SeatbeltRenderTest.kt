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
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * m5-38: the SBPL the Seatbelt provider writes for each kind of profile entry. Text only, so it runs anywhere; the real
 * `sandbox-exec` runs are `ProviderContractSeatbeltTest` and `loop.cli.AgentProfileSeatbeltTest`.
 */
class SeatbeltRenderTest {
    private val tag = "loop-0123456789abcdef0123456789abcdef"
    private val with = "(with message \"$tag\")"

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
    fun `m5-40 a socket folder lets any unix socket under it connect, one rule each, after the socket deny and before loopback`() {
        val lines =
            render(
                SandboxProfile(
                    network = SandboxNetwork.PROXY,
                    unixSockets = listOf("/T/loop/a1b2.sock"),
                    unixSocketFolders = listOf("/private/tmp/loop-check-1", "/private/tmp/loop-check-2"),
                ),
            )

        val denySockets = lines.indexOfRule("(deny network-outbound (remote unix-socket) $with)")
        val first = lines.indexOfRule("(allow network-outbound (remote unix-socket (subpath \"/private/tmp/loop-check-1\")))")
        val second = lines.indexOfRule("(allow network-outbound (remote unix-socket (subpath \"/private/tmp/loop-check-2\")))")
        val loopback = lines.indexOfRule("(allow network-outbound (remote ip \"localhost:*\"))")
        assertTrue(denySockets < first && first < second && second < loopback, "the folder allows must follow the socket deny")
    }

    @Test
    fun `m5-40 no socket folder renders no subpath socket rule, so only the listed sockets connect`() {
        val lines = render(SandboxProfile(network = SandboxNetwork.PROXY, unixSockets = listOf("/T/loop/a1b2.sock")))

        assertTrue(lines.none { "(remote unix-socket (subpath" in it }, lines.joinToString("\n"))
    }

    @Test
    fun `m5-40 a quote or a backslash in a socket folder is escaped, a control character fails the render`() {
        val lines = render(SandboxProfile(unixSocketFolders = listOf("/t/a \"b\" \\c")))

        lines.indexOfRule("(allow network-outbound (remote unix-socket (subpath \"/t/a \\\"b\\\" \\\\c\")))")
        assertFailsWith<SandboxException> { SeatbeltRender.render(SandboxProfile(unixSocketFolders = listOf("/t/a\nb")), tag) }
    }

    @Test
    fun `loopback off is denied`() {
        val lines = render(SandboxProfile(network = SandboxNetwork(SandboxNetwork.Outbound.Open, loopback = false)))

        lines.indexOfRule("(deny network* (remote ip \"localhost:*\") $with)")
        assertTrue(lines.none { it == "(allow network* (remote ip \"localhost:*\"))" })
    }

    @Test
    fun `pseudo terminals are writable only when the profile says so`() {
        val pty = "(allow file-write* (literal \"/dev/ptmx\") (regex #\"^/dev/ttys[0-9]+$\"))"

        assertTrue(render(SandboxProfile(pseudoTerminal = true)).contains(pty))
        assertFalse(render(SandboxProfile()).contains(pty))
    }

    @Test
    fun `an empty list renders no rule, so nothing is allowed or denied whole by mistake`() {
        val lines = render(SandboxProfile())

        assertTrue(lines.none { it == "(allow file-write*)" || it == "(allow file-read*)" || it == "(deny process-exec* $with)" })
        assertTrue(lines.none { it.startsWith("(allow file-read-metadata") || it.startsWith("(deny file-read* file-write*") })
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
        assertEquals(12, denies.size, text)
        assertTrue(denies.all { it.endsWith(" $with)") }, text)
    }
}
