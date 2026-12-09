plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.ksp)
    id("kotlin-parcelize")
}

val releaseKeystorePath = System.getenv("KEYSTORE_FILE")
val releaseKeystore = if (!releaseKeystorePath.isNullOrBlank()) file(releaseKeystorePath) else rootProject.file("release.keystore")
val releaseStorePassword = System.getenv("KEYSTORE_PASSWORD")
val releaseKeyAlias = System.getenv("KEY_ALIAS")
val releaseKeyPassword = System.getenv("KEY_PASSWORD")
val releaseSigningConfigured = releaseKeystore.isFile &&
    !releaseStorePassword.isNullOrBlank() &&
    !releaseKeyAlias.isNullOrBlank() &&
    !releaseKeyPassword.isNullOrBlank()

android {
    sourceSets.getByName("main").jniLibs.srcDir(layout.buildDirectory.dir("generated/rustJniLibs"))

    namespace = "com.krinry.scancraft"
    compileSdk = 35
    ndkVersion = "26.1.10909125"

    defaultConfig {
        applicationId = "com.krinry.scancraft"
        minSdk = 26
        targetSdk = 35
        versionCode = 3
        versionName = "1.2.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables {
            useSupportLibrary = true
        }

        ndk {
            abiFilters.addAll(listOf("arm64-v8a", "armeabi-v7a", "x86_64"))
        }

        externalNativeBuild {
            cmake {
                cppFlags += "-std=c++17 -O3 -frtti -fexceptions"
            }
        }
    }

    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "armeabi-v7a", "x86_64")
            isUniversalApk = true
        }
    }

    signingConfigs {
        if (releaseSigningConfigured) {
            create("release") {
                storeFile = releaseKeystore
                storePassword = releaseStorePassword!!
                keyAlias = releaseKeyAlias!!
                keyPassword = releaseKeyPassword!!
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            if (releaseSigningConfigured) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
        debug {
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

    buildFeatures {
        compose = true
        buildConfig = true
    }

    composeOptions {
        kotlinCompilerExtensionVersion = "1.5.11"
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
            excludes += "META-INF/DEPENDENCIES"
            excludes += "META-INF/LICENSE*"
            excludes += "META-INF/NOTICE*"
            excludes += "META-INF/INDEX.LIST"
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    tasks.matching { it.name.contains("AarMetadata") }.configureEach {
        enabled = false
    }

    testOptions {
        unitTests {
            isReturnDefaultValues = true
        }
    }
}

// Build native Rust once for all variants; generated binaries stay under build/.
val rustSourceDir = file("src/main/rust")
val rustJniLibs = layout.buildDirectory.dir("generated/rustJniLibs")
val buildRustNative by tasks.registering(Exec::class) {
    group = "build"
    description = "Build the Rust vector renderer for the supported Android ABIs"
    workingDir(rustSourceDir)
    inputs.files(fileTree(rustSourceDir) { exclude("target/**") })
    inputs.property("ndkVersion", "26.1.10909125")
    outputs.dir(rustJniLibs)
    doFirst {
        val ndkDirectory = android.sdkDirectory.resolve("ndk/26.1.10909125")
        if (!ndkDirectory.isDirectory) {
            throw GradleException("Android NDK 26.1.10909125 is required for the Rust vector renderer: $ndkDirectory")
        }
        environment("ANDROID_NDK_HOME", ndkDirectory.absolutePath)
    }
    commandLine(
        "cargo", "ndk", "--platform", "26",
        "-t", "arm64-v8a", "-t", "armeabi-v7a", "-t", "x86_64",
        "-o", rustJniLibs.get().asFile.absolutePath, "build", "--release", "--locked"
    )
}
tasks.named("preBuild").configure { dependsOn(buildRustNative) }

// Gate only release artifact tasks at execution time. Non-packaging release tasks such as
// testReleaseUnitTest and lintRelease remain runnable without production signing secrets.
tasks.configureEach {
    if (name.matches(Regex("^(assemble|bundle|package|sign|validateSigning).*Release.*"))) {
        doFirst {
            if (!releaseSigningConfigured) {
                throw GradleException(
                    "Release artifacts require a release keystore and KEYSTORE_FILE, KEYSTORE_PASSWORD, KEY_ALIAS, and KEY_PASSWORD."
                )
            }
        }
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.activity.compose)

    // Jetpack Compose
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.ui)
    implementation(libs.androidx.ui.graphics)
    implementation(libs.androidx.ui.tooling.preview)
    implementation(libs.androidx.material3)
    implementation(libs.androidx.material.icons.extended)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.documentfile)

    // CameraX
    implementation(libs.androidx.camera.core)
    implementation(libs.androidx.camera.camera2)
    implementation(libs.androidx.camera.lifecycle)
    implementation(libs.androidx.camera.view)

    // Room Database
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)

    // Coroutines
    implementation(libs.kotlinx.coroutines.android)

    // Coil Image Loader
    implementation(libs.coil.compose)

    // ML Kit OCR
    implementation(libs.google.mlkit.text)
    implementation(libs.google.mlkit.text.devanagari)
    implementation(libs.google.mlkit.text.chinese)
    implementation(libs.google.mlkit.text.japanese)

    // Cloud SDKs
    implementation(libs.play.services.auth)
    implementation(libs.google.api.services.drive)
    implementation("com.google.api-client:google-api-client-android:1.35.2")
    implementation(libs.dropbox.core.sdk)
    implementation(libs.okhttp)
    implementation("androidx.documentfile:documentfile:1.0.1")

    // PDFBox Android
    implementation(libs.pdfbox.android)

    // AndroidX Ink
    implementation(libs.androidx.ink.brush)
    implementation(libs.androidx.ink.strokes)
    implementation(libs.androidx.ink.geometry)
    implementation(libs.androidx.ink.rendering)
    implementation(libs.androidx.ink.authoring)

    debugImplementation(libs.androidx.ui.tooling)

    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.8.0")
    testImplementation("io.mockk:mockk:1.13.10")
}
