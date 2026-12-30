import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "com.orbit.browser"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.orbit.browser"
        minSdk = 24
        targetSdk = 36
        versionCode = 2700
        versionName = "2.7"
        vectorDrawables.useSupportLibrary = true
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // Sign with the real key from keystore.properties (kept outside git),
            // not the debug key. If the file is missing the built APK is signed
            // manually with apksigner (see docs/pipeline/brief.md).
            val ks = rootProject.file("keystore.properties")
            if (ks.exists()) {
                val props = Properties().apply {
                    ks.inputStream().use { load(it) }
                }
                signingConfigs.create("release") {
                    storeFile = file(props.getProperty("storeFile"))
                    storePassword = props.getProperty("storePassword")
                    keyAlias = props.getProperty("keyAlias")
                    keyPassword = props.getProperty("keyPassword")
                }
                signingConfig = signingConfigs.getByName("release")
            }
        }
        debug {
            applicationIdSuffix = ".debug"
        }
    }

    // 1 GB RAM target: small single-ABI APKs are produced.
    splits {
        abi {
            isEnable = true
            reset()
            include("armeabi-v7a", "arm64-v8a", "x86_64")
            isUniversalApk = true
        }
    }

    packaging {
        resources {
            excludes += setOf(
                "META-INF/*.version",
                "META-INF/*.kotlin_module",
                "DebugProbesKt.bin",
                "kotlin-tooling-metadata.json"
            )
        }
    }

    compileOptions {
        isCoreLibraryDesugaringEnabled = true
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlin {
        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
            // The null-check calls Kotlin adds to every public method
            // (Intrinsics.checkNotNullParameter etc.) are removed: smaller
            // dex, fewer calls. The caller side is Kotlin anyway.
            freeCompilerArgs.addAll(
                "-Xno-param-assertions",
                "-Xno-call-assertions",
                "-Xno-receiver-assertions"
            )
        }
    }

    buildFeatures {
        viewBinding = true
        buildConfig = true
    }

    lint {
        abortOnError = false
        // The release build must not fail on lint findings (the CI builds with assembleRelease).
        checkReleaseBuilds = false
    }
}

// ---------------------------------------------------------------------------
// Native engine (Brave adblock-rust) build.
//
// The generated .so files are kept in the repository, so the project can also be
// built on a machine without Rust; if cargo-ndk is available the library is refreshed.
// ---------------------------------------------------------------------------
val rustDir = rootProject.file("rust/adblock-jni")
val jniLibsDir = layout.projectDirectory.dir("src/main/jniLibs")
val ndkAbis = listOf("arm64-v8a", "armeabi-v7a", "x86_64")

// Resolved at configuration time: no closure over the script object is kept inside
// the task, so the configuration cache is not broken.
val cargoNdkAvailable = providers.exec {
    commandLine("sh", "-c", "command -v cargo-ndk >/dev/null 2>&1 && echo yes || echo no")
    isIgnoreExitValue = true
}.standardOutput.asText.get().trim() == "yes"

val canBuildNative = cargoNdkAvailable && rustDir.isDirectory

val buildNativeAdblock = tasks.register<Exec>("buildNativeAdblock") {
    group = "build"
    description = "Builds the adblock-jni library for the Android ABIs"
    workingDir = rustDir
    commandLine(
        buildList {
            add("cargo")
            add("ndk")
            ndkAbis.forEach { add("-t"); add(it) }
            add("-P"); add("24")
            add("-o"); add(jniLibsDir.asFile.absolutePath)
            add("build"); add("--release")
        }
    )
    enabled = canBuildNative
    inputs.dir(rustDir.resolve("src"))
    inputs.file(rustDir.resolve("Cargo.toml"))
    outputs.dir(jniLibsDir)
}

tasks.named("preBuild") { dependsOn(buildNativeAdblock) }

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.recyclerview)
    implementation(libs.androidx.webkit)
    implementation(libs.androidx.lifecycle.runtime)
    implementation(libs.material)
    implementation(libs.okhttp)
    implementation(libs.media3.exoplayer)
    implementation(libs.media3.exoplayer.hls)
    implementation(libs.media3.exoplayer.dash)
    implementation(libs.media3.ui)
    implementation(libs.media3.datasource.okhttp)
    implementation(libs.media3.session)
    implementation(libs.newpipe.extractor)
    implementation(libs.newpipe.nanojson)
    implementation(libs.rxjava)
    implementation(libs.rxandroid)
    implementation(libs.guava)
    coreLibraryDesugaring(libs.desugar.nio)
}
