import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.ksp)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.kotlin.parcelize)
}

android {
    namespace = "mobile.racemaster"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "mobile.racemaster"
        minSdk = 26
        targetSdk = 37
        versionCode = 36
        versionName = "0.0.36"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    // Release signing comes from a git-ignored keystore.properties at the repo root (storeFile,
    // storePassword, keyAlias, keyPassword), so no secret is ever in the repo. Without that file the
    // release build is simply left unsigned (Android refuses to install it) and the publish script
    // says so; it is never silently signed with the debug key. See docs/release-signing.md.
    val keystoreProps = Properties().apply {
        val f = rootProject.file("keystore.properties")
        if (f.exists()) f.inputStream().use { load(it) }
    }
    val releaseSigning = if (keystoreProps.getProperty("storeFile") != null) {
        signingConfigs.create("release") {
            storeFile = rootProject.file(keystoreProps.getProperty("storeFile"))
            storePassword = keystoreProps.getProperty("storePassword")
            keyAlias = keystoreProps.getProperty("keyAlias")
            keyPassword = keystoreProps.getProperty("keyPassword")
        }
    } else null

    buildTypes {
        release {
            signingConfig = releaseSigning
            optimization {
                enable = false
            }
            // Never resolves to a real address outside dev — matches the empty defaults in
            // defaultConfig below, so a release build never carries live-looking placeholder
            // credentials even though the field itself must exist to compile either variant.
            buildConfigField("String", "DEV_SERVER_URL", "\"\"")
            buildConfigField("String", "DEV_SERVER_USERNAME", "\"\"")
            buildConfigField("String", "DEV_SERVER_PASSWORD", "\"\"")
        }
        debug {
            // A different package from release (mobile.racemaster), so both builds install side by
            // side on one phone: a debug-signed APK can never update a release-signed one (Android
            // refuses a different signing key), so each build type updates only to its own kind
            // (appupdate/). Debug has its own orange launcher icon and "(debug)" label (src/debug/res).
            applicationIdSuffix = ".debug"
            // Lets a fresh debug install's Setup Server screen self-populate against the local
            // dev server (see scripts/dev-server.sh) instead of typing these in by hand every
            // time — only ever used as a fallback when nothing's been saved yet (see
            // MuleServerSetupScreen), so an existing real login is never overwritten.
            buildConfigField("String", "DEV_SERVER_URL", "\"http://127.0.0.1:3000\"")
            buildConfigField("String", "DEV_SERVER_USERNAME", "\"mobiletest\"")
            buildConfigField("String", "DEV_SERVER_PASSWORD", "\"test1234\"")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    buildFeatures {
        compose = true
        buildConfig = true
        aidl = true
    }
}

// One-click convenience for local manual testing (see scripts/dev-server.sh's own doc):
// starts the local racemaster server if it isn't already running and points every connected
// device's "localhost" at it via `adb reverse`. Shows up in Android Studio's Gradle tool
// window under Tasks/other, and can be added as a Run Configuration's "before launch" step.
tasks.register<Exec>("devServer") {
    group = "other"
    description = "Start the local racemaster server and adb reverse it to every connected device"
    commandLine("bash", "${rootDir}/scripts/dev-server.sh")
}

// It's detached from devServer's own Exec process (see scripts/dev-server.sh), so it keeps
// running across builds/IDE restarts on its own — this is the one-click way to kill it again.
tasks.register<Exec>("stopDevServer") {
    group = "other"
    description = "Stop the local racemaster server started by devServer"
    commandLine("bash", "${rootDir}/scripts/stop-dev-server.sh")
}

// Wired into every debug build/install and every debug instrumented-test run (both go through
// these variant preBuild tasks) so "Run" and "connectedDebugAndroidTest" from Android Studio or
// the command line always have a reachable local server and adb-reversed devices first — no
// separate `./gradlew devServer` step to remember each session. Left off preDebugUnitTestBuild
// since JVM unit tests don't touch a real device or network.
tasks.configureEach {
    if (name == "preDebugBuild" || name == "preDebugAndroidTestBuild") {
        dependsOn("devServer")
    }
}

// Builds the debug APK and drops it where the racemaster web app's own static-file fallback
// already serves it from (see server.js's "Static file serving" section — any file under its
// ROOT is servable with no route of its own needed) — the sidebar's "Download APK" link (see
// index.html's "Mobile App" nav section) always points at this same stable filename, so a
// re-run of this task is all a new field-test build needs, no link/URL to update elsewhere.
// Debug-signed deliberately, not release — see TODO.md/session notes for why: swapping to a
// release-signed build later means testers uninstall once (different signing key = different
// app to Android), a one-time cost worth paying only once real Play submission is imminent.
tasks.register<Copy>("publishApkToWebApp") {
    group = "other"
    description = "Build the debug APK and publish it for download from the racemaster web app"
    dependsOn("assembleDebug")
    from(layout.buildDirectory.file("outputs/apk/debug/app-debug.apk"))
    into("${System.getProperty("user.home")}/racemaster/downloads")
    rename { "racemaster-mobile-debug.apk" }
}

dependencies {
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.material3)
    // material3 does not pull this in on its own — Icons.Filled.* (and the materialIcon/
    // materialPath builder DSL mobile.racemaster.ui.icons.ExtraIcons.kt reuses) live here, not in
    // material3 itself. This is the small "core" artifact (~100 commonly-used icons, a couple MB)
    // — see ExtraIcons.kt's own doc for why material-icons-extended (thousands of icons, ~85MB
    // uncompressed) was dropped in favor of hand-copying the handful this app actually draws.
    implementation(libs.androidx.compose.material.icons.core)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.core.splashscreen)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.ktor.client.core)
    implementation(libs.ktor.client.okhttp)
    implementation(libs.ktor.client.content.negotiation)
    implementation(libs.ktor.serialization.kotlinx.json)
    implementation(libs.ktor.server.core)
    implementation(libs.ktor.server.cio)
    implementation(libs.ktor.server.content.negotiation)
    implementation(libs.kable.core)
    // Only needed explicitly for BleHardwareService's own manual KableInitializer().create()
    // call (see its own doc) — otherwise just a transitive dependency of kable-core.
    implementation(libs.androidx.startup.runtime)
    // Same reason, one library down: kable-core depends on this internally (its own
    // broadcastReceiverFlow, used to watch Bluetooth-adapter-state broadcasts) without exposing
    // it as an `api` dependency, so it isn't on this module's compile classpath by default —
    // needed explicitly for BleHardwareService's matching TuulboxCoroutinesInitializer().create()
    // call (see its own doc). compileOnly, not implementation: it's already on the runtime
    // classpath via kable-core's own transitive pull, and an `implementation` declaration here
    // resolves a second, differently-classified variant of the same artifact (observed live as
    // "Namespace 'com.juul.tuulbox.coroutines' is used in multiple modules and/or libraries:
    // com.juul.tuulbox:coroutines-android:8.1.0, com.juul.tuulbox:coroutines-android-debug:8.1.0"
    // — a manifest-merge failure) — this only needs the type visible at compile time, not a
    // second copy packaged.
    compileOnly(libs.tuulbox.coroutines.android)
    ksp(libs.androidx.room.compiler)
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.room.testing)
    androidTestImplementation(libs.kotlinx.coroutines.test)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
    debugImplementation(libs.androidx.compose.ui.tooling)
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}