package loop.cli.starter

import kotlin.io.path.readText

/** An Xcode project or workspace: a placeholder, since the scheme and the device are not known. */
internal object XcodeProject : ProjectType {
    override fun check(folder: ProjectFolder): StarterCheck? =
        if (folder.names.any { it.endsWith(".xcodeproj") || it.endsWith(".xcworkspace") }) {
            StarterCheck(
                null,
                comment =
                    listOf(
                        "Set the check command, such as",
                        "xcodebuild test -scheme <scheme> -destination 'platform=iOS Simulator,name=<device>'",
                    ),
                // Without auto merge, nothing reads them.
                protectedPaths = emptyList(),
                noAutoMerge =
                    "Auto merge is off for an Xcode project: a check that uses a simulator does not run fully in the sandbox.",
            )
        } else {
            null
        }

    /**
     * The project files of Xcode beside those of another type, such as `ios/App.xcodeproj` in a Node project: the check of
     * that type never builds them, so it says nothing of a change to one.
     */
    val FILES = listOf("**/*.xcodeproj/", "**/*.xcworkspace/")

    /** Why the typed [command] gets no auto merge, when it or a script that it runs names `xcodebuild`, or null. */
    fun noAutoMerge(
        command: String,
        folder: ProjectFolder,
    ): String? {
        val scripts = folder.scripts(command).asSequence().map { runCatching { it.readText() }.getOrDefault("") }
        if ((sequenceOf(command) + scripts).none(XCODEBUILD::containsMatchIn)) return null
        return "Auto merge is off: your check uses xcodebuild, and a check that uses a simulator does not run fully in the sandbox."
    }

    /** `xcodebuild` as a program, at any path, and not as a part of another name. */
    private val XCODEBUILD = Regex("""(?<![\w.-])xcodebuild(?![\w/-]|\.\w)""")
}
