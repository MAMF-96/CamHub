import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import org.jetbrains.kotlin.gradle.ExperimentalWasmDsl
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.androidApplication)
    alias(libs.plugins.composeMultiplatform)
    alias(libs.plugins.composeCompiler)
}

// Release version: -PcamhubVersion=1.2.3 (CI passes the tag). Native installers need plain MAJOR.MINOR.PATCH.
val camhubVersion = (findProperty("camhubVersion") as String?)?.removePrefix("v") ?: "1.0.0"
val camhubInstallerVersion = Regex("""^\d+\.\d+\.\d+""").find(camhubVersion)?.value ?: "1.0.0"
val camhubVersionCode = camhubInstallerVersion.split(".").let { (a, b, c) ->
    a.toInt() * 10_000 + b.toInt() * 100 + c.toInt()
}

/** `APP_VERSION` for the settings screen, from the same version as the installers. */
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

    listOf(iosX64(), iosArm64(), iosSimulatorArm64()).forEach { iosTarget ->
        iosTarget.binaries.framework {
            baseName = "ComposeApp"
            isStatic = true
        }
    }

    jvm("desktop")

    @OptIn(ExperimentalWasmDsl::class)
    wasmJs {
        outputModuleName.set("camhub")
        // Bundles to composeApp.js + .wasm (index.html loads it); `wasmJsBrowserDevelopmentRun` serves it locally.
        browser()
        binaries.executable()
    }

    sourceSets {
        val desktopMain by getting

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
        desktopMain.dependencies {
            implementation(compose.desktop.currentOs)
            implementation(libs.kotlinx.coroutines.swing)
        }
        val desktopTest by getting {
            dependencies {
                // Compose UI tests (runComposeUiTest) on the desktop target.
                @OptIn(org.jetbrains.compose.ExperimentalComposeLibrary::class)
                implementation(compose.uiTest)
                implementation(compose.desktop.currentOs)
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
    }
    packaging {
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

compose.desktop {
    application {
        mainClass = "com.camhub.app.MainKt"
        nativeDistributions {
            targetFormats(
                TargetFormat.Dmg, TargetFormat.Pkg, // macOS
                TargetFormat.Msi, TargetFormat.Exe, // Windows
                TargetFormat.Deb, TargetFormat.Rpm, TargetFormat.AppImage, // Linux
            )
            packageName = "CamHub"
            packageVersion = camhubInstallerVersion
            description = "Wi-Fi camera viewer"
            vendor = "CamHub"
            copyright = "© 2026 CamHub"
            // From `suggestRuntimeModules`, plus jdk.crypto.ec (TLS to https:// cameras).
            modules("java.instrument", "java.management", "java.prefs", "jdk.unsupported", "jdk.crypto.ec")

            val icons = rootProject.layout.projectDirectory.dir("packaging/icons")

            windows {
                iconFile.set(icons.file("icon.ico"))
                menu = true
                menuGroup = "CamHub"
                shortcut = true
                perUserInstall = true
                dirChooser = true
                // Must never change: lets newer MSIs upgrade older installs in place.
                upgradeUuid = "C803F06C-0397-4D03-97DB-3B680EF5A0F6"
            }
            macOS {
                iconFile.set(icons.file("icon.icns"))
                // macOS requires MAJOR >= 1
                packageVersion = camhubInstallerVersion.let { if (it.startsWith("0.")) "1" + it.removePrefix("0") else it }
                bundleID = "com.camhub.app"
                appCategory = "public.app-category.utilities"
                dockName = "CamHub"
            }
            linux {
                iconFile.set(icons.file("icon.png"))
                packageName = "cam-hub"
                shortcut = true
                menuGroup = "Utility"
                appCategory = "Utility"
            }
        }
    }
}
