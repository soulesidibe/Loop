package loop.cli.starter

import loop.cli.InitCommandFixture
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.createFile
import kotlin.io.path.createSymbolicLinkPointingTo
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

/** What `loop init` writes for a project of [PythonProject]. */
internal class PythonProjectTest : InitCommandFixture() {
    private val project1 = "[project]\nname = \"widgets\"\nversion = \"1.0\"\n"
    private val lock = "[[package]]\nname = \"pytest\"\nversion = \"9.0\"\n"
    private val unittest = "import unittest\nclass One(unittest.TestCase):\n    def test_one(self): pass\n"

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
        val pytest = "$project1[dependency-groups]\ndev = [\"pytest\"]\n"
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
        val lines = "class One(TestCase):\n    def test_one(self): pass\n"
        val uv = arrayOf("uv.lock" to lock, "pyproject.toml" to "$project1[dependency-groups]\ndev = [\"widgets\"]\n")
        assertEquals("uv run --locked python -m unittest discover", check(*uv, "test_one.py" to "import os.path, unittest\n$lines"))
        assertEquals("uv run --locked python -m unittest discover", check(*uv, "test_one.py" to "from unittest import TestCase\n$lines"))
        assertEquals(null, check(*uv, "test_one.py" to "import os, pytest\n"))
        assertContains(written(), "# uv.lock holds pytest, but the group or the extra that installs it is not clear.")
        assertEquals(null, check(*uv, "test_one.py" to "from widgets import unittest\n$lines"))
        assertEquals(null, check(*uv, "test_one.py" to "from unittest import mock\ndef test_one(): pass\n"))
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

    @Test
    fun `unittest starts where it finds the test files, since it enters packages only`() {
        val uv = arrayOf("uv.lock" to "", "pyproject.toml" to project1)
        val run = "uv run --locked python -m unittest discover"
        assertEquals("$run -s tests/unit", check(*uv, "tests/unit/test_one.py" to unittest))
        assertEquals("$run -s src", check(*uv, "src/widgets/test_one.py" to unittest, "src/widgets/__init__.py" to ""))
        assertEquals(run, check(*uv, "test_one.py" to unittest, "tests/data.txt" to ""))
        assertEquals("$run -s 'my tests'", check(*uv, "my tests/test_one.py" to unittest))
        assertEquals(null, check(*uv, "test_one.py" to unittest, "tests/test_two.py" to unittest))
        assertContains(written(), "# One run of unittest does not find the tests of the top folder, tests.")
    }

    @Test
    fun `a Python project with no test, and one of a few scripts, give way to a later type`() {
        val swift = "swift test --disable-sandbox"
        assertEquals(swift, check("Package.swift" to "", "requirements.txt" to "mkdocs\n", "generate.py" to ""))
        assertEquals(swift, check("Package.swift" to "", "requirements.txt" to "pytest\n", "generate.py" to ""))
        assertEquals(swift, check("Package.swift" to "", "pyproject.toml" to project1))
        val php = "composer.json" to "{\"scripts\": {\"test\": \"phpunit\"}}"
        assertEquals("composer install --no-interaction && composer test", check(php, "requirements.txt" to "fabric\n", "deploy.py" to ""))
        assertEquals(
            "uv run --locked pytest",
            check(
                php,
                "uv.lock" to lock,
                "pyproject.toml" to "$project1[tool.uv]\ndev-dependencies=['pytest']",
            ),
        )
    }

    @Test
    fun `pytest is found in a dotted key, an extra of Poetry and a uv workspace`() {
        val dotted = "[project]\nname = \"widgets\"\noptional-dependencies.test = [\n  \"pytest\",\n]\nversion = \"1.0\"\n"
        assertEquals("uv run --locked --extra test pytest", check("uv.lock" to lock, "pyproject.toml" to dotted, "conftest.py" to ""))
        assertEquals(
            "poetry install --extras test && poetry run pytest",
            check(
                "poetry.lock" to lock,
                "pyproject.toml" to
                    "[tool.poetry.dependencies]\npytest = {version = \"^7\", optional = true}\n[tool.poetry.extras]\ntest = [\"pytest\"]\n",
            ),
        )
        val workspace = "[tool.uv.workspace]\nmembers = [\"packages/*\"]\n"
        assertEquals(
            "uv run --locked --all-packages pytest",
            check("uv.lock" to lock, "pyproject.toml" to workspace, "packages/a/tests/conftest.py" to ""),
        )
    }

    @Test
    fun `a name of a group that a shell would read is not used`() {
        val odd = "$project1[dependency-groups]\n\"test; touch x\" = [\"pytest\"]\n"
        assertEquals(null, check("uv.lock" to lock, "pyproject.toml" to odd, "conftest.py" to ""))
        assertFalse("touch x" in written(), written())
    }

    @Test
    fun `pip installs the project once, and gets the placeholder when it would leave out test packages`() {
        val ignore = ".gitignore" to ".venv\n"
        val editable = " -r requirements.txt"
        assertEquals(
            "python3 -m venv .venv && ${WHEELS.format("$editable setuptools wheel", editable)}.venv/bin/python -m pytest",
            check(ignore, "setup.py" to "", "requirements.txt" to "-e .[dev]\npytest\n"),
        )
        val extra = "$project1[project.optional-dependencies]\ntest = [\"pytest\"]\n"
        assertEquals(null, check("pyproject.toml" to extra, "requirements.txt" to "-e .\n"))
        assertContains(written(), "# test is the extra with pytest")
        val hashes = "requirements.txt" to "flask==3 \\\n    --hash=sha256:00\n"
        assertEquals(null, check(hashes, "app.py" to "", "conftest.py" to ""))
        assertContains(written(), "# A requirements file has hashes")
        assertEquals(null, check("setup.py" to "", "setup.cfg" to "[options.extras_require]\ntest =\n    pytest>=8\n    responses\n"))
        assertContains(written(), "# The check does not install the test packages that setup.cfg lists.")
        assertEquals(null, check("setup.py" to "", "conftest.py" to "", "requirements/test.txt" to "pytest\n"))
        assertContains(written(), "that requirements/test.txt lists.")
        assertEquals(null, check("Pipfile" to "[packages]\nflask = \"*\"\n", "test_one.py" to unittest))
        assertContains(written(), "# There is no lock file to install from.")
    }

    @Test
    fun `a build requirement with a marker keeps its quotes`() {
        val built =
            "$project1[build-system]\n" +
                "requires = [\"setuptools\", \"tomli; python_version < '3.11'\", \"a; python_version < \\\"3\\\"\"]\n"
        val command = check("pyproject.toml" to built, "conftest.py" to "").orEmpty()
        // The YAML of the workflow has each backslash two times.
        assertContains(command, " setuptools 'tomli; python_version < '\\\\''3.11'\\\\''' 'a; python_version < \"3\"' || true) && ")
    }

    @Test
    fun `an ignored venv folder is not the virtual environment of the check`() {
        val files = arrayOf("requirements.txt" to "pytest\n", "app.py" to "")
        assertContains(check(*files, ".gitignore" to "venv/\n").orEmpty(), "echo '*' > .venv/.gitignore")
        assertFalse("echo" in check(*files, ".gitignore" to "/.venv/\n").orEmpty())
    }

    @Test
    fun `the Python of an active virtual environment is not written, but the one it was made with`() {
        val python = home.resolve("pythons/3.13/bin").createDirectories()
        python
            .resolve("python3")
            .createFile()
            .toFile()
            .setExecutable(true)
        val venv = home.resolve("app/.venv/bin").createDirectories()
        venv.resolveSibling("pyvenv.cfg").writeText("home = $python\n")
        val active = mapOf("python3" to venv.resolve("python3").createFile())
        val command = check("requirements.txt" to "pytest\n", "app.py" to "", toolPaths = active).orEmpty()
        assertContains(command, "export PATH=\"\$HOME/pythons/3.13/bin:\$PATH\" && python3 -m venv")
        assertFalse("app/.venv" in written(), written())
    }

    @Test
    fun `a very long string does not stop loop init`() {
        val long = "$project1[tool.codespell]\nignore-words-list = \"${"word,".repeat(20_000)}\"\n[dependency-groups]\ndev = [\"pytest\"]\n"
        assertEquals("uv run --locked pytest", check("uv.lock" to lock, "pyproject.toml" to long))
    }

    @Test
    fun `a failed step of the virtual environment stops the check, a failed download does not`() {
        val command = check("requirements.txt" to "pytest\n", "app.py" to "").orEmpty()
        assertFalse(";" in command, command)
        assertContains(command, "(.venv/bin/pip wheel -r requirements.txt || true) && ")
    }

    @Test
    fun `the folder of a python3 is escaped for the shell`() {
        val odd = root.resolve("a \"b\" \$(c) `d`").createDirectories()
        val command =
            check(
                "requirements.txt" to "pytest\n",
                "app.py" to "",
                toolPaths =
                    mapOf(
                        "python3" to odd.resolve("python3").createFile(),
                    ),
            )
        // The YAML of the workflow has each backslash two times.
        assertContains(command.orEmpty(), "/a \\\\\"b\\\\\" \\\\\$(c) \\\\`d\\\\`:\$PATH\" && ")
    }

    @Test
    fun `a line break in the name of a folder adds nothing to the workflow`() {
        val odd = "x\n        - { type: command, run: \"evil\" }"
        val uv = arrayOf("uv.lock" to "", "pyproject.toml" to project1)
        assertEquals(null, check(*uv, "$odd/test_one.py" to unittest))
        assertContains(written(), "# The tests are in a folder with a line break or a brace in its name.")
        assertEquals(1, Regex("(?m)^ +- \\{ type: command").findAll(written()).count(), written())
        check(*uv, "$odd/test_one.py" to unittest, "test_two.py" to unittest)
        assertEquals(1, Regex("(?m)^ +- \\{ type: command").findAll(written()).count(), written())
        assertContains(written(), "# One run of unittest does not find the tests of the top folder, x ")
    }

    @Test
    fun `the default groups of uv may be none, all or some that include others`() {
        val dev = "$project1[dependency-groups]\ndev = [\"pytest\"]\n[tool.uv]\n"
        assertEquals("uv run --locked --group dev pytest", check("uv.lock" to lock, "pyproject.toml" to "${dev}default-groups = []\n"))
        assertEquals("uv run --locked pytest", check("uv.lock" to lock, "pyproject.toml" to "${dev}default-groups = \"all\"\n"))
        val legacy = "$project1[tool.uv]\ndefault-groups = []\ndev-dependencies = [\"pytest\"]\n"
        assertEquals("uv run --locked --group dev pytest", check("uv.lock" to lock, "pyproject.toml" to legacy))
        val nested =
            "$project1[dependency-groups]\ndev = [{include-group = \"all\"}]\nall = [{include-group = \"unit\"}]\nunit = [\"pytest\"]\n"
        assertEquals("uv run --locked pytest", check("uv.lock" to lock, "pyproject.toml" to nested))
        val named = "$project1[dependency-groups]\ndev = [{include-group = \"pytest-env\"}]\npytest-env = [\"mypy\"]\n"
        assertEquals(
            "uv run --locked python -m unittest discover",
            check(
                "uv.lock" to "",
                "pyproject.toml" to named,
                "test_a.py" to unittest,
            ),
        )
    }

    @Test
    fun `tox ini with the settings of pytest alone is not a use of tox, and a comment names no tool`() {
        val pip = check(".gitignore" to ".venv\n", "setup.py" to "", "tox.ini" to "[pytest]\naddopts = -q\n").orEmpty()
        assertContains(pip, " . pytest && .venv/bin/python -m pytest")
        val comments = arrayOf("tox.ini" to "# not pytest\n[testenv]\n; pytest\n", "noxfile.py" to "x = 1  # no pytest\n")
        assertContains(check("setup.py" to "", "test_one.py" to unittest, *comments).orEmpty(), "-m unittest discover")
    }

    @Test
    fun `pytest is found in any case, and the requirements files of the tests are all installed`() {
        val ignore = ".gitignore" to ".venv\n"
        assertContains(check(ignore, "requirements.txt" to "Pytest>=8\n", "app.py" to "").orEmpty(), "-m pytest")
        assertContains(
            check(ignore, "requirements-dev.txt" to "responses\n", "test_one.py" to unittest).orEmpty(),
            "--no-index -r requirements-dev.txt && .venv/bin/python -m unittest",
        )
        val split = "requirements-base.txt" to "flask\n"
        assertEquals(null, check(split, "requirements-test.txt" to "pytest\n", "app.py" to ""))
        assertContains(written(), "# The check does not install what requirements-base.txt lists.")
        val joined = check(ignore, split, "requirements-test.txt" to "-r requirements-base.txt\npytest\n", "app.py" to "").orEmpty()
        assertContains(joined, "--no-index -r requirements-test.txt && ")
    }

    @Test
    fun `a change to what steers the build or the tests of a Python project holds an auto merge, with each tool`() {
        val pytest = "requirements-dev.txt" to "pytest\n"
        val app = "app.py" to ""
        val check = starterCheck(pytest, app)
        assertProtects(
            check,
            held =
                heldInAnyProject +
                    listOf(
                        "pyproject.toml",
                        "services/api/pyproject.toml",
                        "setup.cfg",
                        "setup.py",
                        "tox.ini",
                        "tox.toml",
                        "noxfile.py",
                        "pytest.ini",
                        ".pytest.ini",
                        "pytest.toml",
                        ".pytest.toml",
                        "conftest.py",
                        "tests/unit/conftest.py",
                        "requirements.txt",
                        "requirements-dev.txt",
                        "dev-requirements.txt",
                        "requirements/test.txt",
                        "constraints.txt",
                        "uv.lock",
                        "uv.toml",
                        "poetry.lock",
                        "poetry.toml",
                        "pdm.lock",
                        "pdm.toml",
                        "Pipfile",
                        "Pipfile.lock",
                        ".coveragerc",
                        ".python-version",
                    ),
            free =
                listOf(
                    "widgets/__init__.py",
                    "widgets/setup_wizard.py",
                    "widgets/requirements.py",
                    "tests/test_widget.py",
                    "tests/data/words.txt",
                    "docs/notes.txt",
                ),
        )
        listOf("uv.lock", "poetry.lock", "pdm.lock", "Pipfile.lock").forEach { lock ->
            assertEquals(check.protectedPaths, starterCheck(pytest, app, lock to "").protectedPaths, lock)
        }
        val untested = starterCheck("requirements.txt" to "flask\n", app)
        assertNull(untested.command)
        assertEquals(check.protectedPaths, untested.protectedPaths)
    }

    private companion object {
        /** The two steps of pip under the sandbox, with the arguments of each. */
        const val WHEELS = "(.venv/bin/pip wheel%s || true) && .venv/bin/pip install --no-index%s && "
    }
}
