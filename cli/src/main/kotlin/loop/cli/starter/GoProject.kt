package loop.cli.starter

/**
 * A Go module, or a Go workspace, whose `go.work` names several. In a workspace `./...` covers one module at most, so the
 * check uses the `work` pattern of Go 1.25, which covers them all. With one `main` package, `go build` would leave its
 * program in the workspace, as a new file of the result, so the check writes it nowhere.
 */
internal object GoProject : ProjectType {
    override fun check(folder: ProjectFolder): StarterCheck? {
        val workspace = GO_WORK in folder.names
        if (!workspace && GO_MOD !in folder.names) return null
        val packages = if (workspace) "work" else "./..."
        val command = "go build -o /dev/null $packages && go test $packages"
        val outside = listOf(GO_WORK, GO_MOD).firstOrNull { file -> folder.text(file)?.let(::leavesFolder) == true }
        return StarterCheck(
            command.takeIf { outside == null },
            comment =
                if (outside == null) {
                    emptyList()
                } else {
                    listOf(
                        "$outside names a module in a folder outside this repository. Loop checks a clone of the repository alone,",
                        "where that folder is missing. Name a published version, then set the check command:",
                        command,
                    )
                },
            sandbox =
                SandboxSetup(
                    comment =
                        listOf(
                            "The sandboxed processes get a Go folder of their own for the modules and the build cache: " +
                                "the sandbox closes ~/go.",
                        ),
                    env =
                        listOf(
                            SandboxVariable("GOPATH", "~/.go-loop"),
                            SandboxVariable("GOCACHE", "~/.go-loop/build"),
                            SandboxVariable(
                                "GOFLAGS",
                                "-buildvcs=false",
                                "To stamp a program, go runs git, which stops on your closed ~/.gitconfig.",
                            ),
                            SandboxVariable(
                                "GOTOOLCHAIN",
                                "local",
                                "The Go you installed: another version comes from a host that is closed.",
                            ),
                        ),
                    writable = listOf("~/.go-loop"),
                    readHome = goFolders(folder),
                    readHomeNames = listOf("Go"),
                    hosts = listOf(SandboxHost("proxy.golang.org:443"), SandboxHost("sum.golang.org:443")),
                    closedHosts = if ("vendor" in folder.names) emptyList() else LARGE_MODULES,
                ),
            runsTool = StarterCheck.startsWith("go"),
        )
    }

    /** The folder of a `go` under the home folder and the whole Go it belongs to, which holds the compiler and the library. */
    private fun goFolders(folder: ProjectFolder): List<String> {
        val go = folder.tool("go") ?: return emptyList()
        return folder.host.toolFolders(go) + listOfNotNull(folder.host.installFolder(go, "VERSION"))
    }

    /** Whether the [text] of a `go.mod` or a `go.work` replaces or uses a module by a path that leaves the folder. */
    private fun leavesFolder(text: String): Boolean = text.lines().any { OUTSIDE.containsMatchIn(it.substringBefore("//")) }

    /** `proxy.golang.org` redirects a zip of more than about 10 MB there (seen on 2026-12-23). */
    private val LARGE_MODULES =
        listOf(
            "Go gets a very large module, such as modernc.org/sqlite, from storage.googleapis.com, which stays closed:",
            "through it an agent could reach any public bucket. If your build needs one, add this to the list below.",
            "- storage.googleapis.com:443",
        )

    private const val GO_MOD = "go.mod"
    private const val GO_WORK = "go.work"

    /** A path after `=>`, or after `use` or alone on a line of a `use` block, that is absolute or starts with `..`. */
    private val OUTSIDE = Regex("""(?:=>|^\s*use|^)\s*"?(?:/|\.\.(?:/|"?\s*$))""")
}
