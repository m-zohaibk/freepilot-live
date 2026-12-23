plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.jetbrains.kotlin.android)
}

android {
    namespace = "com.fake.youtube"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.google.android.youtube"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "1.0-fake"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }
    kotlinOptions {
        jvmTarget = "1.8"
    }
}
