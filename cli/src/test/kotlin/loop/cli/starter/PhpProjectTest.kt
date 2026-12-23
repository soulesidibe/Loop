package loop.cli.starter

import loop.cli.InitCommandFixture
import kotlin.io.path.createDirectories
import kotlin.io.path.createFile
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

/** What `loop init` writes for a project of [PhpProject]. */
internal class PhpProjectTest : InitCommandFixture() {
    private val tested = "composer.json" to """{"require": {"php": ">=8.2", "psr/log": "^3.0"}, "scripts": {"test": "phpunit"}}"""

    @Test
    fun `a PHP project installs with Composer, then runs its test script`() {
        gitRepository()
        files(tested)

        init("--yes")

        assertEquals("composer install --no-interaction && composer test", checkCommand())
        assertContains(sandboxBlock(), "    COMPOSER_HOME: ~/.composer-loop\n")
        assertContains(sandboxBlock(), "  writable:\n    - ~/.composer-loop\n")
        assertEquals(listOf("repo.packagist.org:443"), hosts())
        assertLoads(MAC)

        files("composer.json" to """{"scripts": {"test": ["@php artisan config:clear", "@php artisan test"]}}""", "artisan" to "")
        init("--force", "--yes")
        assertEquals("composer install --no-interaction && composer test", checkCommand())
        assertContains(written(), "# A workspace has no .env")
    }

    @Test
    fun `a PHP project with no test script gets the placeholder`() {
        gitRepository()
        listOf("{}", """{"scripts": {"test": []}}""", """{"scripts": {"test": " "}}""", "{ not json").forEach { json ->
            files("composer.json" to json)

            init("--force", "--yes")

            assertEquals(null, checkCommand(), json)
            assertContains(written(), "# composer.json has no test script.")
            assertLoads(MAC)
        }
    }

    @Test
    fun `GitHub stays closed, and init says which hosts to open when a package comes from there`() {
        gitRepository()
        val pages = """"support": {"source": "https://github.com/acme/kit/tree/1.0"}, "funding": [{"url": "https://github.com/acme"}]"""
        val gitHub = """{"packages": [{"dist": {"url": "https://api.github.com/repos/php-fig/log/zipball/f16e1d5"}}]}"""
        val other = """{"packages": [{"dist": {"url": "https://example.com/kit.zip"}, $pages}]}"""

        fun named(lock: String?): Boolean {
            files(tested)
            lock?.let { files("composer.lock" to it) }
            val result = init("--force", "--yes")
            assertLoads(MAC)
            assertFalse(hosts().any { "github" in it }, written())
            val said = "The packages of Composer come from GitHub, which the sandbox blocks." in result.stdout
            assertEquals(said, "  # - api.github.com:443\n  # - codeload.github.com:443\n" in sandboxBlock(), sandboxBlock())
            return said
        }

        // With no lock file any package may come from there.
        assertEquals(true, named(null))
        assertEquals(true, named(gitHub))
        assertEquals(false, named(other))
    }

    @Test
    fun `on Linux init names no sandbox host`() {
        gitRepository()
        files(tested)

        val result = init("--yes", osName = LINUX)

        assertFalse("GitHub, which the sandbox blocks" in result.stdout, result.stdout)
        assertLoads(LINUX)
    }

    @Test
    fun `a php under the home folder is readable in the sandbox`() {
        gitRepository()
        files(tested)
        val php =
            home
                .resolve("Library/Application Support/Herd/bin")
                .createDirectories()
                .resolve("php")
                .createFile()

        init("--yes", toolPaths = mapOf("php" to php))

        assertContains(sandboxBlock(), "    - \"~/Library/Application Support/Herd/bin\"\n")
        assertLoads(MAC)
    }

    @Test
    fun `a change to what steers the build or the tests of a PHP project holds an auto merge`() {
        val check = starterCheck("composer.json" to """{"scripts": {"test": "phpunit"}}""")
        assertProtects(
            check,
            held =
                heldInAnyProject +
                    listOf(
                        "composer.json",
                        "packages/kit/composer.json",
                        "composer.lock",
                        "phpunit.xml",
                        "phpunit.xml.dist",
                        "phpunit.dist.xml",
                        "tests/Pest.php",
                        "tests/bootstrap.php",
                        "vendor/phpunit/phpunit/phpunit",
                    ),
            free =
                listOf(
                    "src/Widget.php",
                    "tests/WidgetTest.php",
                    "tests/TestCase.php",
                    "bootstrap/app.php",
                    "config/app.php",
                ),
        )
        assertNull(starterCheck("composer.json" to "{}").also { assertEquals(check.protectedPaths, it.protectedPaths) }.command)
    }
}
