pluginManagement {
    includeBuild("build-logic")
    repositories {
        gradlePluginPortal()
        mavenCentral()
    }
}

plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        mavenCentral()
    }
}

rootProject.name = "loop"

providers.environmentVariable("LOOP_SHARED_BUILD_CACHE").orNull?.takeIf { it.isNotBlank() }?.let { cacheDir ->
    buildCache {
        local {
            directory = file(cacheDir)
            isPush = providers.environmentVariable("LOOP_SHARED_BUILD_CACHE_PUSH").orNull == "true"
        }
    }
}

include(
    ":spec-core",
    ":plugin-api",
    ":store",
    ":mcp",
    ":plugins:tracker-files",
    ":plugins:tracker-github",
    ":plugins:runner-process",
    ":plugins:runner-command",
    ":plugins:runner-claude-code",
    ":plugins:runner-codex-app-server",
    ":plugins:runner-acp",
    ":plugins:resource-ios",
    ":plugins:resource-android",
    ":plugins:export-otel",
    ":plugins:sandbox-seatbelt",
    ":conformance",
    ":cli",
)
