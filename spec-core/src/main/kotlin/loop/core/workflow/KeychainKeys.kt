package loop.core.workflow

import com.charleskorn.kaml.Yaml
import com.charleskorn.kaml.YamlList
import com.charleskorn.kaml.YamlMap
import com.charleskorn.kaml.YamlNode
import com.charleskorn.kaml.YamlScalar
import com.charleskorn.kaml.YamlTaggedNode
import loop.core.secrets.KeychainReference

/**
 * Loop-240: the keys of a `WORKFLOW.md` front matter whose value is the reference `keychain:<service>`, for the hint of
 * `loop keychain set`. It reads the front matter as plain YAML, so a workflow with any other problem, an unknown tracker
 * or a missing key, still gives its keys. A key is written with dots, `tracker.provider.token`, and a list entry with its
 * index, `trackers[0].provider.token`.
 */
object KeychainKeys {
    /**
     * The keys of the front matter of [text] that name `keychain:<[service]>`, in the order written, or a failure saying
     * why the front matter could not be read as YAML. A text with no front matter names none.
     */
    fun naming(
        text: String,
        service: String,
    ): Result<List<String>> =
        scalars(text).map { values -> values.filterValues { KeychainReference.serviceOf(it) == service }.keys.toList() }

    /**
     * op-07: every scalar of the front matter of [text] by its key, written with dots and list indexes as in [naming], in
     * the order written, or a failure saying why the front matter could not be read as YAML. `loop github-app create`
     * reads the tracker's repository and keys from it, past the workflow's other problems.
     */
    fun scalars(text: String): Result<Map<String, String>> =
        runCatching {
            val lines = text.lines()
            if (lines.firstOrNull()?.trim() != FENCE) return@runCatching emptyMap()
            val end = lines.drop(1).indexOfFirst { it.trim() == FENCE }
            if (end < 0) throw IllegalArgumentException("its front matter has no closing $FENCE")
            val frontMatter = lines.subList(1, end + 1).joinToString("\n")
            if (frontMatter.isBlank()) return@runCatching emptyMap()
            val root =
                try {
                    Yaml.default.parseToYamlNode(frontMatter)
                } catch (e: RuntimeException) {
                    throw IllegalArgumentException("its front matter is not valid YAML")
                }
            linkedMapOf<String, String>().also { collect(root, "", it) }
        }

    private fun collect(
        node: YamlNode,
        path: String,
        values: MutableMap<String, String>,
    ) {
        when (node) {
            is YamlMap ->
                node.entries.forEach { (key, value) ->
                    collect(value, if (path.isEmpty()) key.content else "$path.${key.content}", values)
                }
            is YamlList -> node.items.forEachIndexed { index, item -> collect(item, "$path[$index]", values) }
            is YamlTaggedNode -> collect(node.innerNode, path, values)
            is YamlScalar -> values[path] = node.content
            else -> Unit
        }
    }

    private const val FENCE = "---"
}
