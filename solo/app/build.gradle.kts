plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "com.taiwanet.kebbi.solo.app"
    compileSdk {
        version = release(36) {
            minorApiLevel = 1
        }
    }

    defaultConfig {
        // 和電腦連線版（com.taiwanet.kebbilink）分開，兩個可以同時裝
        applicationId = "com.taiwanet.kebbisolo"
        minSdk = 28             // Kebbi Air S 是 Android 9
        targetSdk = 36
        versionCode = 1
        versionName = "1.0"
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
    }

    // 和電腦連線版共用同一把固定的 debug 簽名，新版才能直接覆蓋安裝
    signingConfigs {
        getByName("debug") {
            storeFile = rootProject.file("app/kebbi-debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }
    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    // 動作庫與 BlazePose 模型只留一份，直接從原本的資料夾打包
    sourceSets.getByName("main").assets.srcDirs(
        "src/main/assets", rootProject.file("solo/library/dist"), rootProject.file("app/src/main/assets"))
    androidResources {
        noCompress += listOf("tflite", "task")
    }
}

dependencies {
    implementation(project(":solo-core"))
    implementation(files(rootProject.file("app/libs/NuwaSDK-2021-07-08_1058_2.1.0.08_e21fe7.aar")))
    // Nuwa 的 Camera SDK 用它解析結果，AAR 沒有宣告這個相依
    implementation("com.google.code.gson:gson:2.8.9")
    implementation("org.tensorflow:tensorflow-lite:2.16.1")
    implementation("com.google.mediapipe:tasks-vision:0.10.29")
}
