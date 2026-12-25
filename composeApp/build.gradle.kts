import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.androidApplication)
    alias(libs.plugins.composeMultiplatform)
    alias(libs.plugins.composeCompiler)
}

// Release version: -PcamhubVersion=1.2.3 (CI passes the tag).
val camhubVersion = (findProperty("camhubVersion") as String?)?.removePrefix("v") ?: "1.11.1"
val camhubVersionCode = (Regex("""^\d+\.\d+\.\d+""").find(camhubVersion)?.value ?: "1.0.0").split(".").let { (a, b, c) ->
    a.toInt() * 10_000 + b.toInt() * 100 + c.toInt()
}

/** `APP_VERSION` for the settings screen, from the same version as the APK. */
val generateVersion by tasks.registering {
    val version = camhubVersion
    val dir = layout.buildDirectory.dir("generated/version/kotlin")
    inputs.property("version", version)
    outputs.dir(dir)
    doLast { dir.get().file("Version.kt").asFile.writeText("package com.camhub.app\n\ninternal const val APP_VERSION = \"$version\"\n") }
}

kotlin {
    compilerOptions { freeCompilerArgs.add("-Xexpect-actual-classes") }

    androidTarget {
        compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
    }

    sourceSets {
        commonMain.get().kotlin.srcDir(generateVersion)
        commonMain.dependencies {
            implementation(projects.core)

            implementation(compose.runtime)
            implementation(compose.foundation)
            implementation(compose.material3)
            implementation(compose.materialIconsExtended)
            implementation(compose.ui)
            implementation(compose.components.resources)

            implementation(libs.androidx.lifecycle.viewmodel.compose)
            implementation(libs.androidx.lifecycle.runtime.compose)

            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.datetime)

            implementation(libs.ktor.client.core)

            implementation(libs.multiplatform.settings)
            implementation(libs.multiplatform.settings.no.arg)
        }
        commonTest.dependencies {
            implementation(libs.kotlin.test)
            implementation(libs.kotlinx.coroutines.test)
        }
        androidMain.dependencies {
            implementation(libs.androidx.activity.compose)
            // RTSP / HLS camera live view (+ camera microphone audio).
            implementation(libs.androidx.media3.exoplayer)
            implementation(libs.androidx.media3.exoplayer.rtsp)
            implementation(libs.androidx.media3.exoplayer.hls)
            implementation(libs.androidx.media3.ui)
        }
        androidUnitTest.dependencies {
            // Compose UI tests on the JVM, no device needed.
            @OptIn(org.jetbrains.compose.ExperimentalComposeLibrary::class)
            implementation(compose.uiTest)
            implementation(libs.robolectric)
            implementation(libs.ktor.client.mock)
        }
        val androidInstrumentedTest by getting {
            dependencies {
                implementation(libs.kotlin.test)
                implementation(libs.androidx.test.runner)
                implementation(libs.androidx.test.uiautomator)
                implementation(libs.webrtc)
            }
        }
    }
}

android {
    namespace = "com.camhub.app"
    compileSdk = libs.versions.android.compileSdk.get().toInt()

    defaultConfig {
        applicationId = "com.camhub.app"
        minSdk = libs.versions.android.minSdk.get().toInt()
        targetSdk = libs.versions.android.targetSdk.get().toInt()
        versionCode = camhubVersionCode
        versionName = camhubVersion
        // WebRTC brings native code. x86_64 is for emulators.
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64") }
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    packaging {
        // Compressed: half the download.
        jniLibs.useLegacyPackaging = true
        resources { excludes += "/META-INF/{AL2.0,LGPL2.1,INDEX.LIST,io.netty.versions.properties}" }
    }
    buildTypes {
        getByName("release") {
            isMinifyEnabled = false
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    testOptions.unitTests.isIncludeAndroidResources = true
    // CamHub-<version>-debug.apk
    @Suppress("DEPRECATION")
    applicationVariants.all {
        outputs.all {
            (this as com.android.build.gradle.internal.api.BaseVariantOutputImpl).outputFileName =
                "CamHub-$camhubVersion-$name.apk"
        }
    }
}

compose.resources {
    // Bundled fonts (Plus Jakarta Sans, DM Sans, JetBrains Mono, IBM Plex Sans Arabic — all SIL OFL).
    packageOfResClass = "com.camhub.app.resources"
    publicResClass = false
}

dependencies {
    // Declares the empty activity Compose UI tests run in.
    debugImplementation(libs.androidx.compose.ui.test.manifest)
}
