// ============================================================
// PhoneHub - Standard Kotlin + AGP build
// ============================================================
// Usage: gradlew.bat assembleDebug
// Output: app/build/outputs/apk/debug/app-debug.apk
// ============================================================

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.serialization")
}

android {
    namespace = "com.phonehub"
    compileSdk = 36

    signingConfigs {
        create("release") {
            storeFile = file("../phonehub.keystore")
            storePassword = "phonehub123"
            keyAlias = "phonehub"
            keyPassword = "phonehub123"
        }
    }

    defaultConfig {
        applicationId = "com.phonehub"
        minSdk = 24
        targetSdk = 36
        versionCode = 2
        versionName = "2.0"
        multiDexEnabled = true
        ndk {
            abiFilters += listOf("armeabi-v7a", "arm64-v8a")
        }
    }

    lint {
        abortOnError = false
    }

    buildTypes {
        release {
            // 开启 R8 混淆（proguard-rules.pro 已 keep 整个 com.phonehub 包，
            // 防止反射/Manifest 组件引用被移除）
            // 注意：禁用资源收缩以避免 Material 库自动生成向量资源被误删
            isMinifyEnabled = true
            isShrinkResources = false
            signingConfig = signingConfigs.getByName("release")
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
        debug {
            isMinifyEnabled = false
            isShrinkResources = false
        }
    }

    buildFeatures {
        dataBinding = false
        viewBinding = false
        buildConfig = false
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }

    sourceSets {
        getByName("main") {
            kotlin.srcDirs("src/main/java")
            res.srcDirs("src/main/res")
            jniLibs.srcDirs("src/main/jniLibs")
        }
    }

    
}



dependencies {
    // Multi-Dex 支持
    implementation("androidx.multidex:multidex:2.0.1")

    // Kotlin
    implementation("org.jetbrains.kotlin:kotlin-stdlib:1.9.23")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.7.3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.6.2")

    // Ktor client
    implementation("io.ktor:ktor-client-android:2.3.7")
    implementation("io.ktor:ktor-client-content-negotiation:2.3.7")
    implementation("io.ktor:ktor-serialization-kotlinx-json:2.3.7")

    // OkHttp
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    // Coil
    implementation("io.coil-kt:coil:2.5.0")

    // AndroidX
    implementation("androidx.core:core-ktx:1.12.0")
    implementation("androidx.drawerlayout:drawerlayout:1.2.0")
    implementation("androidx.appcompat:appcompat:1.6.1")
    implementation("androidx.activity:activity-ktx:1.8.2")
    implementation("androidx.fragment:fragment-ktx:1.6.2")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("androidx.exifinterface:exifinterface:1.3.7")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.7.0")
    implementation("androidx.startup:startup-runtime:1.1.1")
    implementation("androidx.profileinstaller:profileinstaller:1.3.1")

    // CameraX
    implementation("androidx.camera:camera-core:1.3.1")
    implementation("androidx.camera:camera-lifecycle:1.3.1")
    implementation("androidx.camera:camera-view:1.3.1")
    implementation("androidx.camera:camera-camera2:1.3.1")

    // Material
    implementation("com.google.android.material:material:1.12.0")

    // AndroidX Preference (styles.xml 引用了相关属性)
    implementation("androidx.preference:preference-ktx:1.2.1")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    // 电脑声音媒体通知：MediaStyle 显示封面大图（音乐播放器样式）
    implementation("androidx.media:media:1.7.0")
}