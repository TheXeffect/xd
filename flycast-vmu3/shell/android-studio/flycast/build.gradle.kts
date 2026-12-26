plugins {
    alias(libs.plugins.android.application)
}

fun gitVersionName(): String {
    return providers.exec {
        commandLine("git", "describe", "--tags", "--always")
    }.standardOutput.asText.get().trim()
}

android {
    namespace = "com.flycast.emulator"
    ndkVersion = "29.0.14206865"
    compileSdk {
        version = release(36) {
            minorApiLevel = 1
        }
    }

    defaultConfig {
        // XD Stage 2: own package id so XD installs alongside stock Flycast
        applicationId = "com.xue.xd"
        minSdk = 21
        targetSdk = 36
        versionCode = 30
        versionName = "XD-VMU3-v30"
        vectorDrawables.useSupportLibrary = true

        externalNativeBuild {
            cmake {
                arguments += "-DANDROID_ARM_MODE=arm"
                arguments += "-DSENTRY_UPLOAD_URL=" + (System.getenv("SENTRY_UPLOAD_URL") ?: "")
                arguments += "-DUSE_OPENMP=OFF"
                arguments += "-DANDROID_WEAK_API_DEFS=ON"
            }
        }

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        // XD Stage 1: build arm64-v8a only (AYN Thor is arm64; avoids a 4-ABI build in the sandbox)
        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    signingConfigs {
        // XD Stage 2: peppermini signing (same keystore as the XW/XC projects).
        // Password is supplied via the XD_KS_PASS environment variable at build time;
        // it is never written into this file or any log.
        create("xd") {
            storeFile = file(System.getenv("XD_KS_FILE") ?: "/home/hatch/workspace/android-ai-agent/peppermini.keystore")
            storePassword = System.getenv("XD_KS_PASS")
            keyAlias = "peppermini"
            keyPassword = System.getenv("XD_KS_PASS")
        }
        getByName("debug") {
            storeFile = file("../debug.keystore")
        }
        create("release") {
            storeFile = file("../playstore.jks")
            storePassword = System.getenv("ANDROID_KEYSTORE_PASSWORD")
            keyAlias = "uploadkey"
            keyPassword = System.getenv("ANDROID_KEYSTORE_PASSWORD")
        }
    }

    buildTypes {
        // XD Stage 2/3 deliverable is built as assembleDebug but signed with peppermini
        getByName("debug") {
            signingConfig = signingConfigs.getByName("xd")
        }
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = signingConfigs.getByName("release")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    externalNativeBuild {
        cmake {
            path = file("../../../CMakeLists.txt")
            version = "3.22.1"
        }
    }
    packaging {
        jniLibs {
            // not used
            excludes += "lib/*/libz.so"
            // This is necessary for libadrenotools custom driver loading
            useLegacyPackaging = true
        }
        resources {
            excludes += "META-INF/DEPENDENCIES"
        }
    }
}

dependencies {
    implementation(libs.appcompat)
    implementation(libs.commons.lang3)
    implementation(libs.httpclient5)
    implementation(libs.slf4j.android)
    implementation(fileTree("libs") { include("*.aar", "*.jar") })
    implementation(libs.documentfile)
    testImplementation(libs.junit)
    androidTestImplementation(libs.espresso.core)
    androidTestImplementation(libs.ext.junit)
}