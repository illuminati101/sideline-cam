plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.clawmedia.sidelinecam"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.clawmedia.sidelinecam"
        minSdk = 29 // Android 10+
        targetSdk = 35
        // Each GitHub build gets a higher number, so new APKs install as updates.
        val buildNumber = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 1
        versionCode = buildNumber
        versionName = "1.0.$buildNumber"
    }

    // One fixed key so every build from GitHub installs over the previous one.
    // This app is only sideloaded onto your own phone, never published.
    signingConfigs {
        create("sideline") {
            storeFile = file("sideline.keystore")
            storePassword = "sidelinecam"
            keyAlias = "sideline"
            keyPassword = "sidelinecam"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("sideline")
        }
        debug {
            signingConfig = signingConfigs.getByName("sideline")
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

dependencies {
    val camerax = "1.4.1"
    implementation("androidx.camera:camera-core:$camerax")
    implementation("androidx.camera:camera-camera2:$camerax")
    implementation("androidx.camera:camera-lifecycle:$camerax")
    implementation("androidx.camera:camera-video:$camerax")
    implementation("androidx.camera:camera-view:$camerax")

    implementation("androidx.annotation:annotation-experimental:1.4.1")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.lifecycle:lifecycle-service:2.8.7")
}
