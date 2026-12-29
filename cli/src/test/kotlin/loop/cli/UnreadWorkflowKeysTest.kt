package loop.cli

import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.extension
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/** `loop run` names the keys that Loop does not read, and no `WORKFLOW.md` or example of this repository has one. */
class UnreadWorkflowKeysTest {
    @TempDir
    lateinit var root: Path

    private val ownWorkflow: Path =
        Path.of(System.getProperty("loop.rootWorkflow") ?: fail("system property loop.rootWorkflow is not set"))

    private val repoRoot: Path = ownWorkflow.toRealPath().parent

    private fun unread(text: String): List<String> {
        val home = root.resolve("home").createDirectories()
        val file =
            root
                .resolve("project")
                .createDirectories()
                .resolve("WORKFLOW.md")
                .also { it.writeText(text) }
        val workflow = workflowLoader(env = emptyMap(), home = home, deferSecrets = true).load(file).getOrThrow()
        return (workflow.configWarnings + ExporterPlugins.classpath.warnings(workflow.exporters, emptyMap()))
            .filter { "Loop ignores it" in it }
    }

    @Test
    fun `loop run names a misspelled budget when it starts, and goes on`() {
        UnixSockets.assumeConnect()
        val fixture = LoopFixture(root)
        fixture.writeWorkflow(extra = "budgets:\n  per_dy_usd: 20\n")
        fixture.issue("bud-1")

        val result = fixture.loop("run", "--once")

        assertEquals(0, result.exitCode, result.toString())
        assertContains(
            result.stderr,
            "loop run: warning: budgets.per_dy_usd is not a key of budgets, Loop ignores it (did you mean per_day_usd?).\n",
        )
        assertEquals("review", fixture.stateOf("bud-1"))
    }

    @Test
    fun `the WORKFLOW_md of this repository has no unread key`() {
        assertEquals(emptyList(), unread(ownWorkflow.readText()))
    }

    @Test
    fun `no example of the README or of the docs has an unread key`() {
        val docs = Files.walk(repoRoot.resolve("docs")).use { files -> files.filter { it.extension == "md" }.sorted().toList() }
        var examples = 0
        for (page in listOf(repoRoot.resolve("README.md")) + docs) {
            for (match in YAML.findAll(page.readText())) {
                val example = match.groupValues[2].trimIndent() + "\n"
                // The machine config is a file of its own.
                if (example.startsWith("machine:")) continue
                examples++
                val warnings =
                    runCatching { unread(whole(example)) }.getOrElse { fail("${page.name}: ${it.message}\n${whole(example)}") }
                assertEquals(emptyList(), warnings, "${page.name}\n$example")
            }
        }
        assertTrue(examples >= 50, "$examples examples")
    }

    /** A workflow with the sections of [example], and the ones that a load needs where it has none. */
    private fun whole(example: String): String {
        if (example.startsWith("---")) return example + "Prompt\n"
        val text =
            when {
                example.startsWith("verify:") -> "kinds:\n  code:\n" + example.prependIndent("    ") + "\n"
                example.startsWith("guards:") ->
                    "kinds:\n  code:\n    verify:\n      checks: [...]\n" + example.prependIndent("      ") +
                        "\n"
                else -> example
            }.replace("checks: [...]", "checks: [$CHECKS]")
                .replace("[...]", "[any/]")
        val missing = NEEDED.filterKeys { key -> !Regex("(?m)^$key:").containsMatchIn(text) }.values.joinToString("")
        return "---\n$missing${complete(text)}---\nPrompt\n"
    }

    /** [text] with the keys that its `code` kind needs, where the example shows only a part of it. */
    private fun complete(text: String): String {
        var whole = text
        if ("  code:\n" in whole && "verify:" !in whole) {
            whole = whole.replace("  code:\n", "  code:\n    verify:\n      checks: [$CHECKS]\n")
        }
        if ("pull_request:\n" in whole && "repo:" !in whole) {
            whole = whole.replace("pull_request:\n", "pull_request:\n        repo: acme/widgets\n        token: \$LOOP_PR_TOKEN\n")
        }
        if ("merge:" in whole && "pull_request:" in whole && "on_delivered:" !in whole) {
            whole = whole.replace("    delivery:\n", "    delivery:\n      on_delivered: { move_to: done }\n")
        }
        return whole
    }

    private companion object {
        val YAML = Regex("(?ms)^( *)```yaml\n(.*?)^ *```$")

        const val CHECKS = "{ type: command, run: make check }, { type: acceptance_commands }"

        val NEEDED =
            mapOf(
                "tracker" to "tracker:\n  kind: files\n",
                "runner" to "runner:\n  kind: command\n",
                "runners" to "runners:\n  command:\n    command: ./agent.sh\n",
            )
    }
}
