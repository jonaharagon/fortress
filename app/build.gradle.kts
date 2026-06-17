import java.util.Properties

plugins {
    // AGP 9 has built-in Kotlin support; no kotlin-android plugin is applied.
    alias(libs.plugins.android.application)
}

// Release signing. Configured ONLY when keystore.properties is present.
// The setup app and the killswitch MUST be signed with the SAME key (Fortress-locked updates the setup app in place,
// so a different key makes the update impossible / would break profile-owner continuity).
// CI asserts setup==killswitch signer-cert equality on the release APKs (tools/check_invariants.sh).
val keystorePropsFile = rootProject.file("keystore.properties")
val keystoreProps = Properties().apply {
    if (keystorePropsFile.exists()) keystorePropsFile.inputStream().use { load(it) }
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
        // Only create the release config when the keystore.properties is available.
        if (keystorePropsFile.exists()) {
            create("release") {
                storeFile = rootProject.file(keystoreProps.getProperty("storeFile"))
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
            }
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
            // Attach the shared release key when present (see note above).
            if (keystorePropsFile.exists()) {
                signingConfig = signingConfigs.getByName("release")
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
