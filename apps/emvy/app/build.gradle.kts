plugins {
    id("com.android.application")
}

android {
    namespace = "cc.lab217.emvy"
    compileSdk = 36
    buildToolsVersion = "36.0.0"

    defaultConfig {
        applicationId = "cc.lab217.emvyar"
        // The only target is the Clip Total 3 running AOSP 15 (API 35); see ../../docs/DEVICE.md.
        minSdk = 35
        targetSdk = 35
        versionCode = 6
        versionName = "0.6.0"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    // Real org.json for the JVM unit tests (the android.jar stubs throw "not mocked").
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
