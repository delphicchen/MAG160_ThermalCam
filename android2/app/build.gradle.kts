plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.magnity.viewer"
    compileSdk = 35

    defaultConfig {
        // own domain (delphicchen.github.io), not the vendor's: com.magnity.viewer up to 2.13.3.
        // Code keeps the com.magnity.viewer namespace — only the installed id changed.
        applicationId = "io.github.delphicchen.openthermal"
        minSdk = 29
        targetSdk = 35
        versionCode = 79
        versionName = "2.16.1-test1"
        ndk { abiFilters += "arm64-v8a" }
        externalNativeBuild {
            cmake { arguments += listOf("-DANDROID_STL=c++_shared") }
        }
    }

    ndkVersion = "27.0.12077973"
    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    androidResources {
        // ncnn model weights must not be compressed — they are mmap'd from the APK.
        // "so": native libs stored as-is although extracted at install (useLegacyPackaging
        // below would deflate them) — the 7z'd test APK stays under the 30 MB upload limit
        noCompress += listOf("param", "bin", "tflite", "so")
    }

    defaultConfig.manifestPlaceholders["appLabel"] = "MagViewer"

    // Snapdragon NPU (PLAN_NPU_SR.md, stage 2): Qualcomm's QAIRT libraries and the SR models
    // compiled ahead of time per SoC, made by tools/qnn_prepare.py into app/qnn/ — never
    // committed (Qualcomm AI Stack License: object code inside an application only). Without
    // that directory the app builds as before, with no Snapdragon NPU.
    sourceSets["main"].jniLibs.srcDir("qnn/jniLibs")
    sourceSets["main"].assets.srcDir("qnn/assets")

    // Release key: kept out of the repo. ~/.gradle/gradle.properties holds
    //   OPENTHERMAL_STORE_FILE / OPENTHERMAL_STORE_PASSWORD / OPENTHERMAL_KEY_ALIAS /
    //   OPENTHERMAL_KEY_PASSWORD; without them assembleRelease gives an unsigned APK.
    val releaseKey = providers.gradleProperty("OPENTHERMAL_STORE_FILE").orNull
    signingConfigs {
        if (releaseKey != null) create("release") {
            storeFile = file(releaseKey)
            storePassword = providers.gradleProperty("OPENTHERMAL_STORE_PASSWORD").get()
            keyAlias = providers.gradleProperty("OPENTHERMAL_KEY_ALIAS").get()
            keyPassword = providers.gradleProperty("OPENTHERMAL_KEY_PASSWORD").get()
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            if (releaseKey != null) signingConfig = signingConfigs.getByName("release")
        }
        // Side-by-side test build: own application id, so it installs next to the stable
        // app (separate settings and model dir) and is labelled "MagViewer β".
        create("beta") {
            initWith(getByName("debug"))
            applicationIdSuffix = ".beta"
            versionNameSuffix = "-beta"
            manifestPlaceholders["appLabel"] = "MagViewer β"
            matchingFallbacks += listOf("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
        // LiteRT 2.4.1 (NPU probe) is built with Kotlin 2.4; ours is 2.0 — we only call its
        // plain methods / enums, which read fine without the metadata version check
        freeCompilerArgs += "-Xskip-metadata-version-check"
    }
    buildFeatures { compose = true }
    packaging {
        // the AC020 SDK ships its own libc++_shared (older NDK); ours from CMake wins
        jniLibs.pickFirsts += "**/libc++_shared.so"
        // both InfiRay SDKs (AC020, IRUVC) ship an LLVM OpenMP runtime; one copy is packaged
        jniLibs.pickFirsts += "**/libomp.so"
        // Huawei NPU runtime inside the AC020 AAR: no other library links or names it
        // (readelf DT_NEEDED + strings) — 2.5 MB. libopencv_java4 / libMNN* must stay:
        // libAC020sdk.so lists them as DT_NEEDED.
        jniLibs.excludes += listOf("**/libcpucl.so", "**/libhcl.so")
        // the Guide (MobIR) and AC020 AARs both ship a libyuv.so; either copy exports what
        // the other's users import (checked with nm), so one is packaged
        jniLibs.pickFirsts += "**/libyuv.so"
        // LiteRT finds the MediaTek NPU dispatch / compiler plugin by listing a directory
        // (Environment DispatchLibraryDir): the .so files must be extracted at install
        // (PLAN_NPU_SR.md)
        jniLibs.useLegacyPackaging = true
        // Qualcomm's libraries go in as shipped: the Hexagon (DSP) skeletons are not ARM code
        // and are not to be stripped, nor are the others altered
        jniLibs.keepDebugSymbols += listOf("**/libQnn*.so", "**/libqc_litert_dispatch.so")
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.10.01")
    implementation(composeBom)
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.core:core-ktx:1.15.0")
    // visible-camera fusion: phone camera luma stream via CameraX ImageAnalysis
    implementation("androidx.camera:camera-core:1.4.1")
    implementation("androidx.camera:camera-camera2:1.4.1")
    implementation("androidx.camera:camera-lifecycle:1.4.1")
    // InfiRay Tiny2C (AC020 UVC) — vendor SDK 1.1.5 from Tiny-2C/SDK/Android/sdk/
    implementation(files("libs/ac020/libAC020sdk_USB_IR_UVC_1.1.5.aar",
                         "libs/ac020/libcommon_1.2.0_2409191614.aar",
                         "libs/ac020/libirutils_1.2.1.aar"))
    // InfiRay Tiny1C / Tiny1B (IRUVC) — vendor SDK 1.4.2 from Tiny1C-SDK.zip
    implementation(files("libs/iruvc/libusbirsdk_1.4.2_2407111936_standard.aar"))
    // Guide Sensmart MobIR 2S / 2T (ZX05A) — zm04c AAR from the ZM11A Android SDK 1.5.0.6
    implementation(files("libs/guide/zm04c_v2.0.24_20251114_release.aar"))
    // NPU probe (PLAN_NPU_SR.md): LiteRT CompiledModel + the MediaTek NeuroPilot runtime
    // (dispatch + on-device compiler plugin; it uses the phone's own NeuroPilot libraries)
    implementation("com.google.ai.edge.litert:litert:2.4.1")
    implementation("com.google.ai.edge.litert:litert-npu-runtime-mediatek:2.4.1")
}
