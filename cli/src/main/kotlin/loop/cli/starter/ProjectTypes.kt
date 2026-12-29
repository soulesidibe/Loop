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

/** The first type of [PROJECT_TYPES] with a check for this folder, or null for none. */
private fun ProjectFolder.firstType(): ProjectType? = PROJECT_TYPES.firstOrNull { checkOf(it) != null }

/**
 * The check that `loop init` offers for this folder: that of its [firstType], else a placeholder. Beside any type other
 * than Xcode, also with no type, the iOS code that the check does not build is protected, see [XcodeProject.protectMixed].
 */
internal fun ProjectFolder.starterCheck(): StarterCheck {
    val type = firstType()
    val check = type?.let(::checkOf) ?: StarterCheck.UNKNOWN
    return if (type == XcodeProject) check else XcodeProject.protectMixed(check, this, topFiles = type?.buildsSwift != true)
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
 * The names of the types with tests in this folder other than the first one, whose check alone `loop init` writes: no
 * check runs these tests. A type before the first one gave way to it, see [ProjectType.hasTests]. Not Gradle after
 * Android, which is one build. Not Xcode: beside another type, init protects its files and says what the check does
 * not build, see [starterCheck].
 */
internal fun ProjectFolder.typesWithNoCheck(): List<String> {
    val first = firstType() ?: return emptyList()
    return PROJECT_TYPES
        .filterNot { it == first || it == XcodeProject || (first == AndroidProject && it == GradleProject) }
        .filter { it.hasTests(this) }
        .map { PROJECT_TYPE_NAMES[it] ?: "second" }
}
