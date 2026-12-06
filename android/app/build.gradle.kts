import org.gradle.api.tasks.Sync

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
    defaultConfig {
        ndk { abiFilters += listOf("arm64-v8a") }
        externalNativeBuild {
            cmake {
                arguments += listOf(
                    "-DSDCPP_SOURCE_DIR=${rootProject.projectDir.parentFile.resolve("stable-diffusion.cpp").absolutePath}"
                )
            }
        }
    }
    externalNativeBuild {
        cmake { path = file("src/main/cpp/CMakeLists.txt"); version = "3.22.1" }
    }
}
dependencies {
    implementation("androidx.work:work-runtime-ktx:2.10.0")
    implementation("dev.ihorshevchuk.piper:piper-engine:1.0.0")
}


val piperEspeakDataDir = layout.projectDirectory.dir("../../piper-kotlin/third-party/espeak-ng/build/espeak-ng-data")
val stagePiperEspeakData = tasks.register<Sync>("stagePiperEspeakData") {
    from(piperEspeakDataDir)
    into(layout.buildDirectory.dir("generated/piper-assets/espeak-ng-data"))
}
android.sourceSets.getByName("main").assets.srcDir(layout.buildDirectory.dir("generated/piper-assets"))
tasks.named("preBuild").configure { dependsOn(stagePiperEspeakData) }
