// 裝在電視上的聲音傳送小程式：擷取電視正在播的聲音，只交給 ADB 讀取。沒有第三方套件。
plugins {
    id("com.android.application")
}

android {
    namespace = "com.mytvcontrol.tvaudio"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.mytvcontrol.tvaudio"
        minSdk = 29 // 擷取播放聲音的功能從 Android 10 開始
        targetSdk = 34
        // 改了小程式就加 1，並同步桌面版和手機版的 REQUIRED 版本，舊的才會被更新
        versionCode = 2
        versionName = "2.0"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
