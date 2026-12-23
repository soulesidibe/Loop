package loop.cli.starter

import kotlin.io.path.createDirectories
import kotlin.io.path.deleteExisting
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

/** What `loop init` writes for a project of [DotNetProject]. */
internal class DotNetProjectTest : ProjectTypeFixture() {
    private val testSdk = """<Project><PackageReference Include="Microsoft.NET.Test.Sdk" Version="17.14.1" /></Project>"""

    private fun solution(name: String = "Widgets.slnx") =
        file(name, """<Solution><Project Path="test/Widgets.Tests/Widgets.Tests.csproj" /></Solution>""")

    private fun tests(text: String = testSdk) = file("test/Widgets.Tests/Widgets.Tests.csproj", text)

    @Test
    fun `a solution is tested with one MSBuild process, since the sandbox closes the sockets between several`() {
        gitRepository()
        tests()
        listOf("Widgets.slnx", "Widgets.sln").forEach { name ->
            solution(name)
            assertEquals("dotnet test -m:1", check(), name)
            assertEquals("dotnet test", check(LINUX), name)
            project.resolve(name).deleteExisting()
        }
    }

    @Test
    fun `the user settings beside a project file are no second project`() {
        gitRepository()
        file("Widgets.Tests.csproj", testSdk)
        file("Widgets.Tests.csproj.user", "<Project />")

        assertEquals("dotnet test -m:1", check())
    }

    @Test
    fun `the packages and the home of dotnet are in folders of their own, with the telemetry off`() {
        gitRepository()
        solution()
        tests()

        check()

        val sandbox = sandboxBlock()
        assertContains(sandbox, "    NUGET_PACKAGES: ~/.nuget-loop/packages\n")
        assertContains(sandbox, "    DOTNET_CLI_HOME: ~/.dotnet-loop\n")
        assertContains(sandbox, "    DOTNET_CLI_TELEMETRY_OPTOUT: \"1\"\n")
        // macOS 26 does not take ::ffff:127.0.0.1, which a socket of both families uses, for the loopback interface.
        assertContains(sandbox, "    DOTNET_SYSTEM_NET_DISABLEIPV6: \"1\"\n")
        assertContains(sandbox, "    UseSharedCompilation: \"false\"\n")
        assertContains(sandbox, "  writable:\n    - ~/.nuget-loop\n    - ~/.dotnet-loop\n")
        assertContains(sandbox, "      - api.nuget.org:443")
        assertFalse("read_home" in sandbox, sandbox)
    }

    @Test
    fun `with a packages lock json of any project, the restore is locked`() {
        gitRepository()
        solution()
        tests()
        file("test/Widgets.Tests/packages.lock.json", "{}\n")

        assertEquals("dotnet restore --locked-mode -m:1 && dotnet test --no-restore -m:1", check())
        assertEquals("dotnet restore --locked-mode && dotnet test --no-restore", check(LINUX))
    }

    @Test
    fun `a packages lock json that git ignores is not in the clone, so the restore is not locked`() {
        gitRepository()
        solution()
        tests()
        file("test/Widgets.Tests/packages.lock.json", "{}\n")
        listOf(
            "packages.lock.json",
            "**/packages.lock.json",
            "*.lock.json",
            "test/Widgets.Tests/packages.lock.json",
            "/test/**/packages.lock.json",
            "test/",
            "*\n!*/\n!*.csproj",
        ).forEach {
            file(".gitignore", "bin/\n$it\n")
            assertEquals("dotnet test -m:1", check(), it)
        }
        listOf(
            "/packages.lock.json",
            "src/",
            "Widgets.Tests/packages.lock.json",
            "project.lock.json",
            "{a",
            "*\n!*/\n!packages.lock.json",
        ).forEach {
            file(".gitignore", "$it\n")
            assertEquals("dotnet restore --locked-mode -m:1 && dotnet test --no-restore -m:1", check(), it)
        }

        file(".gitignore", "/test/Widgets.Tests/packages.lock.json\n")
        file("src/Widgets/packages.lock.json", "{}\n")
        assertEquals("dotnet restore --locked-mode -m:1 && dotnet test --no-restore -m:1", check())
    }

    @Test
    fun `with Microsoft Testing Platform the check is a placeholder under the sandbox, which closes the socket of dotnet test`() {
        gitRepository()
        solution()
        tests()
        file("global.json", """{ "test": { "runner": "Microsoft.Testing.Platform" } }""")
        val run = "dotnet run --no-build --project test/Widgets.Tests/Widgets.Tests.csproj"
        assertContains(PLACEHOLDER, check())
        assertContains(written(), "# With Microsoft.Testing.Platform, dotnet test needs a socket in /tmp")
        assertContains(written(), "# dotnet build -m:1 && $run\n")
        assertContains(sandboxBlock(), "NUGET_PACKAGES")
        assertEquals("dotnet test", check(LINUX))

        file("Tool.csproj", "<Project />")
        assertEquals("dotnet test --solution Widgets.slnx", check(LINUX))

        project.resolve("Tool.csproj").deleteExisting()
        file("test/Widgets.Tests/packages.lock.json", "{}\n")
        assertContains(PLACEHOLDER, check())
        assertContains(written(), "# dotnet restore --locked-mode -m:1 && dotnet build --no-restore -m:1 && $run\n")
        assertEquals("dotnet restore --locked-mode && dotnet test --no-restore", check(LINUX))
    }

    @Test
    fun `a project file alone is tested, whatever says that it holds tests`() {
        gitRepository()
        listOf(
            testSdk,
            "<Project><PropertyGroup><IsTestProject>true</IsTestProject></PropertyGroup></Project>",
            "<Project Sdk=\"MSTest.Sdk/4.0.0\" />",
            "<Project><PackageReference Include=\"xunit.v3\" Version=\"3.2.0\" /></Project>",
            "<Project><PackageReference Include=\"TUnit\" Version=\"1.5.0\" /></Project>",
        ).forEach {
            file("Widgets.Tests.csproj", it)
            assertEquals("dotnet test -m:1", check(), it)
        }
    }

    @Test
    fun `a solution beside other build files is named, since dotnet does not choose`() {
        gitRepository()
        solution("My Widgets.sln")
        tests()
        file("Tool.csproj", "<Project />")
        assertEquals("dotnet test 'My Widgets.sln' -m:1", check())

        file("test/Widgets.Tests/packages.lock.json", "{}\n")
        assertEquals("dotnet restore 'My Widgets.sln' --locked-mode -m:1 && dotnet test 'My Widgets.sln' --no-restore -m:1", check())
    }

    @Test
    fun `a build file of another language is not tested, but dotnet sees it, so the target is named`() {
        gitRepository()
        solution()
        tests()
        val native = "Project(\"{8BC9CEB8}\") = \"Native\", \"Native.vcxproj\", \"{1}\"\n"
        listOf("Native.sln", "Native.vcxproj", "Build.proj").forEach { name ->
            file(name, native)
            assertEquals("dotnet test Widgets.slnx -m:1", check(), name)
            assertEquals("dotnet test Widgets.slnx", check(LINUX), name)
            project.resolve(name).deleteExisting()
        }

        // A project of Xcode is a folder, and a solution filter gives way to the solution.
        project.resolve("App.xcodeproj").createDirectories()
        file("Widgets.slnf", "{}")
        assertEquals("dotnet test -m:1", check())

        project.resolve("Widgets.slnx").deleteExisting()
        file("Native.sln", native)
        file("Widgets.Tests.csproj", testSdk)
        assertEquals("dotnet test Widgets.Tests.csproj -m:1", check())
    }

    @Test
    fun `several solutions, or several projects with none, get the placeholder`() {
        gitRepository()
        solution("A.sln")
        solution("B.slnx")
        tests()
        assertContains(PLACEHOLDER, check())
        assertContains(written(), "# The top folder has several build files: A.sln, B.slnx.")
        assertContains(written(), "# dotnet test A.sln -m:1\n")
        assertContains(sandboxBlock(), "NUGET_PACKAGES")

        project.resolve("A.sln").deleteExisting()
        project.resolve("B.slnx").deleteExisting()
        file("A.csproj", "<Project />")
        file("A.Tests.csproj", testSdk)
        assertContains(PLACEHOLDER, check())
        assertContains(written(), "several build files: A.Tests.csproj, A.csproj.")
    }

    @Test
    fun `with no test project the check is a placeholder, since dotnet test passes with none`() {
        gitRepository()
        solution()
        listOf(
            "<Project Sdk=\"Microsoft.NET.Sdk\" />",
            "<Project><!-- <PackageReference Include=\"Microsoft.NET.Test.Sdk\" /> --></Project>",
            "<Project><PropertyGroup><IsTestProject>false</IsTestProject></PropertyGroup></Project>",
        ).forEach {
            tests(it)
            assertContains(PLACEHOLDER, check(), message = it)
            assertContains(written(), "# No project here has tests, and dotnet test passes with none.")
            assertContains(written(), "# dotnet test -m:1\n")
        }
    }

    @Test
    fun `a solution of C and C++ projects alone is not a dotnet project`() {
        gitRepository()
        file("Widgets.sln", "Project(\"{8BC9CEB8}\") = \"Widgets\", \"Widgets.vcxproj\", \"{1}\"\n")
        file("CMakeLists.txt", "enable_testing()\n")

        assertContains(check(), "cmake -S . -B")
    }

    @Test
    fun `a dotnet under the home folder is opened for reading`() {
        gitRepository()
        solution()
        tests()
        val dotnet =
            home
                .resolve(".dotnet")
                .createDirectories()
                .resolve("dotnet")
                .also { it.writeText("") }

        check(toolPaths = mapOf("dotnet" to dotnet))

        assertContains(sandboxBlock(), "  read_home:\n    - ~/.dotnet\n")
        assertContains(sandboxBlock(), "may read: the agent CLI and .NET.")
    }

    @Test
    fun `a typed dotnet command keeps the sandbox setup`() {
        gitRepository()
        solution()
        tests()

        init("--force", stdin = "\ndotnet test -m:1 -c Release\n")
        assertContains(written(), "run: \"dotnet test -m:1 -c Release\"")
        assertContains(sandboxBlock(), "NUGET_PACKAGES: ~/.nuget-loop/packages")

        init("--force", stdin = "\nmake test\n")
        assertFalse("NUGET_PACKAGES" in sandboxBlock(), written())
    }

    @Test
    fun `a change to what steers the build or the tests of a NET project holds an auto merge`() {
        val project = "<Project><PackageReference Include=\"Microsoft.NET.Test.Sdk\"/></Project>"
        val check = starterCheck("Widgets.Tests.csproj" to project)
        assertEquals("dotnet test -m:1", check.command)
        assertProtects(
            check,
            held =
                heldInAnyProject +
                    listOf(
                        "Widgets.sln",
                        "Widgets.slnx",
                        "src/Widgets/Widgets.csproj",
                        "src/Core/Core.fsproj",
                        "src/Old/Old.vbproj",
                        "Directory.Build.props",
                        "Directory.Packages.props",
                        "build/Common.props",
                        "Directory.Build.targets",
                        "build/Pack.targets",
                        "Directory.Build.rsp",
                        "global.json",
                        "NuGet.Config",
                        "src/Widgets/packages.lock.json",
                        "tests/ci.runsettings",
                        ".editorconfig",
                        "src/.globalconfig",
                    ),
            free =
                listOf(
                    "src/Widgets/Widget.cs",
                    "src/Widgets/appsettings.json",
                    "src/Core/Project.fs",
                    "tests/Widgets.Tests/WidgetTests.cs",
                    "src/Widgets/Properties/launchSettings.json",
                ),
        )
        assertNull(starterCheck("Widgets.csproj" to "<Project/>").also { assertEquals(check.protectedPaths, it.protectedPaths) }.command)
    }
}
