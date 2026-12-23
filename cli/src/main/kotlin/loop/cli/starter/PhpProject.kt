package loop.cli.starter

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import loop.cli.InitCommand

/**
 * A PHP project with Composer: an install, then its `test` script. Composer gets the packages of packagist.org from
 * GitHub, whose hosts `loop init` leaves closed (decided 2026-12-20), so they are named to the user.
 */
internal object PhpProject : ProjectType {
    private const val COMPOSER_JSON = "composer.json"
    private const val COMPOSER_LOCK = "composer.lock"
    private const val HOME = "~/.composer-loop"

    override fun check(folder: ProjectFolder): StarterCheck? {
        if (COMPOSER_JSON !in folder.names) return null
        val json = folder.json(COMPOSER_JSON)
        val scripts = json?.scripts()
        val tested = (scripts?.get("test") as? JsonArray)?.isNotEmpty() ?: !scripts?.text("test").isNullOrBlank()
        val command = "composer install --no-interaction && composer test"
        val gitHub = fromGitHub(folder, json)
        val laravel =
            if ("artisan" in folder.names) {
                listOf("A workspace has no .env, which git ignores. When the tests need one, make it before composer test.")
            } else {
                emptyList()
            }
        return StarterCheck(
            command.takeIf { tested },
            comment =
                laravel +
                    if (tested) emptyList() else listOf("composer.json has no test script. Add one, then set the check command:", command),
            sandbox =
                SandboxSetup(
                    comment =
                        listOf(
                            "The sandboxed processes get a Composer home of their own: the sandbox closes yours, where your tokens are.",
                        ),
                    env = listOf(SandboxVariable("COMPOSER_HOME", HOME), SandboxVariable("COMPOSER_CACHE_DIR", "$HOME/cache")),
                    writable = listOf(HOME),
                    readHome = (folder.toolFolders("php") + folder.toolFolders("composer")).distinct(),
                    readHomeNames = listOf("PHP", "Composer"),
                    hosts = listOf(SandboxHost("repo.packagist.org:443")),
                    closedHosts = if (gitHub) GITHUB_CLOSED else emptyList(),
                ),
            nextSteps = if (gitHub && folder.sandboxed) listOf(OPEN_GITHUB) else emptyList(),
            runsTool = StarterCheck.uses("composer"),
            protectedPaths = PROTECTED,
        )
    }

    /** Whether a package comes from GitHub: `composer.lock` says so, and without one any package may. */
    private fun fromGitHub(
        folder: ProjectFolder,
        json: JsonObject?,
    ): Boolean =
        folder.text(COMPOSER_LOCK)?.let { GITHUB_URL.containsMatchIn(it) }
            ?: listOf("require", "require-dev").any { key -> (json?.get(key) as? JsonObject)?.keys.orEmpty().any { '/' in it } }

    /** What steers the install and the tests. PHPUnit and Pest load the two files of `tests/` before the tests. */
    private val PROTECTED =
        StarterCheck.ANY_PROJECT +
            listOf(
                "**/composer.json",
                "**/composer.lock",
                "**/phpunit.xml*",
                "**/phpunit.dist.xml",
                "**/tests/Pest.php",
                "**/tests/bootstrap.php",
                "vendor/",
            )

    /** The `url` of a source or a dist on GitHub, not the links to its pages, which are under other keys. */
    private val GITHUB_URL = Regex(""""url"\s*:\s*"https://(?:api\.)?github\.com/(?:repos/[^"]+/zipball/|[^"]+\.git")""")

    private val GITHUB_CLOSED =
        listOf(
            "The packages of Composer come from GitHub, which stays closed: through it an agent could reach any",
            "repository there. To let the builds fetch them, add these two hosts to the list.",
            "- api.github.com:443",
            "- codeload.github.com:443",
        )

    private const val OPEN_GITHUB =
        "The packages of Composer come from GitHub, which the sandbox blocks. " +
            "See the comment under sandbox in ${InitCommand.WORKFLOW} to open it."
}
