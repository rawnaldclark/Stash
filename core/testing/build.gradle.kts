plugins {
    id("stash.android.library")
}

/**
 * What every module's unit tests get without asking (AndroidLibraryConventionPlugin adds it), and nothing of the app does:
 * a main thread for the time between two tests (MainBetweenTests.kt).
 */
android {
    namespace = "com.stash.core.testing"
    // android.os.Looper answers null in a plain test, as in the modules it is for.
    testOptions.unitTests.isReturnDefaultValues = true
}
dependencies {
    implementation(libs.kotlinx.coroutines.android)

    testImplementation("junit:junit:4.13.2")
    testImplementation(libs.truth)
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.1")
}
