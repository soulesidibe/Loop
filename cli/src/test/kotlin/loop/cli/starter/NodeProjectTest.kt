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
import kotlin.test.assertNull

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

    /** A project of another Node tool: its files, what follows the name in `package.json`, and the check it gets. */
    private class Case(
        val command: String,
        val more: String = "",
        val files: Map<String, String> = emptyMap(),
        val test: String? = "node --test",
    )

    private fun checked(case: Case): String {
        packageJson(case.test, case.more)
        case.files.forEach { (name, text) -> project.resolve(name).also { it.parent.createDirectories() }.writeText(text) }
        val result = init("--force", "--yes")
        assertEquals(0, result.statusCode, result.output)
        assertLoads(MAC)
        case.files.keys.forEach { Files.delete(project.resolve(it)) }
        return written()
    }

    private fun run(command: String) = """- { type: command, run: "${command.replace("\"", "\\\"")}" }"""

    @Test
    fun `packageManager, then the lock file, names the Node tool whose check installs from the lock file`() {
        gitRepository()
        val pnpmLock = "pnpm-lock.yaml" to "lockfileVersion: '9.0'\n"
        val yarn1 = "yarn.lock" to "# yarn lockfile v1\n"
        val yarn4 = "yarn.lock" to "__metadata:\n  version: 8\n"
        val bun = "bun install --frozen-lockfile && bun run test"
        val cases =
            listOf(
                Case(PNPM, files = mapOf(pnpmLock)),
                Case(YARN_1, files = mapOf(yarn1)),
                Case(YARN_1, ", \"packageManager\": \"yarn@1.22.22\"", mapOf(yarn1)),
                Case(YARN_4, ", \"packageManager\": \"yarn@4.2.0\"", mapOf("yarn.lock" to "")),
                Case(YARN_4, files = mapOf(yarn4)),
                Case(YARN_4, files = mapOf("yarn.lock" to "", ".yarnrc.yml" to "nodeLinker: node-modules\n")),
                Case(bun, files = mapOf("bun.lock" to "{}")),
                Case(bun, files = mapOf("bun.lockb" to "")),
                // packageManager names the tool in use, whatever lock file another one left.
                Case(PNPM, ", \"packageManager\": \"pnpm@9.1.0+sha512.ab\"", mapOf(yarn1, pnpmLock)),
                Case(bun, ", \"packageManager\": \"bun@1.1.0\"", mapOf(yarn1, "bun.lock" to "{}")),
                // A tool init does not know says nothing.
                Case(YARN_1, ", \"packageManager\": \"vlt@1.0.0\"", mapOf(yarn1)),
            )
        cases.forEach { case -> assertContains(checked(case), run(case.command)) }
    }

    @Test
    fun `a Node tool other than npm with no lock file or no test script gets the placeholder that says why`() {
        gitRepository()
        val noLock = checked(Case(PNPM, ", \"packageManager\": \"pnpm@9.1.0\""))
        assertContains(noLock, PLACEHOLDER)
        assertContains(noLock, "# There is no pnpm-lock.yaml to install from.")
        assertContains(noLock, "# $PNPM\n")

        val noTest = checked(Case(PNPM, files = mapOf("pnpm-lock.yaml" to ""), test = null))
        assertContains(noTest, PLACEHOLDER)
        assertContains(noTest, "# package.json has no test script, so pnpm test would always fail.")
        assertContains(noTest, "    pnpm_config_store_dir: ~/.pnpm-loop/store\n")
    }

    @Test
    fun `a Bun project with no test script runs its own test files, and gets the placeholder with none`() {
        gitRepository()
        val lock = "bun.lock" to "{}"
        val none = checked(Case("", files = mapOf(lock, "src/one.ts" to "", "node_modules/a/a.test.js" to ""), test = null))
        assertContains(none, PLACEHOLDER)
        val own = checked(Case("", files = mapOf(lock, "src/one.test.ts" to ""), test = null))
        assertContains(own, run("bun install --frozen-lockfile && bun test"))
    }

    @Test
    fun `each Node tool gets a cache folder of its own and only its registry hosts`() {
        gitRepository()
        val pnpm = sandboxBlock(checked(Case(PNPM, files = mapOf("pnpm-lock.yaml" to ""))))
        listOf("npm_config", "pnpm_config").forEach { prefix ->
            assertContains(pnpm, "    ${prefix}_store_dir: ~/.pnpm-loop/store\n")
            assertContains(pnpm, "    ${prefix}_cache_dir: ~/.pnpm-loop/cache\n")
        }
        assertContains(pnpm, "    XDG_RUNTIME_DIR: ~/.pnpm-loop\n")
        assertContains(pnpm, "  writable:\n    - ~/.pnpm-loop\n")
        assertEquals(listOf("registry.npmjs.org:443"), hosts(pnpm))

        val yarn1 = sandboxBlock(checked(Case(YARN_1, files = mapOf("yarn.lock" to ""))))
        assertContains(yarn1, "    YARN_CACHE_FOLDER: ~/.yarn-loop\n")
        assertEquals(listOf("registry.npmjs.org:443", "registry.yarnpkg.com:443"), hosts(yarn1))

        val yarn4 = sandboxBlock(checked(Case(YARN_4, files = mapOf("yarn.lock" to "__metadata:\n  version: 8\n"))))
        assertContains(yarn4, "    YARN_GLOBAL_FOLDER: ~/.yarn-loop\n")
        assertContains(yarn4, "  writable:\n    - ~/.yarn-loop\n")
        assertFalse("YARN_ENABLE_GLOBAL_CACHE" in yarn4, yarn4)

        val bun = sandboxBlock(checked(Case("", files = mapOf("bun.lock" to "{}"))))
        assertContains(bun, "    BUN_INSTALL_CACHE_DIR: ~/.bun-loop\n")
        assertEquals(listOf("registry.npmjs.org:443"), hosts(bun))
    }

    @Test
    fun `a Yarn that keeps its cache in the project uses the shared one, unless the project commits its cache`() {
        gitRepository()
        val yarn3 = "yarn.lock" to "__metadata:\n  version: 6\n"
        val yarn4 = "yarn.lock" to "__metadata:\n  version: 8\n"
        val shared = "    YARN_ENABLE_GLOBAL_CACHE: \"true\"\n"
        assertContains(checked(Case(YARN_4, files = mapOf(yarn3))), shared)
        assertContains(checked(Case(YARN_4, files = mapOf(yarn4, ".yarnrc.yml" to "enableGlobalCache: false\n"))), shared)
        assertFalse(shared in checked(Case(YARN_4, files = mapOf(yarn3, ".gitignore" to ".yarn/*\n!.yarn/cache\n"))))
        // The cache of the repository, and one that git ignores.
        project.resolve(".yarn/cache").createDirectories()
        assertFalse(shared in checked(Case(YARN_4, files = mapOf(yarn3))))
        assertContains(checked(Case(YARN_4, files = mapOf(yarn3, ".gitignore" to ".yarn/*\n"))), shared)
    }

    @Test
    fun `on Linux a Yarn project keeps its home folder and proxy as they are`() {
        packageJson()
        project.resolve("yarn.lock").writeText("__metadata:\n  version: 8\n")
        gitRepository()

        init("--yes", osName = LINUX)

        assertContains(written(), run("yarn install --immutable && yarn test"))
        assertLoads(LINUX)
    }

    @Test
    fun `a typed command of the same Node tool keeps its sandbox setup`() {
        packageJson()
        project.resolve("yarn.lock").writeText("")
        gitRepository()

        init(stdin = "\nHOME=/tmp yarn vitest\n")

        assertContains(written(), run("HOME=/tmp yarn vitest"))
        assertContains(sandboxBlock(), "YARN_CACHE_FOLDER: ~/.yarn-loop")
    }

    @Test
    fun `a Node project with no test script gives way to a later type of the same folder, and only then`() {
        gitRepository()
        val composer = "composer.json" to """{"scripts": {"test": "phpunit"}}"""
        val xcode = "App.xcodeproj/project.pbxproj" to ""
        val swift = "Package.swift" to "// swift-tools-version:5.9\n"

        assertContains(checked(Case("", files = mapOf(composer), test = null)), "composer install")
        assertContains(checked(Case("", files = mapOf(composer, "pnpm-lock.yaml" to ""), test = null)), "composer install")
        assertContains(checked(Case("", files = mapOf(composer, "bun.lock" to "{}"), test = null)), "composer install")
        assertContains(checked(Case("", files = mapOf(swift), test = null)), "swift test")
        assertContains(checked(Case("", files = mapOf(composer))), "npm test")
        assertContains(checked(Case("", files = mapOf("settings.gradle.kts" to ""), test = null)), "./gradlew build")
        assertContains(checked(Case("", files = mapOf(xcode), test = null)), "xcodebuild test")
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
    fun `the folders of a node and a pnpm in a folder with a space are in the workflow once`() {
        packageJson()
        project.resolve("pnpm-lock.yaml").writeText("")
        gitRepository()
        val bin = home.resolve("Library/Application Support/fnm/bin").createDirectories()

        init("--yes", toolPaths = listOf("node", "pnpm").associateWith { bin.resolve(it).createFile() })

        val inside =
            sandboxBlock()
                .substringAfter("  read_home:\n")
                .substringBefore("  #")
                .lines()
                .map { it.trim() }
        assertEquals(1, inside.count { "fnm/bin" in it }, "$inside")
        assertContains(inside, "- \"~/Library/Application Support/fnm/bin\"")
        assertLoads(MAC)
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

    private companion object {
        const val PNPM = "pnpm install --frozen-lockfile && pnpm test"
        const val YARN_1 = "export HOME=\"\$TMPDIR\" && yarn install --frozen-lockfile && yarn test"
        const val YARN_4 = "export HOME=\"\$TMPDIR\" YARN_HTTPS_PROXY=\"\$HTTPS_PROXY\" && yarn install --immutable && yarn test"
    }

    @Test
    fun `a change to what steers the build or the tests of a Node project holds an auto merge, with each tool`() {
        val test = """{"scripts": {"test": "vitest"}}"""
        val check = starterCheck("package.json" to test)
        assertProtects(
            check,
            held =
                heldInAnyProject +
                    listOf(
                        "package.json",
                        "ios/App.xcodeproj/project.pbxproj",
                        "ios/App.xcworkspace/contents.xcworkspacedata",
                        "packages/web/package.json",
                        "package-lock.json",
                        "npm-shrinkwrap.json",
                        "yarn.lock",
                        "pnpm-lock.yaml",
                        "pnpm-workspace.yaml",
                        "bun.lock",
                        "bun.lockb",
                        "bunfig.toml",
                        ".npmrc",
                        ".yarnrc",
                        ".yarnrc.yml",
                        ".yarn/releases/yarn-4.6.0.cjs",
                        ".pnpmfile.cjs",
                        "patches/vitest@3.0.0.patch",
                        "tsconfig.json",
                        "packages/web/tsconfig.build.json",
                        "jest.config.js",
                        "jest.setup.ts",
                        "packages/web/vitest.config.mts",
                        "vitest.workspace.ts",
                        "vitest.setup.ts",
                        "vite.config.ts",
                        "playwright.config.ts",
                        "cypress.config.ts",
                        "karma.conf.js",
                        ".mocharc.yml",
                        "src/setupTests.ts",
                        "babel.config.js",
                        ".babelrc",
                        ".swcrc",
                        ".nycrc.json",
                        "angular.json",
                        "nx.json",
                        "turbo.json",
                        ".nvmrc",
                        ".node-version",
                    ),
            free =
                listOf(
                    "src/index.ts",
                    "src/config.ts",
                    "src/patches.ts",
                    "src/package.ts",
                    "src/vite.ts",
                    "test/widget.test.ts",
                    "src/__tests__/widget.spec.tsx",
                    "src/__snapshots__/widget.test.ts.snap",
                    "public/manifest.json",
                    "index.html",
                ),
        )
        assertNull(starterCheck("package.json" to "{}").also { assertEquals(check.protectedPaths, it.protectedPaths) }.command)
        listOf("pnpm-lock.yaml", "yarn.lock", "bun.lock").forEach { lock ->
            assertEquals(check.protectedPaths, starterCheck("package.json" to test, lock to "").protectedPaths, lock)
        }
    }

    @Test
    fun `a React Native project protects its ios folder and tells the user`() {
        val check =
            starterCheck(
                "package.json" to """{"name": "app", "scripts": {"test": "jest"}}""",
                "ios/App.xcodeproj/project.pbxproj" to "",
                "ios/App.xcworkspace/contents.xcworkspacedata" to "",
            )
        assertContains(check.protectedPaths, "ios/")
        assertContains(XcodeProject.nextSteps(check, autoMerge = true), "The check does not build ios/, so a change there waits for you.")
    }
}
