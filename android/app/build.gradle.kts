plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "mx.xcv.bifrost"
    compileSdk = 35

    defaultConfig {
        applicationId = "mx.xcv.bifrost"
        minSdk = 26
        targetSdk = 35
        versionCode = 167
        versionName = "1.36.31-spike2"
    }

    // Dedicated signing key, kept in the agent's persistent config (never
    // in git). The default debug keystore lives outside the persistent
    // home and was lost once to a VM replacement, which made Android
    // refuse updates ("App not installed"); this key makes every build
    // update-compatible forever. Password read from the file next to it.
    signingConfigs {
        create("bifrost") {
            // CI provides the same key through the environment (the
            // keystore is decoded from a repository secret); local
            // builds use the persistent file below.
            val envStore = System.getenv("BIFROST_KEYSTORE_PATH")
            if (envStore != null) {
                storeFile = File(envStore)
                storePassword = System.getenv("BIFROST_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("BIFROST_KEY_ALIAS") ?: "bifrost"
                keyPassword = System.getenv("BIFROST_KEY_PASSWORD") ?: storePassword
            } else {
                // Absolute path on purpose: the build runs as root, whose
                // user.home is not the persistent home directory.
                val dir = File("/home/hatch/.config/bifrost-signing")
                storeFile = File(dir, "bifrost.keystore")
                storePassword = File(dir, "password").readText().trim()
                keyAlias = "bifrost"
                keyPassword = storePassword
            }
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("bifrost")
        }
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("bifrost")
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

dependencies {
    // ADB client library (pairing + TLS connect), Apache-2.0 election of its
    // dual license. Served from ../local-repo (seeded by curl; see SPEC.md).
    implementation("com.github.MuntashirAkon:libadb-android:3.1.1")
    // Declared explicitly: the library scopes BouncyCastle as runtime-only,
    // but the bridge's own key/certificate generation needs it at compile time.
    implementation("org.bouncycastle:bcprov-jdk15to18:1.81")
    // Bundled Conscrypt: Android 17's platform Conscrypt removed the internal
    // exportKeyingMaterial method the pairing protocol reflects on; the
    // library detects and uses this standalone provider instead.
    implementation("org.conscrypt:conscrypt-android:2.5.2")
}
