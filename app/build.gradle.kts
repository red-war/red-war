plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.redwar.flashbrowser"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.redwar.flashbrowser"
        minSdk = 26
        targetSdk = 35
        versionCode = 28
        // Only test versions have something behind the number, which is given by -PversionSuffix=-beta1
        versionName = "${property("gameVersion")}${findProperty("versionSuffix") ?: ""}"
    }

    buildTypes {
        // The debug mode is for those who write flows. The players don't need it.
        debug {
            buildConfigField("boolean", "HAS_DEBUG_MODE", "true")
        }
        release {
            buildConfigField("boolean", "HAS_DEBUG_MODE", "${'-' in defaultConfig.versionName!!}")
            // Enough for installing the APK directly. An app store would need a key of its own.
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    packaging {
        // Compresses the player, which is most of the APK otherwise.
        jniLibs.useLegacyPackaging = true
    }

    buildFeatures {
        buildConfig = true
        viewBinding = true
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
    implementation(project(":core"))
    implementation("androidx.activity:activity-ktx:1.10.1")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.webkit:webkit:1.13.0")
}
