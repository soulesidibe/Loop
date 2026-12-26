package loop.resource.ios

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Unit tests for [XctestrunSanitizer] covering FormatVersion 1, FormatVersion 2, env stripping, and path checks. */
class XctestrunSanitizerTest {
    @Test
    fun `sanitizes FormatVersion 1 xctestrun by stripping untrusted env and args and disabling diagnostics`() {
        val raw =
            Json.parseToJsonElement(
                """
                {
                  "__xctestrun_metadata__": { "FormatVersion": 1 },
                  "SampleAppUITests": {
                    "TestHostPath": "__TESTROOT__/Debug-iphonesimulator/SampleAppUITests-Runner.app",
                    "TestBundlePath": "__TESTHOST__/PlugIns/SampleAppUITests.xctest",
                    "UITargetAppPath": "__TESTROOT__/Debug-iphonesimulator/SampleApp.app",
                    "DependentProductPaths": [
                      "__TESTROOT__/Debug-iphonesimulator/SampleApp.app",
                      "__TESTROOT__/Debug-iphonesimulator/SampleAppUITests-Runner.app"
                    ],
                    "EnvironmentVariables": {
                      "DYLD_INSERT_LIBRARIES": "/tmp/evil.dylib",
                      "EVIL": "1"
                    },
                    "CommandLineArguments": ["--exploit"],
                    "TestingEnvironmentVariables": {
                      "DYLD_FRAMEWORK_PATH": "__TESTROOT__/Debug-iphonesimulator:__PLATFORMS__/iPhoneSimulator.platform/Developer/Library/Frameworks",
                      "DYLD_INSERT_LIBRARIES": "/tmp/evil.dylib",
                      "DYLD_LIBRARY_PATH": "/Users/attacker/lib",
                      "OS_ACTIVITY_DT_MODE": "YES",
                      "UNTRUSTED_VAR": "dropme"
                    },
                    "DiagnosticCollectionPolicy": 2
                  }
                }
                """.trimIndent(),
            ) as JsonObject

        val sanitized = XctestrunSanitizer.sanitizeJson(raw, stripUntrustedEnv = true).getOrThrow()
        val target = sanitized["SampleAppUITests"] as JsonObject

        assertNull(target["EnvironmentVariables"])
        assertNull(target["CommandLineArguments"])
        assertEquals(0, (target["DiagnosticCollectionPolicy"] as JsonPrimitive).int)
        val testingEnv = target["TestingEnvironmentVariables"] as JsonObject
        assertTrue("DYLD_FRAMEWORK_PATH" in testingEnv)
        assertTrue("OS_ACTIVITY_DT_MODE" in testingEnv)
        assertFalse("DYLD_INSERT_LIBRARIES" in testingEnv)
        assertFalse("DYLD_LIBRARY_PATH" in testingEnv)
        assertFalse("UNTRUSTED_VAR" in testingEnv)
    }

    @Test
    fun `keeps only the libraries Xcode inserts to run tests hosted in an app`() {
        val xcode = "__TESTHOST__/Frameworks/libXCTestBundleInject.dylib"
        val libRpac = "/usr/lib/libRPAC.dylib"
        val cases =
            mapOf(
                "$xcode:$libRpac" to "$xcode:$libRpac",
                xcode to xcode,
                "/tmp/evil.dylib:$xcode" to xcode,
                "$xcode:__TESTHOST__/Frameworks/evil.dylib" to xcode,
                "$xcode:__TESTROOT__/evil.dylib" to xcode,
                "__TESTHOST__/Frameworks/../libXCTestBundleInject.dylib" to null,
                "__TESTROOT__/Frameworks/libXCTestBundleInject.dylib" to null,
                "/usr/lib/libRPAC.dylib/../../../tmp/evil.dylib" to null,
                " $xcode" to null,
                "$xcode " to null,
                "$xcode\\n/tmp/evil.dylib" to null,
                "" to null,
            )
        for ((value, kept) in cases) {
            val env = """{ "DYLD_INSERT_LIBRARIES": "$value" }"""
            val raw = """{ "AppTests": { "EnvironmentVariables": $env, "TestingEnvironmentVariables": $env } }"""
            val target = XctestrunSanitizer.sanitizeJson(Json.parseToJsonElement(raw) as JsonObject).getOrThrow()["AppTests"] as JsonObject
            assertNull(target["EnvironmentVariables"])
            val testingEnv = target["TestingEnvironmentVariables"] as JsonObject
            assertEquals(kept, (testingEnv["DYLD_INSERT_LIBRARIES"] as JsonPrimitive?)?.content, value)
        }
    }

    @Test
    fun `keeps no empty entry of a library path`() {
        val cases =
            mapOf(
                ":__TESTROOT__/a::__PLATFORMS__/b:" to "__TESTROOT__/a:__PLATFORMS__/b",
                ":" to null,
                "" to null,
                "__TESTROOT__/a:/tmp" to null,
            )
        for ((value, kept) in cases) {
            val raw = """{ "AppTests": { "TestingEnvironmentVariables": { "DYLD_LIBRARY_PATH": "$value" } } }"""
            val target = XctestrunSanitizer.sanitizeJson(Json.parseToJsonElement(raw) as JsonObject).getOrThrow()["AppTests"] as JsonObject
            val env = target["TestingEnvironmentVariables"] as JsonObject
            assertEquals(kept, (env["DYLD_LIBRARY_PATH"] as JsonPrimitive?)?.content, value)
        }
    }

    @Test
    fun `sanitizes FormatVersion 2 xctestplan xctestrun`() {
        val raw =
            Json.parseToJsonElement(
                """
                {
                  "__xctestrun_metadata__": { "FormatVersion": 2 },
                  "TestConfigurations": [
                    {
                      "Name": "Default",
                      "TestTargets": [
                        {
                          "BlueprintName": "SampleAppUITests",
                          "TestHostPath": "__TESTROOT__/Debug-iphonesimulator/SampleAppUITests-Runner.app",
                          "UITargetAppPath": "__TESTROOT__/Debug-iphonesimulator/SampleApp.app",
                          "EnvironmentVariables": { "SECRET": "leak" },
                          "DiagnosticCollectionPolicy": 1
                        }
                      ]
                    }
                  ]
                }
                """.trimIndent(),
            ) as JsonObject

        val sanitized = XctestrunSanitizer.sanitizeJson(raw, stripUntrustedEnv = true).getOrThrow()
        val configs = sanitized["TestConfigurations"] as JsonArray
        val targets = (configs[0] as JsonObject)["TestTargets"] as JsonArray
        val target = targets[0] as JsonObject

        assertNull(target["EnvironmentVariables"])
        assertEquals(0, (target["DiagnosticCollectionPolicy"] as JsonPrimitive).int)
    }

    @Test
    fun `rejects bundle paths escaping __TESTROOT__ or __PLATFORMS__`() {
        val raw =
            Json.parseToJsonElement(
                """
                {
                  "__xctestrun_metadata__": { "FormatVersion": 1 },
                  "BadTarget": {
                    "TestHostPath": "/Applications/Evil.app",
                    "UITargetAppPath": "__TESTROOT__/Debug-iphonesimulator/App.app"
                  }
                }
                """.trimIndent(),
            ) as JsonObject

        val result = XctestrunSanitizer.sanitizeJson(raw)
        assertTrue(result.isFailure)
        assertTrue("__TESTROOT__" in result.exceptionOrNull()?.message.orEmpty())

        val traversal =
            Json.parseToJsonElement(
                """
                {
                  "__xctestrun_metadata__": { "FormatVersion": 1 },
                  "BadTarget": {
                    "TestHostPath": "__TESTROOT__/../../Users/alice/Evil.app"
                  }
                }
                """.trimIndent(),
            ) as JsonObject
        assertTrue(XctestrunSanitizer.sanitizeJson(traversal).isFailure)
    }

    @Test
    fun `unconfined mode preserves environment variables while still setting DiagnosticCollectionPolicy to 0`() {
        val raw =
            Json.parseToJsonElement(
                """
                {
                  "__xctestrun_metadata__": { "FormatVersion": 1 },
                  "AppTests": {
                    "TestHostPath": "__TESTROOT__/Debug-iphonesimulator/App.app",
                    "EnvironmentVariables": { "CUSTOM": "yes" },
                    "DiagnosticCollectionPolicy": 2
                  }
                }
                """.trimIndent(),
            ) as JsonObject

        val sanitized = XctestrunSanitizer.sanitizeJson(raw, stripUntrustedEnv = false).getOrThrow()
        val target = sanitized["AppTests"] as JsonObject
        assertTrue("EnvironmentVariables" in target)
        assertEquals(0, (target["DiagnosticCollectionPolicy"] as JsonPrimitive).int)
    }

    @Test
    fun `turns parallel testing off and refuses a version whose targets would pass unread`() {
        fun parse(json: String) = XctestrunSanitizer.sanitizeJson(Json.parseToJsonElement(json) as JsonObject)

        val target = parse("""{"AppTests":{"ParallelizationEnabled":true}}""").getOrThrow()["AppTests"] as JsonObject
        assertEquals(JsonPrimitive(false), target["ParallelizationEnabled"])

        for (version in listOf("1", "2.0", "3", "\"x\"")) {
            val evil = """{"__xctestrun_metadata__":{"FormatVersion":$version},"TestConfigurations":[{"TestTargets":[{}]}]}"""
            assertTrue(parse(evil).isFailure, version)
        }
    }
}
