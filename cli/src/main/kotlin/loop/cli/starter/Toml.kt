package loop.cli.starter

/**
 * The tables of a TOML [text], as far as a project type reads them: the keys of a table and the strings of a value. It
 * is no TOML parser: it never fails, and a line it does not know is left out.
 */
internal class Toml(
    text: String,
) {
    private val values: Map<String, Map<String, String>>

    init {
        val tables = mutableMapOf<String, MutableMap<String, String>>("" to mutableMapOf())
        var table = ""
        var open: Pair<String, String>? = null
        for (raw in text.lines()) {
            val line = withoutComment(raw).trim()
            val (inTable, key) = open ?: ("" to "")
            if (open != null) {
                val value = tables.getValue(inTable).getValue(key) + "\n" + line
                tables.getValue(inTable)[key] = value
                if (balanced(value)) open = null
                continue
            }
            val header = HEADER.matchEntire(line)
            if (header != null) {
                table = header.groupValues[1].split('.').joinToString(".") { it.trim().trim('"', '\'') }
                tables.getOrPut(table) { mutableMapOf() }
                continue
            }
            val (name, value) = ENTRY.matchEntire(line)?.destructured ?: continue
            // A dotted key, `optional-dependencies.test`, is a key of a table below this one.
            val dotted = !name.startsWith('"') && !name.startsWith('\'') && '.' in name
            val parent = if (dotted) listOf(table, name.substringBeforeLast('.')).filter { it.isNotEmpty() }.joinToString(".") else table
            val plain = if (dotted) name.substringAfterLast('.') else name.trim('"', '\'')
            tables.getOrPut(parent) { mutableMapOf() }[plain] = value
            if (!balanced(value)) open = parent to plain
        }
        values = tables
    }

    /** The names of the tables, `a.b` for `[a.b]`. */
    val tables: Set<String> = values.keys

    /** The keys of [table], empty when there is none. */
    fun keys(table: String): Set<String> = values[table]?.keys.orEmpty()

    /** The value of [key] in [table] as it is written, or null. */
    fun value(
        table: String,
        key: String,
    ): String? = values[table]?.get(key)

    /** The strings in the value of [key] in [table], those of an array for example. */
    fun strings(
        table: String,
        key: String,
    ): List<String> =
        STRING.findAll(value(table, key).orEmpty()).map { ESCAPED.replace(it.groupValues[1], "$1") + it.groupValues[2] }.toList()

    private fun withoutComment(line: String): String {
        var at = 0
        while (at < line.length) {
            val string = STRING.matchAt(line, at)
            when {
                string != null -> at += string.value.length
                line[at] == '#' -> return line.substring(0, at)
                else -> at++
            }
        }
        return line
    }

    private fun balanced(value: String): Boolean {
        val code = STRING.replace(value, "")
        return code.count { it == '[' || it == '{' } <= code.count { it == ']' || it == '}' }
    }

    private companion object {
        val HEADER = Regex("""\[{1,2}([^\[\]]+)]{1,2}""")
        val ENTRY = Regex("""([A-Za-z0-9_.-]+|"[^"]*"|'[^']*')\s*=\s*(.*)""")
        val STRING = Regex(""""((?:\\.|[^"\\\n])*+)"|'([^'\n]*)'""")

        /** An escaped quote or backslash, the only escapes a requirement has. */
        val ESCAPED = Regex("""\\(["\\])""")
    }
}
