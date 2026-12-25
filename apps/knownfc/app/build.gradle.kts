plugins {
    id("com.android.application")
}

android {
    namespace = "cc.iwakura.knownfc"
    compileSdk = 36
    buildToolsVersion = "36.0.0"

    defaultConfig {
        applicationId = "cc.iwakura.knownfc"
        // The only target is the Clip Total 3 running AOSP 15 (API 35); see docs/DEVICE.md.
        minSdk = 35
        targetSdk = 35
        versionCode = 14
        versionName = "0.6.5"
        ndk { abiFilters += "arm64-v8a" }
    }

    // Debug builds use the stable key too when tools/build.sh provides it, so they install over
    // the released app; a clean image also admits the app by that certificate (docs/signing/README.md).
    val houseKeystore = System.getenv("T3_KEYSTORE")
    if (houseKeystore != null) {
        signingConfigs {
            create("house") {
                storeFile = file(houseKeystore)
                storePassword = System.getenv("T3_KEYSTORE_PASSWORD")
                keyAlias = "total3apps"
                keyPassword = System.getenv("T3_KEYSTORE_PASSWORD")
            }
        }
        buildTypes {
            getByName("debug") { signingConfig = signingConfigs.getByName("house") }
            // The published APK is the release build: not debuggable.
            getByName("release") { signingConfig = signingConfigs.getByName("house") }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation(project(":posil"))
    testImplementation("junit:junit:4.13.2")
}

// The Rust core is built by tools/build-rust.sh into src/main/jniLibs before the APK is packaged.
val buildRustCore = tasks.register<Exec>("buildRustCore") {
    workingDir = rootProject.projectDir
    commandLine("../../tools/build-rust.sh", "core", "app/src/main/jniLibs")
}
tasks.named("preBuild") { dependsOn(buildRustCore) }
