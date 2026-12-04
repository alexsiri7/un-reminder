import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.tasks.KotlinJvmCompile

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.hilt)
    alias(libs.plugins.ksp)
    alias(libs.plugins.sentry)
    alias(libs.plugins.paparazzi)
}

// Reads an environment variable via gradle's `providers` API so the lookup is
// tracked by the configuration cache (plain `System.getenv` is not tracked and
// can cause the cached value to be reused across CI builds). Also treats a
// blank/empty string as "unset" so `?:` style fallbacks actually fire when the
// env var exists but was exported as "".
fun envOrDefault(name: String, default: String): String =
    providers.environmentVariable(name).orNull
        ?.takeUnless { it.isBlank() }
        ?: default

android {
    namespace = "net.interstellarai.unreminder"
    // Compose BOM 2026.11 libraries require API 37.1 (a minor SDK level) to compile against.
    compileSdk {
        version = release(37) { minorApiLevel = 1 }
    }

    defaultConfig {
        applicationId = "net.interstellarai.unreminder"
        minSdk = 31
        targetSdk = 36
        versionCode = System.getenv("VERSION_CODE")?.toIntOrNull() ?: 1
        versionName = System.getenv("VERSION_NAME") ?: "0.1.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        val resolvedFeedbackUrl = envOrDefault(
            "FEEDBACK_ENDPOINT_URL",
            "https://feedback.alexsiri7.workers.dev/"
        )
        val resolvedSentryDsn = envOrDefault("SENTRY_DSN", "")
        println("[gradle] FEEDBACK_ENDPOINT_URL resolved at configuration: ${resolvedFeedbackUrl.take(60)}…")
        println("[gradle] SENTRY_DSN resolved at configuration: ${if (resolvedSentryDsn.isBlank()) "empty" else "set"}")
        val resolvedWorkerUrl = envOrDefault("WORKER_URL", "")
        val resolvedPlayCloudProjectNumber = envOrDefault("PLAY_CLOUD_PROJECT_NUMBER", "")

        println("[gradle] WORKER_URL resolved at configuration: ${if (resolvedWorkerUrl.isBlank()) "empty" else "set"}")
        println("[gradle] PLAY_CLOUD_PROJECT_NUMBER resolved at configuration: ${if (resolvedPlayCloudProjectNumber.isBlank()) "empty" else "set"}")

        buildConfigField(
            "String",
            "FEEDBACK_ENDPOINT_URL",
            "\"${resolvedFeedbackUrl}\""
        )
        buildConfigField(
            "String",
            "FEEDBACK_REPO",
            "\"alexsiri7/un-reminder\""
        )
        buildConfigField("String", "SENTRY_DSN", "\"${resolvedSentryDsn}\"")
        buildConfigField("String", "WORKER_URL", "\"${resolvedWorkerUrl}\"")
        buildConfigField("String", "PLAY_CLOUD_PROJECT_NUMBER", "\"${resolvedPlayCloudProjectNumber}\"")

    }

    signingConfigs {
        create("release") {
            val keystorePath = System.getenv("KEYSTORE_PATH")
            if (!keystorePath.isNullOrBlank()) {
                storeFile = file(keystorePath)
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = System.getenv("KEY_ALIAS")
                keyPassword = System.getenv("KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            signingConfig = signingConfigs.getByName("release")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            ndk {
                debugSymbolLevel = "FULL"
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        isCoreLibraryDesugaringEnabled = true
    }

    kotlin {
        jvmToolchain(21)
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    sourceSets {
        // Wire-format fixtures the Worker's tests also assert against; see WorkerTokenTest and RequestyProxyClientTest.
        getByName("test").resources.srcDir("../worker/test/fixtures")
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
        unitTests.isIncludeAndroidResources = true
        // Paparazzi's layoutlib ships a real android.util.Log with JNI natives that shadows the
        // mockable android.jar, so ordinary tests only pass if a screenshot test loaded those
        // natives first in the same JVM. Each Test task is its own JVM fork: debug runs
        // everything but the screenshot package with layoutlib excluded from its runtime
        // classpath (see below); release runs only the screenshot tests. The package name is
        // load-bearing for both filters.
        unitTests.all { test ->
            when (test.name) {
                "testDebugUnitTest" -> test.filter.excludeTestsMatching("net.interstellarai.unreminder.screenshot.*")
                "testReleaseUnitTest" -> test.filter.includeTestsMatching("net.interstellarai.unreminder.screenshot.*")
            }
        }
    }
}

// jvmToolchain(21) runs the Kotlin compiler on JDK 21 (required by Paparazzi 2.0.0-alpha04),
// but Android min-SDK 31 only supports up to JVM 17 bytecode. Override the target here.
tasks.withType<KotlinJvmCompile>().configureEach {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

// layoutlib (transitive via app.cash.paparazzi:paparazzi) is the only jar on the unit-test
// classpath that ships android.* framework classes; without it the mockable android.jar backs
// android.util.Log & co. The configuration is created lazily, hence matching{} over named().
configurations.matching { it.name == "debugUnitTestRuntimeClasspath" }.configureEach {
    exclude(group = "com.android.tools.layoutlib", module = "layoutlib")
}

val canUploadToSentry = envOrDefault("SENTRY_AUTH_TOKEN", "").isNotBlank()

sentry {
    autoInstallation { enabled.set(false) }
    tracingInstrumentation { enabled.set(false) }
    org.set("alex-siri")
    projectName.set("un-reminder")
    // Release builds are minified, so without the R8 mapping Sentry shows obfuscated frames (#231).
    includeProguardMapping.set(canUploadToSentry)
    includeSourceContext.set(true)
    autoUploadProguardMapping.set(canUploadToSentry)
    autoUploadSourceContext.set(canUploadToSentry)
    uploadNativeSymbols.set(false)
}

dependencies {
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.4")

    // Compose
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.material3)
    implementation(libs.compose.ui.tooling.preview)
    implementation(libs.compose.material.icons.extended)
    implementation(libs.activity.compose)
    // Pinned to 1.7.0+ to guard against NoSuchFieldError: fontWeightAdjustment on OEM Android 12 (see PR #155)
    implementation(libs.androidx.appcompat)
    implementation(libs.lifecycle.viewmodel.compose)
    implementation(libs.lifecycle.runtime.compose)
    implementation(libs.navigation.compose)
    debugImplementation(libs.compose.ui.tooling)
    debugImplementation(libs.compose.ui.test.manifest)

    // Room
    implementation(libs.room.runtime)
    implementation(libs.room.ktx)
    ksp(libs.room.compiler)

    // Hilt
    implementation(libs.hilt.android)
    ksp(libs.hilt.android.compiler)
    implementation(libs.hilt.navigation.compose)
    implementation(libs.hilt.work)
    ksp(libs.hilt.compiler)

    // WorkManager
    implementation(libs.work.runtime.ktx)

    // Home-screen widget
    implementation(libs.glance.appwidget)

    // OkHttp
    implementation(libs.okhttp)

    // Play Services Location (geofencing)
    implementation(libs.play.services.location)
    implementation(libs.play.app.update)
    implementation(libs.play.integrity)
    implementation(libs.osmdroid.android)

    // DataStore
    implementation(libs.androidx.datastore.preferences)

    // Sentry
    implementation(libs.sentry.android)

    // Coroutines
    implementation(libs.coroutines.android)
    implementation(libs.coroutines.play.services)

    // Testing
    testImplementation(libs.junit)
    testImplementation(libs.mockk)
    testImplementation(libs.coroutines.test)
    testImplementation(libs.room.testing)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
    testImplementation(libs.kotlin.test)
    testImplementation(libs.okhttp.mockwebserver)
    testImplementation(platform(libs.compose.bom))
    testImplementation(libs.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(platform(libs.compose.bom))
    androidTestImplementation(libs.compose.ui.test.junit4)
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}
