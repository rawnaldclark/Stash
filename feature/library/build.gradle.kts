plugins {
    id("stash.android.feature")
}
android {
    namespace = "com.stash.feature.library"

    testOptions {
        unitTests {
            // Return Kotlin defaults (Unit) from stubbed Android SDK methods —
            // needed so android.util.Log calls inside production code don't
            // throw "not mocked" in JVM unit tests.
            isReturnDefaultValues = true
            // Robolectric (a page over a real Room database, MadeForYouAfterRestoreTest) boots on the merged resources.
            isIncludeAndroidResources = true
        }
    }
}
dependencies {
    implementation(project(":core:auth"))
    implementation(project(":core:common"))
    implementation(project(":core:data"))
    implementation(project(":core:media"))
    // Artist-credit parsing: album-card display (String.primaryArtist) and
    // album/artist matching (matchesArtistCredits).
    implementation(project(":core:common"))
    // LocalImportCoordinator for "Import from device" flow.
    implementation(project(":data:download"))
    implementation(project(":data:ytmusic"))
    implementation(libs.compose.material.icons.extended)
    implementation(libs.coil.compose)
    implementation(libs.coil.network.okhttp)
    implementation(libs.activity.compose)
    implementation(libs.datastore.preferences)
    // MixBuilderViewModel enqueues StashMixRefreshWorker on save.
    implementation(libs.work.runtime.ktx)

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.1")
    testImplementation("com.google.truth:truth:1.4.4")
    // Matches the test harness in :feature:search — see SearchViewModelTest.
    testImplementation("org.mockito:mockito-core:5.14.2")
    testImplementation("org.mockito.kotlin:mockito-kotlin:5.4.0")
    testImplementation("io.mockk:mockk:1.13.8") // same version core/data uses
    // A page over a real Room database, as core/data's tests run it: MadeForYouAfterRestoreTest.
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
    testImplementation(libs.room.runtime)
    // Edit details' sheet and Stash Bot's and New mix's pages are composed on Robolectric, as :feature:home's rows are. The Compose BOM
    // is only on the main classpath, so it is applied again here.
    testImplementation(platform(libs.compose.bom))
    testImplementation("androidx.compose.ui:ui-test-junit4")
    testImplementation("androidx.compose.ui:ui-test-manifest")
}
