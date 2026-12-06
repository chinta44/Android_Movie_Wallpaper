plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// リリース署名は環境変数がある場合のみ有効化する。
// キーストア自体とパスワードは GitHub Secrets 等で管理し、リポジトリには含めない。
//   KEYSTORE_FILE      : キーストアファイルのパス
//   KEYSTORE_PASSWORD  : キーストアのパスワード
//   KEY_ALIAS          : 鍵エイリアス
//   KEY_PASSWORD       : 鍵パスワード
val keystoreFilePath: String? = System.getenv("KEYSTORE_FILE")
val hasReleaseKeystore: Boolean = !keystoreFilePath.isNullOrBlank()

android {
    namespace = "com.example.videowallpaper"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.example.videowallpaper"
        minSdk = 24
        targetSdk = 34
        versionCode = 10
        versionName = "1.3.0"
    }

    signingConfigs {
        if (hasReleaseKeystore) {
            create("release") {
                storeFile = file(keystoreFilePath!!)
                storePassword = System.getenv("KEYSTORE_PASSWORD")
                keyAlias = System.getenv("KEY_ALIAS")
                keyPassword = System.getenv("KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            // 環境変数が揃っている場合だけ固定鍵で署名する（無い場合は未署名ビルド）
            if (hasReleaseKeystore) {
                signingConfig = signingConfigs.getByName("release")
            }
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
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")

    // ExoPlayer 動画再生エンジン
    implementation("androidx.media3:media3-exoplayer:1.3.1")
    implementation("androidx.media3:media3-ui:1.3.1")
    implementation("androidx.media3:media3-common:1.3.1")

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.0")
}
