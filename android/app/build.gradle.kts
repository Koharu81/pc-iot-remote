import java.io.File
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "live.koharu.pcremote"
    compileSdk = 35

    defaultConfig {
        applicationId = "live.koharu.pcremote"
        minSdk = 26
        targetSdk = 35
        versionCode = 10
        versionName = "7.1.2"
        resourceConfigurations += listOf("ko", "en")
        // Release APK 크기 최적화: 실기기(ARM)만 포함하고 에뮬레이터용 x86 네이티브 라이브러리는 제외
        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
    }

    // Build-time signing configuration (NEVER commit keystores or passwords!).
    // Priority: environment variables (CI secrets) > untracked android/keystore.properties.
    // When neither is present (public repo / CI without secrets) the release build falls
    // back to the debug signing key so `assembleRelease` still produces an installable APK.
    val keystoreProps: Properties? = rootProject.file("keystore.properties")
        .takeIf { it.isFile }
        ?.let { file ->
            Properties().apply { file.inputStream().use { load(it) } }
        }

    fun signingValue(envName: String, propName: String): String? =
        System.getenv(envName)?.trim()?.takeIf { it.isNotEmpty() }
            ?: keystoreProps?.getProperty(propName)?.trim()?.takeIf { it.isNotEmpty() }

    val releaseStorePath = signingValue("KEYSTORE_PATH", "storeFile")
    val releaseStorePassword = signingValue("KEYSTORE_PASSWORD", "storePassword")
    val releaseKeyAlias = signingValue("KEY_ALIAS", "keyAlias")
    val releaseKeyPassword = signingValue("KEY_PASSWORD", "keyPassword")
    val releaseKeystoreFile: File? = releaseStorePath?.let { path ->
        val f = File(path)
        if (f.isAbsolute) f else rootProject.file(path)
    }
    val hasReleaseSigning = releaseKeystoreFile != null && releaseKeystoreFile.isFile &&
        !releaseStorePassword.isNullOrEmpty() && !releaseKeyAlias.isNullOrEmpty() &&
        !releaseKeyPassword.isNullOrEmpty()

    signingConfigs {
        create("release") {
            if (hasReleaseSigning) {
                storeFile = releaseKeystoreFile
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
        }
        release {
            // v2 최적화: R8 코드 축소 + 리소스 축소 (keep 규칙은 proguard-rules.pro)
            isMinifyEnabled = true
            isShrinkResources = true
            // Release keystore when configured; otherwise debug signing keeps the build valid.
            signingConfig = if (hasReleaseSigning) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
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

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        resources {
            excludes += setOf(
                "META-INF/AL2.0",
                "META-INF/LGPL2.1",
                "META-INF/DEPENDENCIES",
                "META-INF/LICENSE",
                "META-INF/LICENSE.txt",
                "META-INF/NOTICE",
                "META-INF/NOTICE.txt",
                "META-INF/INDEX.LIST"
            )
        }
    }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.10.01")
    implementation(composeBom)

    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")

    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    // 온디바이스 Gemini Nano (AICore) — ML Kit GenAI Prompt API (GA 1.0.0)
    implementation("com.google.mlkit:genai-prompt:1.0.0")

    // QR 페어링 스캐너: CameraX + ML Kit Barcode Scanning (번들 모델)
    val cameraX = "1.4.0"
    implementation("androidx.camera:camera-camera2:$cameraX")
    implementation("androidx.camera:camera-lifecycle:$cameraX")
    implementation("androidx.camera:camera-view:$cameraX")
    implementation("com.google.mlkit:barcode-scanning:17.3.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
