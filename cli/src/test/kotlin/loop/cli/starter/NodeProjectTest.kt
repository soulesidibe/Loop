package loop.cli.starter

import loop.cli.InitCommandFixture
import java.nio.file.Files
import kotlin.io.path.createDirectories
import kotlin.io.path.createFile
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/** What `loop init` writes for a project of [NodeProject]. */
internal class NodeProjectTest : InitCommandFixture() {
    @Test
    fun `an npm project with a lock file installs its dependencies, then runs npm test`() {
        packageJson()
        project.resolve("package-lock.json").writeText("{}\n")
        gitRepository()

        init("--yes")

        val text = written()
        assertContains(text, """- { type: command, run: "npm ci --prefer-offline && npm test" }""")
        assertContains(text, "registry.npmjs.org:443")
        // The sandbox denies ~/.npm, where npm keeps its cache, so npm installs nothing without a cache of its own.
        assertContains(sandboxBlock(text), "    NPM_CONFIG_CACHE: ~/.npm-loop\n")
        assertContains(sandboxBlock(text), "  writable:\n    - ~/.npm-loop\n")
        assertLoads(MAC)
    }

    @Test
    fun `an npm project with no lock file installs without writing one in the workspace`() {
        packageJson()
        gitRepository()

        init("--yes")

        assertContains(written(), """- { type: command, run: "npm install --no-package-lock --prefer-offline && npm test" }""")
        assertLoads(MAC)
    }

    @Test
    fun `an npm project with no test script gets the placeholder and keeps the npm sandbox setup`() {
        val scripts =
            mapOf(
                "no script" to null,
                "the script npm init writes" to "echo \"Error: no test specified\" && exit 1",
                "a blank script" to " ",
            )
        gitRepository()
        scripts.forEach { (name, script) ->
            packageJson(script)

            val result = init("--force", "--yes")

            assertEquals(0, result.statusCode, "$name: ${result.output}")
            val text = written()
            assertContains(text, PLACEHOLDER, message = name)
            assertContains(text, "package.json has no test script")
            // npm ci fails with no lock file, so the comment names the command that fits the project.
            assertContains(text, "# npm install --no-package-lock --prefer-offline && npm test\n")
            assertContains(text, "NPM_CONFIG_CACHE: ~/.npm-loop")
            assertContains(result.stdout, SET_CHECK)
            assertLoads(MAC)
        }
    }

    @Test
    fun `a package json that is not JSON gets the placeholder`() {
        project.resolve("package.json").writeText("{ not json\n")
        gitRepository()

        val result = init("--yes")

        assertEquals(0, result.statusCode, result.output)
        assertContains(written(), PLACEHOLDER)
        assertLoads(MAC)
    }

    @Test
    fun `a pnpm or yarn project gets the placeholder that names its command`() {
        gitRepository()
        val pnpm = "pnpm install --frozen-lockfile && pnpm test"
        val yarn = "yarn install --immutable && yarn test"
        val cases =
            listOf(
                Triple("pnpm-lock.yaml", "", pnpm),
                Triple("yarn.lock", "", "yarn install --frozen-lockfile && yarn test"),
                Triple("yarn.lock", ", \"packageManager\": \"yarn@1.22.22\"", "yarn install --frozen-lockfile && yarn test"),
                Triple(null, ", \"packageManager\": \"pnpm@9.1.0\"", pnpm),
                Triple(null, ", \"packageManager\": \"yarn@4.2.0\"", yarn),
                // packageManager names the tool in use, whatever lock file another one left.
                Triple("yarn.lock", ", \"packageManager\": \"pnpm@9.1.0\"", pnpm),
                Triple("pnpm-lock.yaml", ", \"packageManager\": \"yarn@4.2.0\"", yarn),
                // A tool init does not know says nothing of the Yarn version.
                Triple("yarn.lock", ", \"packageManager\": \"bun@1.1.0\"", "yarn install --frozen-lockfile && yarn test"),
            )
        cases.forEach { (lock, more, command) ->
            packageJson(more = more)
            lock?.let { project.resolve(it).writeText("") }

            init("--force", "--yes")

            assertContains(written(), PLACEHOLDER)
            assertContains(written(), command)
            assertLoads(MAC)
            lock?.let { Files.delete(project.resolve(it)) }
        }
    }

    @Test
    fun `an npm packageManager wins over the lock file another tool left`() {
        gitRepository()
        packageJson(more = ", \"packageManager\": \"npm@10.8.0\"")
        listOf("yarn.lock", "pnpm-lock.yaml").forEach { lock ->
            project.resolve(lock).writeText("")

            init("--force", "--yes")

            assertContains(
                written(),
                """- { type: command, run: "npm install --no-package-lock --prefer-offline && npm test" }""",
                message = lock,
            )
            assertLoads(MAC)
            Files.delete(project.resolve(lock))
        }
    }

    @Test
    fun `a node under the home folder is readable in the sandbox, with its global packages, and one outside adds nothing`() {
        packageJson()
        gitRepository()
        val version = home.resolve(".nvm/versions/node/v22.1.0")
        val node =
            version
                .resolve("bin")
                .createDirectories()
                .resolve("node")
                .createFile()

        init("--yes", toolPaths = mapOf("node" to node))

        val inside = sandboxBlock().substringAfter("  read_home:\n")
        assertContains(inside, "    - ~/.nvm/versions/node/v22.1.0/bin\n")
        assertContains(inside, "    - ~/.nvm/versions/node/v22.1.0/lib/node_modules\n")
        assertLoads(MAC)

        init("--force", "--yes", tools = setOf("claude", "node"))
        assertFalse("read_home" in written(), written())
    }

    @Test
    fun `on Linux an npm project gets the command and no sandbox setup`() {
        packageJson()
        project.resolve("package-lock.json").writeText("{}\n")
        gitRepository()

        init("--yes", osName = LINUX)

        assertContains(written(), """- { type: command, run: "npm ci --prefer-offline && npm test" }""")
        assertFalse("NPM_CONFIG_CACHE" in written(), written())
        assertLoads(LINUX)
    }

    @Test
    fun `Loop-544 typing the detected npm check gives the same workflow as Return`() {
        val returned = answered("package.json", "\n\n")
        val typed = answered("package.json", "\n  npm install --no-package-lock --prefer-offline && npm test  \n")

        assertEquals(returned, typed)
        assertContains(typed, "registry.npmjs.org:443")
    }

    @Test
    fun `Loop-544 a typed npm variant keeps the npm network allow list`() {
        val text = answered("package.json", "\nnpm run test\n")

        assertContains(text, """- { type: command, run: "npm run test" }""")
        assertContains(text, "      - registry.npmjs.org:443\n")
        assertLoads(MAC)
    }
}
