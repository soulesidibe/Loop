package loop.cli.starter

import loop.cli.InitCommandFixture
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** What `loop init` writes for a project of [DenoProject]. */
internal class DenoProjectTest : InitCommandFixture() {
    @Test
    fun `the test task of a Deno project wins, and its lock file is installed as it is`() {
        val task = """{"tasks": {"test": "deno test -A"}}"""

        assertEquals("deno task test", check("deno.json" to task))
        assertEquals("deno install --frozen && deno task test", check("deno.json" to task, "deno.lock" to "{}"))
        assertEquals("deno task test", check("deno.jsonc" to "// ours\n{\"tasks\": {\"test\": {\"command\": \"deno test\"}},}"))
    }

    @Test
    fun `with no test task the check runs deno test with the permissions the project states`() {
        val test = "src/one_test.ts" to ""

        assertEquals("deno test", check("deno.json" to "{}", test))
        assertContains(written(), "# Deno gives a test no permission.")
        assertEquals(
            "deno test --frozen -P",
            check("deno.json" to """{"test": {"permissions": {"read": true}}}""", "deno.lock" to "{}", test),
        )
        assertEquals("deno test --frozen", check("deno.lock" to "{}", test))
    }

    @Test
    fun `a Deno project with no test gets the placeholder, or gives way to a later type`() {
        assertEquals(null, check("deno.json" to "{}"))
        assertContains(written(), "# No test task and no test file was found.")
        assertEquals("swift test --disable-sandbox", check("deno.json" to "{}", "Package.swift" to ""))
    }

    @Test
    fun `a Deno project gets a cache folder of its own and the hosts of its registries`() {
        check("deno.json" to """{"tasks": {"test": "deno test"}}""")

        assertContains(sandboxBlock(), "    DENO_DIR: ~/.deno-loop\n")
        assertContains(sandboxBlock(), "  writable:\n    - ~/.deno-loop\n")
        assertEquals(listOf("jsr.io:443", "deno.land:443", "registry.npmjs.org:443"), hosts())
    }

    @Test
    fun `a package json beside deno json is a Node project only when it names a Node tool`() {
        val deno = "deno.json" to """{"tasks": {"test": "deno test"}}"""
        val node = "package.json" to """{"scripts": {"test": "vitest"}}"""

        assertEquals("deno task test", check(deno, node))
        assertEquals("npm ci --prefer-offline && npm test", check(deno, node, "package-lock.json" to "{}"))
        assertEquals("deno task test", check("deno.json" to "{}", node))
        val none = "package.json" to """{"scripts": {"test": "echo \\"Error: no test specified\\" && exit 1"}}"""
        assertEquals("deno test", check("deno.json" to "{}", none, "one_test.ts" to ""))
    }

    @Test
    fun `a change to what steers the build or the tests of a Deno project holds an auto merge`() {
        val check = starterCheck("deno.json" to """{"tasks": {"test": "deno test"}}""")
        assertProtects(
            check,
            held =
                heldInAnyProject +
                    listOf(
                        "deno.json",
                        "packages/kit/deno.jsonc",
                        "deno.lock",
                        "package.json",
                        "import_map.json",
                        ".npmrc",
                        "vendor/jsr.io/@std/assert/mod.ts",
                    ),
            free =
                listOf(
                    "main.ts",
                    "src/deno.ts",
                    "src/widget_test.ts",
                    "src/data.json",
                ),
        )
        assertNull(starterCheck("deno.json" to "{}").also { assertEquals(check.protectedPaths, it.protectedPaths) }.command)
    }
}
