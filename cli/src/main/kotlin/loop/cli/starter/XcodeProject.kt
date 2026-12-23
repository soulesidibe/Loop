package loop.cli.starter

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
}
