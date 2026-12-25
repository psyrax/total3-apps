plugins {
    id("com.android.application")
}

android {
    namespace = "cc.iwakura.layer"
    compileSdk = 36
    buildToolsVersion = "36.0.0"

    defaultConfig {
        applicationId = "cc.iwakura.layer"
        // The only target is the Clip Total 3 running AOSP 15 (API 35); see docs/DEVICE.md.
        minSdk = 35
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"
    }

    // Signed with the house key when tools/build.sh provides it (docs/signing/README.md).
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
            // A system image may install the release build as privileged: it must not be debuggable.
            getByName("release") { signingConfig = signingConfigs.getByName("house") }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
}
