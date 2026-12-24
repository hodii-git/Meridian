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
        versionCode = 10
        versionName = "9.0-testnet"
    }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
}
