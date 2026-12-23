package loop.cli.starter

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

/**
 * The presets of a `CMakePresets.json` and of the files it includes, read for one question: which preset tests the project
 * on this system. A condition or a build folder that needs more than the names CMake gives here is not guessed.
 */
internal class CMakePresets private constructor(
    private val folder: ProjectFolder,
) {
    private val files = mutableMapOf<String, JsonObject>()

    /** The commands of the first test preset that works here, up to the options of `ctest`, or null when there is none. */
    private fun command(): String? = presets("testPresets").values.firstNotNullOfOrNull { command(it) }

    private fun command(test: JsonObject): String? {
        val tests = presets("testPresets")
        val configures = presets("configurePresets")
        if (test.isHidden() || !works(test, tests)) return null
        val name = inherited(test, tests, CONFIGURE)?.string() ?: return null
        val configure = configures[name]?.takeIf { !it.isHidden() && works(it, configures) } ?: return null
        val builds = presets("buildPresets")
        val build =
            builds.values
                .firstOrNull { !it.isHidden() && works(it, builds) && inherited(it, builds, CONFIGURE)?.string() == name }
                ?.let { "--preset ${shellWord(it.name())}" }
                ?: inherited(configure, configures, "binaryDir")?.string()?.let { folderOf(it, name) }?.let(::shellWord)
                ?: return null
        return "cmake --preset ${shellWord(name)} && cmake --build $build && ctest --preset ${shellWord(test.name())}"
    }

    /** A `binaryDir` from the top of the project, or null for one with a macro whose value is not known here. */
    private fun folderOf(
        binaryDir: String,
        preset: String,
    ): String? = expanded(binaryDir.removePrefix("\${sourceDir}/"), preset)?.takeIf { it.isNotBlank() && !it.startsWith("-") }

    private fun expanded(
        text: String,
        preset: String,
    ): String? =
        text
            .replace("\${presetName}", preset)
            .replace("\${hostSystemName}", system)
            .takeIf { '$' !in it }

    private val system = if (folder.sandboxed) "Darwin" else "Linux"

    private fun works(
        preset: JsonObject,
        all: Map<String, JsonObject>,
    ): Boolean = inherited(preset, all, "condition").let { it == null || it is JsonNull || holds(it, preset.name()) == true }

    /** Whether a condition holds on this system, or null when it cannot be told. */
    private fun holds(
        condition: JsonElement?,
        preset: String,
    ): Boolean? {
        if (condition is JsonPrimitive) return condition.booleanOrNull
        if (condition !is JsonObject) return null

        fun text(key: String): String? = condition[key]?.string()?.let { expanded(it, preset) }

        fun list(key: String): List<JsonElement> = (condition[key] as? JsonArray).orEmpty()

        fun equal(): Boolean? = text("lhs")?.let { left -> text("rhs")?.let { left == it } }

        fun listed(): Boolean? =
            text("string")?.let { searched ->
                val values = list("list").map { value -> value.string()?.let { expanded(it, preset) } }
                if (searched in values) true else false.takeIf { null !in values }
            }

        fun all(wanted: Boolean): Boolean? {
            val results = list("conditions").map { holds(it, preset) }
            return if (results.any { it == !wanted }) !wanted else wanted.takeIf { null !in results }
        }
        return when (condition["type"]?.string()) {
            "const" -> (condition["value"] as? JsonPrimitive)?.booleanOrNull
            "equals" -> equal()
            "notEquals" -> equal()?.not()
            "inList" -> listed()
            "notInList" -> listed()?.not()
            "allOf" -> all(wanted = true)
            "anyOf" -> all(wanted = false)
            "not" -> holds(condition["condition"], preset)?.not()
            else -> null
        }
    }

    /** The [key] of [preset], else of the first preset it inherits from that has one. */
    private fun inherited(
        preset: JsonObject,
        all: Map<String, JsonObject>,
        key: String,
        seen: Set<String> = emptySet(),
    ): JsonElement? {
        preset[key]?.let { return it }
        val parents =
            when (val inherits = preset["inherits"]) {
                is JsonArray -> inherits.mapNotNull { it.string() }
                else -> listOfNotNull(inherits?.string())
            }
        return parents
            .filter { it !in seen }
            .firstNotNullOfOrNull { parent -> all[parent]?.let { inherited(it, all, key, seen + parent) } }
    }

    private fun presets(kind: String): Map<String, JsonObject> =
        files.values
            .flatMap { (it[kind] as? JsonArray).orEmpty() }
            .filterIsInstance<JsonObject>()
            .filter { it["name"]?.string() != null }
            .associateBy { it.name() }

    /** Reads [file], a path from the top, then the files it includes from its own folder. Never one outside the project. */
    private fun read(file: String) {
        if (file in files || files.size >= MAX_FILES) return
        val json = runCatching { Json.parseToJsonElement(folder.text(file).orEmpty()) as? JsonObject }.getOrNull() ?: return
        files[file] = json
        (json["include"] as? JsonArray).orEmpty().mapNotNull { it.string() }.forEach { included ->
            val path =
                folder.path
                    .resolve(file)
                    .resolveSibling(included)
                    .normalize()
            if (path.startsWith(folder.path)) read(folder.path.relativize(path).toString())
        }
    }

    private fun JsonElement.string(): String? = (this as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

    private fun JsonObject.name(): String = get("name")?.string().orEmpty()

    private fun JsonObject.isHidden(): Boolean = (get("hidden") as? JsonPrimitive)?.booleanOrNull == true

    companion object {
        const val FILE = "CMakePresets.json"
        private const val CONFIGURE = "configurePreset"
        private const val MAX_FILES = 20

        /** The commands that configure, build and test [folder] with its own presets, or null when none does so here. */
        fun command(folder: ProjectFolder): String? =
            if (FILE in folder.names) CMakePresets(folder).apply { read(FILE) }.command() else null
    }
}
