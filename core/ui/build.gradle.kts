plugins {
    id("stash.android.library")
    id("stash.compose.library")
}
android {
    namespace = "com.stash.core.ui"

    testOptions {
        unitTests {
            // Robolectric (ThemeAccentSwapTest composes the album scheme) boots on the merged resources.
            isIncludeAndroidResources = true
        }
    }
}
dependencies {
    implementation(project(":core:model"))
    implementation(project(":core:common"))
    implementation(libs.core.ktx)
    // StashModalBottomSheet's own Back on a TV.
    implementation(libs.activity.compose)
    implementation(libs.compose.material.icons.extended)
    implementation(libs.compose.animation)
    implementation(libs.coil.compose)
    implementation(libs.coil.network.okhttp)
    implementation(libs.haze)
    // rememberPageActive reads the page's lifecycle (LocalLifecycleOwner).
    implementation(libs.lifecycle.runtime.compose)

    // SelectionState unit tests run on the JVM. The Compose BOM is only on the
    // main classpath (added by stash.compose.library), so re-apply it here to
    // version-align compose-runtime + runtime-saveable on the test classpath.
    testImplementation(platform(libs.compose.bom))
    testImplementation("junit:junit:4.13.2")
    testImplementation(libs.truth)
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.1")
    // ArtSizeInterceptorTest builds real Coil ImageRequests, which need a (mocked) Context.
    testImplementation(libs.mockk)
    testImplementation(libs.compose.runtime)
    testImplementation("androidx.compose.runtime:runtime-saveable")
    // ThemeAccentSwapTest counts the album scheme's swaps through the real composable, on Robolectric.
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
    testImplementation("androidx.compose.ui:ui-test-junit4")
    testImplementation("androidx.compose.ui:ui-test-manifest")
}

// SheetsAreStashSheetsTest reads every module's main sources: they're inputs of these tests too, so a sheet added
// in another module reruns it instead of leaving its last result up to date (or answered by the build cache).
tasks.withType<Test>().configureEach {
    inputs.files(
        rootProject.allprojects.map { module ->
            fileTree(module.projectDir.resolve("src/main")) { include("**/*.kt") }
        },
    ).withPathSensitivity(PathSensitivity.RELATIVE).withPropertyName("allModuleMainSources")
}
