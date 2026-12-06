plugins {
    id("com.android.application")
}
android {
    namespace = "local.bikeflock"
    compileSdk = 36
    defaultConfig {
        applicationId = "local.bikeflock"
        minSdk = 26
        targetSdk = 36
        versionCode = 2
        versionName = "0.2-burst"
    }
}
dependencies {
    implementation("androidx.exifinterface:exifinterface:1.4.2")
}
