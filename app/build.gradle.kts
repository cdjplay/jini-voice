import java.io.File
import java.util.Base64

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// ── v1.2: 고정 서명 키 (덮어쓰기 업데이트가 되도록 같은 서명으로 계속 빌드) ──
// - 공개 저장소(Public)이므로 키스토어·비밀번호는 저장소에 커밋하지 않는다.
// - GitHub Actions 에서는 Secrets 4개를 환경변수로 받아 여기서 읽는다:
//     JINI_KEYSTORE_BASE64  (키스토어 파일을 base64 한 문자열)
//     JINI_KEYSTORE_PASS    (키스토어 비밀번호)
//     JINI_KEY_ALIAS        (키 별칭, 예: jini-release)
//     JINI_KEY_PASS         (키 비밀번호 — 없으면 키스토어 비밀번호와 같다고 본다)
//   또는 JINI_KEYSTORE_FILE 로 로컬 키스토어 경로를 직접 지정할 수 있다.
// - 아무 환경변수도 없으면 기존처럼 기본 debug 서명으로 빌드한다 (빌드는 실패하지 않음).
val jiniKeystoreB64 = System.getenv("JINI_KEYSTORE_BASE64")?.trim().orEmpty()
val jiniKeystorePath = System.getenv("JINI_KEYSTORE_FILE")?.trim().orEmpty()
val jiniKeystorePass = System.getenv("JINI_KEYSTORE_PASS")?.trim().orEmpty()
val jiniKeyAlias = System.getenv("JINI_KEY_ALIAS")?.trim().orEmpty().ifEmpty { "jini-release" }
val jiniKeyPass = System.getenv("JINI_KEY_PASS")?.trim().orEmpty().ifEmpty { jiniKeystorePass }
val jiniKeystoreFile: File? = when {
    jiniKeystoreB64.isNotEmpty() && jiniKeystorePass.isNotEmpty() -> {
        val dir = layout.buildDirectory.dir("jini-signing").get().asFile
        dir.mkdirs()
        val f = File(dir, "jini-release.jks")
        f.writeBytes(Base64.getDecoder().decode(jiniKeystoreB64))
        f
    }
    jiniKeystorePath.isNotEmpty() && jiniKeystorePass.isNotEmpty() -> {
        val f = File(jiniKeystorePath)
        if (f.isAbsolute) f else rootProject.file(jiniKeystorePath)
    }
    else -> null
}
val hasJiniKeystore = jiniKeystoreFile != null && jiniKeystoreFile.exists()
if (hasJiniKeystore) {
    logger.lifecycle("JiniVoice: 고정 서명 키 사용 (${jiniKeystoreFile!!.name}, alias=$jiniKeyAlias)")
} else {
    logger.lifecycle("JiniVoice: 고정 서명 키 없음 — 기본 debug 서명으로 빌드 (JINI_KEYSTORE_BASE64 등 Secrets를 등록하면 자동 적용)")
}

android {
    namespace = "com.jini.voice"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.jini.voice"
        minSdk = 26
        targetSdk = 34
        versionCode = 76
        versionName = "3.6.23-stt-timeout-cooldown"

        // 갤럭시 S10+(arm64) + 구형 32비트 기기까지 커버하되 APK 용량은 줄입니다.
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
    }

    signingConfigs {
        if (hasJiniKeystore) {
            create("jini") {
                storeFile = jiniKeystoreFile
                storePassword = jiniKeystorePass
                keyAlias = jiniKeyAlias
                keyPassword = jiniKeyPass
            }
        }
    }

    buildTypes {
        debug {
            // 환경변수(Secrets)로 고정 키가 들어오면 debug APK 도 그 키로 서명한다
            if (hasJiniKeystore) signingConfig = signingConfigs.getByName("jini")
        }
        release {
            if (hasJiniKeystore) signingConfig = signingConfigs.getByName("jini")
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
    implementation("com.tom-roush:pdfbox-android:2.0.27.0")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")

    // v3.0: 오프라인 한국어 스트리밍 음성인식 엔진 sherpa-onnx (Apache 2.0, 가입·키 없음)
    //  - 공식 Android AAR (2.0.4 · onnxruntime 정적 링크 · arm64-v8a + armeabi-v7a)
    //  - Maven Central 에 sherpa-onnx 가 없어 app/libs 에 동봉합니다.
    //  - v3.1-kws: 이 AAR 안에 KeywordSpotter(전용 호출어 검출)도 들어 있어 추가 라이브러리 없이 씁니다.
    implementation(files("libs/sherpa-onnx-static-link-onnxruntime-2.0.4.aar"))
    // 모델 파일 직접 선택 시 tar.bz2 (bzip2 + tar) 해제용 (Apache 2.0)
    implementation("org.apache.commons:commons-compress:1.26.2")
}
