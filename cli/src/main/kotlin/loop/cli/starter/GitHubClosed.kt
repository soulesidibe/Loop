package loop.cli.starter

import loop.cli.InitCommand

/**
 * What `loop init` says when [packages], a plural such as "The CMake dependencies", come from github.com, which stays
 * closed (decided 2026-12-20). [hosts] are those to open, and [listed] says that the setup opens other hosts already.
 */
internal class GitHubClosed(
    private val packages: String,
    hosts: List<String> = listOf(GITHUB),
    listed: Boolean = true,
) {
    val setup =
        SandboxSetup(
            closedHosts =
                listOf(
                    "$packages come from github.com, which stays closed: through it an agent could reach any repository",
                    "there. To let the builds fetch them, ${if (listed) "add this to the list below." else "turn the next line into a setting."}",
                ) + if (listed) hosts.map { "- $it" } else listOf("network: { allow: [${hosts.joinToString()}] }"),
        )

    val step: String =
        "$packages come from github.com, which the sandbox blocks. " +
            "See the comment under sandbox in ${InitCommand.WORKFLOW} to open it."

    companion object {
        const val GITHUB = "github.com:443"
    }
}
