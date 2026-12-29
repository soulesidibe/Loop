package loop.cli.starter

import kotlinx.serialization.json.JsonObject
import kotlin.io.path.isDirectory
import kotlin.io.path.name

/**
 * A Node project, with the tool `packageManager` names, else that of the lock file found, since another tool may have
 * left one. With no test to run it gives way to a later type of [PROJECT_TYPES]: a Laravel or a Rails project has a
 * `package.json` for its assets only.
 */
internal object NodeProject : ProjectType {
    override fun check(folder: ProjectFolder): StarterCheck? {
        if (PACKAGE_JSON !in folder.names) return null
        val json = folder.json(PACKAGE_JSON)
        val manager = json?.text("packageManager").orEmpty()
        val tool = tool(folder, manager) ?: return null
        val tested = hasTest(json)
        val check =
            when (tool) {
                "pnpm" -> pnpm(folder, tested)
                "yarn" -> yarn(folder, manager, tested)
                "bun" -> bun(folder, tested)
                else -> npm(folder, tested)
            }
        val runs = tested || (tool == "bun" && check.command != null)
        return check.takeIf { runs || !folder.hasLaterType(this) }?.let { XcodeProject.protectMixed(it, folder) }
    }

    /** A `package.json` with no `test` script is there for its tools, unless Bun has tests for its own test runner. */
    override fun hasTests(folder: ProjectFolder): Boolean {
        if (PACKAGE_JSON !in folder.names) return false
        val json = folder.json(PACKAGE_JSON)
        val tool = tool(folder, json?.text("packageManager").orEmpty()) ?: return false
        return hasTest(json) || (tool == "bun" && holdsBunTest(folder))
    }

    /** The tool that [manager], the `packageManager`, names, else that of the lock file. Null for a [DenoProject]. */
    private fun tool(
        folder: ProjectFolder,
        manager: String,
    ): String? =
        manager.substringBefore('@').takeIf { it in TOOLS }
            ?: when {
                "pnpm-lock.yaml" in folder.names -> "pnpm"
                YARN_LOCK in folder.names -> "yarn"
                BUN_LOCKS.any { it in folder.names } -> "bun"
                NPM_LOCKS.none { it in folder.names } && DenoProject.isIn(folder) -> null
                else -> "npm"
            }

    private fun holdsBunTest(folder: ProjectFolder): Boolean = folder.holdsFile(matching = BUN_TEST::matches)

    /** Whether [json], a `package.json`, has a `test` script, other than the one of `npm init`. */
    fun hasTest(json: JsonObject?): Boolean {
        val script = json?.scripts()?.text("test").orEmpty()
        return script.isNotBlank() && NO_TEST !in script
    }

    /**
     * An npm project. A workspace is a fresh clone with no `node_modules`, so the check installs them: `npm ci` with a
     * lock file, else an install that writes none in the workspace. `--prefer-offline` takes what the cache holds, since
     * a check after the attempt has no network. With no `test` script the check is a placeholder: `npm test` could never
     * pass.
     */
    private fun npm(
        folder: ProjectFolder,
        tested: Boolean,
    ): StarterCheck {
        val command =
            if (NPM_LOCKS.any { it in folder.names }) {
                "npm ci --prefer-offline && npm test"
            } else {
                "npm install --no-package-lock --prefer-offline && npm test"
            }
        return StarterCheck(
            command.takeIf { tested },
            comment = if (tested) emptyList() else listOf(noTest("npm test"), command),
            sandbox =
                SandboxSetup(
                    comment =
                        listOf(
                            "The sandboxed processes get an npm cache of their own: the sandbox closes ~/.npm, " +
                                "and npm installs nothing without one.",
                        ),
                    env = listOf(SandboxVariable("NPM_CONFIG_CACHE", "~/.npm-loop")),
                    writable = listOf("~/.npm-loop"),
                    readHome = nodeFolders(folder),
                    readHomeNames = listOf("Node"),
                    hosts = listOf(SandboxHost(NPM_REGISTRY)),
                ),
            runsTool = StarterCheck.startsWith("npm"),
            protectedPaths = PROTECTED,
        )
    }

    /**
     * A pnpm project. pnpm 10 reads `npm_config_*` and pnpm 11 `pnpm_config_*`, so both are set. The cache folder is as
     * needed as the store: pnpm 12 keeps there that it checked the lock file, and else asks the registry again.
     */
    private fun pnpm(
        folder: ProjectFolder,
        tested: Boolean,
    ): StarterCheck {
        val home = "~/.pnpm-loop"
        return locked(
            "pnpm",
            "pnpm-lock.yaml".takeIf { it in folder.names },
            "pnpm-lock.yaml",
            "pnpm install --frozen-lockfile && pnpm test",
            tested,
            SandboxSetup(
                comment = listOf("The sandboxed processes get a pnpm store and cache of their own: the sandbox closes yours."),
                env =
                    listOf(
                        SandboxVariable(
                            "npm_config_store_dir",
                            "$home/store",
                            "pnpm 10 and earlier read npm_config_*, later ones pnpm_config_*.",
                        ),
                        SandboxVariable("npm_config_cache_dir", "$home/cache"),
                        SandboxVariable("pnpm_config_store_dir", "$home/store"),
                        SandboxVariable("pnpm_config_cache_dir", "$home/cache"),
                        SandboxVariable("PNPM_HOME", "$home/home", "Where pnpm puts the version that packageManager names."),
                        SandboxVariable("XDG_RUNTIME_DIR", home, "Where pnpm 12 puts its lock files, else in /tmp, which is closed."),
                    ) + corepack(home),
                writable = listOf(home),
                readHome = nodeFolders(folder) + folder.toolFolders("pnpm"),
                readHomeNames = listOf("Node", "pnpm"),
                hosts = listOf(SandboxHost(NPM_REGISTRY)),
            ),
        )
    }

    /**
     * A Yarn project. Every Yarn stops on a settings file of the home folder it cannot read, such as `~/.yarnrc.yml`, and
     * the home of a check is the user's, which the sandbox closes: so the check gives it an empty one. Yarn 2 and later
     * read no `HTTPS_PROXY`, the way out of the sandbox.
     */
    private fun yarn(
        folder: ProjectFolder,
        manager: String,
        tested: Boolean,
    ): StarterCheck {
        val lock = folder.text(YARN_LOCK)
        val settings = folder.text(".yarnrc.yml")
        // Yarn 1 has another flag than the later versions, whose settings are in .yarnrc.yml.
        val classic =
            settings == null && !(manager.startsWith("yarn@") && !manager.startsWith("yarn@1.")) && "__metadata:" !in lock.orEmpty()
        val home = "~/.yarn-loop"
        val run = "yarn install ${if (classic) "--frozen-lockfile" else "--immutable"} && yarn test"
        val setUp = if (classic) "export HOME=\"\$TMPDIR\"" else "export HOME=\"\$TMPDIR\" YARN_HTTPS_PROXY=\"\$HTTPS_PROXY\""
        val reason =
            if (classic) {
                "Yarn stops on a ~/.yarnrc it cannot read, so the check gives it an empty home folder."
            } else {
                "Yarn stops on a ~/.yarnrc.yml it cannot read, so the check gives it an empty home folder. It reads no HTTPS_PROXY."
            }
        val env =
            if (classic) {
                listOf(SandboxVariable("YARN_CACHE_FOLDER", home))
            } else {
                listOfNotNull(
                    SandboxVariable("YARN_GLOBAL_FOLDER", home),
                    SandboxVariable(
                        "YARN_ENABLE_GLOBAL_CACHE",
                        "true",
                        "Yarn 3 and earlier keep their cache in the project, which each workspace loses.",
                    ).takeIf {
                        !cachesGlobally(manager, lock.orEmpty(), settings.orEmpty()) && !holdsYarnCache(folder)
                    },
                    SandboxVariable("YARN_ENABLE_TELEMETRY", "0"),
                )
            }
        return locked(
            "yarn",
            YARN_LOCK.takeIf { lock != null },
            YARN_LOCK,
            if (folder.sandboxed) "$setUp && $run" else run,
            tested,
            SandboxSetup(
                comment = listOf("The sandboxed processes get a Yarn cache of their own: the sandbox closes yours."),
                env =
                    env + corepack(home) +
                        SandboxVariable(
                            "COREPACK_NPM_REGISTRY",
                            "https://registry.npmjs.org",
                            "Else corepack gets Yarn from repo.yarnpkg.com.",
                        ),
                writable = listOf(home),
                readHome = nodeFolders(folder) + folder.toolFolders("yarn"),
                readHomeNames = listOf("Node", "Yarn"),
                hosts =
                    listOf(
                        SandboxHost(NPM_REGISTRY),
                        SandboxHost("registry.yarnpkg.com:443", "The registry that yarn.lock names by default."),
                    ),
            ),
            comment = if (folder.sandboxed) listOf(reason) else emptyList(),
        )
    }

    /**
     * Whether the Yarn of [manager], else of [lock], keeps its cache outside the project: Yarn 4 does, unless [settings]
     * tell it not to.
     */
    private fun cachesGlobally(
        manager: String,
        lock: String,
        settings: String,
    ): Boolean {
        val named = YARN_VERSION.find(manager)?.number()
        val locked = LOCK_VERSION.find(lock)?.number()
        val isYarn4 = named?.let { it >= YARN_4 } ?: (locked == null || locked >= YARN_4_LOCK)
        return isYarn4 && !CACHE_IN_PROJECT.containsMatchIn(settings)
    }

    private fun MatchResult.number(): Int? = groupValues[1].toIntOrNull()

    /** Whether the repository holds the cache of Yarn: it is there, and git does not ignore it. */
    private fun holdsYarnCache(folder: ProjectFolder): Boolean {
        val ignored = folder.text(".gitignore").orEmpty()
        return "!.yarn/cache" in ignored || (folder.path.resolve(".yarn/cache").isDirectory() && !YARN_IGNORED.containsMatchIn(ignored))
    }

    /** A Bun project: its `test` script, else Bun's own test runner when it has tests for it. */
    private fun bun(
        folder: ProjectFolder,
        tested: Boolean,
    ): StarterCheck {
        val own = !tested && holdsBunTest(folder)
        val home = "~/.bun-loop"
        return locked(
            "bun",
            BUN_LOCKS.firstOrNull { it in folder.names },
            "bun.lock",
            "bun install --frozen-lockfile && " + if (own) "bun test" else "bun run test",
            tested || own,
            SandboxSetup(
                comment = listOf("The sandboxed processes get a Bun cache of their own: the sandbox closes ~/.bun."),
                env = listOf(SandboxVariable("BUN_INSTALL_CACHE_DIR", home)),
                writable = listOf(home),
                readHome = nodeFolders(folder) + folder.toolFolders("bun"),
                readHomeNames = listOf("Node", "Bun"),
                hosts = listOf(SandboxHost(NPM_REGISTRY)),
            ),
        )
    }

    /** The check [command] of [tool], or a placeholder when the project has no [lock] file or is not [tested]. */
    private fun locked(
        tool: String,
        lock: String?,
        lockName: String,
        command: String,
        tested: Boolean,
        sandbox: SandboxSetup,
        comment: List<String> = emptyList(),
    ): StarterCheck {
        val problem =
            when {
                !tested -> noTest("$tool test")
                lock == null -> "There is no $lockName to install from. Make one with $tool install, commit it, then set the check command:"
                else -> null
            }
        return StarterCheck(
            command.takeIf { problem == null },
            comment = if (problem == null) comment else listOf(problem, command),
            sandbox = sandbox,
            runsTool = StarterCheck.uses(tool),
            protectedPaths = PROTECTED,
        )
    }

    private fun noTest(command: String) =
        "package.json has no test script, so $command would always fail. Add one, then set the check command:"

    /** What corepack, a `pnpm` or a `yarn` that gets the version of `packageManager`, needs, with its copies under [home]. */
    private fun corepack(home: String): List<SandboxVariable> =
        listOf(
            SandboxVariable(
                "COREPACK_HOME",
                "$home/corepack",
                "For a pnpm or a yarn of corepack, which downloads the version of packageManager.",
            ),
            SandboxVariable("NODE_USE_ENV_PROXY", "1"),
        )

    /**
     * The folders of a `node` under the home folder, as a version manager such as nvm installs it, as YAML values: the one on
     * the `PATH`, its real file's, and the global packages beside that one, where npm itself is. Empty for one elsewhere.
     */
    private fun nodeFolders(folder: ProjectFolder): List<String> {
        val node = folder.tool("node") ?: return emptyList()
        val bin = runCatching { node.toRealPath().parent }.getOrNull()
        val packages = bin?.takeIf { it.name == "bin" }?.resolveSibling("lib")?.resolve("node_modules")
        return (folder.host.toolFolders(node) + listOfNotNull(packages?.let(folder.host::underHome))).map(::yamlValue)
    }

    /** What steers the install and the tests, for every tool, since a project may change it. */
    private val PROTECTED =
        StarterCheck.ANY_PROJECT +
            listOf(
                "**/package.json",
                "**/package-lock.json",
                "**/npm-shrinkwrap.json",
                "**/yarn.lock",
                "**/pnpm-lock.yaml",
                "**/pnpm-workspace.yaml",
                "**/bun.lock",
                "**/bun.lockb",
                "**/bunfig.toml",
                "**/.npmrc",
                // Yarn runs the program that yarn-path or yarnPath names in .yarnrc or .yarnrc.yml.
                "**/.yarnrc",
                "**/.yarnrc.yml",
                ".yarn/",
                // A hook of pnpm and a patch both change an installed package.
                "**/.pnpmfile.*",
                "**/*.patch",
                // The settings of the compilers and of the test runners, with the usual names of the files they load first.
                "**/tsconfig*.json",
                "**/babel.config.*",
                "**/.babelrc*",
                "**/.swcrc",
                "**/jest.*",
                "**/vitest.*",
                "**/setupTests.*",
                "**/vite.config.*",
                "**/playwright.config.*",
                "**/cypress.config.*",
                "**/karma.conf.*",
                "**/.mocharc.*",
                "**/.nycrc*",
                // A test script often starts one of these, which choose the packages to test.
                "**/angular.json",
                "**/nx.json",
                "**/turbo.json",
                "**/.nvmrc",
                "**/.node-version",
            ) + XcodeProject.FILES

    private const val PACKAGE_JSON = "package.json"
    private const val YARN_LOCK = "yarn.lock"
    const val NPM_REGISTRY = "registry.npmjs.org:443"

    private val TOOLS = setOf("npm", "pnpm", "yarn", "bun")

    private val NPM_LOCKS = setOf("package-lock.json", "npm-shrinkwrap.json")
    private val BUN_LOCKS = listOf("bun.lock", "bun.lockb")

    /** The text of the `test` script `npm init` writes, which always fails. */
    private const val NO_TEST = "Error: no test specified"

    /** The files `bun test` runs. */
    private val BUN_TEST = Regex(""".+[._](?:test|spec)\.(?:js|jsx|ts|tsx|mjs|cjs|mts|cts)""")

    /** The version of a `yarn.lock` of Yarn 2 and later, 8 the first of Yarn 4. */
    private val LOCK_VERSION = Regex("""__metadata:\s*\n\s+version:\s*"?(\d+)""")
    private const val YARN_4_LOCK = 8
    private const val YARN_4 = 4
    private val YARN_VERSION = Regex("""^yarn@(\d+)""")

    /** A line of `.gitignore` that holds the cache of Yarn. */
    private val YARN_IGNORED = Regex("""(?m)^/?(?:\*\*/)?\.yarn(?:/|/\*{1,2}|/cache(?:/.*)?)?\s*$""")

    private val CACHE_IN_PROJECT = Regex("""(?m)^enableGlobalCache:\s*["']?false""")
}
