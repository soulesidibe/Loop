package loop.cli.starter

/** The project types that `loop init` knows, in the order it looks for them: the first with a check wins. */
internal val PROJECT_TYPES: List<ProjectType> =
    listOf(
        AndroidProject,
        GradleProject,
        MavenProject,
        NodeProject,
        GoProject,
        RustProject,
        DotNetProject,
        SwiftProject,
        XcodeProject,
        RubyProject,
        DartProject,
        CMakeProject,
    )
