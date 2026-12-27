plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.jini.voice"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.jini.voice"
        minSdk = 26
        targetSdk = 34
        versionCode = 2
        versionName = "1.1"

        // 갤럭시 S10+(arm64) + 구형 32비트 기기까지 커버하되 APK 용량은 줄입니다.
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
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
        resources {
            excludes += setOf(
                "META-INF/DEPENDENCIES",
                "META-INF/LICENSE",
                "META-INF/LICENSE.txt",
                "META-INF/NOTICE",
                "META-INF/NOTICE.txt",
                "META-INF/*.kotlin_module",
                "META-INF/INDEX.LIST"
            )
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")

    // 오프라인 한국어 음성인식 엔진 (Apache 2.0, 가입·키 없음)
    implementation("com.alphacephei:vosk-android:0.3.75")
    // Vosk 가 JNA 로 네이티브 라이브러리를 부릅니다 (aar 타입 필수)
    implementation("net.java.dev.jna:jna:5.18.1@aar")
}
