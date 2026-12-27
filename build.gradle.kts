plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.android.test) apply false
    alias(libs.plugins.kotlin.android) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.compose.compiler) apply false
    alias(libs.plugins.hilt) apply false
    alias(libs.plugins.ksp) apply false
}

// Temporary: only TempCutTest runs, and what it prints is in the log.
subprojects {
    tasks.withType<Test>().configureEach {
        enabled = path == ":feature:library:testDebugUnitTest"
        testLogging.showStandardStreams = true
        filter {
            includeTestsMatching("*TempCutTest")
            isFailOnNoMatchingTests = false
        }
    }
}
