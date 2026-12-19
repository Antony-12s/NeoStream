import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// ---- Version: single source of truth in <root>/version.properties ----
val versionProps = Properties().apply {
    val f = rootProject.file("version.properties")
    if (f.isFile) f.inputStream().use { load(it) }
}
val neoVersionMajor = versionProps.getProperty("VERSION_MAJOR", "1").trim().toInt()
val neoVersionMinor = versionProps.getProperty("VERSION_MINOR", "0").trim().toInt()
val neoVersionPatch = versionProps.getProperty("VERSION_PATCH", "0").trim().toInt()
val neoVersionName = "$neoVersionMajor.$neoVersionMinor.$neoVersionPatch"
val neoVersionCode = versionProps.getProperty("VERSION_CODE")?.trim()?.toIntOrNull()
    ?: (neoVersionMajor * 10000 + neoVersionMinor * 100 + neoVersionPatch)

// ---- Release signing: <root>/keystore.properties (git-ignored) ----
val keystoreProps = Properties().apply {
    val f = rootProject.file("keystore.properties")
    if (f.isFile) f.inputStream().use { load(it) }
}
val hasReleaseKeystore = keystoreProps.getProperty("storeFile")
    ?.let { rootProject.file(it).isFile } == true

android {
    namespace = "com.neostream.app"
    compileSdk = 35
    buildToolsVersion = "35.0.0"

    defaultConfig {
        applicationId = "com.neostream.app"
        minSdk = 26
        // targetSdk = 28 is intentional for Micro-Firefox LD_PRELOAD execution
        // compatibility across Android 11 (Geely EX5 / User 11) and Android 13.
        @Suppress("ExpiredTargetSdkVersion")
        targetSdk = 28
        versionCode = neoVersionCode
        versionName = neoVersionName

        // In-App Updater (GitHub Releases, plain HTTPS 443 from the app process only).
        buildConfigField("String", "UPDATE_GITHUB_REPO", "\"iearthmaster98/NeoStream-Releases\"")

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    signingConfigs {
        if (hasReleaseKeystore) {
            create("release") {
                storeFile = rootProject.file(keystoreProps.getProperty("storeFile"))
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
                enableV1Signing = true
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        release {
            // Keep code/JNI/reflection/extractNativeLibs/noCompress identical to the tested debug build.
            isMinifyEnabled = false
            isShrinkResources = false
            if (hasReleaseKeystore) {
                signingConfig = signingConfigs.getByName("release")
            } else {
                logger.warn("NeoStream: keystore.properties not found -> release APK will be UNSIGNED.")
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        debug {
            applicationIdSuffix = ".test"
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        viewBinding = true
        buildConfig = true
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
            // Preserve pre-stripped glibc ARM64 LD_PRELOAD shim without requiring NDK strip
            keepDebugSymbols += "**/libneostream_*.so"
        }
    }

    androidResources {
        noCompress += listOf("xz", "tgz", "gz")
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    lint {
        disable += listOf("ExpiredTargetSdkVersion")
    }

    // Output names: NeoStream-v1.0.0.apk (release) / NeoStream-v1.0.0-debug.apk (debug).
    applicationVariants.all {
        val variant = this
        outputs.all {
            val suffix = if (variant.buildType.name == "release") "" else "-${variant.buildType.name}"
            (this as com.android.build.gradle.internal.api.BaseVariantOutputImpl).outputFileName =
                "NeoStream-v${variant.versionName}$suffix.apk"
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.cardview:cardview:1.0.0")
    implementation("androidx.media:media:1.7.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.6")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("org.apache.commons:commons-compress:1.27.1")
    implementation("org.tukaani:xz:1.10")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
