plugins {
    id("com.android.application")
}

// Keep the production artifact ARM64-only, even during emulator tests.
val emulatorDebug = providers.gradleProperty("chesspilotEmulator").orNull == "true"

android {
    namespace = "com.chessassist"
    compileSdk = 37
    ndkVersion = "26.1.10909125"

    defaultConfig {
        applicationId = "com.chessassist"
        minSdk = 27
        targetSdk = 36
        versionCode = 18
        versionName = "0.7.0"
        externalNativeBuild {
            cmake {
                cppFlags += "-O3"
                arguments += listOf("-DANDROID_STL=c++_static")
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    packaging {
        jniLibs {
            // Stockfish is exec()'d from nativeLibraryDir (not dlopen'd), so the .so
            // must be physically extracted by the package installer (extractNativeLibs).
            useLegacyPackaging = true
        }
    }

    buildTypes {
        debug {
            ndk { abiFilters += if (emulatorDebug) "x86_64" else "arm64-v8a" }
        }
        release {
            ndk { abiFilters += "arm64-v8a" }
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
    // The bridge tests stub Android logging and UI. CI also runs the UCI
    // client against a native Stockfish build via STOCKFISH_BIN.
    testOptions.unitTests.isReturnDefaultValues = true
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    packaging.resources.merges += "META-INF/xposed/*"
}

kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }

dependencies {
    implementation(project(":module"))
    // R8 needs the host ABI as a library input. It stays out of the APK.
    compileOnly("io.github.libxposed:api:102.0.0")
    implementation("com.github.bhlangonijr:chesslib:1.3.6")
    implementation("org.apache.commons:commons-lang3:3.22.0")
    implementation("io.github.libxposed:service:102.0.0")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20261213")
    testImplementation("io.github.libxposed:api:102.0.0")
}

tasks.withType<Test>().configureEach {
    inputs.file(rootProject.file("pc/pc_engine.py")).withPropertyName("pcEngine")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    // Running a second time with the native engine must not reuse skipped tests.
    providers.environmentVariable("STOCKFISH_BIN").orNull?.takeIf { it.isNotBlank() }?.let {
        inputs.file(it).withPropertyName("stockfishBinary").withPathSensitivity(PathSensitivity.NONE)
    }
}
