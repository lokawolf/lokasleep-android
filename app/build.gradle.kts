plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}
android {
    val isolatedTest = providers.gradleProperty("lokasleepIsolatedTest").orNull == "true"
    namespace = "de.privat.lokasleep"
    compileSdk = 36
    buildToolsVersion = "35.0.0"
    defaultConfig {
        applicationId = "de.privat.lokasleep"
        minSdk = 28
        targetSdk = 36
        versionCode = 10
        versionName = "1.0"
        manifestPlaceholders["lokaSleepLabel"] = "@string/app_name"
        testInstrumentationRunner = if (isolatedTest) "de.privat.lokasleep.LS008ShareRunner"
            else "de.privat.lokasleep.LS007Runner"
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }
    }
    buildTypes.named("debug") {
        if (isolatedTest) {
            applicationIdSuffix = ".ls008check"
            manifestPlaceholders["lokaSleepLabel"] = "LokaSleep LS-008 Test"
        }
    }
    buildTypes.named("release") {
        applicationIdSuffix = ".release"
    }
    buildFeatures { compose = true; buildConfig = true }
    bundle { language { enableSplit = false } }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    packaging { jniLibs { useLegacyPackaging = true } }
}
kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }
dependencies {
    implementation(platform("androidx.compose:compose-bom:2025.11.01"))
    implementation("androidx.activity:activity-compose:1.11.0")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.media3:media3-exoplayer:1.11.1")
    implementation("androidx.media3:media3-session:1.11.1")
    implementation("org.apache.commons:commons-compress:1.28.0")
    implementation("org.tukaani:xz:1.10")
    testImplementation("junit:junit:4.13.2")
}
