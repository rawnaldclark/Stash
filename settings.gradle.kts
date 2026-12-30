pluginManagement {
    includeBuild("build-logic")
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "Stash"

include(":app")

include(":core:ui")
include(":core:model")
include(":core:common")
include(":core:data")
include(":core:media")
include(":core:auth")
include(":core:network")
include(":core:addons")
include(":core:mornye")
include(":core:usbaudio")

// For unit tests only: every module's tests run with it, nothing in the app does.
include(":core:testing")

include(":data:spotify")
include(":data:ytmusic")
include(":data:download")
include(":data:lyrics")
include(":data:cloud")

// The YouTube Music extension: radio, and later Home's shelves. Detachable — it only
// implements hooks in :core, so this include plus one dependency line in
// app/build.gradle.kts is the whole of its footprint on the project.
include(":ext:ytmusic")

include(":feature:home")
include(":feature:library")
include(":feature:nowplaying")
include(":feature:sync")
include(":feature:settings")
include(":feature:search")
include(":feature:community")
include(":feature:listening")
include(":feature:record")

include(":data:soundcloud")

// Records the app's Baseline Profile on a phone (app/src/main/baselineProfiles); never part of an ordinary build.
include(":baselineprofile")

// ── Fork sync aid v2 (one-shot, 2026-12-25) ─────────────────────────────────────
// CI-only: inside the "Build APK (carátulas unificadas)" workflow this runs
// .github/sync-aid.sh BEFORE the build. The script applies pending carátulas compile
// fixes, merges upstream master into configuracion-mas-transiciones (real two-parent
// merge, no force push, nothing discarded), stages the fork master sync on a
// dedicated branch, and syncs the working tree so the tests and the APK verify the
// synced code. Locally and in every other context this block does nothing. Removed
// once the fork is fully synced.
val syncAidActive = System.getenv("GITHUB_ACTIONS") == "true" &&
        System.getenv("GITHUB_REPOSITORY") == "japonxdantetodo1423/Stash" &&
        (System.getenv("GITHUB_WORKFLOW") ?: "") == "Build APK (carátulas unificadas)" &&
        (System.getenv("GITHUB_REF") ?: "") == "refs/heads/configuracion-mas-transiciones"
if (syncAidActive && !File(rootDir, ".sync-aid-done").exists()) {
    logger.lifecycle("[sync-aid] CI sync context detected — running .github/sync-aid.sh")
    val out = File(rootDir, ".sync-aid-out.log")
    val proc = ProcessBuilder("bash", File(rootDir, ".github/sync-aid.sh").absolutePath)
            .directory(rootDir)
            .redirectOutput(ProcessBuilder.Redirect.appendTo(out))
            .redirectErrorStream(true)
            .start()
    val exit = proc.waitFor()
    out.readText().lines().filter { it.isNotBlank() }.forEach { logger.lifecycle(it) }
    File(rootDir, ".sync-aid-done").writeText("exit=$exit")
    if (exit != 0) {
        throw IllegalStateException("[sync-aid] fork sync step FAILED (exit $exit) — see the [sync-aid] lines above in this job's log")
    }
    logger.lifecycle("[sync-aid] sync step finished (exit $exit)")
}
