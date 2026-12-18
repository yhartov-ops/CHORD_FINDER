plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.chordfinder.app"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.chordfinder.app"
        minSdk = 24
        targetSdk = 34
        // The GitHub build number: every build is a newer version, shown in Settings
        val build = (System.getenv("GITHUB_RUN_NUMBER") ?: "1").toInt()
        versionCode = build
        versionName = "1.$build"
    }

    // The fixed signing key from the build (repository secret SIGNING_KEY, written to a file by the
    // workflow). With it every build is signed the same way, so updates install over the old version.
    val ciKeystore = System.getenv("SIGNING_KEYSTORE")?.let { file(it) }?.takeIf { it.exists() }
    signingConfigs {
        if (ciKeystore != null) create("fixed") {
            storeFile = ciKeystore
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        debug {
            if (ciKeystore != null) signingConfig = signingConfigs.getByName("fixed")
        }
        release {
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
}
