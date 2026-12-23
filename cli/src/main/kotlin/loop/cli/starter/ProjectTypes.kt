package loop.cli.starter

/** The project types that `loop init` knows, in the order it looks for them: the first with a check wins. */
internal val PROJECT_TYPES: List<ProjectType> =
    listOf(
        AndroidProject,
        GradleProject,
        MavenProject,
        NodeProject,
        DenoProject,
        GoProject,
        RustProject,
        PythonProject,
        PhpProject,
        DotNetProject,
        SwiftProject,
        XcodeProject,
        RubyProject,
        DartProject,
        CMakeProject,
    )

/**
 * Whether a type after [type] in [PROJECT_TYPES] knows this folder, for a type that then gives way to it. With [tested],
 * only one that has a command for its check.
 */
internal fun ProjectFolder.hasLaterType(
    type: ProjectType,
    tested: Boolean = false,
): Boolean =
    PROJECT_TYPES.dropWhile { it != type }.drop(1).any { later ->
        val check = checkOf(later)
        check != null && (!tested || check.command != null)
    }
