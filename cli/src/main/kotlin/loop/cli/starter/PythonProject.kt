package loop.cli.starter

import loop.cli.Host
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.isExecutable
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.relativeTo

/**
 * A Python project, with the tool of the lock file found, uv, Poetry, PDM or Pipenv, else pip. Its test tool is pytest
 * when the project names it, else unittest when a test file uses it. When neither is clear, or the check would not
 * install pytest, the check is a placeholder that says why. It gives way to a later type of [PROJECT_TYPES] with no test
 * to run, and when only a few scripts make it a Python project.
 */
internal object PythonProject : ProjectType {
    override fun check(folder: ProjectFolder): StarterCheck? {
        val project = PythonFiles(folder)
        val check =
            when {
                UV_LOCK in folder.names -> uv(project)
                POETRY_LOCK in folder.names -> poetry(project)
                PDM_LOCK in folder.names -> pdm(project)
                PIPENV_LOCK in folder.names -> pipenv(project)
                project.isPython -> pip(project)
                else -> return null
            }
        val locked = LOCKS.any { it in folder.names }
        val givesWay =
            (check.command == null && folder.hasLaterType(this)) ||
                (!locked && !project.isDeclared && folder.hasLaterType(this, tested = true))
        return check.takeUnless { givesWay }
    }

    /** `uv run` installs what the lock file names, then runs the tool. */
    private fun uv(project: PythonFiles): StarterCheck {
        val folder = project.folder
        val home = "~/.uv-loop"
        val pythons = uvPythons(folder.host)
        val option =
            project.option(defaults = project.uvGroups(), group = "--group", extra = "--extra")
                ?: " --all-packages".takeIf { project.isUvWorkspace }
        return locked(
            project,
            "uv",
            UV_LOCK,
            option,
            { added, test -> "uv run --locked$added $test" },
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
            project.option(defaults = project.poetryGroups(), group = "--with", extra = "--extras"),
            { added, test -> "poetry install$added && poetry run $test" },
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
            project.option(defaults = null, group = "-G", extra = "-G"),
            { added, test -> "pdm sync$added && pdm run $test" },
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
            "",
            { added, test -> "pipenv sync --dev$added && pipenv run $test" },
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

    /**
     * The check of a tool with a lock file: the [command] of the [option] that installs pytest, null when it is not known,
     * and of the test tool, or the placeholder that says what is not clear.
     */
    private fun locked(
        project: PythonFiles,
        tool: String,
        lock: String,
        option: String?,
        command: (option: String, test: String) -> String,
        sandbox: SandboxSetup,
    ): StarterCheck {
        val problem =
            when {
                project.namesPytest && !project.locksPytest(lock) ->
                    "The project names pytest, but $lock does not hold it. Add it to the project, then set the check command:"
                project.namesPytest && option == null ->
                    "$lock holds pytest, but the group or the extra that installs it is not clear. Set the check command, such as"
                project.namesPytest || project.unittest != null -> null
                else -> project.noTestTool
            }
        val test = if (project.namesPytest) "pytest" else project.unittest?.let { "python $it" } ?: "pytest"
        val whole = path(project.folder) + command(option.orEmpty().takeIf { project.namesPytest }.orEmpty(), test)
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
        val build = needs.build.joinToString("") { " ${quoted(it)}" }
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
                else -> project.noTestTool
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
        val bin = userPython(folder)?.parent
        if (!folder.sandboxed || bin == null || "$bin" in LOGIN_PATH || UV_LOCK in folder.names) return ""
        val shown = folder.host.underHome(bin)?.let { "\$HOME" + it.removePrefix("~") } ?: "$bin"
        return "export PATH=\"$shown:\$PATH\" && "
    }

    /** Where uv keeps the Pythons it installs, as `~/...` when it is under the home folder. */
    private fun uvPythons(host: Host): String {
        val given = host.env("UV_PYTHON_INSTALL_DIR")?.let { runCatching { Path.of(it) }.getOrNull() }?.takeIf { it.isAbsolute }
        return if (given == null) "~/.local/share/uv/python" else host.underHome(given) ?: "$given"
    }

    /**
     * The `python3` of the user, not that of an active virtual environment: this one is of a single checkout, so then it is
     * the one it was made with, else the next of the `PATH`.
     */
    private fun userPython(folder: ProjectFolder): Path? {
        val python = folder.tool(PYTHON) ?: return null
        val made = venvHome(venvOf(python) ?: return python)?.resolve(PYTHON)
        val others =
            folder.host
                .env("PATH")
                .orEmpty()
                .split(':')
                .filter { it.startsWith("/") }
                .map { Path.of(it, PYTHON) }
        return (listOfNotNull(made) + others).firstOrNull { it.isExecutable() && venvOf(it) == null }
    }

    /** The virtual environment that holds [program] in its `bin`, or null. */
    private fun venvOf(program: Path): Path? = program.parent?.parent?.takeIf { it.resolve(VENV_FILE).exists() }

    /** The `bin` folder of the Python that made [venv]. */
    private fun venvHome(venv: Path): Path? =
        runCatching { venv.resolve(VENV_FILE).readText() }
            .getOrNull()
            ?.let { VENV_HOME.find(it)?.groupValues?.get(1) }
            ?.let { runCatching { Path.of(it.trim()) }.getOrNull() }

    /** The folders of a `python3` under the home folder: with pyenv all of it, since its shims read the rest. */
    private fun pythonFolders(folder: ProjectFolder): List<String> {
        val python = userPython(folder) ?: return emptyList()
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
        val venv = folder.tool(tool)?.real()?.let(::venvOf)
        val own = listOfNotNull(venv?.let(folder.host::underHome)) + installation(folder.host, venv?.let(::venvHome))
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
    fun quoted(text: String): String = if (SHELL_WORD.matches(text)) text else "'${text.replace("'", "'\\''")}'"

    private const val UV_LOCK = "uv.lock"
    private const val POETRY_LOCK = "poetry.lock"
    private const val PDM_LOCK = "pdm.lock"
    private const val PIPENV_LOCK = "Pipfile.lock"
    private val LOCKS = setOf(UV_LOCK, POETRY_LOCK, PDM_LOCK, PIPENV_LOCK)

    private const val PYTHON = "python3"

    private const val VENV_FILE = "pyvenv.cfg"
    private val VENV_HOME = Regex("""(?m)^home\s*=\s*(.+)$""")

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

    /** Whether its own files say that it is a Python project, not only a few scripts. */
    val isDeclared: Boolean = isPackage || PIPFILE in folder.names || toml.tables.any { it.startsWith("tool.poetry") }

    val isUvWorkspace: Boolean = "tool.uv.workspace" in toml.tables || "workspace" in toml.keys("tool.uv")

    /**
     * Whether the folder is a Python project. A `requirements.txt` or a `pyproject.toml` with the settings of a tool only
     * is in many projects of another language, so then a Python file must be at the top or a test file below it.
     */
    val isPython: Boolean by lazy {
        isDeclared ||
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
    private val groups: List<String> = listing(GROUPS)
    private val extra: String? = listing(EXTRAS).firstOrNull() ?: listing(POETRY_EXTRAS).firstOrNull()
    private val required: Boolean = toml.strings("project", "dependencies").any(::isPytest)
    private val listing: String? =
        requirements.sortedBy { it != REQUIREMENTS_TXT }.firstOrNull { file ->
            folder
                .text(file)
                .orEmpty()
                .lines()
                .any { isPytest(it.trim()) }
        }

    /** Another file that lists pytest, which the check does not install from, or null. */
    private val elsewhere: String? by lazy {
        val nested =
            folder.path
                .resolve(NESTED)
                .takeIf { it.isDirectory() }
                ?.listDirectoryEntries("*.txt")
                .orEmpty()
        listOf("setup.cfg", "setup.py").firstOrNull { PYTEST_LISTED.containsMatchIn(folder.text(it).orEmpty()) }
            ?: nested.sorted().map { "$NESTED/${it.name}" }.firstOrNull { PYTEST_LISTED.containsMatchIn(folder.text(it).orEmpty()) }
            ?: PYPROJECT.takeIf {
                toml.tables.filter { it.startsWith("tool.hatch.envs") }.any { t ->
                    toml.keys(t).any { toml.strings(t, it).any(::isPytest) }
                }
            }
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
        groups.isNotEmpty() ||
            extra != null ||
            required ||
            listing != null ||
            elsewhere != null ||
            automation != null ||
            poetryTable() != null ||
            toolGroup() != null ||
            PYTEST_KEY.containsMatchIn(folder.text(PIPFILE).orEmpty()) ||
            configuresPytest
    }

    /**
     * The folders where unittest must start to find the test files that use it, as paths in the project, empty for the top.
     * It enters only the folders that are packages, and an old Python passes with no test found.
     */
    private val unittestStarts: Set<String> by lazy {
        folder
            .files(holding = { text -> UNITTEST.all { it.containsMatchIn(text) } }, matching = UNITTEST_FILE::matches)
            .map { file ->
                generateSequence(file.parent) { it.parent }
                    .first { it == folder.path || !it.resolve("__init__.py").exists() }
                    .relativeTo(folder.path)
                    .toString()
            }.toSet()
    }

    /** The arguments of `python` for unittest, when one run of it finds all the test files that use it, else null. */
    val unittest: String? by lazy {
        val start = unittestStarts.singleOrNull()
        start?.let { "-m unittest discover" + if (it.isEmpty()) "" else " -s ${PythonProject.quoted(it)}" }
    }

    /** Why there is no test tool. */
    val noTestTool: String by lazy {
        if (unittestStarts.size > 1) {
            "One run of unittest does not find the tests of ${unittestStarts.sorted().joinToString { it.ifEmpty { "the top folder" } }}. " +
                "Set the check command, such as"
        } else {
            "No test tool is clear: the project does not name pytest, and no test file uses unittest. Set the check command, such as"
        }
    }

    val ignoresVenv: Boolean = VENV_IGNORED.containsMatchIn(folder.text(".gitignore").orEmpty())

    fun locksPytest(lock: String): Boolean = PYTEST_LOCKED.containsMatchIn(folder.text(lock).orEmpty())

    /**
     * The option that adds what holds pytest, with a space before it, empty when the tool installs it by [defaults], every
     * group for null. Null when no file of the project says what holds it.
     */
    fun option(
        defaults: Set<String>?,
        group: String,
        extra: String,
    ): String? {
        val poetry = poetryTable()
        return when {
            required || toolGroup() != null || (groups + listOfNotNull(poetry)).any { defaults == null || it in defaults } -> ""
            poetry != null -> " $group $poetry"
            groups.isNotEmpty() -> " $group ${groups.first()}"
            this.extra != null -> " $extra ${this.extra}"
            else -> null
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

    /** The Poetry group that lists pytest, or null. */
    private fun poetryTable(): String? =
        toml.tables.firstNotNullOfOrNull { table ->
            val name = POETRY_GROUP.matchEntire(table)?.groupValues?.get(1) ?: POETRY_MAIN.takeIf { table in POETRY_TABLES }
            name?.takeIf { NAME.matches(it) && toml.keys(table).any { key -> isPytest(key) && !isOptional(table, key) } }
        }

    /** Whether Poetry installs [key] only with an extra. */
    private fun isOptional(
        table: String,
        key: String,
    ): Boolean = OPTIONAL.containsMatchIn(toml.value(table, key).orEmpty())

    /** The keys of [table] that list pytest and are names a shell takes as they are. */
    private fun listing(table: String): List<String> =
        toml.keys(table).filter { name -> NAME.matches(name) && toml.strings(table, name).any(::isPytest) }

    /** The group of a tool's own table that lists pytest, which uv and PDM install with no option. */
    private fun toolGroup(): String? =
        "uv".takeIf { toml.strings("tool.uv", "dev-dependencies").any(::isPytest) }
            ?: toml.keys(PDM_GROUPS).firstOrNull { toml.strings(PDM_GROUPS, it).any(::isPytest) }

    /** What the project needs to be built, for a build with no network. */
    private fun buildNeeds(editable: Boolean): List<String> {
        val needs = toml.strings("build-system", "requires").ifEmpty { listOf("setuptools", "wheel") }
        // An older setuptools asks for wheel by itself when it makes an editable one.
        return needs + if (editable && needs.none { it == "wheel" }) listOf("wheel") else emptyList()
    }

    class PipNeeds(
        /** The arguments of `pip install`. */
        val arguments: List<String>,
        /** What a build of the project needs, empty when it is not built. */
        val build: List<String>,
        /** Why these are not enough for the tests, or null. */
        val problem: String?,
    )

    /** What pip installs: the project, its requirements and pytest. */
    fun pipNeeds(): PipNeeds {
        val files = (listOf(REQUIREMENTS_TXT).filter { it in requirements } + listOfNotNull(listing)).distinct()
        val texts = files.map { folder.text(it).orEmpty() }
        val itself = texts.firstNotNullOfOrNull { ITSELF.find(it) }
        val project = if (isPackage && itself == null) extra?.let { "'.[$it]'" } ?: "." else null
        val listed = required || extra != null || listing != null
        val added = if (namesPytest && !listed) listOf("pytest") else emptyList()
        val noExtra =
            itself != null && listing == null && !required && extra != null && extra !in NAME.findAll(itself.value).map { it.value }
        val hashed = texts.filter { "--hash=" in it }
        val problem =
            when {
                hashed.isNotEmpty() && (hashed.size < texts.size || project != null || added.isNotEmpty()) ->
                    "A requirements file has hashes, and pip then installs nothing without one. Set the check command, such as"
                noExtra ->
                    "$extra is the extra with pytest, and the requirements file installs the project without it. " +
                        "Set the check command, such as"
                files.isEmpty() && !isPackage && isDeclared -> NO_LOCK
                !namesPytest || listed -> null
                groups.isNotEmpty() ->
                    "pytest is in the dependency group ${groups.first()}, which pip installs since 25.1 with --group ${groups.first()}. " +
                        "Set the check command, such as"
                PIPFILE in folder.names || poetryTable() != null || toolGroup() != null -> NO_LOCK
                elsewhere != null -> "The check does not install the test packages that $elsewhere lists. Set the check command, such as"
                automation != null ->
                    "Only $automation names pytest. tox and nox get their packages from the network each time, and a check has none. " +
                        "Set the check command, such as"
                else -> null
            }
        return PipNeeds(
            files.map { "-r $it" } + listOfNotNull(project) + added,
            if (project != null || itself != null) buildNeeds(editable = itself != null) else emptyList(),
            problem,
        )
    }

    private fun isPytest(requirement: String): Boolean = PYTEST.containsMatchIn(requirement)

    private companion object {
        const val PYPROJECT = "pyproject.toml"
        const val PIPFILE = "Pipfile"
        const val REQUIREMENTS_TXT = "requirements.txt"
        const val GROUPS = "dependency-groups"
        const val EXTRAS = "project.optional-dependencies"
        const val POETRY_EXTRAS = "tool.poetry.extras"
        const val NESTED = "requirements"
        const val NO_LOCK =
            "There is no lock file to install from. Make one with the tool of the project, commit it, then set the check command, such as"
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

        /** What a test file of unittest holds: the import, a test case and a test. */
        val UNITTEST =
            listOf(
                Regex("""(?m)^\s*(?:import\s+(?:[\w.]+\s*,\s*)*|from\s+)unittest\b"""),
                Regex("""(?m)^\s*class\s+\w+\([^)]*TestCase"""),
                Regex("""(?m)^\s*(?:async\s+)?def\s+test"""),
            )
        val TEST = Regex("""test_.+\.py|.+_test\.py""")

        /** The files unittest finds. */
        val UNITTEST_FILE = Regex("""test.*\.py""")
        val VENV_IGNORED = Regex("""(?m)^/?[.*]venv\*?/?\s*$""")

        /** A name of a group or an extra. */
        val NAME = Regex("[A-Za-z0-9][A-Za-z0-9._-]*")
        val OPTIONAL = Regex("""optional\s*=\s*true""")

        /** A line that lists pytest or a plugin of it, in a requirements file, `setup.cfg` or `setup.py`. */
        val PYTEST_LISTED = Regex("""(?m)(?:^\s*|["'])pytest(?:[-\w]*)\s*(?:[<>=~!;\[,"'].*)?$""")

        /** A line of a requirements file that installs the project itself, with its extras. */
        val ITSELF = Regex("""(?m)^[ \t]*(?:(?:-e|--editable)[ \t=]*)?["']?\./?(?:\[[^\]\n]*])?["']?[ \t]*(?:#.*)?$""")
    }
}
