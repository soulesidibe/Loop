package loop.core.workflow

import com.charleskorn.kaml.YamlList
import com.charleskorn.kaml.YamlMap
import com.charleskorn.kaml.YamlNode
import com.charleskorn.kaml.YamlTaggedNode
import java.util.Collections
import java.util.IdentityHashMap

/**
 * The keys that [WorkflowLoader] asks each map of a front matter for, so the keys it knows come from the code that reads
 * them and no list has to follow it. A key of a map that it asked for other keys is one that Loop does not read. A map it
 * asked for no key is passed on as written, or has free names, such as `agent.env`: nothing is said about its keys.
 */
internal class AskedKeys {
    /** By the map itself, not its content, so two loads at once never mix. Holds the maps of the running loads only. */
    private val asked: MutableMap<YamlMap, MutableSet<String>> = Collections.synchronizedMap(IdentityHashMap())

    /** Runs [load] with the keys of the maps under [front] recorded, and forgets them after it. */
    fun <T> during(
        front: YamlMap?,
        load: () -> T,
    ): T {
        val maps = front?.maps().orEmpty()
        maps.forEach { asked[it] = linkedSetOf() }
        try {
            return load()
        } finally {
            maps.forEach { asked.remove(it) }
        }
    }

    fun ask(
        map: YamlMap?,
        key: String,
    ) {
        if (map != null) asked[map]?.add(key)
    }

    /** One warning per key under [front] that the load did not ask for, those of `budgets` first, else in the order written. */
    fun warnings(front: YamlMap?): UnreadWarnings {
        val (budgets, others) = front?.unread("").orEmpty().partition { it.section == BUDGETS || it.closest == BUDGETS }
        return UnreadWarnings(budgets.map { it.warning }, others.map { it.warning })
    }

    private fun YamlNode.maps(): List<YamlMap> =
        when (this) {
            is YamlMap -> listOf(this) + entries.values.flatMap { it.maps() }
            is YamlList -> items.flatMap { it.maps() }
            is YamlTaggedNode -> innerNode.maps()
            else -> emptyList()
        }

    private fun YamlNode.unread(path: String): List<UnreadKey> =
        when (this) {
            is YamlMap -> {
                val known = asked[this].orEmpty()
                if (known.isEmpty()) {
                    emptyList()
                } else {
                    entries.entries.flatMap { (key, value) ->
                        val name = key.content
                        if (name in known) value.unread(joined(path, name)) else listOf(UnreadKey(path, name, known))
                    }
                }
            }
            is YamlList -> items.flatMapIndexed { index, item -> item.unread("$path[$index]") }
            is YamlTaggedNode -> innerNode.unread(path)
            else -> emptyList()
        }

    private companion object {
        const val BUDGETS = "budgets"
    }
}

/** The warnings of the keys that Loop does not read: the limits on spending apart, since they come first. */
internal class UnreadWarnings(
    val budgets: List<String>,
    val others: List<String>,
)

private class UnreadKey(
    val section: String,
    name: String,
    known: Set<String>,
) {
    val closest: String? = closestKey(name, known)
    val warning: String = unreadKeyWarning(section, name, section.ifEmpty { "WORKFLOW.md" }, known)
}

/**
 * The warning of the key [name] of [section], which is not one of the [known] keys of [owner]: its full path, and the known
 * key it is close to, if there is one. Without a final period.
 */
fun unreadKeyWarning(
    section: String,
    name: String,
    owner: String,
    known: Collection<String>,
): String {
    val hint = closestKey(name, known)?.let { " (did you mean $it?)" }.orEmpty()
    return "${joined(section, name)} is not a key of $owner, Loop ignores it$hint"
}

private fun joined(
    section: String,
    name: String,
): String = if (section.isEmpty()) name else "$section.$name"

/** The key of [known] that [name] is a slip of: one or two letters away, or else one that starts with it or that it starts with. */
private fun closestKey(
    name: String,
    known: Collection<String>,
): String? {
    val limit = if (name.length < SHORT) 1 else 2
    return known.minByOrNull { distance(name, it) }?.takeIf { distance(name, it) <= limit }
        ?: known.firstOrNull { minOf(it.length, name.length) >= SHORT - 1 && (it.startsWith(name) || name.startsWith(it)) }
}

/** A key shorter than this is a slip of another only when one letter differs. */
private const val SHORT = 5

/** How many letters to add, drop or change to make [a] of [b], whatever their case. */
private fun distance(
    a: String,
    b: String,
): Int {
    var previous = IntArray(b.length + 1) { it }
    for (i in 1..a.length) {
        val row = IntArray(b.length + 1)
        row[0] = i
        for (j in 1..b.length) {
            val change = if (a[i - 1].equals(b[j - 1], ignoreCase = true)) 0 else 1
            row[j] = minOf(previous[j] + 1, row[j - 1] + 1, previous[j - 1] + change)
        }
        previous = row
    }
    return previous[b.length]
}
