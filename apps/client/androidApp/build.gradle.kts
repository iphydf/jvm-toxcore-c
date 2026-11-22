plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

// Timings record this commit with each measurement.
val commit =
    providers
        .exec { commandLine("git", "describe", "--always", "--dirty", "--abbrev=8") }
        .standardOutput.asText
        .get()
        .trim()

android {
    namespace = "chat.tox.ktox"
    compileSdk = 37

    buildFeatures.buildConfig = true

    defaultConfig {
        applicationId = "chat.tox.ktox"
        minSdk = 29
        targetSdk = 36
        versionCode = 1
        versionName = "0.0.1"
        buildConfigField("String", "COMMIT", "\"$commit\"")
        // `native/build.sh` builds these by default.
        ndk.abiFilters += listOf("arm64-v8a", "x86_64")
    }

    // `native/build.sh android` puts `libtox4j-c.so` here.
    sourceSets["main"].jniLibs.directories.add("../native/out/android")

    // Robolectric needs the app's manifest and resources.
    testOptions.unitTests.isIncludeAndroidResources = true

    buildTypes {
        // A release build for measurements, as debuggable builds are slower. We sign it with the debug key so it can
        // replace a debug build and keep its data.
        create("profileable") {
            initWith(getByName("release"))
            signingConfig = signingConfigs.getByName("debug")
        }
    }
}

kotlin {
    jvmToolchain(21)
}

dependencies {
    implementation(project(":shared"))
    implementation(libs.activity.compose)
    implementation(libs.sqlcipher)
    implementation(libs.sqlite.framework)
    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
}
