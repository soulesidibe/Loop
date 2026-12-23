package loop.cli.starter

/**
 * A Maven project. `MAVEN_USER_HOME` is a variable of the Maven wrapper, for its downloads. Under a sandbox Loop also puts
 * Maven's local repository there (`MavenEnv` in the core), so the check after an attempt finds what the attempt got.
 */
internal object MavenProject : ProjectType {
    override fun check(folder: ProjectFolder): StarterCheck? {
        if ("pom.xml" !in folder.names) return null
        val wrapper = WRAPPER in folder.names
        val maven = folder.installation("mvn", "boot")
        return StarterCheck(
            if (wrapper) "./$WRAPPER -B verify" else "mvn -B verify",
            sandbox =
                SandboxSetup(
                    comment =
                        listOf(
                            "The sandboxed builds get a Maven folder of their own, so no agent writes ~/.m2, which your own " +
                                "builds run.",
                            "Loop puts the local repository in it. Your ~/.m2/settings.xml stays closed: it can hold passwords.",
                        ),
                    env = listOf(SandboxVariable("MAVEN_USER_HOME", "~/.m2-loop")),
                    writable = listOf("~/.m2-loop"),
                    readHome = (listOf(JDKS) + folder.installation("java", "release") + maven).distinct(),
                    readHomeNames = if (maven.isEmpty()) listOf("the JDKs") else listOf("the JDKs", "Maven"),
                    hosts = listOf(SandboxHost("repo.maven.apache.org:443")),
                ),
            runsTool = { RUNS_WRAPPER(it) || RUNS_MAVEN(it) },
            protectedPaths = PROTECTED,
        )
    }

    /** What steers the build and the tests, with the files of the test runners, which can leave tests out. */
    private val PROTECTED =
        StarterCheck.ANY_PROJECT +
            listOf(
                "**/pom.xml",
                "mvnw",
                "mvnw.cmd",
                ".mvn/",
                "**/junit-platform.properties",
                "**/kotest.properties",
                "**/testng.xml",
            )

    private const val WRAPPER = "mvnw"
    private const val JDKS = "~/Library/Java/JavaVirtualMachines"
    private val RUNS_WRAPPER = StarterCheck.startsWith("./$WRAPPER")
    private val RUNS_MAVEN = StarterCheck.startsWith("mvn")
}
