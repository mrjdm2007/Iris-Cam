plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.example.videocam"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.iris.cam"
        minSdk = 29
        targetSdk = 34
        // Each GitHub build gets a higher number, which is what the in-app update check compares.
        val run = System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull()
        versionCode = if (run != null) 1000 + run else 26
        versionName = if (run != null) "2.6.$run" else "2.6-v26"
        // "owner/repo" to check for updates; set automatically on GitHub, or use -PirisRepo=owner/repo
        resValue("string", "update_repo", (project.findProperty("irisRepo") as String?) ?: System.getenv("GITHUB_REPOSITORY") ?: "")
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") } // phones only: smaller APK
    }

    // Optional real signing: set IRIS_KEYSTORE (path), IRIS_KEYSTORE_PASSWORD, IRIS_KEY_ALIAS, IRIS_KEY_PASSWORD.
    // Without them the release APK is signed with the debug key so it still installs.
    val irisKeystore = System.getenv("IRIS_KEYSTORE")
    signingConfigs {
        if (irisKeystore != null) {
            create("iris") {
                storeFile = file(irisKeystore)
                storePassword = System.getenv("IRIS_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("IRIS_KEY_ALIAS")
                keyPassword = System.getenv("IRIS_KEY_PASSWORD")
            }
        }
    }
    buildTypes {
        release {
            isDebuggable = false
            isJniDebuggable = false
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("iris") ?: signingConfigs.getByName("debug")
        }
        debug {
            isDebuggable = true
            applicationIdSuffix = ".debug"
        }
    }
    lint {
        checkReleaseBuilds = false
    }
    androidResources {
        noCompress += listOf("tflite") // big models are read straight from the APK, no unzip step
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
}


dependencies {
    implementation("androidx.exifinterface:exifinterface:1.3.7")
    implementation("com.google.mlkit:image-labeling:17.0.9")
    implementation("com.google.android.material:material:1.12.0")
    implementation("com.google.android.gms:play-services-mlkit-subject-segmentation:16.0.0-beta1")
    implementation("com.google.mlkit:segmentation-selfie:16.0.0-beta6")
    implementation("com.google.mlkit:face-detection:16.1.7")
    implementation("com.google.ai.edge.litert:litert:2.1.0")
}

base {
    archivesName.set("IrisCam")
}
