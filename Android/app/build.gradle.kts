plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// 有提供簽章金鑰（環境變數）才簽正式版；否則只建 debug 版
val keystore: String? = System.getenv("ANDROID_KEYSTORE_FILE")?.takeIf { it.isNotBlank() }
val versionTag = System.getenv("APP_VERSION")?.removePrefix("v")?.takeIf { it.isNotBlank() } ?: "0.0.0"

android {
    namespace = "com.mytvcontrol.tvcontroller"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.mytvcontrol.tvcontroller"
        minSdk = 26
        targetSdk = 36
        versionName = versionTag
        // 1.2.3 -> 10203，讓新版可以直接覆蓋安裝
        versionCode = versionTag.substringBefore('-').split('.')
            .map { it.toIntOrNull() ?: 0 }
            .let { v -> v.getOrElse(0) { 0 } * 10000 + v.getOrElse(1) { 0 } * 100 + v.getOrElse(2) { 0 } }
            .coerceAtLeast(1)
    }

    signingConfigs {
        if (keystore != null) {
            create("release") {
                storeFile = file(keystore)
                storePassword = System.getenv("ANDROID_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("ANDROID_KEY_ALIAS")
                keyPassword = System.getenv("ANDROID_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures { compose = true }
    packaging { resources.excludes += "META-INF/versions/9/OSGI-INF/MANIFEST.MF" }
}

kotlin { jvmToolchain(21); compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }

// 即時聲音要裝到電視上的小程式，建置時放進 App 的 assets
val tvAudioAssets = layout.buildDirectory.dir("generated/tvaudio")
val copyTvAudio = tasks.register<Copy>("copyTvAudio") {
    dependsOn(":tvaudio:assembleDebug") // 只裝到自己的電視，debug 簽章就夠
    from(rootProject.file("tvaudio/build/outputs/apk/debug/tvaudio-debug.apk"))
    into(tvAudioAssets)
}
android.sourceSets.getByName("main").assets.srcDir(tvAudioAssets)
tasks.configureEach {
    // 會讀 assets 的工作都要等複製完成
    if (name == "preBuild" || name.contains("lint", ignoreCase = true)) dependsOn(copyTvAudio)
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2025.10.01")
    implementation(composeBom)
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.9.4")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.4")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("dev.mobile:dadb:2.0.0") // ADB：抓電視畫面
    implementation("org.bouncycastle:bcpkix-jdk18on:1.82") // 產生配對用的憑證

    testImplementation("junit:junit:4.13.2")
}

tasks.withType<Test>().configureEach {
    // 只有明確指定電視 IP 時，才跑連真電視的測試
    System.getenv("TV_IP")?.let { environment("TV_IP", it) }
}
