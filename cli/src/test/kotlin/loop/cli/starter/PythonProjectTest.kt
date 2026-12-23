package loop.cli.starter

import loop.cli.InitCommandFixture
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.createFile
import kotlin.io.path.createSymbolicLinkPointingTo
import kotlin.io.path.deleteRecursively
import kotlin.io.path.exists
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/** What `loop init` writes for a project of [PythonProject]. */
internal class PythonProjectTest : InitCommandFixture() {
    private val project1 = "[project]\nname = \"widgets\"\nversion = \"1.0\"\n"
    private val lock = "[[package]]\nname = \"pytest\"\nversion = \"9.0\"\n"
    private val unittest = "import unittest\nclass One(unittest.TestCase):\n    pass\n"

    /** The check of a project that holds [written] alone. */
    @OptIn(kotlin.io.path.ExperimentalPathApi::class)
    private fun check(
        vararg written: Pair<String, String>,
        osName: String = MAC,
        toolPaths: Map<String, Path> = emptyMap(),
    ): String? {
        if (project.exists()) project.deleteRecursively()
        project.createDirectories()
        gitRepository()
        files(*written)
        val result = init("--force", "--yes", osName = osName, toolPaths = toolPaths)
        assertEquals(0, result.statusCode, result.output)
        assertLoads(osName)
        return checkCommand()
    }

    @Test
    fun `a uv project runs pytest with the group or the extra that holds it`() {
        val run = "uv run --locked"
        assertEquals("$run pytest", check("uv.lock" to lock, "pyproject.toml" to "$project1[dependency-groups]\ndev = [\"pytest>=8\"]\n"))
        assertEquals("$run pytest", check("uv.lock" to lock, "pyproject.toml" to "$project1[tool.uv]\ndev-dependencies = [\"pytest\"]\n"))
        assertEquals(
            "$run --group test pytest",
            check("uv.lock" to lock, "pyproject.toml" to "$project1[dependency-groups]\ntest = [\n  \"pytest>=8\", # ours\n]\n"),
        )
        assertEquals(
            "$run pytest",
            check(
                "uv.lock" to lock,
                "pyproject.toml" to "$project1[dependency-groups]\ntest = [\"pytest\"]\ndev = [{include-group = \"test\"}]\n",
            ),
        )
        assertEquals(
            "$run pytest",
            check(
                "uv.lock" to lock,
                "pyproject.toml" to "$project1[dependency-groups]\ntest = [\"pytest\"]\n[tool.uv]\ndefault-groups = [\"test\"]\n",
            ),
        )
        assertEquals(
            "$run --extra test pytest",
            check("uv.lock" to lock, "pyproject.toml" to "$project1[project.optional-dependencies]\ntest = [\"pytest-cov\"]\n"),
        )
        assertEquals(listOf("pypi.org:443", "files.pythonhosted.org:443"), hosts())
        val sandbox = sandboxBlock()
        assertContains(sandbox, "    UV_CACHE_DIR: ~/.uv-loop/cache\n")
        assertContains(sandbox, "    UV_PYTHON_DOWNLOADS: \"never\"\n")
        assertContains(sandbox.substringAfter("  read_home:\n"), "    - ~/.local/share/uv/python\n")
    }

    @Test
    fun `each lock file names its tool`() {
        val pytest = "$project1[tool.pytest.ini_options]\n"
        assertEquals("poetry install && poetry run pytest", check("poetry.lock" to lock, "pyproject.toml" to pytest))
        assertContains(sandboxBlock(), "    POETRY_VIRTUALENVS_IN_PROJECT: \"true\"\n")
        assertEquals("pdm sync && pdm run pytest", check("pdm.lock" to lock, "pyproject.toml" to pytest))
        assertContains(sandboxBlock(), "    PDM_LOG_DIR: ~/.pdm-loop/log\n")
        assertEquals(
            "pipenv sync --dev && pipenv run pytest",
            check("Pipfile.lock" to "{\"develop\": {\"pytest\": {}}}", "Pipfile" to "[dev-packages]\npytest = \"*\"\n"),
        )
        assertContains(sandboxBlock(), "    PIPENV_CACHE_DIR: ~/.pipenv-loop\n")
    }

    @Test
    fun `an optional group or an extra of Poetry and an extra of PDM are installed by name`() {
        val group = "$project1[tool.poetry.group.test.dependencies]\npytest = \"^8\"\n"
        assertEquals("poetry install && poetry run pytest", check("poetry.lock" to lock, "pyproject.toml" to group))
        assertEquals(
            "poetry install --with test && poetry run pytest",
            check("poetry.lock" to lock, "pyproject.toml" to "$group[tool.poetry.group.test]\noptional = true\n"),
        )
        val extra = "$project1[project.optional-dependencies]\ntest = [\"pytest\"]\n"
        assertEquals("poetry install --extras test && poetry run pytest", check("poetry.lock" to lock, "pyproject.toml" to extra))
        assertEquals("pdm sync -G test && pdm run pytest", check("pdm.lock" to lock, "pyproject.toml" to extra))
        assertEquals(
            "pdm sync && pdm run pytest",
            check("pdm.lock" to lock, "pyproject.toml" to "$project1[tool.pdm.dev-dependencies]\ntest = [\"pytest\"]\n"),
        )
    }

    @Test
    fun `a lock file with no pytest gets the placeholder when the project names pytest, tox and nox included`() {
        listOf(
            "pytest.ini" to "[pytest]\n",
            "tox.ini" to "[testenv]\ndeps = pytest\n",
            "noxfile.py" to "session.run(\"pytest\")\n",
        ).forEach { names ->
            assertEquals(null, check("uv.lock" to "", "pyproject.toml" to project1, names), names.first)
            assertContains(written(), "# The project names pytest, but uv.lock does not hold it.")
        }
    }

    @Test
    fun `a test tool is found among the modules of one import`() {
        val lines = "class One(unittest.TestCase):\n    pass\n"
        val uv = arrayOf("uv.lock" to lock, "pyproject.toml" to project1)
        assertEquals("uv run --locked python -m unittest discover", check(*uv, "test_one.py" to "import os.path, unittest\n$lines"))
        assertEquals("uv run --locked python -m unittest discover", check(*uv, "test_one.py" to "from unittest import mock\n"))
        assertEquals("uv run --locked pytest", check(*uv, "test_one.py" to "import os, pytest\n"))
        assertEquals(null, check(*uv, "test_one.py" to "from widgets import unittest\n"))
    }

    @Test
    fun `unittest is the test tool when a test file uses it and nothing names pytest`() {
        val uv = arrayOf("uv.lock" to "", "pyproject.toml" to project1)
        assertEquals("uv run --locked python -m unittest discover -s tests", check(*uv, "tests/test_one.py" to unittest))
        assertEquals("uv run --locked python -m unittest discover", check(*uv, "tests/test_one.py" to unittest, "tests/__init__.py" to ""))
        assertEquals(null, check(*uv, "tests/test_one.py" to "def test_one(): pass\n"))
        assertContains(written(), "# No test tool is clear")
        assertEquals(
            "python3 -m venv .venv && echo '*' > .venv/.gitignore && .venv/bin/python -m unittest discover",
            check(
                "test_one.py" to unittest,
                "requirements.txt" to "",
            ).let { it?.replace(WHEELS.format(" -r requirements.txt", " -r requirements.txt"), "") },
        )
    }

    @Test
    fun `a pip project keeps its wheels for the check that has no network`() {
        val ignore = ".gitignore" to ".venv/\n"
        val files = " -r requirements.txt -r requirements-dev.txt"
        assertEquals(
            "python3 -m venv .venv && ${WHEELS.format(files, files)}.venv/bin/python -m pytest",
            check(ignore, "requirements.txt" to "flask\n", "requirements-dev.txt" to "-r requirements.txt\npytest==8.3\n", "app.py" to ""),
        )
        val sandbox = sandboxBlock()
        assertContains(sandbox, "    PIP_WHEEL_DIR: ~/.pip-loop/wheels\n")
        assertContains(sandbox, "    PIP_FIND_LINKS: ~/.pip-loop/wheels\n")
        assertContains(sandbox, "  writable:\n    - ~/.pip-loop\n")

        val built = "$project1[project.optional-dependencies]\ntest = [\"pytest\"]\n[build-system]\nrequires = [\"setuptools>=61\"]\n"
        assertEquals(
            "python3 -m venv .venv && ${WHEELS.format(" '.[test]' 'setuptools>=61'", " '.[test]'")}.venv/bin/python -m pytest",
            check(ignore, "pyproject.toml" to built),
        )
        assertEquals(
            "python3 -m venv .venv && ${WHEELS.format(" . pytest setuptools wheel", " . pytest")}.venv/bin/python -m pytest",
            check(ignore, "setup.py" to "", "tests/conftest.py" to ""),
        )
    }

    @Test
    fun `on Linux a pip project installs with one command`() {
        assertEquals(
            "python3 -m venv .venv && .venv/bin/pip install -r requirements.txt && .venv/bin/python -m pytest",
            check(".gitignore" to ".venv\n", "requirements.txt" to "pytest\n", "app.py" to "", osName = LINUX),
        )
    }

    @Test
    fun `a project with no lock file whose pytest pip cannot install gets the placeholder that says why`() {
        assertEquals(null, check("pyproject.toml" to "$project1[dependency-groups]\ntest = [\"pytest\"]\n"))
        assertContains(written(), "# pytest is in the dependency group test")
        assertEquals(null, check("pyproject.toml" to "$project1[tool.poetry.group.dev.dependencies]\npytest = \"^8\"\n"))
        assertContains(written(), "# There is no lock file to install from.")
        assertEquals(null, check("setup.py" to "", "tox.ini" to "[testenv]\ndeps = pytest\ncommands = pytest\n"))
        assertContains(written(), "# Only tox.ini names pytest.")
        assertEquals(null, check("setup.py" to ""))
        assertContains(written(), "# No test tool is clear")
    }

    @Test
    fun `the settings of a Python tool or a requirements file alone make no Python project`() {
        assertEquals("swift test --disable-sandbox", check("Package.swift" to "", "requirements.txt" to "mkdocs\n"))
        assertEquals("swift test --disable-sandbox", check("Package.swift" to "", "pyproject.toml" to "[tool.ruff]\nline-length = 100\n"))
        check("requirements.txt" to "mkdocs\n")
        assertContains(written(), "# Set the check command, the one that builds and tests this project.")
    }

    @Test
    fun `the folder of a python3 that a login shell puts after the old one of macOS comes first`() {
        val files = arrayOf(".gitignore" to ".venv\n", "requirements.txt" to "pytest\n", "app.py" to "")
        val brew = check(*files, toolPaths = mapOf("python3" to Path.of("/opt/homebrew/bin/python3"))).orEmpty()
        assertContains(brew, "export PATH=\"/opt/homebrew/bin:\$PATH\" && python3 -m venv .venv && ")
        val usual = check(*files, toolPaths = mapOf("python3" to Path.of("/usr/local/bin/python3"))).orEmpty()
        assertFalse("export PATH" in usual, usual)

        val shims = home.resolve(".pyenv/shims").createDirectories()
        val pyenv = check(*files, toolPaths = mapOf("python3" to shims.resolve("python3").createFile())).orEmpty()
        assertContains(pyenv, "export PATH=\"\$HOME/.pyenv/shims:\$PATH\" && ")
        assertContains(sandboxBlock().substringAfter("  read_home:\n"), "    - ~/.pyenv\n")
    }

    @Test
    fun `a Poetry in a virtual environment under the home folder is readable, with its Python, and nothing beside it`() {
        val python = home.resolve(".local/share/uv/python/cpython-3.13/bin").createDirectories()
        val support = home.resolve("Library/Application Support/pypoetry")
        val venv = support.resolve("venv")
        val real =
            venv
                .resolve("bin")
                .createDirectories()
                .resolve("poetry")
                .createFile()
        venv.resolve("pyvenv.cfg").writeText("home = $python\nversion = 3.13.1\n")
        support.resolve("auth.toml").writeText("")
        val link = home.resolve(".local/bin").createDirectories().resolve("poetry")
        link.createSymbolicLinkPointingTo(real)

        check("poetry.lock" to lock, "pyproject.toml" to "$project1[tool.pytest.ini_options]\n", toolPaths = mapOf("poetry" to link))

        val inside = sandboxBlock().substringAfter("  read_home:\n").substringBefore("  #")
        assertEquals(
            listOf(
                "~/.local/bin",
                "\"~/Library/Application Support/pypoetry/venv/bin\"",
                "\"~/Library/Application Support/pypoetry/venv\"",
                "~/.local/share/uv/python/cpython-3.13/bin",
                "~/.local/share/uv/python/cpython-3.13/lib",
            ),
            inside.lines().filter { it.isNotBlank() }.map { it.trim().removePrefix("- ") },
        )
    }

    private companion object {
        /** The two steps of pip under the sandbox, with the arguments of each. */
        const val WHEELS = ".venv/bin/pip wheel%s; .venv/bin/pip install --no-index%s && "
    }
}
