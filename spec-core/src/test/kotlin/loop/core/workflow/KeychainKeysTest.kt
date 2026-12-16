package loop.core.workflow

import kotlin.test.Test
import kotlin.test.assertEquals

/** Loop-240: the keys of a front matter that name `keychain:<service>`, for the hint of `loop keychain set`. */
class KeychainKeysTest {
    @Test
    fun `gives each key that names the service, with dots and list indexes, in the order written`() {
        val text =
            "---\n" +
                "tracker:\n" +
                "  kind: github\n" +
                "  provider:\n" +
                "    token: \" keychain:loop-token \"\n" +
                "trackers:\n" +
                "  - id: other\n" +
                "    provider:\n" +
                "      token: keychain:loop-token\n" +
                "kinds:\n" +
                "  code:\n" +
                "    delivery:\n" +
                "      pull_request:\n" +
                "        token: keychain:loop-pr-token\n" +
                "---\n" +
                "token: keychain:loop-token\n"

        assertEquals(listOf("tracker.provider.token", "trackers[0].provider.token"), KeychainKeys.naming(text, "loop-token").getOrThrow())
        assertEquals(emptyList(), KeychainKeys.naming(text, "loop-absent").getOrThrow())
    }

    @Test
    fun `a text with no front matter names none, and a front matter that is not YAML says so`() {
        assertEquals(emptyList(), KeychainKeys.naming("Work on it.\n", "loop-token").getOrThrow())
        assertEquals(
            "its front matter is not valid YAML",
            KeychainKeys.naming("---\ntracker: [\n---\n", "loop-token").exceptionOrNull()?.message,
        )
        assertEquals(
            "its front matter has no closing ---",
            KeychainKeys.naming("---\ntracker:\n", "loop-token").exceptionOrNull()?.message,
        )
    }

    @Test
    fun `op-07 scalars gives every scalar by its key, past the workflow's other problems`() {
        val text = "---\ntracker:\n  kind: nothing\n  provider:\n    repo: octocat/widgets\n    labels: [a, b]\n---\nPrompt\n"

        assertEquals(
            mapOf(
                "tracker.kind" to "nothing",
                "tracker.provider.repo" to "octocat/widgets",
                "tracker.provider.labels[0]" to "a",
                "tracker.provider.labels[1]" to "b",
            ),
            KeychainKeys.scalars(text).getOrThrow(),
        )
        assertEquals(emptyMap(), KeychainKeys.scalars("no front matter").getOrThrow())
    }
}
