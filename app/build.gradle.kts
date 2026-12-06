plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// リリース署名は環境変数がある場合のみ有効化する。
// キーストア自体とパスワードは GitHub Secrets 等で管理し、リポジトリには含めない。
//   KEYSTORE_FILE      : キーストアファイルのパス
//   KEYSTORE_PASSWORD  : ストアパスワード
//   KEY_ALIAS          : 鍵エイリアス
//   KEY_PASSWORD       : 鍵パスワード
val keystoreFilePath: String? = System.getenv("KEYSTORE_FILE")
val hasReleaseKeystore: Boolean = !keystoreFilePath.isNullOrBlank()

android {
    namespace = "com.chinta44.moviewallpaper"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.chinta44.moviewallpaper"
        minSdk = 26
        targetSdk = 34
        // バージョンの単一の源はこのファイル。設定画面は PackageManager から読み取る。
        versionCode = 22
        versionName = "2.0.2"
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

    buildFeatures {
        compose = true
    }
    composeOptions {
        kotlinCompilerExtensionVersion = "1.5.14"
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
    // activity-compose / lifecycle-runtime-compose は Compose BOM 2024.06.00（UI 1.6.8）と
    // 整合する組み合わせに固定する。lifecycle 2.8.0 は LocalLifecycleOwner の提供元が
    // 変わり、UI 1.6.8 では初回コンポジションで IllegalStateException になるため上げない。
    implementation("androidx.activity:activity-compose:1.8.2")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.7.0")

    // Jetpack Compose
    implementation(platform("androidx.compose:compose-bom:2024.06.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.material3:material3")

    // ExoPlayer 動画再生エンジン
    implementation("androidx.media3:media3-exoplayer:1.3.1")
    implementation("androidx.media3:media3-ui:1.3.1")
    implementation("androidx.media3:media3-common:1.3.1")

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.0")
}
