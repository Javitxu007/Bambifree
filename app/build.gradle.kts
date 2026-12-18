plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.ksp)
    alias(libs.plugins.hilt)
}

import java.util.Properties

val localProps = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
// APK para publicar en GitHub: si existe .public_build con "1", se compila SIN ninguna clave ni dato privado
// (ni las claves iniciales ni el secreto de Trakt), pase lo que pase en local.properties.
val publicBuild: Boolean = rootProject.file(".public_build").let { it.exists() && it.readText().trim() == "1" }
val seedKeys: Boolean = !publicBuild && localProps.getProperty("seedKeys")?.trim()?.lowercase() == "true"
fun seed(name: String): String = if (seedKeys) localProps.getProperty(name) ?: "" else ""
fun privateProp(name: String): String = if (publicBuild) "" else localProps.getProperty(name)?.trim() ?: ""
val rdToken: String = seed("rdToken")
val subdlApiKey: String = seed("subdlApiKey")
val tmdbApiKey: String = seed("tmdbApiKey")
val traktClientId: String = localProps.getProperty("traktClientId")?.trim() ?: ""
val traktClientSecret: String = privateProp("traktClientSecret")
val traktRedirectUri: String = localProps.getProperty("traktRedirectUri")?.trim() ?: "urn:ietf:wg:oauth:2.0:oob"

android {
    namespace = "com.shieldstream.tv"
    compileSdk = 36
    ndkVersion = "29.0.13846066"

    defaultConfig {
        applicationId = "com.shieldstream.tv"
        minSdk = 21
        targetSdk = 35
        versionCode = 108
        versionName = "1.0.8"
        manifestPlaceholders["appLabel"] = "@string/app_name"

        buildConfigField("String", "RD_TOKEN", "\"$rdToken\"")
        buildConfigField("String", "SUBDL_API_KEY", "\"$subdlApiKey\"")
        buildConfigField("String", "TMDB_API_KEY", "\"$tmdbApiKey\"")
        buildConfigField("String", "TRAKT_CLIENT_ID", "\"$traktClientId\"")
        buildConfigField("String", "TRAKT_CLIENT_SECRET", "\"$traktClientSecret\"")
        buildConfigField("String", "TRAKT_REDIRECT_URI", "\"$traktRedirectUri\"")
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }

    signingConfigs {
        create("release") {
            storeFile = rootProject.file(localProps.getProperty("releaseStoreFile") ?: "keystore/butaca.keystore")
            storePassword = localProps.getProperty("releaseStorePassword") ?: "android"
            keyAlias = localProps.getProperty("releaseKeyAlias") ?: "androiddebugkey"
            keyPassword = localProps.getProperty("releaseKeyPassword") ?: "android"
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-pruebas"
            manifestPlaceholders["appLabel"] = "Bambi by Bichu"
        }
        release {
            isMinifyEnabled = false
            isShrinkResources = false
            signingConfig = signingConfigs.getByName("release")
        }
        // Release-like performance testing without touching the stable app or enabling self-updates.
        // Shares the debug package/data, but is non-debuggable so AGP packages the baseline profile.
        create("benchmark") {
            initWith(getByName("release"))
            isDebuggable = false
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-benchmark"
            manifestPlaceholders["appLabel"] = "Bambi by Bichu (benchmark)"
            signingConfig = signingConfigs.getByName("debug")
            matchingFallbacks += "release"
        }
    }
}

dependencies {
    implementation(project(":core:model"))
    implementation(project(":core:strings"))
    implementation(project(":core:domain"))
    implementation(project(":core:network"))
    implementation(project(":core:data"))
    implementation(project(":core:media"))
    implementation(project(":core:ui"))
    implementation(project(":feature:home"))
    implementation(project(":feature:details"))
    implementation(project(":feature:player"))
    implementation(project(":feature:settings"))

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.hilt.navigation.compose)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.work.runtime.ktx)
    implementation(libs.okhttp)
    implementation(libs.androidx.hilt.work)
    implementation(libs.androidx.tvprovider)
    implementation(libs.coil)
    implementation(files("libs/media3-decoder-av1-1.6.0.aar"))
    implementation(libs.kotlinx.coroutines.android)

    implementation(libs.hilt.android)
    ksp(libs.hilt.compiler)
    ksp(libs.androidx.hilt.compiler)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.mockk)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
}


// Experimental build: use the same libtorrent backend as the Stremio Native Android
// reference client. The workflow installs each ABI's vcpkg dependencies before Gradle runs.
data class StreamServerTarget(
    val taskSuffix: String,
    val abi: String,
    val rustTarget: String,
    val vcpkgTriplet: String,
    val vcpkgArch: String,
    val makeHost: String,
    val androidAbi: String,
)

val streamServerRoot = rootProject.file("stream-server")
val vcpkgRoot = providers.environmentVariable("VCPKG_ROOT").orNull
val streamServerTargets = listOf(
    StreamServerTarget("Arm64", "arm64-v8a", "aarch64-linux-android", "arm64-android", "arm64", "aarch64-linux-android", "arm64-v8a"),
    StreamServerTarget("Armv7", "armeabi-v7a", "armv7-linux-androideabi", "arm-android", "arm", "armv7a-linux-androideabi", "armeabi-v7a"),
    StreamServerTarget("X86_64", "x86_64", "x86_64-linux-android", "x64-android", "x64", "x86_64-linux-android", "x86_64"),
    StreamServerTarget("X86", "x86", "i686-linux-android", "x86-android", "x86", "i686-linux-android", "x86"),
)

streamServerTargets.forEach { target ->
    tasks.register<Exec>("buildStreamServer${target.taskSuffix}") {
        workingDir = streamServerRoot.resolve("server")
        val installedDir = rootProject.file("vcpkg_installed-${target.abi}").absolutePath
        val tripletRoot = "${installedDir}/${target.vcpkgTriplet}"
        vcpkgRoot?.let { environment("VCPKG_ROOT", it) }
        environment("VCPKG_INSTALLED_DIR", installedDir)
        environment("VCPKGRS_TRIPLET", target.vcpkgTriplet)
        environment("PKG_CONFIG_ALLOW_CROSS", "1")
        environment("PKG_CONFIG_PATH", "${tripletRoot}/lib/pkgconfig")
        environment("PKG_CONFIG_SYSROOT_DIR", tripletRoot)
        environment("OPENSSL_DIR", tripletRoot)
        commandLine(
            "cargo", "ndk",
            "--target", target.rustTarget,
            "--platform", "24",
            "build", "--lib", "--release",
            "--no-default-features", "--features", "libtorrent",
        )
    }
}

tasks.register<Copy>("copyStreamServerJniLibs") {
    dependsOn(streamServerTargets.map { "buildStreamServer${it.taskSuffix}" })
    streamServerTargets.forEach { target ->
        from(streamServerRoot.resolve("target/${target.rustTarget}/release/libstream_server.so")) {
            into(target.abi)
        }
    }
    into("src/main/jniLibs")
}

// The Rust server links against the Android NDK's shared C++ runtime.
val androidNdkHome = providers.environmentVariable("ANDROID_NDK_HOME").orNull
    ?: error("ANDROID_NDK_HOME must point to the installed Android NDK")
val cppRuntimeTargets = listOf(
    "arm64-v8a" to "aarch64-linux-android",
    "armeabi-v7a" to "arm-linux-androideabi",
    "x86_64" to "x86_64-linux-android",
    "x86" to "i686-linux-android",
)

tasks.register<Copy>("copyAndroidCppSharedRuntime") {
    cppRuntimeTargets.forEach { (abi, triple) ->
        from("$androidNdkHome/toolchains/llvm/prebuilt/linux-x86_64/sysroot/usr/lib/$triple/libc++_shared.so") {
            into(abi)
        }
    }
    into("src/main/jniLibs")
}

tasks.named("preBuild") {
    dependsOn("copyStreamServerJniLibs", "copyAndroidCppSharedRuntime")
}
