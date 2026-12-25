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
        minSdk = 21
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

    // ---- 单元测试（方案 B：不装模拟器，纯 JVM 跑）----
    // 这台机器是 i5-4210U / 8G，**没有硬件虚拟化**，官方 AVD 起不来。
    // 所以测试全部走 Robolectric（纯 JVM）+ 资源校验，不需要任何虚拟化支持。
    testOptions {
        unitTests {
            // Robolectric 要读真实 res（主题/颜色/布局），必须开
            isIncludeAndroidResources = true
            isReturnDefaultValues = true
            all {
                // 8G 机器内存紧，单独给测试进程限量，避免跟 gradle daemon 抢内存
                it.maxHeapSize = "1024m"
                it.jvmArgs("-XX:HeapBaseMinAddress=5g", "-Dfile.encoding=UTF-8")
            }
        }
    }

    /**
     * 让 `testDebugUnitTest` 真正跟踪那些**被测试直接读取的源文件**。
     *
     * ## 为什么必须加这个
     * PublicXmlTest / ThemeColorTest 是**直接读 `src/main/res/...` 源文件**做校验的，
     * 不经过 classpath。Gradle 判断任务是否要重跑，看的是它**声明的输入**（编译产物、
     * 依赖的 jar…）—— 直接 read 源文件这件事它**看不见**，于是：
     *
     *     改坏 public.xml → gradle 认为 testDebugUnitTest 是 UP-TO-DATE → 测试根本不跑
     *     → 报告时间戳还是上一次的 → 一片绿，**故障直接漏过去**
     *
     * 我就是被这个坑了一次：注入 id 重复故障后跑出来 BUILD SUCCESSFUL，
     * 查时间戳才发现测试压根没执行。
     *
     * `inputs.files(...)` 把这些文件声明成任务输入，gradle 就会按它们的
     * 内容哈希判断是否需要重跑。
     */
    tasks.withType<Test>().configureEach {
        // DemoShotTest 不是回归测试，是**演示素材生成器**：它启动真实 Activity 并渲染
        // 12 个页面成 PNG（给演示视频/文档配图用）。在这台 i5-4210U 上要跑好几分钟，
        // 不该拖慢日常测试，所以默认排除。
        // 需要重新生成素材时，把下面这行注释掉，再跑：
        //   gradle :app:testDebugUnitTest --tests "com.phonehub.DemoShotTest"
        filter { excludeTestsMatching("*DemoShotTest*") }

        inputs.files(
            "src/main/res/values/public.xml",
            "src/main/res/values/styles.xml",
            "src/main/res/values-night/styles.xml",
            "src/main/AndroidManifest.xml",
            // core 层纯度守卫测试（CorePurityTest）直接读这个目录下的 .kt 源码，
            // 不声明成输入的话，往 core 里塞 android import 也会报 UP-TO-DATE 而不跑测试。
            project.fileTree("src/main/java/com/phonehub/core")
        ).withPropertyName("themeAndIdSourceFiles")
        // 这些是校验对象，输出变了没有意义；关掉 up-to-date 的输出快照省时间
        outputs.upToDateWhen { false }
    }

    buildTypes {        release {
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
            // 2026-10-23：debug 也用工程自带的 phonehub.keystore 签名。
            // 原来 debug 走 ~/.android/debug.keystore，和历史上装到手机上的
            // 那个包签名对不上，每次 install 都报
            //   INSTALL_FAILED_UPDATE_INCOMPATIBLE: signatures do not match
            // 只能先 uninstall（用户设置全丢）再装。统一到同一个钥匙就没这问题了。
            signingConfig = signingConfigs.getByName("release")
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

    // ---- 测试依赖（方案 B）----
    // ⚠️ 4.16 是为了 **Windows 上的 NATIVE 图形模式** 升上来的：
    //    4.11.1 带的 nativeruntime-dist-compat 只打包 linux/mac 的 native 库，
    //    在 Windows 上开 @GraphicsMode(NATIVE) 会抛
    //      "resource native/windows/x86_64/robolectric-nativeruntime.dll not found"；
    //    单独覆盖该库到 1.0.19（有 windows dll）会因为 JNI 版本不匹配让测试进程
    //    直接崩（exit 0xC0000409），必须整体升级 Robolectric。
    // ⚠️ 这些依赖默认**不在**离线缓存里，第一次必须联网拉取，之后才能 --offline。
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.robolectric:robolectric:4.16")
    testImplementation("androidx.test:core:1.5.0")
    testImplementation("androidx.test.ext:junit:1.1.5")
}