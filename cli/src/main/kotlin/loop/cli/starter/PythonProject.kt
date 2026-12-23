package loop.cli.starter

import loop.cli.Host
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.name
import kotlin.io.path.readText

/**
 * A Python project, with the tool of the lock file found, uv, Poetry, PDM or Pipenv, else pip. Its test tool is pytest
 * when the project names it, else unittest when a test file uses it. When neither is clear, or the check would not
 * install pytest, the check is a placeholder that says why.
 */
internal object PythonProject : ProjectType {
    override fun check(folder: ProjectFolder): StarterCheck? {
        val project = PythonFiles(folder)
        return when {
            UV_LOCK in folder.names -> uv(project)
            POETRY_LOCK in folder.names -> poetry(project)
            PDM_LOCK in folder.names -> pdm(project)
            PIPENV_LOCK in folder.names -> pipenv(project)
            project.isPython -> pip(project)
            else -> null
        }
    }

    /** `uv run` installs what the lock file names, then runs the tool. */
    private fun uv(project: PythonFiles): StarterCheck {
        val folder = project.folder
        val home = "~/.uv-loop"
        val pythons = uvPythons(folder.host)
        val run = "uv run --locked" + project.group(defaults = project.uvGroups(), group = "--group", extra = "--extra")
        return locked(
            project,
            "uv",
            UV_LOCK,
            { "$run $it" },
            SandboxSetup(
                comment = listOf("The sandboxed processes get a uv cache of their own: the sandbox closes yours."),
                env =
                    listOf(
                        SandboxVariable("UV_CACHE_DIR", "$home/cache"),
                        SandboxVariable(
                            "UV_PYTHON_INSTALL_DIR",
                            pythons,
                            "The Pythons that uv installed for you, which the sandboxed processes only read.",
                        ),
                        SandboxVariable(
                            "UV_PYTHON_DOWNLOADS",
                            "never",
                            "uv gets a Python from github.com, which stays closed. Install a missing one yourself with uv python install.",
                        ),
                    ),
                writable = listOf(home),
                readHome = (folder.toolFolders("uv") + listOf(pythons).filter { it.startsWith("~/") }.map(::yamlValue)).distinct(),
                readHomeNames = listOf("uv", "its Pythons"),
                hosts = PYPI,
            ),
        )
    }

    private fun poetry(project: PythonFiles): StarterCheck {
        val home = "~/.poetry-loop"
        return locked(
            project,
            "poetry",
            POETRY_LOCK,
            { "poetry install${project.group(defaults = project.poetryGroups(), group = "--with", extra = "--extras")} && poetry run $it" },
            SandboxSetup(
                comment = listOf("The sandboxed processes get a Poetry cache of their own: the sandbox closes yours."),
                env =
                    listOf(
                        SandboxVariable("POETRY_CACHE_DIR", home),
                        SandboxVariable(
                            "POETRY_VIRTUALENVS_IN_PROJECT",
                            "true",
                            "The virtual environment goes in the workspace, as .venv.",
                        ),
                    ),
                writable = listOf(home),
                readHome = venvTool(project.folder, "poetry"),
                readHomeNames = listOf("Python", "Poetry"),
                hosts = PYPI,
            ),
        )
    }

    private fun pdm(project: PythonFiles): StarterCheck {
        val home = "~/.pdm-loop"
        return locked(
            project,
            "pdm",
            PDM_LOCK,
            { "pdm sync${project.group(defaults = project.allGroups(), group = "-G", extra = "-G")} && pdm run $it" },
            SandboxSetup(
                comment = listOf("The sandboxed processes get a PDM cache of their own: the sandbox closes yours."),
                env =
                    listOf(
                        SandboxVariable("PDM_CACHE_DIR", "$home/cache"),
                        SandboxVariable("PDM_LOG_DIR", "$home/log"),
                        SandboxVariable("PDM_CHECK_UPDATE", "0"),
                    ),
                writable = listOf(home),
                readHome = venvTool(project.folder, "pdm"),
                readHomeNames = listOf("Python", "PDM"),
                hosts = PYPI,
            ),
        )
    }

    private fun pipenv(project: PythonFiles): StarterCheck {
        val home = "~/.pipenv-loop"
        return locked(
            project,
            "pipenv",
            PIPENV_LOCK,
            { "pipenv sync --dev && pipenv run $it" },
            SandboxSetup(
                comment = listOf("The sandboxed processes get a Pipenv cache of their own: the sandbox closes yours."),
                env =
                    listOf(
                        SandboxVariable("PIPENV_CACHE_DIR", home),
                        SandboxVariable("PIP_CACHE_DIR", "$home/pip"),
                        SandboxVariable("PIPENV_VENV_IN_PROJECT", "1", "The virtual environment goes in the workspace, as .venv."),
                    ),
                writable = listOf(home),
                readHome = venvTool(project.folder, "pipenv"),
                readHomeNames = listOf("Python", "Pipenv"),
                hosts = PYPI,
            ),
        )
    }

    /** The check of a tool with a lock file, `<command>` of the test tool, or the placeholder that says what is not clear. */
    private fun locked(
        project: PythonFiles,
        tool: String,
        lock: String,
        command: (test: String) -> String,
        sandbox: SandboxSetup,
    ): StarterCheck {
        val problem =
            when {
                project.namesPytest && !project.locksPytest(lock) ->
                    "The project names pytest, but $lock does not hold it. Add it to the project, then set the check command:"
                project.namesPytest || project.unittest != null -> null
                else -> NO_TEST_TOOL
            }
        val whole = path(project.folder) + command(project.unittest?.takeIf { !project.namesPytest }?.let { "python $it" } ?: "pytest")
        return StarterCheck(
            whole.takeIf { problem == null },
            comment = if (problem == null) emptyList() else listOf(problem, whole),
            sandbox = sandbox,
            runsTool = StarterCheck.uses(tool),
        )
    }

    /**
     * A project with no lock file, in a virtual environment of the workspace. pip keeps no list of the packages it saw, so
     * with no network it finds none in its cache: under the sandbox the check first puts a wheel of each package in a
     * folder, then installs from that folder only. The first step fails with no network, and what is there is used.
     */
    private fun pip(project: PythonFiles): StarterCheck {
        val folder = project.folder
        val home = "~/.pip-loop"
        val needs = project.pipNeeds()
        val test = project.unittest?.takeIf { !project.namesPytest } ?: "-m pytest"
        val build = if (needs.project != null) project.buildNeeds().joinToString("") { " ${quoted(it)}" } else ""
        val install = needs.arguments.joinToString("") { " $it" }
        val ignore = if (project.ignoresVenv) "" else " && echo '*' > .venv/.gitignore"
        val command =
            path(folder) + "python3 -m venv .venv$ignore && " +
                when {
                    install.isEmpty() -> ""
                    folder.sandboxed -> ".venv/bin/pip wheel$install$build; .venv/bin/pip install --no-index$install && "
                    else -> ".venv/bin/pip install$install && "
                } + ".venv/bin/python $test"
        val problem =
            when {
                needs.problem != null -> needs.problem
                project.namesPytest || project.unittest != null -> null
                else -> NO_TEST_TOOL
            }
        return StarterCheck(
            command.takeIf { problem == null },
            comment =
                when {
                    problem != null -> listOf(problem, command)
                    folder.sandboxed && install.isNotEmpty() ->
                        listOf(
                            "pip wheel fills the folder of PIP_WHEEL_DIR, and fails with no network. pip install then takes all from there.",
                        )
                    else -> emptyList()
                },
            sandbox =
                SandboxSetup(
                    comment =
                        listOf(
                            "The sandboxed processes get a pip cache of their own, and a folder with the wheels for a check with no network.",
                        ),
                    env =
                        listOf(
                            SandboxVariable("PIP_CACHE_DIR", "$home/cache"),
                            SandboxVariable("PIP_WHEEL_DIR", "$home/wheels"),
                            SandboxVariable("PIP_FIND_LINKS", "$home/wheels"),
                            SandboxVariable("PIP_RETRIES", "1"),
                            SandboxVariable("PIP_DISABLE_PIP_VERSION_CHECK", "1"),
                        ),
                    writable = listOf(home),
                    readHome = pythonFolders(folder),
                    readHomeNames = listOf("Python"),
                    hosts = PYPI,
                ),
            runsTool = StarterCheck.uses("python3", ".venv/bin/pip", ".venv/bin/python", "pip", "pytest"),
        )
    }

    /**
     * Puts the folder of the user's `python3` first. A check runs in a login shell, where macOS puts its own `/usr/bin`,
     * with an old `python3`, before the folders of the user, such as `/opt/homebrew/bin` and `~/.pyenv/shims`.
     */
    private fun path(folder: ProjectFolder): String {
        val bin = folder.tool("python3")?.parent
        if (!folder.sandboxed || bin == null || "$bin" in LOGIN_PATH || UV_LOCK in folder.names) return ""
        val shown = folder.host.underHome(bin)?.let { "\$HOME" + it.removePrefix("~") } ?: "$bin"
        return "export PATH=\"$shown:\$PATH\" && "
    }

    /** Where uv keeps the Pythons it installs, as `~/...` when it is under the home folder. */
    private fun uvPythons(host: Host): String {
        val given = host.env("UV_PYTHON_INSTALL_DIR")?.let { runCatching { Path.of(it) }.getOrNull() }?.takeIf { it.isAbsolute }
        return if (given == null) "~/.local/share/uv/python" else host.underHome(given) ?: "$given"
    }

    /** The folders of a `python3` under the home folder: with pyenv all of it, since its shims read the rest. */
    private fun pythonFolders(folder: ProjectFolder): List<String> {
        val python = folder.tool("python3") ?: return emptyList()
        val shims =
            python.parent
                ?.takeIf { it.name == "shims" }
                ?.parent
                ?.takeIf { it.name == ".pyenv" }
        if (shims != null) return listOfNotNull(folder.host.underHome(shims)).map(::yamlValue)
        return (folder.host.toolFolders(python) + installation(folder.host, python.real()?.parent)).distinct().map(::yamlValue)
    }

    /** The folders of [tool], a Python program in a virtual environment of its own, as pipx and uv install it, and of its Python. */
    private fun venvTool(
        folder: ProjectFolder,
        tool: String,
    ): List<String> {
        val real = folder.tool(tool)?.real()
        val venv = real?.parent?.parent?.takeIf { it.resolve(VENV_FILE).exists() }
        val base =
            venv
                ?.let { runCatching { it.resolve(VENV_FILE).readText() }.getOrNull() }
                ?.let { VENV_HOME.find(it)?.groupValues?.get(1) }
                ?.let { runCatching { Path.of(it.trim()) }.getOrNull() }
        val own = listOfNotNull(venv?.let(folder.host::underHome)) + installation(folder.host, base)
        return (folder.toolFolders(tool) + own.map(::yamlValue) + pythonFolders(folder)).distinct()
    }

    /** The `bin` and `lib` folders of the Python whose real `bin` folder is [bin], when they are under the home folder. */
    private fun installation(
        host: Host,
        bin: Path?,
    ): List<String> {
        val real = bin?.real()?.takeIf { it.name == "bin" } ?: return emptyList()
        return listOf(real, real.resolveSibling("lib")).mapNotNull(host::underHome)
    }

    private fun Path.real(): Path? = runCatching { toRealPath() }.getOrNull()

    /** [text] as one word of a shell. */
    private fun quoted(text: String): String = if (SHELL_WORD.matches(text)) text else "'${text.replace("'", "")}'"

    private const val UV_LOCK = "uv.lock"
    private const val POETRY_LOCK = "poetry.lock"
    private const val PDM_LOCK = "pdm.lock"
    private const val PIPENV_LOCK = "Pipfile.lock"

    private const val VENV_FILE = "pyvenv.cfg"
    private val VENV_HOME = Regex("""(?m)^home\s*=\s*(.+)$""")

    private const val NO_TEST_TOOL =
        "No test tool is clear: the project does not name pytest, and no test file uses unittest. Set the check command, such as"

    private val PYPI = listOf(SandboxHost("pypi.org:443"), SandboxHost("files.pythonhosted.org:443"))

    /** The first folders of the `PATH` in a login shell of macOS. */
    private val LOGIN_PATH = setOf("/usr/local/bin", "/usr/bin")

    private val SHELL_WORD = Regex("[A-Za-z0-9_./=-]+")
}

/** What the files of a Python project say of its tests and of what they need. */
private class PythonFiles(
    val folder: ProjectFolder,
) {
    private val toml = Toml(folder.text("pyproject.toml").orEmpty())
    private val requirements = folder.names.filter { REQUIREMENTS.matches(it) }.sorted()

    private val isPackage: Boolean = "setup.py" in folder.names || "project" in toml.tables || "build-system" in toml.tables

    /**
     * Whether the folder is a Python project. A `requirements.txt` or a `pyproject.toml` with the settings of a tool only
     * is in many projects of another language, so then a Python file must be at the top or a test file below it.
     */
    val isPython: Boolean by lazy {
        isPackage ||
            PIPFILE in folder.names ||
            toml.tables.any { it.startsWith("tool.poetry") } ||
            (
                (requirements.isNotEmpty() || PYPROJECT in folder.names) &&
                    (folder.names.any { it.endsWith(".py") } || folder.holdsFile(matching = TEST::matches))
            )
    }

    private val conftest by lazy { folder.holdsFile { it == "conftest.py" } }

    /** Whether the settings of pytest are there, or a test file imports it. */
    private val configuresPytest: Boolean by lazy {
        PYTEST_FILES.any { it in folder.names } ||
            toml.tables.any { it == "tool.pytest" || it.startsWith("tool.pytest.") } ||
            "[tool:pytest]" in folder.text("setup.cfg").orEmpty() ||
            PYTEST_SECTION.containsMatchIn(folder.text("tox.ini").orEmpty()) ||
            conftest ||
            folder.holdsFile(holding = { PYTEST_IMPORT.containsMatchIn(it) }, matching = TEST::matches)
    }

    /** The groups, the optional groups and the files that list pytest or a plugin of it. */
    private val group: String? = toml.keys(GROUPS).firstOrNull { name -> toml.strings(GROUPS, name).any(::isPytest) }
    private val extra: String? = toml.keys(EXTRAS).firstOrNull { name -> toml.strings(EXTRAS, name).any(::isPytest) }
    private val required: Boolean = toml.strings("project", "dependencies").any(::isPytest)
    private val listing: String? =
        requirements.sortedBy { it != REQUIREMENTS_TXT }.firstOrNull { file ->
            folder
                .text(file)
                .orEmpty()
                .lines()
                .any { isPytest(it.trim()) }
        }

    private val automation: String? =
        listOf("tox.ini", "tox.toml", "noxfile.py").firstOrNull { "pytest" in folder.text(it).orEmpty() }
            ?: "pyproject.toml".takeIf {
                toml.tables.filter { it.startsWith("tool.tox") }.any { t ->
                    toml.keys(t).any {
                        "pytest" in
                            toml.value(t, it).orEmpty()
                    }
                }
            }

    val namesPytest: Boolean by lazy {
        group != null ||
            extra != null ||
            required ||
            listing != null ||
            automation != null ||
            poetryTable() != null ||
            toolGroup() != null ||
            PYTEST_KEY.containsMatchIn(folder.text(PIPFILE).orEmpty()) ||
            configuresPytest
    }

    /** The arguments of `python` for unittest, when a test file uses it, else null. A `tests` folder that is no package is given by name. */
    val unittest: String? by lazy {
        val uses = { text: String -> UNITTEST.containsMatchIn(text) }
        when {
            !folder.holdsFile(holding = uses, matching = UNITTEST_FILE::matches) -> null
            else -> {
                val tests = listOf("tests", "test").firstOrNull { it in folder.names && !folder.path.resolve("$it/__init__.py").exists() }
                "-m unittest discover" + tests?.let { " -s $it" }.orEmpty()
            }
        }
    }

    val ignoresVenv: Boolean = VENV_IGNORED.containsMatchIn(folder.text(".gitignore").orEmpty())

    fun locksPytest(lock: String): Boolean = PYTEST_LOCKED.containsMatchIn(folder.text(lock).orEmpty())

    /** The option that adds the group of pytest, with a space before it, or nothing when the tool installs it by [defaults]. */
    fun group(
        defaults: Set<String>,
        group: String,
        extra: String,
    ): String {
        val groups = toml.keys(GROUPS).filter { name -> toml.strings(GROUPS, name).any(::isPytest) }
        val poetry = poetryTable()
        return when {
            required || groups.any { it in defaults || "all" in defaults } || (toolGroup() != null) -> ""
            poetry != null -> if (poetry in defaults) "" else " $group $poetry"
            groups.isNotEmpty() -> " $group ${groups.first()}"
            this.extra != null -> " $extra ${this.extra}"
            else -> ""
        }
    }

    /** The groups uv installs with no option, with those they include. */
    fun uvGroups(): Set<String> {
        val given = toml.strings("tool.uv", "default-groups").toSet().ifEmpty { setOf("dev") }
        return given + given.flatMap { name -> INCLUDED.findAll(toml.value(GROUPS, name).orEmpty()).map { it.groupValues[1] } }
    }

    /** The groups Poetry installs with no option: all but the optional ones. */
    fun poetryGroups(): Set<String> =
        (toml.keys(GROUPS) + toml.tables.mapNotNull { POETRY_GROUP.matchEntire(it)?.groupValues?.get(1) } + POETRY_MAIN)
            .filter { toml.value("tool.poetry.group.$it", "optional") != "true" }
            .toSet()

    /** Every group, which PDM installs with no option. */
    fun allGroups(): Set<String> = setOf("all")

    /** The Poetry group that lists pytest, or null. */
    private fun poetryTable(): String? =
        toml.tables.firstNotNullOfOrNull { table ->
            val name = POETRY_GROUP.matchEntire(table)?.groupValues?.get(1) ?: POETRY_MAIN.takeIf { table in POETRY_TABLES }
            name?.takeIf { toml.keys(table).any(::isPytest) }
        }

    /** The group of a tool's own table that lists pytest, which uv and PDM install with no option. */
    private fun toolGroup(): String? =
        "uv".takeIf { toml.strings("tool.uv", "dev-dependencies").any(::isPytest) }
            ?: toml.keys(PDM_GROUPS).firstOrNull { toml.strings(PDM_GROUPS, it).any(::isPytest) }

    /** What the project needs to be built, for a build with no network. */
    fun buildNeeds(): List<String> = toml.strings("build-system", "requires").ifEmpty { listOf("setuptools", "wheel") }

    class PipNeeds(
        /** The arguments of `pip install`. */
        val arguments: List<String>,
        /** The one that is the project itself, or null. */
        val project: String?,
        /** Why these are not enough for the tests, or null. */
        val problem: String?,
    )

    /** What pip installs: the project, its requirements and pytest. */
    fun pipNeeds(): PipNeeds {
        val project = if (isPackage) extra?.let { "'.[$it]'" } ?: "." else null
        val files = (listOf(REQUIREMENTS_TXT).filter { it in requirements } + listOfNotNull(listing)).distinct()
        val listed = required || extra != null || listing != null
        val problem =
            when {
                !namesPytest || listed -> null
                group != null ->
                    "pytest is in the dependency group $group, which pip installs since 25.1 with --group $group. " +
                        "Set the check command, such as"
                PIPFILE in folder.names || poetryTable() != null || toolGroup() != null ->
                    "There is no lock file to install from. Make one with the tool of the project, commit it, then set the check command, such as"
                automation != null ->
                    "Only $automation names pytest. tox and nox get their packages from the network each time, and a check has none. Set the check command, such as"
                else -> null
            }
        val added = if (namesPytest && !listed) listOf("pytest") else emptyList()
        return PipNeeds(files.map { "-r $it" } + listOfNotNull(project) + added, project, problem)
    }

    private fun isPytest(requirement: String): Boolean = PYTEST.containsMatchIn(requirement)

    private companion object {
        const val PYPROJECT = "pyproject.toml"
        const val PIPFILE = "Pipfile"
        const val REQUIREMENTS_TXT = "requirements.txt"
        const val GROUPS = "dependency-groups"
        const val EXTRAS = "project.optional-dependencies"
        const val PDM_GROUPS = "tool.pdm.dev-dependencies"
        const val POETRY_MAIN = "main"
        val POETRY_TABLES = setOf("tool.poetry.dependencies", "tool.poetry.dev-dependencies")
        val POETRY_GROUP = Regex("""tool\.poetry\.group\.([^.]+)\.dependencies""")
        val INCLUDED = Regex("""include-group\s*=\s*["']([^"']+)["']""")

        val REQUIREMENTS = Regex("""[A-Za-z0-9_.-]*requirements[A-Za-z0-9_.-]*\.txt""")
        val PYTEST = Regex("""^pytest(?![A-Za-z0-9])""")
        val PYTEST_KEY = Regex("""(?m)^\s*["']?pytest["']?\s*=""")
        val PYTEST_LOCKED = Regex("""(?m)^name = "pytest"$|"pytest"\s*:\s*\{""")
        val PYTEST_FILES = setOf("pytest.ini", ".pytest.ini", "pytest.toml", ".pytest.toml")
        val PYTEST_SECTION = Regex("""(?m)^\[pytest]""")
        val PYTEST_IMPORT = Regex("""(?m)^\s*(?:import\s+(?:[\w.]+\s*,\s*)*|from\s+)pytest\b""")
        val UNITTEST = Regex("""(?m)^\s*(?:import\s+(?:[\w.]+\s*,\s*)*|from\s+)unittest\b""")
        val TEST = Regex("""test_.+\.py|.+_test\.py""")

        /** The files unittest finds. */
        val UNITTEST_FILE = Regex("""test.*\.py""")
        val VENV_IGNORED = Regex("""(?m)^/?\.?\*?venv\*?/?\s*$""")
    }
}
