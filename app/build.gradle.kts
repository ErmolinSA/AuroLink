import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

/** Short commit this build was made from -- for the in-app update checker to compare against. */
fun gitSha(): String = runCatching {
    providers.exec { commandLine("git", "rev-parse", "--short=10", "HEAD") }.standardOutput.asText.get().trim()
}.getOrDefault("unknown")

android {
    namespace = "dev.aurolink.app"
    compileSdk = 34

    defaultConfig {
        applicationId = "dev.aurolink.app"
        minSdk = 29
        targetSdk = 34
        versionCode = 16
        versionName = "0.0.2-beta"
        buildConfigField("String", "GIT_SHA", "\"${gitSha()}\"")
    }

    buildFeatures {
        buildConfig = true
    }

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
        }
    }

    signingConfigs {
        // Committed on purpose (see .gitignore) so every debug build --
        // local, CI, anyone's machine -- signs with the same key. Without
        // this, each environment's auto-generated ~/.android/debug.keystore
        // differs, so swapping a locally-built APK for a CI-built one (or
        // vice versa) fails to install with INSTALL_FAILED_UPDATE_INCOMPATIBLE.
        getByName("debug") {
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }

        val keystorePropsFile = rootProject.file("keystore.properties")
        val releaseProps = Properties().apply {
            if (keystorePropsFile.isFile) {
                keystorePropsFile.inputStream().use(::load)
            }
        }
        val relStorePath = System.getenv("AUROLINK_KEYSTORE_PATH") ?: releaseProps.getProperty("storeFile")
        val relStorePass = System.getenv("AUROLINK_KEYSTORE_PASSWORD") ?: releaseProps.getProperty("storePassword")
        val relKeyAlias = System.getenv("AUROLINK_KEY_ALIAS") ?: releaseProps.getProperty("keyAlias")
        val relKeyPass = System.getenv("AUROLINK_KEY_PASSWORD") ?: releaseProps.getProperty("keyPassword")
        if (!relStorePath.isNullOrBlank() && !relStorePass.isNullOrBlank() && !relKeyAlias.isNullOrBlank() && !relKeyPass.isNullOrBlank()) {
            create("release") {
                storeFile = rootProject.file(relStorePath)
                storePassword = relStorePass
                keyAlias = relKeyAlias
                keyPassword = relKeyPass
                enableV1Signing = true
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            isDebuggable = false
            signingConfigs.findByName("release")?.let { signingConfig = it }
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
    implementation(project(":protocol"))
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.preference:preference-ktx:1.2.1")
    implementation("com.google.android.material:material:1.12.0")
    implementation("com.google.android.gms:play-services-code-scanner:16.1.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.mockito:mockito-core:5.11.0")
    testImplementation("org.robolectric:robolectric:4.14.1")
}
