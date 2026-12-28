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
        check != null && (!tested || check.hasCheck)
    }

/** Each type of [PROJECT_TYPES] as a sentence of `loop init` names it, before the word project. */
internal val PROJECT_TYPE_NAMES: Map<ProjectType, String> =
    mapOf(
        AndroidProject to "Android",
        GradleProject to "Gradle",
        MavenProject to "Maven",
        NodeProject to "Node",
        DenoProject to "Deno",
        GoProject to "Go",
        RustProject to "Rust",
        PythonProject to "Python",
        PhpProject to "PHP",
        DotNetProject to ".NET",
        SwiftProject to "Swift",
        XcodeProject to "Xcode",
        RubyProject to "Ruby",
        DartProject to "Dart",
        CMakeProject to "CMake",
    )

/**
 * The names of the types that know this folder after the first one, whose check alone `loop init` writes: no check builds
 * or tests them. Not Gradle after Android, which is one build. Not Xcode: a type that can hold an Xcode project protects
 * its files and says what the check does not build, see [XcodeProject.protectMixed].
 */
internal fun ProjectFolder.typesWithNoCheck(): List<String> {
    val first = PROJECT_TYPES.firstOrNull { checkOf(it) != null } ?: return emptyList()
    return PROJECT_TYPES
        .dropWhile { it != first }
        .drop(1)
        .filterNot { it == XcodeProject || (first == AndroidProject && it == GradleProject) }
        .filter { checkOf(it) != null }
        .map { PROJECT_TYPE_NAMES[it] ?: "second" }
}
