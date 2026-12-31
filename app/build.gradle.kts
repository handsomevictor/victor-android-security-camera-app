import java.io.FileInputStream
import java.util.Properties

val keystorePropertiesFile = rootProject.file("keystore.properties")
val useKeystoreProperties = keystorePropertiesFile.canRead()
val keystoreProperties = Properties()
if (useKeystoreProperties) {
    keystoreProperties.load(FileInputStream(keystorePropertiesFile))
}

plugins {
    alias(libs.plugins.android.application)
}

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(17))
    }
}

android {
    if (useKeystoreProperties) {
        signingConfigs {
            create("release") {
                storeFile = rootProject.file(keystoreProperties["storeFile"]!!)
                storePassword = keystoreProperties["storePassword"] as String
                keyAlias = keystoreProperties["keyAlias"] as String
                keyPassword = keystoreProperties["keyPassword"] as String
                enableV4Signing = true
            }

            create("play") {
                storeFile = rootProject.file(keystoreProperties["storeFile"]!!)
                storePassword = keystoreProperties["storePassword"] as String
                keyAlias = keystoreProperties["uploadKeyAlias"] as String
                keyPassword = keystoreProperties["uploadKeyPassword"] as String
            }
        }
    }

    compileSdk = 37
    buildToolsVersion = "37.0.0"
    ndkVersion = "30.0.16248370"

    namespace = "app.grapheneos.camera"

    defaultConfig {
        applicationId = "app.grapheneos.camera"
        minSdk = 29
        targetSdk = 37
        versionCode = 95
        versionName = versionCode.toString()

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        getByName("release") {
            isShrinkResources = true
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (useKeystoreProperties) {
                signingConfig = signingConfigs.getByName("release")
            }
            resValue("string", "app_name", "Camera")
        }

        getByName("debug") {
            applicationIdSuffix = ".dev"
            resValue("string", "app_name", "Camera d")
            // isDebuggable = false
        }

        create("play") {
            initWith(getByName("release"))
            applicationIdSuffix = ".play"
            if (useKeystoreProperties) {
                signingConfig = signingConfigs.getByName("play")
            }
        }
    }

    buildFeatures {
        viewBinding = true
        buildConfig = true
        resValues = true
    }

    androidResources {
        localeFilters += listOf("en")
    }
}

dependencies {
    implementation(libs.androidx.appcompat)
    implementation(libs.material)
    implementation(libs.androidx.constraintlayout)
    implementation(libs.androidx.core.ktx)

    implementation(libs.bundles.camerax)

    implementation(libs.zxing.core)

    androidTestImplementation(libs.androidx.test.core.ktx)
    androidTestImplementation(libs.androidx.test.ext.junit.ktx)
    androidTestImplementation(libs.androidx.test.rules)
    androidTestImplementation(libs.androidx.test.runner)
}

// OCAM 以下全部是我们的，上游的部分不要动
val ocam = Properties().apply { rootProject.file("app/src/ocam/version.properties").inputStream().use { load(it) } }
android {
    flavorDimensions += "app"
    productFlavors {
        create("ocam") {
            dimension = "app"
            applicationId = "app.ocam"
            minSdk = 34
            versionName = ocam.getProperty("name")
            val (a, b, c) = ocam.getProperty("name").split(".").map { it.toInt() }
            versionCode = a * 10000 + b * 100 + c                 // 和 tools/release.py 的算法一样
            ndk { abiFilters += "arm64-v8a" }
            externalNativeBuild { cmake { arguments += "-DANDROID_STL=c++_shared" } }       // 见下面 packaging 的说明
            buildConfigField("String", "REPO", "\"${ocam.getProperty("repo")}\"")
            resValue("string", "ocam_name", "Original")
            proguardFiles("src/ocam/proguard-ocam.pro")              // 上游的规则文件不改，我们的另放一份
        }
    }
    buildTypes {
        create("trial") {                                         // 手机上试用的：和正式版一样经过优化，只是包名、名字、签名不同
            initWith(getByName("release"))
            applicationIdSuffix = ".dev"
            signingConfig = signingConfigs.getByName("debug")
            resValue("string", "ocam_name", "Original 试用")
        }
        getByName("debug") {
            ndk { abiFilters += "x86_64" }                        // GitHub 上的模拟器是 x86_64
            resValue("string", "ocam_name", "Original 调试")
        }
    }
    androidResources { localeFilters += "zh-rCN"; noCompress += "onnx" }        // 模型不压缩：能直接映射进内存
    // OpenCV 和 c2pa-android 各带一份 libc++_shared.so（NDK r27 的两个小版本），一个包里只能有一份，要用最新的。
    // libocam 也改用共享的运行库，这样我们自己这次编译带出来的那一份（NDK 30，比它们都新）排在最前面，被选中。
    packaging { jniLibs { pickFirsts += "lib/*/libc++_shared.so" } }
    externalNativeBuild { cmake { path = file("src/ocam/cpp/CMakeLists.txt") } }
    testOptions { unitTests.all { test ->
        if (test.name.contains("Ocam")) {
            test.dependsOn("ocamHostNative")
            // 测试运行时还读这些：只改了它们也要重跑，不能算“没变”
            test.inputs.dir(layout.projectDirectory.dir("src/ocam/cpp")).withPropertyName("ocamCpp").withPathSensitivity(PathSensitivity.RELATIVE)
            test.inputs.files(rootProject.file("tools/vectors.json"), rootProject.file("tools/sign_demo.py"), rootProject.fileTree("testdata/golden"), rootProject.fileTree("testdata/phone"), rootProject.fileTree(".local/models"))
                .withPropertyName("ocamAnswers").withPathSensitivity(PathSensitivity.RELATIVE)
            // 测试的临时文件放在 app/build 里，不往系统的临时目录写（这台电脑上别的项目也在用它）
            val ocamTmp = layout.buildDirectory.dir("ocam/tmp").get().asFile
            test.doFirst { ocamTmp.mkdirs() }
            test.systemProperty("java.io.tmpdir", ocamTmp.path)
            test.systemProperty("java.library.path", layout.buildDirectory.dir("ocam/host").get().asFile.path)   // 单元测试在电脑上跑，用电脑版的 libocam
            test.systemProperty("ocam.root", rootProject.projectDir.path)
            test.systemProperty("java.awt.headless", "true")       // 测试里用 ImageIO 画样张，不许它在桌面上弹图标
            test.maxHeapSize = "3g"
            test.jvmArgs("-XX:MaxDirectMemorySize=3g")
        }
    } }
}
dependencies {
    // 我们用的库都写在这里，不动 gradle/libs.versions.toml。加了库要重新生成 gradle/verification-metadata.xml。
    "ocamImplementation"("com.microsoft.onnxruntime:onnxruntime-android:1.32.0")       // 跑 Pixel Seal 的两个网络
    "ocamImplementation"("androidx.dynamicanimation:dynamicanimation:1.1.0")           // 弹簧动画（F25）。上游的界面库本来就带着这一版
    "ocamImplementation"("org.tukaani:xz:1.13")                                         // 补丁的压缩
    "ocamImplementation"("org.opencv:opencv:5.1.0")                                     // 裁剪定位（A6）：SIFT 和 MAGSAC++。和参考代码用的 opencv-python 是同一个版本
    // C2PA 签名和验证（A9）。它带的 OkHttp、按指纹的库、JNA 我们都用不到，不带进安装包：能联网的代码只有 net/Net.kt
    "ocamImplementation"("com.github.contentauth:c2pa-android:0.1.2") {
        exclude(group = "com.squareup.okhttp3")
        exclude(group = "androidx.biometric")
        exclude(group = "net.java.dev.jna")
    }
    "ocamImplementation"("org.bouncycastle:bcprov-jdk18on:1.81")                        // 做证书、软件版的 ML-DSA-65。和 c2pa-android 带的是同一个版本
    "ocamImplementation"("org.bouncycastle:bcpkix-jdk18on:1.81")
    "ocamImplementation"("androidx.work:work-runtime:2.12.0")                           // 前台服务没做完的照片，由它接着处理（F2 第 6 条）
    "testOcamImplementation"("junit:junit:4.13.2")
    "testOcamImplementation"("io.kotest:kotest-property:6.3.0")                         // 随机测试
    "testOcamImplementation"("com.microsoft.onnxruntime:onnxruntime:1.32.0")            // 电脑上的 ONNX Runtime，和手机上的同一个版本
    "testOcamImplementation"("org.json:json:20261213")                                  // 电脑上没有安卓自带的 org.json
}

// 电脑版的 libocam：同一份 C++，给单元测试用。cmake 用 Android SDK 里的那一份，编译器用电脑自带的。
abstract class OcamHostNative @javax.inject.Inject constructor(private val ops: org.gradle.process.ExecOperations) : DefaultTask() {
    @get:InputDirectory abstract val source: DirectoryProperty
    @get:OutputDirectory abstract val out: DirectoryProperty
    @get:Internal abstract val sdk: Property<String>
    @TaskAction fun build() {
        val cmake = File(sdk.get()).resolve("cmake").listFiles()?.sortedBy { it.name }?.lastOrNull()?.resolve("bin/cmake")?.takeIf { it.exists() }?.path ?: "cmake"
        val ninja = File(cmake).resolveSibling("ninja")
        val java = System.getProperty("java.home")                // 找 jni.h 用：就用正在跑 Gradle 的这个 JDK
        ops.exec { environment("JAVA_HOME", java); commandLine(listOf(cmake, "-S", source.get().asFile.path, "-B", out.get().asFile.path, "-DCMAKE_BUILD_TYPE=Release", "-DJAVA_HOME=$java") +
            if (ninja.exists()) listOf("-G", "Ninja", "-DCMAKE_MAKE_PROGRAM=$ninja") else emptyList()) }
        ops.exec { commandLine(cmake, "--build", out.get().asFile.path, "--target", "ocam") }
    }
}
tasks.register<OcamHostNative>("ocamHostNative") {
    source.set(layout.projectDirectory.dir("src/ocam/cpp"))
    out.set(layout.buildDirectory.dir("ocam/host"))
    sdk.set(System.getenv("ANDROID_HOME") ?: System.getenv("ANDROID_SDK_ROOT") ?: "")
}

// 把 tools/models.py fetch 下载并核对过的两个模型放进安装包。没有模型就停：没有它们隐形水印做不了。
abstract class OcamModels : DefaultTask() {
    @get:InputFiles abstract val models: ConfigurableFileCollection
    @get:OutputDirectory abstract val out: DirectoryProperty
    @TaskAction fun copy() {
        val to = out.get().asFile.resolve("models").apply { deleteRecursively(); mkdirs() }
        models.forEach { check(it.exists()) { "缺 .local/models/${it.name}，先运行 python3 tools/models.py fetch" }; it.copyTo(to.resolve(it.name)) }
    }
}
val ocamModels = tasks.register<OcamModels>("ocamModels") {
    models.from(listOf("pixelseal-embed.fp16.onnx", "pixelseal-extract.fp16.onnx").map { rootProject.file(".local/models/$it") })
}

// 模拟器上的测试要用的样张和标准答案：testdata/golden/、testdata/attacks/（已知的伪造办法做的样张）和 tools/vectors.json，放进测试包。
abstract class OcamTestAssets : DefaultTask() {
    @get:InputFiles abstract val files: ConfigurableFileCollection
    @get:OutputDirectory abstract val out: DirectoryProperty
    @TaskAction fun copy() {
        val to = out.get().asFile.apply { deleteRecursively(); mkdirs() }
        files.forEach { it.copyTo(to.resolve(it.name)) }
    }
}
val ocamTestAssets = tasks.register<OcamTestAssets>("ocamTestAssets") {
    files.from(rootProject.fileTree("testdata/golden"), rootProject.fileTree("testdata/attacks"), rootProject.file("tools/vectors.json"))
    files.from(rootProject.fileTree(".local/models") { include("wycheproof-*.json") })          // 公开的加密攻击样本，python3 tools/models.py fetch 下载的
}
androidComponents {
    onVariants {
        it.sources.assets?.addGeneratedSourceDirectory(ocamModels, OcamModels::out)
        it.androidTest?.sources?.assets?.addGeneratedSourceDirectory(ocamTestAssets, OcamTestAssets::out)
    }
}
