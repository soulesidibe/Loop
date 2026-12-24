package loop.cli.starter

/** A Gradle project. One with an Android module is an [AndroidProject]. */
internal object GradleProject : ProjectType {
    /** Whether a typed command runs the Gradle wrapper. */
    val RUNS_WRAPPER = StarterCheck.startsWith("./gradlew")

    val SANDBOX =
        SandboxSetup(
            comment =
                listOf("The sandboxed builds get a Gradle home of their own, so no agent writes ~/.gradle, which your own builds run."),
            env = listOf(SandboxVariable("GRADLE_USER_HOME", "~/.gradle-loop")),
            writable = listOf("~/.gradle-loop"),
            readOnly =
                listOf(
                    "~/.gradle/init.d",
                    "~/.gradle/gradle.properties",
                    "~/.gradle-loop/init.d",
                    "~/.gradle-loop/init.gradle",
                    "~/.gradle-loop/init.gradle.kts",
                    "~/.gradle-loop/gradle.properties",
                ),
            readHome = listOf("~/Library/Java/JavaVirtualMachines"),
            readHomeNames = listOf("the JDKs"),
            hosts = listOf(SandboxHost("repo.maven.apache.org:443"), SandboxHost("*.gradle.org")),
        )

    /** What steers the build and the tests. Loop's own list has the build files, the wrapper and `gradle/`. */
    val PROTECTED =
        StarterCheck.ANY_PROJECT +
            listOf(
                "**/buildSrc/",
                "**/lint.xml",
                "**/proguard-rules.pro",
                // The rules that ./gradlew build checks, where the plugins look for them.
                "**/config/checkstyle/",
                "**/config/pmd/",
                "**/config/codenarc/",
                "**/config/detekt/",
                "**/.editorconfig",
                // What the test runners read: each can leave tests out.
                "**/junit-platform.properties",
                "**/kotest.properties",
                "**/testng.xml",
            ) + XcodeProject.FILES

    private val FILES = setOf("gradlew", "build.gradle", "build.gradle.kts", "settings.gradle", "settings.gradle.kts")

    fun isIn(folder: ProjectFolder): Boolean = FILES.any { it in folder.names }

    override fun check(folder: ProjectFolder): StarterCheck? =
        if (isIn(folder)) {
            XcodeProject.protectMixed(
                StarterCheck("./gradlew build", sandbox = SANDBOX, runsTool = RUNS_WRAPPER, protectedPaths = PROTECTED),
                folder,
            )
        } else {
            null
        }
}
