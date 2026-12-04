plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.metavitae.wizzar"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.metavitae.wizzar"
        minSdk = 30
        targetSdk = 34
        versionCode = 2
        versionName = "0.1.1"
        // Real phones only: no emulator copy of the hand reader.
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
        resValue("string", "app_name", "WIZZAR")
    }

    // Test-only key (not a release key) kept in the repo so every CI build can update-install over the last one.
    signingConfigs {
        getByName("debug") {
            storeFile = file("wizzar-debug.jks")
            storePassword = "android"
            keyAlias = "wizzar"
            keyPassword = "android"
        }
    }
    buildTypes {
        getByName("debug") { signingConfig = signingConfigs.getByName("debug") }
    }
    // The models are read straight from the APK, so they must stay uncompressed.
    androidResources { noCompress += listOf("task", "tflite") }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    testOptions { unitTests.isReturnDefaultValues = true }
}

dependencies {
    implementation("com.google.mediapipe:tasks-vision:0.10.14")
    val camerax = "1.3.4"
    implementation("androidx.camera:camera-core:$camerax")
    implementation("androidx.camera:camera-camera2:$camerax")
    implementation("androidx.camera:camera-lifecycle:$camerax")
    implementation("androidx.camera:camera-view:$camerax")
    implementation("androidx.activity:activity-ktx:1.9.0")
    testImplementation("junit:junit:4.13.2")
}

tasks.withType<Test> { testLogging { showStandardStreams = true; events("passed", "failed") } }
