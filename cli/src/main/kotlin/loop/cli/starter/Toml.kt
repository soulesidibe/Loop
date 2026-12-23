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
        for (raw in onOneLine(text).lines()) {
            val line = raw.trim()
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

    /** The strings in the value of [key] in [table], those of an array for example, not those in an inline table. */
    fun strings(
        table: String,
        key: String,
    ): List<String> {
        val written = value(table, key).orEmpty()
        val found = mutableListOf<String>()
        var depth = 0
        var at = 0
        while (at < written.length) {
            val string = STRING.matchAt(written, at)
            if (string != null) {
                if (depth == 0) found += ESCAPED.replace(string.groupValues[1], "$1") + string.groupValues[2]
                at += string.value.length
                continue
            }
            if (written[at] == '{') depth++
            if (written[at] == '}') depth--
            at++
        }
        return found
    }

    /** [text] with no comments, and each string of several lines as one of a single line. */
    private fun onOneLine(text: String): String =
        TOKEN.replace(text) { token ->
            val basic = token.groups["basic"]?.value
            val literal = token.groups["literal"]?.value
            when {
                token.value.startsWith("#") -> ""
                basic != null -> "\"${QUOTE.replace(basic) { it.value.takeIf { q -> q != "\"" } ?: "\\\"" }.replace('\n', ' ')}\""
                literal != null -> "\"${literal.replace("\\", "\\\\").replace("\"", "\\\"").replace('\n', ' ')}\""
                else -> token.value
            }
        }

    private fun balanced(value: String): Boolean {
        val code = STRING.replace(value, "")
        return code.count { it == '[' || it == '{' } <= code.count { it == ']' || it == '}' }
    }

    private companion object {
        val HEADER = Regex("""\[{1,2}([^\[\]]+)]{1,2}""")
        val ENTRY = Regex("""([A-Za-z0-9_.-]+|"[^"]*"|'[^']*')\s*=\s*(.*)""")
        val STRING = Regex(""""((?:\\.|[^"\\\n])*+)"|'([^'\n]*)'""")

        /** A comment or a string, those of several lines first. */
        val TOKEN =
            Regex(
                """#[^\n]*|"{3}(?<basic>(?:\\[\s\S]|(?!"{3})[^\\])*+)"{3}|'{3}(?<literal>(?:(?!'{3})[\s\S])*+)'{3}|${STRING.pattern}""",
            )
        val QUOTE = Regex("""\\[\s\S]|"""")

        /** An escaped quote or backslash, the only escapes a requirement has. */
        val ESCAPED = Regex("""\\(["\\])""")
    }
}
