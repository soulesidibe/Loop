package loop.cli.starter

import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

/** What `loop init` writes for a project of [RubyProject]. */
internal class RubyProjectTest : ProjectTypeFixture() {
    private fun gemfile(vararg gems: String) = file("Gemfile", "source \"https://rubygems.org\"\n${gems.joinToString("\n")}\n")

    private fun assertPlaceholder(message: String) = assertContains(PLACEHOLDER, check(), message = message)

    @Test
    fun `an RSpec project with a lock file installs what it locks, then runs the specs`() {
        gitRepository()
        gemfile("gem \"rspec\"")
        file("Gemfile.lock", "GEM\n  remote: https://rubygems.org/\n")
        file("spec/widget_spec.rb")

        assertEquals("BUNDLE_FROZEN=true bundle install && bundle exec rspec", check())

        val sandbox = sandboxBlock()
        assertContains(sandbox, "    BUNDLE_USER_HOME: ~/.bundle-loop\n    BUNDLE_PATH: ~/.bundle-loop/gems\n")
        assertContains(sandbox, "  writable:\n    - ~/.bundle-loop\n")
        assertContains(sandbox, "      - rubygems.org:443\n      - index.rubygems.org:443")
        assertFalse("read_home" in sandbox, sandbox)

        // A clone does not hold a lock file that git ignores.
        file(".gitignore", "Gemfile.lock\n")
        assertEquals("{ bundle check || bundle install; } && bundle exec rspec", check())
    }

    @Test
    fun `with no lock file the check looks at the installed gems first, since bundle install asks the registry`() {
        gitRepository()
        gemfile("gemspec")
        file("widgets.gemspec", "Gem::Specification.new { |s| s.add_development_dependency \"rspec\", \"~> 3.13\" }\n")
        file("spec/widget_spec.rb")

        assertEquals("{ bundle check || bundle install; } && bundle exec rspec", check())
    }

    @Test
    fun `a Rails app with a package json for its assets is a Ruby project, unless that has tests of its own`() {
        gitRepository()
        gemfile("gem \"rails\"")
        file("bin/rails")
        file("test/widget_test.rb")
        file("package.json", """{ "scripts": { "build": "esbuild app.js" } }""")
        assertEquals("{ bundle check || bundle install; } && bin/rails test", check())

        file("package.json", """{ "scripts": { "test": "vitest run" } }""")
        assertContains(check(), "npm")
    }

    @Test
    fun `the test task of the Rakefile runs by its name`() {
        gitRepository()
        gemfile("gem \"minitest\"")
        file("test/widget_test.rb")
        mapOf(
            "Rake::TestTask.new do |t|\nend" to "test",
            "Rake::TestTask.new(:test) { |t| }" to "test",
            "Minitest::TestTask.create" to "test",
            "Rake::TestTask.new(:unit)" to "unit",
            "Rake::TestTask.new(:unit)\nRake::TestTask.new :test" to "test",
            "Rake::TestTask.new(\"units\" => :build)" to "units",
            "Rake::TestTask.new(\"test:unit\")" to "test:unit",
            "Rake::TestTask.new :\"unit-fast\"" to "unit-fast",
            "task test: :compile do\nend" to "test",
            "task :test do\nend" to "test",
            "Rake::TestTask.new(name = \"checks\")" to "test",
        ).forEach { (rakefile, task) ->
            file("Rakefile", "$rakefile\n")
            assertEquals("{ bundle check || bundle install; } && bundle exec rake $task", check(), rakefile)
        }
    }

    @Test
    fun `a Rails application runs bin rails test, and its specs with RSpec`() {
        gitRepository()
        gemfile("gem \"rails\"", "gem \"sqlite3\"")
        file("bin/rails")
        file("Rakefile", "Rails.application.load_tasks\n")
        file("test/models/widget_test.rb")
        assertEquals("{ bundle check || bundle install; } && bin/rails test", check())

        gemfile("gem \"rails\"", "gem \"rspec-rails\"")
        file("spec/models/widget_spec.rb")
        assertEquals("{ bundle check || bundle install; } && bundle exec rspec && bin/rails test", check())

        project.resolve("test").toFile().deleteRecursively()
        assertEquals("{ bundle check || bundle install; } && bundle exec rspec", check())
    }

    @Test
    fun `a helper in the test folder is no test, since a run of it alone passes with none`() {
        gitRepository()
        gemfile("gem \"minitest\"")
        file("Rakefile", "Rake::TestTask.new\n")
        listOf("test_helper.rb", "test_helpers.rb", "test_support.rb", "test_case.rb", "dummy/test/test_helper.rb").forEach {
            file("test/$it")
            assertPlaceholder(it)
            assertContains(written(), "# The folder test holds a helper and no test, and a run with no test passes.")
            assertContains(written(), "# { bundle check || bundle install; } && bundle exec rake test\n")
            assertContains(sandboxBlock(), "BUNDLE_PATH: ~/.bundle-loop/gems")
            project.resolve("test").toFile().deleteRecursively()
        }

        // Its name starts as that of a helper, or it tests one.
        listOf("test_helper_methods.rb", "test_helper_test.rb", "test_widget.rb").forEach {
            file("test/test_helper.rb")
            file("test/$it")
            assertEquals("{ bundle check || bundle install; } && bundle exec rake test", check(), it)
            project.resolve("test").toFile().deleteRecursively()
        }
    }

    @Test
    fun `a Rails application with a test helper alone runs its specs, or gets the placeholder`() {
        gitRepository()
        gemfile("gem \"rails\"", "gem \"rspec-rails\"")
        file("bin/rails")
        file("test/test_helper.rb")
        assertPlaceholder("no test")
        assertContains(written(), "# { bundle check || bundle install; } && bin/rails test\n")

        file("spec/models/widget_spec.rb")
        assertEquals("{ bundle check || bundle install; } && bundle exec rspec", check())

        // The specs are tests, so what is missing is their tool.
        gemfile("gem \"rails\"")
        assertPlaceholder("no RSpec")
        assertContains(written(), "# No test tool is clear from the Gemfile and the Rakefile.")
    }

    @Test
    fun `a Rails application on a database server says that the sandbox closes its socket`() {
        gitRepository()
        gemfile("gem \"rails\"", "gem \"pg\"")
        file("bin/rails")
        file("test/models/widget_test.rb")
        file("config/database.yml", "default: &default\n  adapter: postgresql\n")
        assertContains(check(), "bin/rails test")
        assertContains(written(), "host: 127.0.0.1")

        check(LINUX)
        assertFalse("host: 127.0.0.1" in written(), written())

        file("config/database.yml", "default: &default\n  adapter: sqlite3\n  # adapter: postgresql\n")
        check()
        assertFalse("host: 127.0.0.1" in written(), written())
    }

    @Test
    fun `a Ruby project whose tests are not clear gets the placeholder and the Bundler setup`() {
        gitRepository()
        gemfile("# gem \"rspec\"")
        file("widgets.gemspec")
        file("spec/widget_spec.rb")
        file("Rakefile", "# Rake::TestTask.new\ntask :release\n")

        assertPlaceholder("no test tool")
        assertContains(written(), "# { bundle check || bundle install; } && bundle exec rspec\n")
        assertContains(sandboxBlock(), "BUNDLE_PATH: ~/.bundle-loop/gems")
    }

    @Test
    fun `a Gemfile alone, as an app keeps for its release tool, is not a Ruby project`() {
        gitRepository()
        gemfile("gem \"fastlane\"", "gem \"cocoapods\"")
        file("Gemfile.lock", "GEM\n  specs:\n    fastlane (2.230.0)\n")
        file("fastlane/Fastfile")
        file("Rakefile", "task :beta\n")
        assertPlaceholder("release tool")
        assertFalse("bundle" in written(), written())

        project.resolve("App.xcodeproj").createDirectories()
        file("spec/app_spec.rb")
        gemfile("gem \"fastlane\"", "gem \"rspec\"")
        assertPlaceholder("Xcode")
        assertContains(written(), "xcodebuild test -scheme")

        file("build.gradle.kts")
        assertEquals("./gradlew build", check())
    }

    @Test
    fun `a Gemfile beside a pubspec yaml is that of the Dart project`() {
        gitRepository()
        gemfile("gem \"fastlane\"", "gem \"rspec\"")
        file("spec/app_spec.rb")
        file("pubspec.yaml", "name: widgets\n")

        check()
        assertFalse("bundle" in written(), written())
    }

    @Test
    fun `gems from GitHub are named to the user with the setting that opens it`() {
        gitRepository()
        file("spec/widget_spec.rb")
        mapOf(
            "gem \"rspec\", github: \"rspec/rspec\"" to true,
            "gem \"rspec\", :git => \"https://github.com/rspec/rspec.git\"" to true,
            "gem \"rspec\", git: \"https://gitlab.com/rspec/rspec.git\"" to false,
            "git_source(:github) { |repo| \"https://github.com/#{repo}.git\" }\ngem \"rspec\"" to false,
            "gem \"rspec\" # github: \"rspec/rspec\"" to false,
        ).forEach { (gem, gitHub) ->
            gemfile(gem)
            val result = init("--force", "--yes")
            assertEquals(gitHub, "github.com" in sandboxBlock(), gem)
            assertEquals(gitHub, "The gems come from github.com" in result.stdout, gem)
            assertEquals(gitHub, "run: \"export GIT_CONFIG_GLOBAL=/dev/null && { bundle" in written(), gem)
            assertLoads(MAC)
        }
    }

    @Test
    fun `the Ruby of macOS is named only when it is the one found`() {
        gitRepository()
        gemfile("gem \"rspec\"")
        file("spec/widget_spec.rb")
        val old = "The ruby on the PATH is the one of macOS, 2.6"

        check(toolPaths = mapOf("ruby" to Path.of("/usr/bin/ruby")))
        assertContains(written(), old)
        assertContains(written(), "# many gems. Put a newer one first on the PATH, then run loop init --force.")

        check(toolPaths = mapOf("ruby" to Path.of("/opt/homebrew/opt/ruby/bin/ruby")))
        assertFalse(old in written(), written())
        check()
        assertFalse(old in written(), written())
    }

    @Test
    fun `the check puts the ruby found before that of macOS, which a login shell puts first`() {
        gitRepository()
        gemfile("gem \"rspec\"")
        file("spec/widget_spec.rb")
        val plain = "{ bundle check || bundle install; } && bundle exec rspec"

        mapOf(
            "/usr/bin/ruby" to plain,
            "/usr/local/bin/ruby" to plain,
            "/opt/homebrew/opt/ruby/bin/ruby" to """export PATH=\"/opt/homebrew/opt/ruby/bin:${'$'}PATH\" && $plain""",
            "$home/my rubies/bin/ruby" to """export PATH=\"${'$'}HOME/my rubies/bin:${'$'}PATH\" && $plain""",
        ).forEach { (ruby, command) ->
            val toolPaths = mapOf("ruby" to Path.of(ruby))
            assertEquals(command, check(toolPaths = toolPaths), ruby)
            assertEquals("The first command puts yours back in front." in written(), command != plain, ruby)
            assertEquals(plain, check(LINUX, toolPaths), ruby)
        }
    }

    @Test
    fun `a ruby under the home folder opens the folders it needs`() {
        gitRepository()
        gemfile("gem \"rspec\"")
        file("spec/widget_spec.rb")

        fun ruby(folder: String): Path {
            val bin = home.resolve(folder).createDirectories()
            return bin.resolve("ruby").also { it.writeText("") }
        }
        home.resolve(".rubies/ruby-3.4.7/lib/ruby").createDirectories()

        check(toolPaths = mapOf("ruby" to ruby(".rubies/ruby-3.4.7/bin")))
        assertContains(sandboxBlock(), "  read_home:\n    - ~/.rubies/ruby-3.4.7/bin\n    - ~/.rubies/ruby-3.4.7\n")
        assertContains(sandboxBlock(), "may read: the agent CLI and Ruby.")

        check(toolPaths = mapOf("ruby" to ruby(".rbenv/shims")))
        assertContains(sandboxBlock(), "  read_home:\n    - ~/.rbenv\n")
        assertFalse("ASDF" in written(), written())

        check(toolPaths = mapOf("ruby" to ruby(".asdf/shims")))
        assertContains(sandboxBlock(), "    ASDF_DATA_DIR: ~/.asdf\n")
        assertContains(
            sandboxBlock(),
            "  read_home:\n    - ~/.asdf/shims\n    - ~/.asdf/plugins\n    - ~/.asdf/installs/ruby\n    - ~/.tool-versions\n",
        )
    }

    @Test
    fun `on Linux the check is the same with no sandbox part`() {
        gitRepository()
        gemfile("gem \"rspec\", github: \"rspec/rspec\"")
        file("spec/widget_spec.rb")

        assertEquals("{ bundle check || bundle install; } && bundle exec rspec", check(LINUX))
        assertFalse("bundle-loop" in written(), written())
    }

    @Test
    fun `a typed Ruby command keeps the sandbox setup`() {
        gitRepository()
        gemfile("gem \"rspec\"")
        file("spec/widget_spec.rb")

        listOf("bundle exec rspec spec/models", "bin/rails test", "bin/rake").forEach {
            init("--force", stdin = "\n$it\n")
            assertContains(written(), "run: \"$it\"")
            assertContains(sandboxBlock(), "BUNDLE_PATH: ~/.bundle-loop/gems", message = it)
        }
        init("--force", stdin = "\nmake test\n")
        assertFalse("BUNDLE_PATH" in sandboxBlock(), written())
    }

    @Test
    fun `a change to what steers the build or the tests of a Ruby project holds an auto merge`() {
        val rspec = "Gemfile" to "gem \"rspec\"\n"
        val check = starterCheck(rspec, "spec/widget_spec.rb" to "")
        assertProtects(
            check,
            held =
                heldInAnyProject +
                    listOf(
                        "Gemfile",
                        "engines/shop/Gemfile",
                        "Gemfile.lock",
                        "gems.rb",
                        "gems.locked",
                        "widgets.gemspec",
                        "Rakefile",
                        "Rakefile.rb",
                        "lib/tasks/test.rake",
                        ".rspec",
                        ".rspec-local",
                        "spec/spec_helper.rb",
                        "spec/rails_helper.rb",
                        "test/test_helper.rb",
                        ".simplecov",
                        "bin/rails",
                        "bin/rake",
                        "bin/rspec",
                        ".bundle/config",
                        ".ruby-version",
                        "vendor/cache/rspec-3.13.0.gem",
                    ),
            free =
                listOf(
                    "app/models/widget.rb",
                    "lib/widgets/rails.rb",
                    "spec/widget_spec.rb",
                    "test/models/widget_test.rb",
                    "spec/support/factories.rb",
                    "config/routes.rb",
                    "bin/console",
                ),
        )
        assertNull(starterCheck("Gemfile" to "", "config.ru" to "").also { assertEquals(check.protectedPaths, it.protectedPaths) }.command)
    }
}
