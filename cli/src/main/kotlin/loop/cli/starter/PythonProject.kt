package loop.cli.starter

import loop.cli.Host
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.isExecutable
import kotlin.io.path.isRegularFile
import kotlin.io.path.name
import kotlin.io.path.readText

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
        val whole = pathPrefix(project.folder) + command(option.orEmpty().takeIf { project.namesPytest }.orEmpty(), test)
        return StarterCheck(
            whole.takeIf { problem == null },
            comment = if (problem == null) emptyList() else listOf(problem, whole),
            sandbox = sandbox,
            runsTool = StarterCheck.uses(tool),
            protectedPaths = PROTECTED,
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
        val build = needs.build.joinToString("") { " ${shellWord(it)}" }
        val install = needs.arguments.joinToString("") { " $it" }
        val ignore = if (project.ignoresVenv) "" else " && echo '*' > .venv/.gitignore"
        val command =
            pathPrefix(folder) + "python3 -m venv .venv$ignore && " +
                when {
                    install.isEmpty() -> ""
                    folder.sandboxed -> "(.venv/bin/pip wheel$install$build || true) && .venv/bin/pip install --no-index$install && "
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
            protectedPaths = PROTECTED,
        )
    }

    /**
     * The start of a command that puts the folder of the user's `python3` first, or nothing. A check runs in a login shell, where macOS puts its own `/usr/bin`,
     * with an old `python3`, before the folders of the user, such as `/opt/homebrew/bin` and `~/.pyenv/shims`.
     */
    private fun pathPrefix(folder: ProjectFolder): String {
        val bin = userPython(folder)?.parent
        if (!folder.sandboxed || bin == null || "$bin" in LOGIN_PATH || UV_LOCK in folder.names) return ""
        val shown = folder.host.underHome(bin)?.let { "\$HOME" + shellEscaped(it.removePrefix("~")) } ?: shellEscaped("$bin")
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
        return (listOfNotNull(made) + others).firstOrNull { it.isRegularFile() && it.isExecutable() && venvOf(it) == null }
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

    /** What steers the install and the tests, for every tool, since a project may change it. */
    private val PROTECTED =
        StarterCheck.ANY_PROJECT +
            listOf(
                "**/pyproject.toml",
                "**/setup.cfg",
                "**/setup.py",
                "**/tox.ini",
                "**/tox.toml",
                "**/noxfile.py",
                "**/pytest.ini",
                "**/.pytest.ini",
                "**/pytest.toml",
                "**/.pytest.toml",
                "**/conftest.py",
                "**/.coveragerc",
                "**/*requirements*.txt",
                "**/requirements/*.txt",
                "**/constraints*.txt",
                "**/uv.lock",
                "**/uv.toml",
                "**/poetry.lock",
                "**/poetry.toml",
                "**/pdm.lock",
                "**/pdm.toml",
                "**/Pipfile",
                "**/Pipfile.lock",
                "**/.python-version",
            )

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
}
