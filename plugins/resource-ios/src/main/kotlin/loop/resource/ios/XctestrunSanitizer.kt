package loop.resource.ios

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import kotlin.time.Duration.Companion.seconds

/** A test plan as Xcode names it in an `.xctestrun`, [isDefault] when it is the one its scheme runs by default. */
internal data class XctestPlan(
    val name: String,
    val isDefault: Boolean,
)

/**
 * Sanitizes an Xcode `.xctestrun` plist (both FormatVersion 1 and FormatVersion 2 used by `.xctestplan` projects)
 * before host-side `xcodebuild test-without-building`.
 *
 * Security invariants:
 * - Strips agent-supplied `EnvironmentVariables` and `CommandLineArguments` so build settings cannot inject
 *   `DYLD_INSERT_LIBRARIES`, host proxy vars, or untrusted flags into the runner or app.
 * - Filters `TestingEnvironmentVariables` to a strict allowlist of Xcode placeholders (`__TESTROOT__`,
 *   `__PLATFORMS__`) and standard Apple runtime keys, rejecting external paths. Of `DYLD_INSERT_LIBRARIES` it keeps only
 *   the two libraries Xcode inserts to run tests hosted in an app, without which `xcodebuild` refuses the target.
 * - Validates every `TestHostPath`, `TestBundlePath`, `UITargetAppPath`, and `DependentProductPaths` entry stays
 *   inside `__TESTROOT__` (the staged products folder) or `__PLATFORMS__`, with no `..` traversal.
 * - Turns `ParallelizationEnabled` off: a parallel target runs on simulator clones `xcodebuild` boots itself, which never
 *   get Loop's `launchd_sim` confinement and which Loop does not delete.
 * - Sets `DiagnosticCollectionPolicy = 0` so failing tests tear down immediately without 38-second diagnostic hangs.
 */
public object XctestrunSanitizer {
    private val PLUTIL = Path.of("/usr/bin/plutil")
    private const val TIMEOUT_SECONDS = 10

    /** The largest `.xctestrun`, and the most `plutil` may print of one: a real one has some tens of kilobytes. */
    private const val MAX_BYTES = 4 * 1024 * 1024

    private val ALLOWED_TESTING_ENV_KEYS =
        setOf(
            "DYLD_FRAMEWORK_PATH",
            "DYLD_LIBRARY_PATH",
            "__XCODE_BUILT_PRODUCTS_DIR_PATHS",
            "__XPC_DYLD_FRAMEWORK_PATH",
            "__XPC_DYLD_LIBRARY_PATH",
            "OS_ACTIVITY_DT_MODE",
            "SQLITE_ENABLE_THREAD_ASSERTIONS",
            "XCTestBundlePath",
            "XCTestSessionIdentifier",
            "IDEiPhoneInternalTestBundleName",
            "NSUnbufferedIO",
            "LLVM_PROFILE_FILE",
        )

    /**
     * What Xcode inserts for a target hosted in an app. The first is Apple's, which `xcodebuild` adds to the app. A file of that
     * name in the staged app is agent code, so the audit reads it and makes it load Loop's dylib, as every binary there.
     */
    private val ALLOWED_INSERTED_LIBRARIES = setOf("__TESTHOST__/Frameworks/libXCTestBundleInject.dylib", "/usr/lib/libRPAC.dylib")

    private val PATH_KEYS = setOf("TestHostPath", "TestBundlePath", "UITargetAppPath")

    /**
     * Sanitizes a parsed `.xctestrun` [root] JSON object (FormatVersion 1 or 2).
     * When [stripUntrustedEnv] is true (sandboxed mode), strips `EnvironmentVariables`, `CommandLineArguments`, and
     * disallowed `TestingEnvironmentVariables`. Always validates bundle paths and sets `DiagnosticCollectionPolicy = 0`.
     */
    public fun sanitizeJson(
        root: JsonObject,
        stripUntrustedEnv: Boolean = true,
    ): Result<JsonObject> =
        runCatching {
            val metadata = root["__xctestrun_metadata__"] as? JsonObject
            val declared = metadata?.get("FormatVersion")
            val formatVersion = if (declared == null) 1 else (declared as? JsonPrimitive)?.intOrNull
            when (formatVersion) {
                2 -> sanitizeFormatV2(root, stripUntrustedEnv)
                1 -> {
                    // Read as version 1 the targets under this key would pass unread.
                    if ("TestConfigurations" in root) throw IOException("FormatVersion 1 xctestrun holds TestConfigurations")
                    sanitizeFormatV1(root, stripUntrustedEnv)
                }
                else -> throw IOException("xctestrun FormatVersion $declared is not supported")
            }
        }

    private fun sanitizeFormatV1(
        root: JsonObject,
        stripUntrustedEnv: Boolean,
    ): JsonObject {
        val out = linkedMapOf<String, JsonElement>()
        for ((key, value) in root) {
            if (key == "__xctestrun_metadata__") {
                out[key] = value
            } else if (value is JsonObject) {
                out[key] = sanitizeTarget(key, value, stripUntrustedEnv)
            } else {
                out[key] = value
            }
        }
        return JsonObject(out)
    }

    private fun sanitizeFormatV2(
        root: JsonObject,
        stripUntrustedEnv: Boolean,
    ): JsonObject {
        val configs = root["TestConfigurations"] as? JsonArray ?: throw IOException("FormatVersion 2 xctestrun missing TestConfigurations")
        val sanitizedConfigs =
            configs.mapIndexed { idx, cfgElem ->
                val cfg = cfgElem as? JsonObject ?: throw IOException("TestConfigurations[$idx] is not a dictionary")
                val targets = cfg["TestTargets"] as? JsonArray ?: throw IOException("TestConfigurations[$idx] missing TestTargets")
                val sanitizedTargets =
                    targets.mapIndexed { tIdx, tElem ->
                        val tObj = tElem as? JsonObject ?: throw IOException("TestTargets[$tIdx] is not a dictionary")
                        sanitizeTarget("TestConfigurations[$idx].TestTargets[$tIdx]", tObj, stripUntrustedEnv)
                    }
                JsonObject(cfg.toMutableMap().apply { put("TestTargets", JsonArray(sanitizedTargets)) })
            }
        return JsonObject(root.toMutableMap().apply { put("TestConfigurations", JsonArray(sanitizedConfigs)) })
    }

    private fun sanitizeTarget(
        label: String,
        target: JsonObject,
        stripUntrustedEnv: Boolean,
    ): JsonObject {
        val out = linkedMapOf<String, JsonElement>()
        for ((key, value) in target) {
            when (key) {
                "EnvironmentVariables", "UITargetAppEnvironmentVariables" -> {
                    if (!stripUntrustedEnv) out[key] = value
                }
                "CommandLineArguments", "UITargetAppCommandLineArguments" -> {
                    if (!stripUntrustedEnv) out[key] = value
                }
                "TestingEnvironmentVariables" -> {
                    if (!stripUntrustedEnv) {
                        out[key] = value
                    } else if (value is JsonObject) {
                        out[key] = sanitizeTestingEnv(value)
                    }
                }
                in PATH_KEYS -> {
                    val str = (value as? JsonPrimitive)?.contentOrNull ?: throw IOException("$label.$key must be a string")
                    validateBundlePath("$label.$key", str)
                    out[key] = value
                }
                "DependentProductPaths" -> {
                    val arr = value as? JsonArray ?: throw IOException("$label.$key must be a list")
                    arr.forEachIndexed { idx, item ->
                        val str = (item as? JsonPrimitive)?.contentOrNull ?: throw IOException("$label.$key[$idx] must be a string")
                        validateBundlePath("$label.$key[$idx]", str)
                    }
                    out[key] = value
                }
                else -> out[key] = value
            }
        }
        out["DiagnosticCollectionPolicy"] = JsonPrimitive(0)
        out["ParallelizationEnabled"] = JsonPrimitive(false)
        return JsonObject(out)
    }

    private fun sanitizeTestingEnv(env: JsonObject): JsonObject {
        val filtered = linkedMapOf<String, JsonElement>()
        for ((key, value) in env) {
            val str = (value as? JsonPrimitive)?.contentOrNull ?: continue
            if (key == "DYLD_INSERT_LIBRARIES") {
                val kept = str.split(':').filter { it in ALLOWED_INSERTED_LIBRARIES }
                if (kept.isNotEmpty()) filtered[key] = JsonPrimitive(kept.joinToString(":"))
                continue
            }
            if (key !in ALLOWED_TESTING_ENV_KEYS) continue
            if (key.contains("DYLD_")) {
                // Only allow colon-separated entries anchored at __TESTROOT__ or __PLATFORMS__ (never host paths). An empty
                // one is dropped, for dyld could read it as the current folder.
                val parts = str.split(':').filter { it.isNotEmpty() }
                if (parts.isEmpty() || parts.any { !isAllowedPlaceholderPath(it) }) continue
                filtered[key] = JsonPrimitive(parts.joinToString(":"))
                continue
            }
            filtered[key] = JsonPrimitive(str)
        }
        return JsonObject(filtered)
    }

    private fun validateBundlePath(
        field: String,
        path: String,
    ) {
        if (!isAllowedPlaceholderPath(path)) {
            throw IOException("xctestrun $field \"$path\" must stay under __TESTROOT__ or __PLATFORMS__")
        }
    }

    internal fun isAllowedPlaceholderPath(path: String): Boolean {
        if (path.isEmpty() || path.any { it.isISOControl() }) return false
        if (".." in path.split('/')) return false
        return path == "__TESTROOT__" ||
            path.startsWith("__TESTROOT__/") ||
            path == "__PLATFORMS__" ||
            path.startsWith("__PLATFORMS__/") ||
            path.startsWith("__TESTHOST__/")
    }

    /** The test plan that Xcode wrote the `.xctestrun` [source] for, null for a scheme without test plans. */
    internal fun testPlanOf(source: Path): XctestPlan? {
        val plan = readFile(source)["TestPlan"] as? JsonObject ?: return null
        val name = (plan["Name"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.ifBlank { null } ?: return null
        return XctestPlan(name, isDefault = (plan["IsDefault"] as? JsonPrimitive)?.booleanOrNull == true)
    }

    /** The folders beside the `.xctestrun` [source] that the bundles of its targets are in, such as `Debug-iphonesimulator`. */
    internal fun productsFoldersOf(source: Path): Set<String> {
        val folders = sortedSetOf<String>()

        fun read(element: JsonElement) {
            when (element) {
                is JsonArray -> element.forEach(::read)
                is JsonObject ->
                    for ((key, value) in element) {
                        when (key) {
                            in PATH_KEYS -> folders += listOfNotNull(productsFolder(value))
                            "DependentProductPaths" -> folders += (value as? JsonArray).orEmpty().mapNotNull(::productsFolder)
                            else -> read(value)
                        }
                    }
                else -> Unit
            }
        }
        read(readFile(source))
        return folders
    }

    private fun productsFolder(path: JsonElement): String? {
        val text = (path as? JsonPrimitive)?.contentOrNull?.takeIf(::isAllowedPlaceholderPath) ?: return null
        return text.removePrefix("__TESTROOT__/").takeIf { it != text }?.substringBefore('/')
    }

    /** The root of [source], which agent code can write, so neither the file nor what `plutil` makes of it may be large. */
    private fun readFile(source: Path): JsonObject {
        if (Files.size(source) > MAX_BYTES) throw IOException("${source.fileName} is larger than $MAX_BYTES bytes")
        val json = runPlutil(listOf("-convert", "json", "-o", "-", "--", source.toString()))
        val root =
            try {
                Json.parseToJsonElement(json)
            } catch (e: SerializationException) {
                throw IOException("plutil gave no JSON for ${source.fileName}", e)
            }
        return root as? JsonObject ?: throw IOException("xctestrun root is not a dictionary")
    }

    /** Converts [source] `.xctestrun` plist to JSON via `plutil`, sanitizes it, and writes XML plist to [dest]. */
    public fun sanitizeFile(
        source: Path,
        dest: Path,
        stripUntrustedEnv: Boolean = true,
    ): Result<Path> =
        runCatching {
            val sanitized = sanitizeJson(readFile(source), stripUntrustedEnv).getOrThrow()
            val sanitizedJson = Json.encodeToString(JsonObject.serializer(), sanitized)
            runPlutil(listOf("-convert", "xml1", "-o", dest.toString(), "-"), sanitizedJson.toByteArray(Charsets.UTF_8))
            dest
        }

    private fun runPlutil(
        args: List<String>,
        stdin: ByteArray = ByteArray(0),
    ): String {
        val ended = HostCommand.run(listOf("$PLUTIL") + args, timeout = TIMEOUT_SECONDS.seconds, stdin = stdin, maxBytes = MAX_BYTES)
        if (ended.exitCode != 0) throw IOException("plutil exited ${ended.exitCode}: ${ended.reason}")
        return ended.out
    }
}
