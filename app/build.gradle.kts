plugins {
    // AGP 9 has built-in Kotlin support; no kotlin-android plugin is applied.
    alias(libs.plugins.android.application)
}

android {
    namespace = "dev.jonaharagon.fortress"
    compileSdk = 36

    defaultConfig {
        applicationId = "dev.jonaharagon.fortress"
        // minSdk 31 (not 30): a profile owner on Android 12+ is platform-barred from granting
        // sensors-related runtime permissions (CAMERA, RECORD_AUDIO, location, BODY_SENSORS, etc.)
        minSdk = 31
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
    }

    signingConfigs {
        // Release key from the environment; the release workflow loads it from 1Password and pins its
        // certificate. Fortress and Fortress-locked MUST be signed with the SAME key: Fortress-locked
        // updates Fortress in place, so a different key would break profile-owner continuity.
        // Without ANDROID_KEYSTORE_PATH the release APK is left unsigned.
        create("release") {
            val keystorePath = System.getenv("ANDROID_KEYSTORE_PATH")
            if (!keystorePath.isNullOrBlank()) {
                storeFile = file(keystorePath)
                storePassword = System.getenv("ANDROID_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("ANDROID_KEY_ALIAS")
                keyPassword = System.getenv("ANDROID_KEY_PASSWORD")
            }
            enableV3Signing = true
        }
    }

    buildTypes {
        debug {
            // Keeps debug builds from ever becoming the real profile owner on a daily device.
            applicationIdSuffix = ".debug"
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            // Attach the release key when present (see note above).
            signingConfigs.getByName("release").takeIf { it.storeFile?.exists() == true }?.let {
                signingConfig = it
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    // Strictest sensible static analysis for a security-first DPC. checkAllWarnings surfaces every
    // check; warningsAsErrors + abortOnError make CI fail loud. Every Android security/correctness
    // check we rely on is pinned to fatal so it can never be silently downgraded.
    lint {
        checkAllWarnings = true
        warningsAsErrors = true
        abortOnError = true
        checkReleaseBuilds = true
        explainIssues = true
        textReport = true
        showAll = true
        lintConfig = file("lint.xml")
        fatal += setOf(
            // Exported-component / IPC surface
            "ExportedReceiver", "ExportedService", "ExportedContentProvider",
            "UnsafeProtectedBroadcastReceiver", "GrantAllUris",
            // PendingIntent / intent-launch hardening
            "UnsafeIntentLaunch", "MutableImplicitPendingIntent", "UnspecifiedImmutableFlag",
            // Storage / crypto / TLS
            "WorldReadableFiles", "WorldWriteableFiles", "SecureRandom", "TrustAllX509TrustManager",
            // Correctness gates that are security-relevant
            "MissingPermission", "WrongConstant", "NewApi",
        )
    }
}

// Fail-loud because we must bundle the release Freighter APK with this app. It lives at src/release/assets/freighter.apk.
tasks.matching { it.name == "mergeReleaseAssets" }.configureEach {
    doFirst {
        val freighterAsset = file("src/release/assets/freighter.apk")
        require(freighterAsset.isFile && freighterAsset.length() > 0L) {
            "Release build is missing the bundled Freighter asset at ${freighterAsset.path}. Build Freighter's " +
                "release APK and copy it there (CI does this) before assembling the Fortress release."
        }
    }
}
