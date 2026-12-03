plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "io.github.hrvbreath"
    compileSdk = 35

    defaultConfig {
        applicationId = "io.github.hrvbreath"
        minSdk = 29
        targetSdk = 35
        versionCode = 4
        versionName = "0.2.1"
    }

    // Fixed key for test builds, so a new APK installs over the old one.
    // Replace with a private key kept in GitHub Secrets before wider distribution.
    signingConfigs {
        create("test") {
            storeFile = rootProject.file("keystore/test-signing.jks")
            storePassword = "hrvbreath"
            keyAlias = "hrvbreath"
            keyPassword = "hrvbreath"
        }
    }

    buildTypes {
        getByName("debug") {
            signingConfig = signingConfigs.getByName("test")
        }
        getByName("release") {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("test")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }
}
