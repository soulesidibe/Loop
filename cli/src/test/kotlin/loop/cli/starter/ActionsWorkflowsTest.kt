package loop.cli.starter

import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.createSymbolicLinkPointingTo
import kotlin.io.path.deleteIfExists
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/** Which GitHub Actions workflow runs for a pull request of Loop. A doubt is a run, since Loop waits for a run only then. */
internal class ActionsWorkflowsTest {
    @TempDir
    lateinit var project: Path

    private val jobs = "jobs:\n  a:\n    runs-on: ubuntu-latest\n    steps:\n      - run: make\n"

    private fun workflow(
        text: String,
        name: String = "ci.yml",
    ) = project
        .resolve(".github/workflows")
        .createDirectories()
        .resolve(name)
        .writeText(text)

    private fun found(base: String? = "main") = ActionsWorkflows.of(project, base)

    private fun assertRuns(
        on: String,
        base: String? = "main",
    ) {
        workflow("name: ci\n$on\n$jobs")
        assertEquals(ActionsWorkflows(listOf("ci.yml"), emptyList()), found(base), on)
    }

    private fun assertNoRun(
        on: String,
        base: String? = "main",
    ) {
        workflow("name: ci\n$on\n$jobs")
        assertEquals(ActionsWorkflows(emptyList(), emptyList()), found(base), on)
    }

    private fun assertUnread(text: String) {
        workflow(text)
        assertEquals(ActionsWorkflows(listOf("ci.yml"), listOf("ci.yml")), found(), text.take(200))
    }

    private fun push(vararg patterns: String) = "on:\n  push:\n    branches:\n" + patterns.joinToString("\n") { "      - '$it'" }

    private fun pullRequest(vararg patterns: String) = push(*patterns).replace("push", "pull_request")

    @Test
    fun `no folder and an empty folder have no run`() {
        assertFalse(found().run)
        project.resolve(".github/workflows").createDirectories()
        assertFalse(found().run)
    }

    @Test
    fun `each file directly in the folder is read, and the ones that run are named`() {
        workflow("on: push\n$jobs", "b.yaml")
        workflow("on: pull_request\n$jobs", "a.yml")
        workflow("on: workflow_dispatch\n$jobs", "manual.yml")
        workflow("on: push\n$jobs", "off.yml.disabled")
        workflow("on: push\n$jobs", "README.md")
        project.resolve(".github/workflows/below.yml").createDirectories()
        workflow("on: push\n$jobs", "below.yml/ci.yml")
        workflow("not: [closed", "z.yml")

        assertEquals(ActionsWorkflows(listOf("a.yml", "b.yaml", "z.yml"), listOf("z.yml")), found())
    }

    @Test
    fun `the short forms run`() {
        assertRuns("on: push")
        assertRuns("on: pull_request")
        assertRuns("on: [push, pull_request]")
        assertRuns("on: [workflow_dispatch, 'pull_request_target']")
        assertRuns("on:\n- workflow_dispatch\n- push")
        assertRuns("on: {pull_request}")
        assertRuns("on: {push: {branches: [main]}, pull_request}")
        assertRuns("on: {push: {branches: [main]}, pull_request: {}}")
        assertRuns("\"on\": push")
        assertRuns("'on':\n  push:")
    }

    @Test
    fun `an event with no value runs`() {
        assertRuns("on:\n  pull_request:")
        assertRuns("on:\n  push:")
        assertRuns("on:\n  pull_request_target: # all")
        assertRuns("on:\n  push:\n    branches: [main]\n  pull_request:")
        assertRuns("on:\n  pull_request:\n  push:\n    tags: ['v*']")
        assertRuns("on:\n  push: ~\n  workflow_dispatch:\n    inputs:\n      push: { description: Whether to push }")
    }

    @Test
    fun `events that Loop does not cause, or whose run has another commit, have no run`() {
        assertNoRun("on: workflow_dispatch")
        assertNoRun("on:\n  workflow_dispatch:")
        assertNoRun("on:\n  # push:\n  #   branches: ['**']\n  schedule: # not pull_request\n    - cron: '0 4 * * *'")
        assertNoRun("on:\n  workflow_dispatch:\n    inputs:\n      push:\n        description: 'Issue #12'\n        type: boolean")
        assertNoRun("on:\n  merge_group:")
        assertNoRun("on:\n  workflow_call:")
        assertNoRun("on:\n  workflow_run:\n    workflows: [push]\n    types: [completed]\n    branches: ['**']")
    }

    @Test
    fun `the new branch of Loop is a create event`() {
        assertRuns("on: create")
        assertRuns("on:\n  create:")
    }

    @Test
    fun `push with a branch filter runs when it can match a branch of Loop`() {
        for (pattern in listOf(
            "**",
            "loop/**",
            "loop/*",
            "*/*",
            "**/*",
            "l*/**",
            "loop/widgets-*",
            "loop/widgets-12",
            "loo?p/*",
            "lo+p/*",
            "[a-z]+/**",
            "loop**",
            "**-12",
            "loop/[0-9]+",
            "*op/*",
            "[l]oop/acme_widgets-12-0123456789abcdef",
        )) {
            assertRuns(push(pattern))
        }
        for (pattern in listOf(
            "main",
            "*",
            "release/**",
            "loop",
            "loop*",
            "loop-*",
            "looop/*",
            "Loop/x",
            "feature/loop/**",
            "[0-9]+/**",
            "l",
        )) {
            assertNoRun(push(pattern))
        }
        assertNoRun("on:\n  push:\n    branches: main")
        assertRuns("on:\n  push:\n    branches: [main, 'loop/**']")
    }

    @Test
    fun `the last pattern that matches wins, and an exception counts only when it takes every branch of Loop`() {
        assertNoRun(push("**", "!loop/**"))
        assertNoRun(push("**", "!loop/*"))
        assertNoRun(push("**", "!*/**", "main"))
        assertRuns(push("**", "!loop/x"))
        assertRuns(push("**", "!loop/[a-z]+"))
        assertRuns(push("**", "!loop/?"))
        assertRuns(push("**", "!main"))
        assertRuns(push("!loop/**", "**"))
        assertRuns(push("!main"))
    }

    @Test
    fun `push with branches-ignore runs unless it takes every branch of Loop`() {
        assertRuns("on:\n  push:\n    branches-ignore: [main]")
        assertRuns("on:\n  push:\n    branches-ignore: ['*', 'loop/docs-*']")
        assertRuns("on:\n  push:\n    branches-ignore: ['**', '!loop/**']")
        assertNoRun("on:\n  push:\n    branches-ignore: [main, 'loop/**']")
        assertNoRun("on:\n  push:\n    branches-ignore: ['**']")
        assertRuns("on:\n  push:\n    branches: [main]\n    branches-ignore: ['**']")
    }

    @Test
    fun `push on tags only has no run, unless branches are named too`() {
        assertNoRun("on:\n  push:\n    tags: ['v*']")
        assertNoRun("on:\n  push:\n    tags:\n      - '**'")
        assertNoRun("on:\n  push:\n    tags-ignore: ['v0*']")
        assertRuns("on:\n  push:\n    tags: ['v*']\n    branches: ['**']")
        assertNoRun("on:\n  push:\n    tags: ['v*']\n    branches: [main]")
        assertRuns("on:\n  push:\n    tags: ['v*']\n    branches-ignore: [main]")
    }

    @Test
    fun `a pull request event runs when its filter can match the base`() {
        assertRuns(pullRequest("main"))
        assertRuns(pullRequest("ma*"))
        assertRuns(pullRequest("release/**", "main"))
        assertRuns("on:\n  pull_request_target:\n    branches: main")
        assertRuns("on:\n  pull_request:\n    branches-ignore: [develop]")
        assertRuns(pullRequest("release/v[0-9]+.x"), base = "release/v12.x")
        assertRuns(pullRequest("a\\+b"), base = "a+b")

        assertNoRun(pullRequest("develop"))
        assertNoRun(pullRequest("Main"))
        assertNoRun(pullRequest("loop/**"))
        assertNoRun(pullRequest("*"), base = "release/1")
        assertNoRun(pullRequest("**", "!main"))
        assertNoRun("on:\n  pull_request:\n    branches-ignore: ['ma**']")
        assertNoRun("on:\n  pull_request_target:\n    branches: [develop]\n  push:\n    branches: [main]")
    }

    @Test
    fun `a base that is not known matches each filter`() {
        assertRuns(pullRequest("develop"), base = null)
        assertRuns("on:\n  pull_request:\n    branches-ignore: ['**']", base = null)
        assertNoRun(push("main"), base = null)
        assertNoRun("on:\n  pull_request:\n    types: [closed]", base = null)
    }

    @Test
    fun `the types of a pull request event count when Loop can cause one`() {
        assertRuns("on:\n  pull_request:\n    types: [opened]")
        assertRuns("on:\n  pull_request:\n    types: [labeled, synchronize]")
        assertRuns("on:\n  pull_request:\n    types: reopened")
        assertRuns("on:\n  pull_request:\n    types: [edited]")
        assertRuns("on:\n  pull_request_target:\n    types: [review_requested]")
        assertRuns("on:\n  pull_request:\n    types: []")
        assertRuns("on:\n  pull_request:\n    types: [some_new_type]")
        assertNoRun("on:\n  pull_request:\n    types: [closed]")
        assertNoRun("on:\n  pull_request:\n    types:\n      - labeled\n      - unlabeled\n      - ready_for_review")
        assertNoRun("on:\n  pull_request:\n    types: [opened]\n    branches: [develop]")
    }

    @Test
    fun `a paths filter is a run`() {
        assertRuns("on:\n  pull_request:\n    paths: ['src/**']")
        assertRuns("on:\n  push:\n    paths-ignore: ['**']")
        assertNoRun("on:\n  push:\n    branches: [main]\n    paths: ['src/**']")
    }

    @Test
    fun `a pattern that Loop cannot read is a match, and no exception`() {
        for (pattern in listOf("[main", "[!a]x", "[z-a]", "+x", "x?+", "[]", "x\\")) {
            assertRuns(push(pattern))
            assertRuns(push("**", "!$pattern"))
            assertRuns(pullRequest(pattern))
            assertRuns("on:\n  push:\n    branches-ignore: ['$pattern']")
        }
    }

    @Test
    fun `a file that Loop cannot read is a run`() {
        assertUnread("")
        assertUnread("# on: workflow_dispatch\n")
        assertUnread("just text")
        assertUnread("on: [push\n$jobs")
        assertUnread("on: workflow_dispatch\njobs: {a: [}\n")
        assertUnread("on: workflow_dispatch\non: schedule\n$jobs")
        assertUnread(jobs)
        assertUnread("on:\n$jobs")
        assertUnread("on: {}\n$jobs")
        assertUnread("on: [ ]\n$jobs")
        assertUnread("on: null\n$jobs")
        assertUnread("true: workflow_dispatch\n$jobs")
        assertUnread("on: &events [workflow_dispatch]\n$jobs")
        assertUnread("on:\n  - push: { branches: [main] }\n$jobs")
        assertUnread("on: workflow_dispatch\n---\non: push\n$jobs")
        assertUnread("on: workflow_dispatch\n" + "# a long file\n".repeat(80_000) + jobs)
    }

    @Test
    fun `a filter with no value is not read`() {
        assertUnread("on:\n  push:\n    branches:\n    tags: ['v*']\n$jobs")
        assertUnread("on:\n  push:\n    branches: []\n    tags: ['v*']\n$jobs")
        assertUnread("on:\n  pull_request:\n    types: [closed]\n  push:\n    branches: ~\n    tags: ['v*']\n$jobs")
        // Loop reads the event here, with no filter.
        assertRuns("on:\n  push:\n    tags: []")
        assertRuns("on:\n  push: ''")
        assertRuns("on:\n  push: [main]")
    }

    @Test
    fun `a text with a hash that could hide an event is not read`() {
        assertUnread("on:\n  workflow_dispatch:\n    inputs:\n      a:\n        description: 'Fix #push'\n$jobs")
    }

    @Test
    fun `a file that is not there behind its name, or a folder that is a file, is a run`() {
        val folder = project.resolve(".github").createDirectories().resolve("workflows")
        folder.writeText("on: workflow_dispatch\n")
        assertEquals(ActionsWorkflows(listOf(".github/workflows"), listOf(".github/workflows")), found())

        folder.deleteIfExists()
        folder.createDirectories().resolve("ci.yml").createSymbolicLinkPointingTo(Path.of("gone.yml"))
        assertEquals(ActionsWorkflows(listOf("ci.yml"), listOf("ci.yml")), found())
    }

    @Test
    fun `the rest of the file does not change the answer`() {
        val script = "      - run: |\n          # push the tags\n          git push --tags\n          cat <<X\n          ---\n          X\n"
        workflow(
            "---\n# ci\nname: push\nenv: { A: push }\non:\n  push:\n    branches: [main]\n\npermissions: {}\n$jobs$script  push:\n    needs: a\n",
        )
        assertFalse(found().run)

        workflow("\uFEFFname: ci\r\non:\r\n  push:\r\n    branches: [main]\r\n  pull_request:\r\n${jobs.replace("\n", "\r\n")}")
        assertEquals(listOf("ci.yml"), found().files)
    }
}
