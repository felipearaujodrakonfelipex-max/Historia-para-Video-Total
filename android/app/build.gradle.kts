plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}
android {
    namespace = "org.historiavideototal"
    compileSdk = 35
    defaultConfig {
        applicationId = "org.historiavideototal"
        minSdk = 26
        targetSdk = 35
        versionCode = 20
        versionName = "2.0-dev"
    }
    buildTypes { release { isMinifyEnabled = false } }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    sourceSets.getByName("main").assets.srcDir("../../piper-kotlin/third-party/espeak-ng/build")
}
dependencies {
    implementation("androidx.work:work-runtime-ktx:2.10.0")
    implementation("dev.ihorshevchuk.piper:piper-engine:1.0.0")
}
