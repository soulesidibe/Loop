package loop.core.workflow

import kotlinx.coroutines.runBlocking
import loop.api.PluginProfile
import loop.api.TrackerAdapter
import loop.api.TrackerContext
import loop.api.TrackerProvider
import loop.core.template.TemplateEngine
import java.nio.file.Path
import kotlin.io.path.createTempDirectory
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

/**
 * bl-266: `delivery.on_delivered.move_to` is a string, checked against every tracker the kind can match, or a map of
 * tracker id to state, each entry checked against the terminal states of the tracker it names, with an entry for every
 * tracker the kind can match. A kind whose `match` names a tracker can match that tracker only; any other kind can
 * match every tracker of the workflow.
 */
class MoveToByTrackerConfigTest {
    private val folder: Path = createTempDirectory("loop-move-to-by-tracker").toRealPath()

    /** A tracker plugin with the given states, standing for `github` (`open`, `closed`) or `files`. */
    private fun provider(
        kind: String,
        active: List<String>,
        terminal: List<String>,
        defined: List<String>,
    ) = object : TrackerProvider {
        override val kind: String = kind
        override val profile: PluginProfile = PluginProfile(emptyList())
        override val defaultActiveStates: List<String> = active
        override val defaultTerminalStates: List<String> = terminal
        override val definedStates: List<String> = defined

        override fun parse(
            provider: Map<String, Any?>,
            env: Map<String, String>,
        ): Any? = null

        override fun create(
            settings: Any?,
            context: TrackerContext,
        ): TrackerAdapter = throw UnsupportedOperationException("never built here")
    }

    private val loader =
        WorkflowLoader(
            env = emptyMap(),
            trackerCheck =
                TrackerCheck.of(
                    listOf(
                        provider("github", listOf("open"), listOf("closed"), listOf("open", "closed")),
                        provider(
                            "files",
                            listOf("todo", "in_progress"),
                            listOf("done", "canceled"),
                            listOf("todo", "in_progress", "review", "needs_info", "done", "canceled"),
                        ),
                    ),
                ),
        )

    /** A GitHub primary tracker `gh` and a `files` extra tracker [extraId], then the [kinds] lines under `kinds:`. */
    private fun write(
        kinds: String,
        extraId: String = "default",
    ): Path =
        folder.resolve("WORKFLOW.md").also {
            it.writeText(
                "---\n" +
                    "tracker:\n  kind: github\n  id: gh\n" +
                    "trackers:\n  - id: $extraId\n    kind: files\n    provider: { dir: ./issues }\n" +
                    "sandbox:\n  kind: none\nrunner:\n  kind: command\nrunners:\n  command:\n    command: ./agent.sh\n" +
                    "kinds:\n" + kinds.trimIndent().prependIndent("  ") + "\n" +
                    "---\nPrompt\n",
            )
        }

    private fun preflight(path: Path): PreflightResult = runBlocking { Preflight(loader, path, TemplateEngine(), { null }).check() }

    private fun refusal(path: Path): String {
        val failed = assertIs<PreflightResult.Failed>(preflight(path))
        assertEquals("invalid_config", failed.code)
        return failed.message
    }

    private fun code(moveTo: String) =
        """
        code:
          delivery:
            on_delivered:
              move_to: $moveTo
          verify:
            checks: []
        """

    private fun research(moveTo: String) =
        """
        code:
          verify:
            checks: []
        research:
          match: { tracker: local }
          delivery:
            on_delivered:
              move_to: $moveTo
          verify:
            checks: []
        """

    @Test
    fun `a code kind with a move map for both trackers passes preflight and reads the map`() {
        val path = write(code("{ gh: closed, default: done }"))

        assertIs<PreflightResult.Ok>(preflight(path))
        val delivery =
            loader
                .load(path)
                .getOrThrow()
                .config.kinds
                ?.code
                ?.delivery
        assertEquals(mapOf("gh" to "closed", "default" to "done"), delivery?.onDeliveredMoveToByTracker)
        assertNull(delivery?.onDeliveredMoveTo)
        assertEquals("closed", delivery?.onDeliveredMoveToOf("gh"))
        assertEquals("done", delivery?.onDeliveredMoveToOf("default"))
    }

    @Test
    fun `a move map with no entry for a tracker the kind can match is refused, naming the tracker`() {
        assertEquals(
            "kinds.code.delivery.on_delivered.move_to has no state for the default tracker, which the kind can match, " +
                "use one of done, canceled",
            refusal(write(code("{ gh: closed }"))),
        )
    }

    @Test
    fun `a move map naming an unknown tracker id is refused, naming the known ones`() {
        assertEquals(
            "kinds.code.delivery.on_delivered.move_to.jira names no tracker of this workflow, use one of gh, default",
            refusal(write(code("{ gh: closed, default: done, jira: resolved }"))),
        )
    }

    @Test
    fun `a move map entry that is not a terminal state of its tracker is refused, naming the tracker`() {
        assertEquals(
            "kinds.code.delivery.on_delivered.move_to.default is \"closed\", which is not a terminal state of the default " +
                "tracker, use one of done, canceled",
            refusal(write(code("{ gh: closed, default: closed }"))),
        )
    }

    @Test
    fun `a move map entry must be a non blank string`() {
        assertEquals(
            "kinds.code.delivery.on_delivered.move_to.gh must not be blank",
            refusal(write(code("{ gh: \" \", default: done }"))),
        )
        assertEquals(
            "kinds.code.delivery.on_delivered.move_to.gh must be a string",
            refusal(write(code("{ gh: [closed], default: done }"))),
        )
    }

    @Test
    fun `an empty move map is refused, so it never switches the move off silently`() {
        assertEquals("kinds.code.delivery.on_delivered.move_to must not be an empty map", refusal(write(code("{}"))))
    }

    @Test
    fun `a kind matching one tracker is checked against that tracker only`() {
        val path = write(research("done"), extraId = "local")

        assertIs<PreflightResult.Ok>(preflight(path))
        assertEquals(
            "done",
            loader
                .load(path)
                .getOrThrow()
                .config.kinds
                ?.named
                ?.getValue("research")
                ?.delivery
                ?.onDeliveredMoveToOf("local"),
        )
    }

    @Test
    fun `a kind matching one tracker refuses a state that tracker lacks, naming its terminal states`() {
        assertEquals(
            "kinds.research.delivery.on_delivered.move_to is \"closed\", which is not a terminal state of the local tracker, " +
                "use one of done, canceled",
            refusal(write(research("closed"), extraId = "local")),
        )
    }

    @Test
    fun `a string on a kind that can match both trackers is refused, naming the tracker that lacks the state`() {
        assertEquals(
            "kinds.code.delivery.on_delivered.move_to is \"done\", which is not a terminal state of the gh tracker, use one of closed",
            refusal(write(code("done"))),
        )
        assertEquals(
            "kinds.code.delivery.on_delivered.move_to is \"closed\", which is not a terminal state of the default tracker, " +
                "use one of done, canceled",
            refusal(write(code("closed"))),
        )
    }

    @Test
    fun `a kind matched by label or state can match every tracker`() {
        val labelKind =
            """
            code:
              verify:
                checks: []
            posts:
              match: { label: posts }
              delivery:
                on_delivered:
                  move_to: done
              verify:
                checks: []
            """
        assertEquals(
            "kinds.posts.delivery.on_delivered.move_to is \"done\", which is not a terminal state of the gh tracker, use one of closed",
            refusal(write(labelKind)),
        )
        assertIs<PreflightResult.Ok>(preflight(write(labelKind.replace("move_to: done", "move_to: { gh: closed, default: done }"))))
    }

    @Test
    fun `a move map is read on a single tracker workflow too, keyed by its primary id`() {
        val path = folder.resolve("WORKFLOW.md")
        path.writeText(
            "---\ntracker:\n  kind: files\nsandbox:\n  kind: none\n" +
                "runner:\n  kind: command\nrunners:\n  command:\n    command: ./agent.sh\n" +
                "kinds:\n" + code("{ default: done }").trimIndent().prependIndent("  ") + "\n---\nPrompt\n",
        )

        assertIs<PreflightResult.Ok>(preflight(path))
        assertEquals(
            "done",
            loader
                .load(path)
                .getOrThrow()
                .config.kinds
                ?.code
                ?.delivery
                ?.onDeliveredMoveToOf("default"),
        )
    }
}
