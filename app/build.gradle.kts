plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}
android {
    namespace = "com.meridian.app"
    compileSdk = 35
    defaultConfig {
        applicationId = "com.meridian.app"
        minSdk = 26
        targetSdk = 35
        versionCode = 13
        versionName = "13.0"
    }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
}
