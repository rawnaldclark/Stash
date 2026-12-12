plugins {
    alias(libs.plugins.android.test)
    alias(libs.plugins.kotlin.android)
}

// Records the app's Baseline Profile and measures its startup on a phone. Nothing here runs in an ordinary build: the
// profile is recorded by hand and its files committed to app/src/main/baselineProfiles (see BaselineProfileGenerator).
//
// `-Pstash.benchmark=true` (as in app/build.gradle.kts) adds the variants that drive the app's benchmark build types.
// Without it this module has only `debug`, which builds against the debug app: CodeQL's `assemble` still compiles the
// journeys, so they can't rot unnoticed, without building another R8 variant of the app.
val benchmarkBuild: Boolean = providers.gradleProperty("stash.benchmark").orNull.toBoolean()

android {
    namespace = "com.stash.baselineprofile"
    compileSdk = 35

    defaultConfig {
        // A Baseline Profile is recorded without root from Android 13 (API 33); rooted phones from Android 9.
        minSdk = 28
        targetSdk = 35
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    targetProjectPath = ":app"
    // The tests drive the app from outside, as a user does (UiAutomator, shell commands).
    experimentalProperties["android.experimental.self-instrumenting"] = true

    buildTypes {
        if (benchmarkBuild) {
            // One per app benchmark build type, same names, so each drives its own.
            create("benchmark") {
                isDebuggable = true
                signingConfig = signingConfigs.getByName("debug")
                matchingFallbacks += listOf("release")
            }
            create("nonMinifiedBenchmark") {
                isDebuggable = true
                signingConfig = signingConfigs.getByName("debug")
                matchingFallbacks += listOf("release")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(libs.androidx.test.ext.junit)
    implementation(libs.androidx.uiautomator)
    implementation(libs.androidx.benchmark.macro.junit4)
}
