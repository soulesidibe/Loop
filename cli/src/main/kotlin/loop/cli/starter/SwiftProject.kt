package loop.cli.starter

import loop.cli.InitCommand

/**
 * A Swift package. SwiftPM runs its manifests and plugins in a sandbox of its own, which cannot start inside Seatbelt, so
 * on macOS the check turns it off. With remote packages, SwiftPM starts git, which stops on the user's `~/.gitconfig` the
 * sandbox closes, so the check gives it an empty one. A package from github.com, a host `loop init` leaves closed
 * (decided 2026-12-20), is named to the user.
 */
internal object SwiftProject : ProjectType {
    override fun check(folder: ProjectFolder): StarterCheck? {
        if ("Package.swift" !in folder.names) return null
        val manifest = withoutComments(folder.text("Package.swift").orEmpty())
        val remote = REMOTE_PACKAGE.containsMatchIn(manifest)
        val gitHub = remote && GITHUB_HOST.containsMatchIn(manifest)
        return XcodeProject.protectMixed(
            StarterCheck(
                when {
                    !folder.sandboxed -> "swift test"
                    remote -> "GIT_CONFIG_GLOBAL=/dev/null swift test --disable-sandbox"
                    else -> "swift test --disable-sandbox"
                },
                sandbox = SandboxSetup.NONE + SandboxSetup(closedHosts = if (gitHub) GITHUB_CLOSED else emptyList()),
                nextSteps = if (gitHub && folder.sandboxed) listOf(OPEN_GITHUB) else emptyList(),
                runsTool = { "swift" in it.split(' ') },
                protectedPaths = PROTECTED,
            ),
            folder,
            // The check builds the Swift files of the package.
            topFiles = emptyList(),
        )
    }

    /** [swift] without its comments, whose blocks nest. A `//` or a block opened in a string, as in a URL, is none. */
    private fun withoutComments(swift: String): String =
        buildString {
            var depth = 0
            var at = 0
            while (at < swift.length) {
                val string = if (depth == 0) SWIFT_STRING.matchAt(swift, at)?.value else null
                when {
                    string != null -> {
                        append(string)
                        at += string.length
                    }
                    swift.startsWith("/*", at) -> {
                        depth++
                        at += 2
                    }
                    depth > 0 && swift.startsWith("*/", at) -> {
                        depth--
                        at += 2
                        append(' ')
                    }
                    depth > 0 -> at++
                    swift.startsWith("//", at) -> at = swift.indexOf('\n', at).takeIf { it >= 0 } ?: swift.length
                    else -> append(swift[at++])
                }
            }
        }

    /** What steers the build and the tests. SwiftPM takes a `Package@swift-6.0.swift` before `Package.swift`. */
    private val PROTECTED =
        StarterCheck.ANY_PROJECT +
            listOf(
                "**/Package.swift",
                "**/Package@swift-*.swift",
                "**/Package.resolved",
                "**/.swiftpm/configuration/",
                "**/.swift-version",
            ) + XcodeProject.FILES

    private val GITHUB_CLOSED =
        listOf(
            "The packages of Package.swift come from github.com, which stays closed: through it an agent could reach",
            "any repository there. To let the builds fetch them, turn the next line into a setting.",
            "network: { allow: [github.com:443] }",
        )

    private const val OPEN_GITHUB =
        "The packages of Package.swift come from github.com, which the sandbox blocks. " +
            "See the comment under sandbox in ${InitCommand.WORKFLOW} to open it."

    /** The `url:` of a package, a literal or not. */
    private val REMOTE_PACKAGE = Regex("""\burl\s*:""")

    private val GITHUB_HOST = Regex("""(?<![\w.-])github\.com[/:]""")

    /** A Swift string, of several lines or of one, with its escapes. */
    private val SWIFT_STRING = Regex(""""{3}(?:\\[\s\S]|(?!"{3})[^\\])*+"{3}|"(?:\\.|[^"\\\n])*+"""")
}
