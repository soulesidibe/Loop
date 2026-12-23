package loop.cli.starter

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlin.io.path.name

/** A Node project, with the tool `packageManager` names, else that of the lock file found, since another tool may have left one. */
internal object NodeProject : ProjectType {
    override fun check(folder: ProjectFolder): StarterCheck? {
        if (PACKAGE_JSON !in folder.names) return null
        val json = runCatching { Json.parseToJsonElement(folder.text(PACKAGE_JSON).orEmpty()) as? JsonObject }.getOrNull()
        val manager = json?.text("packageManager").orEmpty()
        val script = (json?.get("scripts") as? JsonObject)?.text("test").orEmpty()
        val tool =
            manager.substringBefore('@').takeIf { it in TOOLS }
                ?: when {
                    "pnpm-lock.yaml" in folder.names -> "pnpm"
                    "yarn.lock" in folder.names -> "yarn"
                    else -> "npm"
                }
        return when (tool) {
            "pnpm" -> other("pnpm install --frozen-lockfile && pnpm test")
            "yarn" ->
                // Yarn 1 has another flag than the later versions, whose settings are in .yarnrc.yml.
                if (".yarnrc.yml" in folder.names || (manager.startsWith("yarn@") && !manager.startsWith("yarn@1."))) {
                    other("yarn install --immutable && yarn test")
                } else {
                    other("yarn install --frozen-lockfile && yarn test")
                }
            else -> npm(folder, tested = script.isNotBlank() && NO_TEST !in script)
        }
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
        val noTest = "package.json has no test script, so npm test would always fail. Add one, then set the check command:"
        return StarterCheck(
            command.takeIf { tested },
            comment = if (tested) emptyList() else listOf(noTest, command),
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
                    hosts = listOf(SandboxHost("registry.npmjs.org:443")),
                ),
            runsTool = StarterCheck.startsWith("npm"),
        )
    }

    /** A project of another package manager, [example] its usual command: a placeholder, since its sandbox setup is not known. */
    private fun other(example: String): StarterCheck =
        StarterCheck(
            null,
            comment =
                listOf(
                    "Set the check command, such as",
                    example,
                    "Under the sandbox, also give its cache a folder of its own in sandbox.env and sandbox.writable.",
                ),
        )

    /**
     * The folders of a `node` under the home folder, as a version manager such as nvm installs it, as `~/...`: the one on
     * the `PATH`, its real file's, and the global packages beside that one, where npm itself is. Empty for one elsewhere.
     */
    private fun nodeFolders(folder: ProjectFolder): List<String> {
        val node = folder.tool("node") ?: return emptyList()
        val bin = runCatching { node.toRealPath().parent }.getOrNull()
        val packages = bin?.takeIf { it.name == "bin" }?.resolveSibling("lib")?.resolve("node_modules")
        return folder.host.toolFolders(node) + listOfNotNull(packages?.let(folder.host::underHome))
    }

    private fun JsonObject.text(key: String): String? = (get(key) as? JsonPrimitive)?.contentOrNull

    private const val PACKAGE_JSON = "package.json"

    private val TOOLS = setOf("npm", "pnpm", "yarn")

    private val NPM_LOCKS = setOf("package-lock.json", "npm-shrinkwrap.json")

    /** The text of the `test` script `npm init` writes, which always fails. */
    private const val NO_TEST = "Error: no test specified"
}
