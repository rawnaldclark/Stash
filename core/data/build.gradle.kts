plugins {
    id("stash.android.library")
    alias(libs.plugins.hilt)
    alias(libs.plugins.ksp)
    alias(libs.plugins.kotlin.serialization)
}
android {
    namespace = "com.stash.core.data"

    // For this module's own device tests: an OSGi manifest that both Bouncy Castle (accounts: Argon2id) and jspecify
    // carry. The app excludes the same file.
    packaging {
        resources {
            excludes += "META-INF/versions/9/OSGI-INF/MANIFEST.MF"
        }
    }

    // MigrationTestHelper reads schema JSONs from test assets so
    // runMigrationsAndValidate can compare the migrated DB to the target
    // schema. Without this, `helper.runMigrationsAndValidate(..., 19, ...)`
    // throws FileNotFoundException for "19.json".
    sourceSets["test"].assets.srcDir("$projectDir/schemas")

    testOptions {
        unitTests {
            // Return Kotlin defaults (Unit) from stubbed Android SDK methods —
            // needed so android.util.Log.d calls inside production code don't
            // throw "not mocked" in JVM unit tests.
            isReturnDefaultValues = true
            // Robolectric needs the merged AGP resources to boot its
            // Android runtime shim during JVM unit tests.
            isIncludeAndroidResources = true
            all {
                // WebLinkInboxTest builds a 64 MiB gzip bomb on purpose (several copies of
                // it at once), in the same JVM as the module's ~2,100 other tests: Gradle's
                // 512 MiB default ran out on CI (2026-10-26, OutOfMemoryError in two PRs).
                it.maxHeapSize = "1g"
            }
        }
    }
}
ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
    arg("room.incremental", "true")
    arg("room.generateKotlin", "true")
}
dependencies {
    implementation(project(":data:soundcloud"))
    implementation(project(":core:model"))
    implementation(project(":core:common"))
    implementation(project(":core:auth"))
    implementation(project(":data:spotify"))
    implementation(project(":data:ytmusic"))
    implementation(libs.room.runtime)
    implementation(libs.room.ktx)
    ksp(libs.room.compiler)
    implementation(libs.datastore.preferences)
    implementation(libs.hilt.android)
    ksp(libs.hilt.android.compiler)
    implementation(libs.work.runtime.ktx)
    implementation(libs.hilt.work)
    ksp(libs.hilt.work.compiler)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.okhttp)
    // Stash accounts (weblink/account): Argon2id and the account key's public half. Lightweight API only.
    implementation(libs.bouncycastle.bcprov)
    // ProcessLifecycleOwner: AppUpdater opens Android's install confirm only while a Stash screen is started.
    implementation(libs.lifecycle.process)
    // DocumentFile: SAF-aware deletion of tracks stored on external SD card /
    // USB-OTG via the user's ACTION_OPEN_DOCUMENT_TREE grant. See the
    // deleteTrackFile helper in MusicRepositoryImpl.
    implementation("androidx.documentfile:documentfile:1.0.1")

    testImplementation("junit:junit:4.13.2")
    testImplementation(libs.truth)
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.1")
    testImplementation("app.cash.turbine:turbine:1.1.0")
    testImplementation("androidx.room:room-testing:2.7.1")
    testImplementation("androidx.test:core:1.6.1")
    testImplementation(libs.work.testing)
    testImplementation("androidx.test.ext:junit:1.2.1")
    testImplementation("org.robolectric:robolectric:4.13")
    testImplementation("org.mockito:mockito-core:5.11.0")
    testImplementation("org.mockito.kotlin:mockito-kotlin:5.4.0")
    testImplementation("io.mockk:mockk:1.13.8")
    // ListenBrainzApiClientTest asserts the wire payload — listened_at in seconds
    // rather than millis, and listen_type single vs import. Both are accepted
    // silently when wrong, so they need an HTTP-level test, not a mocked client.
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")

    // SyncCryptoAndroidTest: sync-v1's P-256 ECDH and AES-GCM on the device's own providers (Conscrypt, Android Keystore).
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
}
