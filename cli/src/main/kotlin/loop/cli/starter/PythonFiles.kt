package loop.cli.starter

import kotlin.io.path.exists
import kotlin.io.path.isDirectory
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.relativeTo

/** What the files of a Python project say of its tests and of what they need. */
internal class PythonFiles(
    val folder: ProjectFolder,
) {
    private val toml = Toml(folder.text("pyproject.toml").orEmpty())
    private val requirements = folder.names.filter { REQUIREMENTS.matches(it) }.sortedWith(compareBy({ it != REQUIREMENTS_TXT }, { it }))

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
    private val groups: List<String> = keysWithPytest(GROUPS)
    private val extra: String? = (keysWithPytest(EXTRAS) + keysWithPytest(POETRY_EXTRAS)).firstOrNull()
    private val required: Boolean = toml.strings("project", "dependencies").any(::isPytest)
    private val pytestRequirements: List<String> =
        requirements.filter { file ->
            folder
                .text(file)
                .orEmpty()
                .lines()
                .any { isPytest(it.trim()) }
        }

    /** Whether uv's own table lists pytest, which is then in the group `dev`. */
    private val inUvDev: Boolean = toml.strings("tool.uv", "dev-dependencies").any(::isPytest)

    /** Whether a group of PDM's own table lists pytest. PDM installs them all with no option. */
    private val inPdmDev: Boolean = keysWithPytest(PDM_GROUPS).isNotEmpty()

    /** Another file that lists pytest, which the check does not install from, or null. */
    private val elsewhere: String? by lazy {
        val nested =
            folder.path
                .resolve(NESTED)
                .takeIf { it.isDirectory() }
                ?.listDirectoryEntries("*.txt")
                .orEmpty()
        listOf("setup.cfg", "setup.py").firstOrNull { PYTEST_LISTED.containsMatchIn(folder.text(it).orEmpty()) }
            ?: nested
                .map {
                    it.name
                }.filter(
                    REQUIREMENT_FILE::matches,
                ).sorted()
                .map { "$NESTED/$it" }
                .firstOrNull { PYTEST_LISTED.containsMatchIn(folder.text(it).orEmpty()) }
            ?: PYPROJECT.takeIf {
                toml.tables.filter { it.startsWith("tool.hatch.envs") }.any { t ->
                    toml.keys(t).any { toml.strings(t, it).any(::isPytest) }
                }
            }
    }

    /** The file of tox or nox that names pytest, or null. The settings of pytest in `tox.ini` are not for tox. */
    private val automation: String? =
        "tox.ini".takeIf { "pytest" in withoutPytestSection(folder.text(it).orEmpty()) }
            ?: listOf("tox.toml", "noxfile.py").firstOrNull { "pytest" in HASH_COMMENT.replace(folder.text(it).orEmpty(), "") }
            ?: PYPROJECT.takeIf {
                toml.tables.filter { it.startsWith("tool.tox") }.any { table ->
                    toml.keys(table).any { "pytest" in toml.value(table, it).orEmpty() }
                }
            }

    /** The lines of a `tox.ini` with no comment, without its section `[pytest]`. */
    private fun withoutPytestSection(ini: String): String {
        var inPytest = false
        return ini
            .lines()
            .filterNot { it.trimStart().startsWith("#") || it.trimStart().startsWith(";") }
            .filter { line ->
                if (line.startsWith("[")) inPytest = PYTEST_SECTION.containsMatchIn(line)
                !inPytest
            }.joinToString("\n")
    }

    val namesPytest: Boolean by lazy {
        groups.isNotEmpty() ||
            extra != null ||
            required ||
            pytestRequirements.isNotEmpty() ||
            elsewhere != null ||
            automation != null ||
            poetryGroup() != null ||
            inUvDev ||
            inPdmDev ||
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
        val start = unittestStarts.singleOrNull()?.takeUnless(ODD_NAME::containsMatchIn)
        start?.let { "-m unittest discover" + if (it.isEmpty()) "" else " -s ${shellWord(it)}" }
    }

    /** Whether the project names pytest or has a file with the name of a test, also when no test tool is clear. */
    val hasTests: Boolean by lazy {
        namesPytest || folder.holdsFile { TEST.matches(it) || UNITTEST_FILE.matches(it) }
    }

    /** Why there is no test tool. */
    val noTestTool: String by lazy {
        if (unittestStarts.size > 1) {
            "One run of unittest does not find the tests of ${unittestStarts.sorted().joinToString { it.ifEmpty { "the top folder" } }}. " +
                "Set the check command, such as"
        } else if (unittestStarts.isNotEmpty()) {
            "The tests are in a folder with a line break or a brace in its name. Set the check command, such as"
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
        val named = listOfNotNull(poetryGroup()) + groups + listOfNotNull("dev".takeIf { inUvDev })
        return when {
            required || inPdmDev || named.any { defaults == null || it in defaults } -> ""
            named.isNotEmpty() -> " $group ${named.first()}"
            this.extra != null -> " $extra ${this.extra}"
            else -> null
        }
    }

    /** The groups uv installs with no option, with those they include, null for all of them. */
    fun uvGroups(): Set<String>? {
        val given = toml.value("tool.uv", "default-groups")
        if (given != null && !given.startsWith("[")) return null
        val defaults = if (given == null) listOf("dev") else toml.strings("tool.uv", "default-groups")
        val all = defaults.toMutableSet()
        var added = defaults
        while (added.isNotEmpty()) {
            added =
                added
                    .flatMap { name -> INCLUDED.findAll(toml.value(GROUPS, name).orEmpty()).map { it.groupValues[1] } }
                    .filter(all::add)
        }
        return all
    }

    /** The groups Poetry installs with no option: all but the optional ones. */
    fun poetryGroups(): Set<String> =
        (toml.keys(GROUPS) + toml.tables.mapNotNull { POETRY_GROUP.matchEntire(it)?.groupValues?.get(1) } + POETRY_MAIN)
            .filter { toml.value("tool.poetry.group.$it", "optional") != "true" }
            .toSet()

    /** The Poetry group that lists pytest, or null. */
    private fun poetryGroup(): String? =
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
    private fun keysWithPytest(table: String): List<String> =
        toml.keys(table).filter { name -> NAME.matches(name) && toml.strings(table, name).any(::isPytest) }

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
        val files = requirements.filter { it == REQUIREMENTS_TXT || it in pytestRequirements || FOR_TESTS.containsMatchIn(it) }
        val texts = files.map { folder.text(it).orEmpty() }
        val itself = texts.firstNotNullOfOrNull { ITSELF.find(it) }
        val project = if (isPackage && itself == null) extra?.let { "'.[$it]'" } ?: "." else null
        val listed = required || extra != null || pytestRequirements.isNotEmpty()
        val added = if (namesPytest && !listed) listOf("pytest") else emptyList()
        val noExtra =
            itself != null &&
                pytestRequirements.isEmpty() &&
                !required &&
                extra != null &&
                extra !in NAME.findAll(itself.value).map { it.value }
        val left =
            if (isPackage || REQUIREMENTS_TXT in files) {
                emptyList()
            } else {
                requirements - files.toSet() - texts.flatMap { text -> INCLUDED_FILE.findAll(text).map { it.groupValues[1] } }.toSet()
            }
        val hashed = texts.filter { "--hash=" in it }
        val problem =
            when {
                hashed.isNotEmpty() && (hashed.size < texts.size || project != null || added.isNotEmpty()) ->
                    "A requirements file has hashes, and pip then installs nothing without one. Set the check command, such as"
                noExtra ->
                    "$extra is the extra with pytest, and the requirements file installs the project without it. " +
                        "Set the check command, such as"
                files.isEmpty() && !isPackage && isDeclared -> NO_LOCK
                left.isNotEmpty() -> "The check does not install what ${left.joinToString(" and ")} lists. Set the check command, such as"
                !namesPytest || listed -> null
                groups.isNotEmpty() ->
                    "pytest is in the dependency group ${groups.first()}, which pip installs since 25.1 with --group ${groups.first()}. " +
                        "Set the check command, such as"
                PIPFILE in folder.names || poetryGroup() != null || inUvDev || inPdmDev -> NO_LOCK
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

        /** A requirements file for the tests, by its name. */
        val FOR_TESTS = Regex("dev|test")

        /** A line of a requirements file that includes another one beside it. */
        val INCLUDED_FILE = Regex("""(?m)^\s*(?:-r|--requirement)[ =]?\s*(?:\./)?([A-Za-z0-9_.-]+)""")
        val REQUIREMENT_FILE = Regex("""[A-Za-z0-9_.-]+\.txt""")

        /** The name of a package is the same in any case. */
        val PYTEST = Regex("""^pytest(?![A-Za-z0-9])""", RegexOption.IGNORE_CASE)
        val PYTEST_KEY = Regex("""(?m)^\s*["']?pytest["']?\s*=""", RegexOption.IGNORE_CASE)
        val PYTEST_LOCKED = Regex("""(?m)^name = "pytest"$|"pytest"\s*:\s*\{""")
        val PYTEST_FILES = setOf("pytest.ini", ".pytest.ini", "pytest.toml", ".pytest.toml")
        val PYTEST_SECTION = Regex("""(?m)^\[pytest]""")
        val PYTEST_IMPORT = importOf("pytest")
        val HASH_COMMENT = Regex("#.*")

        /** What a test file of unittest holds: the import, a test case and a test. */
        val UNITTEST =
            listOf(
                importOf("unittest"),
                Regex("""(?m)^\s*class\s+\w+\([^)]*TestCase"""),
                Regex("""(?m)^\s*(?:async\s+)?def\s+test"""),
            )
        val TEST = Regex("""test_.+\.py|.+_test\.py""")

        /** The files unittest finds. */
        val UNITTEST_FILE = Regex("""test.*\.py""")
        val VENV_IGNORED = Regex("""(?m)^/?[.*]venv\*?/?\s*$""")

        /** A folder name that would change the prompt of the workflow, a template that holds the check command too. */
        val ODD_NAME = Regex("[\\p{Cntrl}\\u2028\\u2029{}]")

        /** A name of a group or an extra. */
        val NAME = Regex("[A-Za-z0-9][A-Za-z0-9._-]*")
        val OPTIONAL = Regex("""optional\s*=\s*true""")

        /** A line that lists pytest or a plugin of it, in a requirements file, `setup.cfg` or `setup.py`. */
        val PYTEST_LISTED = Regex("""(?m)(?:^\s*|["'])pytest(?:[-\w]*)\s*(?:[<>=~!;\[,"'].*)?$""", RegexOption.IGNORE_CASE)

        /** A line of a requirements file that installs the project itself, with its extras. */
        val ITSELF = Regex("""(?m)^[ \t]*(?:(?:-e|--editable)[ \t=]*)?["']?\./?(?:\[[^\]\n]*])?["']?[ \t]*(?:#.*)?$""")

        /** A line that imports [module], alone or among others. */
        private fun importOf(module: String) = Regex("""(?m)^\s*(?:import\s+(?:[\w.]+\s*,\s*)*|from\s+)$module\b""")
    }
}
