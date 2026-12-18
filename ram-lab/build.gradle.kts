plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "com.shieldstream.ramlab"
    compileSdk = 36
    defaultConfig {
        applicationId = "com.shieldstream.ramlab.network"
        minSdk = 23
        targetSdk = 34
        versionCode = 1
        versionName = "0.2-network"
        ndk { abiFilters += "armeabi-v7a" }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    packaging {
        jniLibs {
            useLegacyPackaging = true
            keepDebugSymbols += "**/libbambi_ram_lab.so"
        }
    }
}

dependencies {
    implementation(libs.media3.exoplayer)
    implementation(libs.media3.ui)
}
