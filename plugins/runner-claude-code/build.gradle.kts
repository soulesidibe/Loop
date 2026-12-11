plugins {
    id("loop.kotlin-jvm")
}

dependencies {
    implementation(project(":plugin-api"))
    implementation(project(":plugins:runner-process"))
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(testFixtures(project(":plugin-api")))
    // Loop-330: the holdout rule is matched against the profiles the core really builds.
    testImplementation(project(":spec-core"))
}
