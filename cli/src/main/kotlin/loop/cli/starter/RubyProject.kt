package loop.cli.starter

import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.name

/**
 * A Ruby project of Bundler. A `Gemfile` alone is none: an app of Xcode, Android or Flutter often has one for its release
 * tool. So a project here has specs, tests, a gemspec or `config.ru` too. The check runs each kind of test it finds, and
 * is a placeholder when no tool is named for them.
 */
internal object RubyProject : ProjectType {
    override fun check(folder: ProjectFolder): StarterCheck? {
        if (GEMFILE !in folder.names || "pubspec.yaml" in folder.names) return null
        val specs = "spec" in folder.names && folder.filesNamed { it.endsWith("_spec.rb") }.any { it.under(folder, "spec") }
        val testFiles =
            if ("test" in folder.names) folder.filesNamed(TEST_FILE::matches).filter { it.under(folder, "test") } else emptyList()
        val tests = testFiles.any { !TEST_HELPER.matches(it.name) }
        val gemspecs = folder.names.filter { it.endsWith(".gemspec") }.sorted()
        if (!specs && testFiles.isEmpty() && gemspecs.isEmpty() && "config.ru" !in folder.names) return null

        val gemfile = folder.text(GEMFILE).orEmpty().withoutComments()
        val lock = if (folder.inClone(LOCK)) folder.text(LOCK) else null
        val gems = listOf(gemfile, lock.orEmpty()) + gemspecs.map { folder.text(it).orEmpty().withoutComments() }
        val commands =
            listOfNotNull(
                RSPEC.takeIf { specs && gems.any(RSPEC_GEM::containsMatchIn) },
                if (tests) testCommand(folder) else null,
            )
        val gitHub = GITHUB_GEM.containsMatchIn(gemfile) || lock?.let(GITHUB_LOCK::containsMatchIn) == true
        val closed = GitHubClosed("The gems").takeIf { gitHub }
        // Without a lock file, bundle install asks the registry for the versions, which a check after an attempt cannot.
        val install = if (lock != null) "BUNDLE_FROZEN=true bundle install" else "{ bundle check || bundle install; }"
        val prefix = listOfNotNull(pathFirst(folder), NO_GIT_CONFIG.takeIf { gitHub && folder.sandboxed }, install)
        return StarterCheck(
            (prefix + commands).joinToString(" && ").takeIf { commands.isNotEmpty() },
            comment =
                if (commands.isEmpty() && !specs && !tests && testFiles.isNotEmpty()) {
                    listOf(
                        "The folder test holds a helper and no test, and a run with no test passes. Add a test, then set the",
                        "check command, such as",
                        (prefix + (testCommand(folder) ?: RSPEC)).joinToString(" && "),
                    )
                } else if (commands.isEmpty()) {
                    listOf(
                        "No test tool is clear from the $GEMFILE and the Rakefile. Set the check command, such as",
                        (prefix + RSPEC).joinToString(" && "),
                    )
                } else {
                    notes(folder)
                },
            sandbox = sandbox(folder) + (closed?.setup ?: SandboxSetup()),
            nextSteps = if (closed != null && folder.sandboxed) listOf(closed.step) else emptyList(),
            runsTool = StarterCheck.uses("bundle", "rake", "rspec", "bin/rails", "bin/rake", "bin/rspec"),
            protectedPaths = PROTECTED,
        )
    }

    /** What runs the files of `test/`: Rails, else the test task of the Rakefile, `test` or the first with another name. */
    private fun testCommand(folder: ProjectFolder): String? {
        if (folder.path.resolve(RAILS).exists()) return "$RAILS test"
        val rakefile = RAKEFILES.firstOrNull { it in folder.names }?.let(folder::text)?.withoutComments() ?: return null
        val tasks =
            TEST_TASK
                .findAll(rakefile)
                .map { it.groupValues[1] + it.groupValues[2] }
                .map { it.ifEmpty { "test" } }
                .toList() +
                if (PLAIN_TEST_TASK.containsMatchIn(rakefile)) listOf("test") else emptyList()
        return (tasks.firstOrNull { it == "test" } ?: tasks.firstOrNull())?.let { "bundle exec rake $it" }
    }

    /**
     * Puts the folder of the `ruby` found back in front. A check starts in a login shell, where macOS moves `/usr/local/bin`
     * and `/usr/bin`, with its own old Ruby, before every other folder of the `PATH`. The home folder is `$HOME`, since the
     * agents have another one, where the folder does not exist and their own `PATH` already has the right order.
     */
    private fun pathFirst(folder: ProjectFolder): String? {
        val bin = folder.tool("ruby")?.parent?.takeIf { folder.sandboxed && it.toString() !in SYSTEM_FOLDERS } ?: return null
        val home = folder.host.underHome(bin)
        val path = shellEscaped(home?.removePrefix("~/") ?: bin.toString())
        return "export PATH=\"${if (home != null) "\$HOME/" else ""}$path:\$PATH\""
    }

    private fun notes(folder: ProjectFolder): List<String> {
        if (!folder.sandboxed) return emptyList()
        val system = folder.tool("ruby")?.toString() == SYSTEM_RUBY
        val server = folder.text("config/database.yml")?.withoutComments()?.let(DATABASE_SERVER::containsMatchIn) == true
        return listOfNotNull(
            "In a check, macOS puts its own old ruby first on the PATH. The first command puts yours back in front."
                .takeIf { pathFirst(folder) != null },
            "The ruby on the PATH is the one of macOS, 2.6, too old for".takeIf { system },
            "many gems. Put a newer one first on the PATH, then run loop init --force.".takeIf { system },
            "Start the database server of config/database.yml first, and set host: 127.0.0.1 there: the sandbox closes its socket."
                .takeIf { server },
        )
    }

    private fun sandbox(folder: ProjectFolder): SandboxSetup {
        val ruby = folder.tool("ruby")
        val shims = ruby?.parent?.takeIf { it.name == "shims" }?.let { folder.host.underHome(it.parent) }
        val asdf = shims == ASDF
        val folders =
            when {
                ruby == null -> emptyList()
                asdf -> listOf("$ASDF/shims", "$ASDF/plugins", "$ASDF/installs/ruby", "~/.tool-versions")
                shims == RBENV -> listOf(RBENV)
                else -> folder.host.toolFolders(ruby) + listOfNotNull(folder.host.installFolder(ruby, "lib/ruby"))
            }
        return SandboxSetup(
            comment =
                listOf(
                    "The sandboxed processes get a Bundler folder of their own for its settings and the gems: the sandbox closes",
                    "~/.bundle, which can hold passwords of gem servers.",
                ),
            env =
                listOfNotNull(
                    SandboxVariable("BUNDLE_USER_HOME", BUNDLE_HOME),
                    SandboxVariable("BUNDLE_PATH", "$BUNDLE_HOME/gems"),
                    SandboxVariable(
                        "ASDF_DATA_DIR",
                        ASDF,
                        "The agents have another home folder, where asdf finds no tool.",
                    ).takeIf { asdf },
                ),
            writable = listOf(BUNDLE_HOME),
            readHome = folders.distinct().map(::yamlValue),
            readHomeNames = listOf("Ruby").filter { folders.isNotEmpty() },
            hosts = listOf(SandboxHost("rubygems.org:443"), SandboxHost("index.rubygems.org:443")),
        )
    }

    private fun Path.under(
        folder: ProjectFolder,
        name: String,
    ): Boolean = startsWith(folder.path.resolve(name))

    /** This Ruby or YAML without its comments. A `#` in a string, as in `"#{name}"`, starts none. */
    private fun String.withoutComments(): String = STRING_OR_COMMENT.replace(this) { if (it.value.startsWith('#')) "" else it.value }

    /** What steers the install and the tests. Bundler 2 takes a `gems.rb` before a `Gemfile`. */
    private val PROTECTED =
        StarterCheck.ANY_PROJECT +
            listOf(
                "**/Gemfile",
                "**/Gemfile.lock",
                "**/gems.rb",
                "**/gems.locked",
                "**/*.gemspec",
                "**/.bundle/",
                "vendor/cache/",
                "**/Rakefile",
                "**/Rakefile.rb",
                "**/*.rake",
                "bin/rails",
                "bin/rake",
                "bin/rspec",
                // What the tests load first.
                "**/.rspec",
                "**/.rspec-local",
                "**/spec_helper.rb",
                "**/rails_helper.rb",
                "**/test_helper.rb",
                "**/.simplecov",
                "**/.ruby-version",
            )

    private const val GEMFILE = "Gemfile"
    private const val LOCK = "Gemfile.lock"
    private const val RAILS = "bin/rails"
    private const val RSPEC = "bundle exec rspec"
    private const val BUNDLE_HOME = "~/.bundle-loop"
    private const val ASDF = "~/.asdf"
    private const val RBENV = "~/.rbenv"
    private const val SYSTEM_RUBY = "/usr/bin/ruby"

    /** The folders that the login shell of macOS puts first, in this order. */
    private val SYSTEM_FOLDERS = setOf("/usr/local/bin", "/usr/bin")

    private val RAKEFILES = listOf("Rakefile", "rakefile", "Rakefile.rb")

    private val TEST_FILE = Regex("""test_.+\.rb|.+_test\.rb""")

    /** What the tests load, named as a test: a run of it alone passes with no test. */
    private val TEST_HELPER = Regex("""test_(?:helpers?|support|case)\.rb""")
    private val RSPEC_GEM = Regex("""(?<![\w-])rspec(?:-core|-rails)?(?![\w-])""")

    /** A test task of Rake or Minitest, with its name when it is a literal. */
    private val TEST_TASK = Regex("""\b(?:Rake::TestTask\.new|Minitest::TestTask\.create)\b(?:\s*\(?\s*(?::(\w+)|:?["']([\w:.-]+)["']))?""")
    private val PLAIN_TEST_TASK = Regex("""\btask[\s(]+(?::test\b|test:|["']test["'])""")

    private val GITHUB_GEM = Regex("""\bgithub:\s|:github\s*=>|(?:\bgit:|:git\s*=>)\s*["'][^"']*\bgithub\.com[/:]""")
    private val GITHUB_LOCK = Regex("""(?m)^GIT\R\s+remote:\s.*\bgithub\.com[/:]""")

    private val DATABASE_SERVER = Regex("""(?m)^\s*adapter:\s*["']?(?:postgresql|postgis|mysql2|trilogy)\b""")

    private val STRING_OR_COMMENT = Regex(""""(?:[^"\\\n]|\\.)*+"|'(?:[^'\\\n]|\\.)*+'|#[^\n]*""")
}
