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
        versionCode = 3
        versionName = "0.3-sync"
    }
}
dependencies {
    implementation("androidx.exifinterface:exifinterface:1.4.2")
    implementation("androidx.work:work-runtime:2.12.0")
    implementation("com.github.mwiede:jsch:2.28.9")
    // Full Bouncy Castle: Android's built-in crypto lacks Ed25519/X25519 for JSch.
    implementation("org.bouncycastle:bcprov-jdk18on:1.87")
}
