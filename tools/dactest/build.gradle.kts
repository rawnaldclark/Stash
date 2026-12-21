plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

// The DAC test app: the guided run of the USB probe (app/src/debug/.../usbprobe) as an APK of a few megabytes that
// somebody with a DAC can install next to Stash and tap through. README.md says how to build and send it. It is never
// part of a Stash release.
android {
    namespace = "com.stash.dactest"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.stash.dactest"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "1"
    }

    signingConfigs {
        getByName("debug") {
            storeFile = rootProject.file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        debug { signingConfig = signingConfigs.getByName("debug") }
        // There is one kind of this app; the release variant exists because the plugin makes it.
        release { signingConfig = signingConfigs.getByName("debug") }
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
    sourceSets.named("main") {
        // The probe is shared with Stash's debug build, where its adb-driven screen stays behind.
        kotlin.srcDir(rootProject.file("app/src/debug/kotlin/com/stash/app/debug/usbprobe"))
        kotlin.exclude("**/UsbProbeActivity.kt")
    }
}

dependencies {
    implementation(project(":core:usbaudio"))
    implementation(libs.core.ktx)
}
