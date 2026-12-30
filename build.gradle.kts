import java.net.URL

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

// ─── CI aid del fork (quitar cuando se adopten los workflows del upstream) ─────
// El fork no puede editar .github/workflows (el token de integración no tiene
// permiso "workflows"), así que la pre-descarga de los jars de Robolectric que
// upstream añadió a tests.yml (2db87933 + de64c11b, 2026-12-18) nunca llegó
// aquí. Robolectric entonces descarga sus jars de Android a mitad de test,
// después de que Conscrypt pasa a ser el proveedor TLS de la JVM, y los tests
// del módulo fallan con un Maven Central caprichoso (429/TLS) — exactamente el
// fallo del job "All module unit tests" en 4e450041 (runs 51743095039 y
// 51743101709, 2026-12-25), la primera vez que el suite completo terminó desde
// el merge. Tres ayudantes que NUNCA pueden romper el build:
//  1) :fetchRobolectricJars — pre-siembra ~/.m2 con los jars de Robolectric
//     4.13 antes de cualquier task Test; todo fallo se traga: en el peor caso
//     Robolectric los descarga él mismo, igual que siempre.
//  2) Un Test listener que escribe cada test fallido en $GITHUB_STEP_SUMMARY
//     (tab Summary del run, sin necesidad de logs autenticados).
//  3) El mismo listener emite ::error:: con los tests fallidos: GitHub los
//     convierte en anotaciones del check-run (caps: 10 por paso), visibles en
//     la página pública del job incluso sin sesión.

val robolectricJarVersions = listOf(
    "8.0.0_r4-robolectric-r1-i6",
    "8.1.0-robolectric-4611349-i6",
    "13-robolectric-9030017-i6",
    "14-robolectric-10818077-i6",
)

tasks.register("fetchRobolectricJars") {
    group = "verification"
    description = "Pre-siembra los jars de Android de Robolectric 4.13 en ~/.m2 (fail-open; ayuda de CI solo del fork)"
    doLast {
        val repo = File(System.getProperty("user.home"), ".m2/repository/org/robolectric/android-all-instrumented")
        for (version in robolectricJarVersions) {
            val jarFile = File(repo, "$version/android-all-instrumented-$version.jar")
            if (jarFile.exists() && jarFile.length() > 10_000_000) continue
            runCatching {
                val url = "https://repo1.maven.org/maven2/org/robolectric/android-all-instrumented/$version/android-all-instrumented-$version.jar"
                val tmp = File.createTempFile("robolectric-jar-", ".part")
                tmp.deleteOnExit()
                var lastError: Exception? = null
                for (attempt in 1..3) {
                    try {
                        val connection = URL(url).openConnection() as java.net.HttpURLConnection
                        connection.connectTimeout = 20_000
                        connection.readTimeout = 120_000
                        connection.instanceFollowRedirects = true
                        connection.getInputStream().use { input ->
                            tmp.outputStream().use { output -> input.copyTo(output, 1 shl 20) }
                        }
                        if (tmp.length() > 10_000_000) {
                            jarFile.parentFile.mkdirs()
                            if (jarFile.exists()) jarFile.delete()
                            if (tmp.renameTo(jarFile)) {
                                lastError = null
                            } else {
                                lastError = IllegalStateException("no se pudo mover el jar a ~/.m2")
                            }
                            break
                        }
                        lastError = IllegalStateException("jar demasiado pequeño: ${tmp.length()} bytes")
                    } catch (e: Exception) {
                        lastError = e
                        Thread.sleep(3_000L * attempt)
                    }
                }
                lastError?.let {
                    logger.warn("fetchRobolectricJars: $version no pre-sembrado (${it.message}) — Robolectric lo descargará él mismo")
                }
            }.onFailure {
                logger.warn("fetchRobolectricJars: pre-siembra omitida ($it) — Robolectric descargará los jars él mismo")
            }
        }
    }
}

val failureSummaryListener = object : TestListener {
    private val lock = Any()
    private var errorLines = 0
    private var suiteLines = 0
    private fun summaryFile(): File? = System.getenv("GITHUB_STEP_SUMMARY")?.let { File(it) }
    override fun beforeSuite(suite: TestDescriptor) {}
    override fun beforeTest(test: TestDescriptor) {}
    override fun afterTest(test: TestDescriptor, result: TestResult) {
        if (result.resultType != TestResult.ResultType.FAILURE) return
        val message = (result.exception?.message ?: "").lineSequence().firstOrNull()?.take(200) ?: ""
        val summary = "FAILED `${test.className}` > `${test.name}`" + (if (message.isEmpty()) "" else " — `$message`")
        val plain = "FAILED ${test.className} > ${test.name}" + (if (message.isEmpty()) "" else " — $message")
        synchronized(lock) {
            runCatching { summaryFile()?.appendText("- $summary\n") }
            if (errorLines < 6) {
                errorLines++
                println("::error::$plain")
            }
        }
    }
    override fun afterSuite(suite: TestDescriptor, result: TestResult) {
        if (suite.parent != null || result.resultType != TestResult.ResultType.FAILURE) return
        val line = "SUITE ${suite.displayName}: ${result.failedTestCount} fallidos de ${result.testCount} tests"
        synchronized(lock) {
            runCatching { summaryFile()?.appendText("\nSUITE `${suite.displayName}`: ${result.failedTestCount} fallidos de ${result.testCount}.\n") }
            if (suiteLines < 4) {
                suiteLines++
                println("::error::$line")
            }
        }
    }
}

subprojects {
    tasks.withType(Test::class.java).configureEach {
        dependsOn(rootProject.tasks.named("fetchRobolectricJars"))
        addTestListener(failureSummaryListener)
    }
}
