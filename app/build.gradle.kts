plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.lancast.receiver"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.lancast.receiver"
        minSdk = 26
        targetSdk = 33
        versionCode = 8
        versionName = "1.0.7"

        // 只保留真机架构。MT9269 是 ARM 芯片，AAR 里带的 x86/x86_64 原生库在投影仪上永远用不到，
        // 留着会让 APK 从 18MB 涨到 42MB，U 盘拷贝和安装都更慢。
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
            // 用 debug 签名，保证 U 盘拷进去能直接安装（未签名的 release 包装不上）
            signingConfig = signingConfigs.getByName("debug")
        }
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("debug")
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }

    packaging {
        resources.excludes += setOf(
            "META-INF/*.kotlin_module",
            "META-INF/DEPENDENCIES",
            "META-INF/LICENSE*",
            "META-INF/NOTICE*"
        )
    }

    // res/raw 里的 p12 不能压缩，否则运行时读不出来
    androidResources {
        noCompress += "p12"
    }
}

dependencies {
    implementation("org.nanohttpd:nanohttpd:2.3.1")
    implementation("org.nanohttpd:nanohttpd-websocket:2.3.1")
    implementation("io.github.webrtc-sdk:android:125.6422.07")
}
