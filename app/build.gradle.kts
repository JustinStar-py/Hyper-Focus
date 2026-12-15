import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "ir.night.guard"
    compileSdk = 36

    defaultConfig {
        applicationId = "io.github.justinstar_py.focus"
        minSdk = 29
        targetSdk = 36
        versionCode = 18
        versionName = "0.3.8-beta"
    }

    testOptions { unitTests.isIncludeAndroidResources = true }

    androidResources {
        localeFilters += listOf("fa", "en")
    }

    buildFeatures {
        aidl = false
        buildConfig = false
        renderScript = false
        resValues = false
        shaders = false
        viewBinding = false
    }

    lint {
        checkReleaseBuilds = false
        abortOnError = false
        htmlReport = true
        sarifReport = true
    }

    // Fixed release keystore (env-based): set RELEASE_KEYSTORE_FILE (+ PASSWORD / ALIAS /
    // KEY_PASSWORD) in CI to sign release builds with the same key every time, so updates
    // install over the old build. Without them the release build stays unsigned and
    // debug builds are unaffected.
    val releaseKeystoreFile = System.getenv("RELEASE_KEYSTORE_FILE")
    if (releaseKeystoreFile != null) {
        signingConfigs {
            create("release") {
                storeFile = file(releaseKeystoreFile)
                storePassword = System.getenv("RELEASE_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("RELEASE_KEY_ALIAS")
                keyPassword = System.getenv("RELEASE_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            if (releaseKeystoreFile != null) {
                signingConfig = signingConfigs.getByName("release")
            }
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        debug {
            isDebuggable = true
            isMinifyEnabled = false
        }
    }

    packaging {
        resources {
            excludes += setOf(
                "META-INF/*.kotlin_module",
                "META-INF/LICENSE*",
                "META-INF/NOTICE*",
                "DebugProbesKt.bin",
                "kotlin-tooling-metadata.json"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    // Pure Kotlin app: no native libraries, Rust, JNI, NDK, or external UI frameworks required.
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.14.1")
}
