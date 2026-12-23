package loop.cli.starter

/** The project types that `loop init` knows, in the order it looks for them: the first with a check wins. */
internal val PROJECT_TYPES: List<ProjectType> =
    listOf(
        AndroidProject,
        GradleProject,
        NodeProject,
        DenoProject,
        PythonProject,
        PhpProject,
        SwiftProject,
        XcodeProject,
    )

/** Whether a type after [type] in [PROJECT_TYPES] knows this folder, for a type that then gives way to it. */
internal fun ProjectFolder.hasLaterType(type: ProjectType): Boolean =
    PROJECT_TYPES.dropWhile { it != type }.drop(1).any { it.check(this) != null }
