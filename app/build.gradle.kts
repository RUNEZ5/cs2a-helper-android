import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "ru.cs2a.helper"
    compileSdk = 34

    // Номер сборки прокидывается из CI (-PappVersionCode=<github.run_number>), чтобы версия в
    // приложении всегда совпадала с номером GitHub Release, который проверяет автообновление.
    val releaseProperties = Properties().apply {
        rootProject.file("version.properties").inputStream().use { load(it) }
    }
    val ciVersionCode = (project.findProperty("appVersionCode") as String?)?.toIntOrNull()
        ?: releaseProperties.getProperty("versionCode").toInt()

    defaultConfig {
        applicationId = "ru.cs2a.helper"
        minSdk = 26
        targetSdk = 34
        versionCode = ciVersionCode
        versionName = "1.0.$ciVersionCode"
    }

    // Для совместимости с уже установленными APK сохраняем текущий сертификат подписи.
    // CI может получать тот же keystore из GitHub Actions Secrets, не храня файл в репозитории.
    // До настройки секретов оставлен временный fallback на исторический debug.keystore:
    // после переноса ключа в Secrets этот файл следует удалить отдельным коммитом.
    signingConfigs {
        create("release") {
            val secretKeystorePath = System.getenv("ANDROID_KEYSTORE_PATH")?.takeIf { it.isNotBlank() }
            storeFile = if (secretKeystorePath != null) file(secretKeystorePath) else file("debug.keystore")

            // GitHub Actions exposes unset secrets as empty strings, not null.
            // Treat blank values as absent so the legacy signing credentials remain usable.
            storePassword = System.getenv("ANDROID_KEYSTORE_PASSWORD")?.takeIf { it.isNotBlank() } ?: "android"
            keyAlias = System.getenv("ANDROID_KEY_ALIAS")?.takeIf { it.isNotBlank() } ?: "androiddebugkey"
            keyPassword = System.getenv("ANDROID_KEY_PASSWORD")?.takeIf { it.isNotBlank() } ?: "android"
        }
    }

    buildTypes {
        release {
            signingConfig = signingConfigs.getByName("release")
            isMinifyEnabled = false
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
        viewBinding = true
        buildConfig = true
    }
    testOptions {
        unitTests.isIncludeAndroidResources = true
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.13")
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("androidx.work:work-runtime-ktx:2.9.1")
    implementation("androidx.security:security-crypto:1.1.0-alpha06")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.8.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.4")
    implementation("androidx.webkit:webkit:1.11.0")
    implementation("io.github.tdlib-android:core:0.1.1")
}
