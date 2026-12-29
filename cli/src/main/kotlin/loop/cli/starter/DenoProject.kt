package loop.cli.starter

import kotlinx.serialization.json.JsonObject

/**
 * A Deno project: its `test` task, else `deno test` with the permissions `deno.json` states for the tests. Deno installs
 * by itself what its lock file names. One with no test gives way to a later type, as a [NodeProject] does.
 */
internal object DenoProject : ProjectType {
    private val CONFIGS = listOf("deno.json", "deno.jsonc")
    private const val LOCK = "deno.lock"

    fun isIn(folder: ProjectFolder): Boolean = (CONFIGS + LOCK).any { it in folder.names }

    override fun check(folder: ProjectFolder): StarterCheck? {
        if (!isIn(folder)) return null
        val config = config(folder)
        val task = hasTask(config) || NodeProject.hasTest(folder.json("package.json"))
        val permissions = (config?.get("test") as? JsonObject)?.containsKey("permissions") == true
        val frozen = if (LOCK in folder.names) " --frozen" else ""
        val own = "deno test$frozen" + if (permissions) " -P" else ""
        val command =
            when {
                task -> (if (LOCK in folder.names) "deno install --frozen && " else "") + "deno task test"
                folder.holdsFile(matching = TEST::matches) -> own
                folder.hasLaterType(this) -> return null
                else -> null
            }
        return StarterCheck(
            command,
            comment =
                when {
                    command == null -> listOf("No test task and no test file was found. Add one, then set the check command:", own)
                    task || permissions -> emptyList()
                    else ->
                        listOf(
                            "Deno gives a test no permission. Name those it needs, such as --allow-read, or state them in deno.json.",
                        )
                },
            sandbox =
                SandboxSetup(
                    comment = listOf("The sandboxed processes get a Deno cache of their own: the sandbox closes yours."),
                    env = listOf(SandboxVariable("DENO_DIR", "~/.deno-loop"), SandboxVariable("DENO_NO_UPDATE_CHECK", "1")),
                    writable = listOf("~/.deno-loop"),
                    readHome = folder.toolFolders("deno"),
                    readHomeNames = listOf("Deno"),
                    hosts =
                        listOf(
                            SandboxHost("jsr.io:443"),
                            SandboxHost("deno.land:443"),
                            SandboxHost(NodeProject.NPM_REGISTRY, "For the npm: packages."),
                        ),
                ),
            runsTool = StarterCheck.uses("deno"),
            protectedPaths = PROTECTED,
        )
    }

    /** Beside a [NodeProject] with tests, only a `test` task of its own counts: else Deno runs the tests of that project. */
    override fun hasTests(folder: ProjectFolder): Boolean =
        folder.checkOf(this)?.command != null && (hasTask(config(folder)) || !NodeProject.hasTests(folder))

    private fun config(folder: ProjectFolder): JsonObject? = CONFIGS.firstNotNullOfOrNull { folder.json(it) }

    /** Whether [config], a `deno.json`, has a `test` task. */
    private fun hasTask(config: JsonObject?): Boolean = (config?.get("tasks") as? JsonObject)?.contains("test") == true

    /** What steers the tests. `vendor/` holds the modules when `deno.json` turns it on, and nothing checks an edit there. */
    private val PROTECTED =
        StarterCheck.ANY_PROJECT +
            listOf(
                "**/deno.json",
                "**/deno.jsonc",
                "**/deno.lock",
                "**/package.json",
                "**/import_map.json",
                "**/.npmrc",
                "vendor/",
            )

    /** The files `deno test` runs. */
    private val TEST = Regex("""(?:.+[._])?test\.(?:ts|tsx|mts|js|mjs|jsx)""")
}
