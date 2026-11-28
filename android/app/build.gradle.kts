// Unchained Droid: an on-device MCP server that lets an AI assistant control an Android phone.
// Copyright (C) 2026 Gallifree
// This program is free software: you can redistribute it and/or modify it under the terms of the
// GNU General Public License version 3. It comes WITHOUT ANY WARRANTY. See the LICENSE file.
// SPDX-License-Identifier: GPL-3.0-only

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "fr.gallifree.unchaineddroid"
    compileSdk = 36

    defaultConfig {
        applicationId = "fr.gallifree.unchaineddroid"
        minSdk = 34
        targetSdk = 36
        versionCode = 2
        versionName = "0.2.0"
        ndk { abiFilters += "arm64-v8a" }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // Personal sideloaded build: sign release with the debug key.
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    // Translations: a string missing in any language, left over, or with the wrong placeholders
    // fails the release build (lintVitalRelease), and so CI.
    lint {
        fatal += listOf("MissingTranslation", "ExtraTranslation", "StringFormatCount", "StringFormatMatches", "StringFormatInvalid")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    // Target Java 17 bytecode from whatever JDK runs Gradle (no fixed JDK 17 needed).
    kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
}

dependencies {
    implementation("androidx.appcompat:appcompat:1.7.1")
    implementation("androidx.core:core-ktx:1.17.0")
}

// ---- Rust ---------------------------------------------------------------
// Builds libunchaineddroid.so into src/main/jniLibs/arm64-v8a/ before every Android
// build, via scripts/build-android-lib.sh (cargo-ndk on x86_64 hosts, host
// clang + NDK sysroot on aarch64 hosts). -PrustDebug builds Rust in debug.
val rustDebug = project.hasProperty("rustDebug")
val cargoBuild by tasks.registering(Exec::class) {
    group = "rust"
    description = "Build the Rust library for arm64-v8a"
    val workspace = rootProject.projectDir.parentFile
    workingDir = workspace
    environment("ANDROID_HOME", android.sdkDirectory.absolutePath)
    // Optional: path to a specific cargo (e.g. an isolated rustup install).
    providers.gradleProperty("flip.cargo").orNull?.let { environment("CARGO", it) }
    providers.gradleProperty("flip.rustupHome").orNull?.let { environment("RUSTUP_HOME", it) }
    commandLine(listOfNotNull("${workspace}/scripts/build-android-lib.sh", if (rustDebug) "--debug" else null))
}
tasks.named("preBuild") { dependsOn(cargoBuild) }
