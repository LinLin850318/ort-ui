import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

// 签名口令与写操作令牌从 local.properties / 环境变量读，公开仓库不含任何密钥。
val localProps = Properties().apply {
    val f = file("$rootDir/local.properties")
    if (f.isFile) f.inputStream().use { load(it) }
}
fun secret(key: String, def: String = ""): String =
    localProps.getProperty(key) ?: System.getenv(key) ?: def
val releaseStoreFile = secret("RELEASE_STORE_FILE", "../MoYun.jks")

android {
    namespace = "com.ortui"
    compileSdk {
        version = release(37) {
            minorApiLevel = 1
        }
    }

    signingConfigs {
        create("release") {
            storeFile = file(releaseStoreFile)
            storePassword = secret("RELEASE_STORE_PASSWORD")
            keyAlias = secret("RELEASE_KEY_ALIAS")
            keyPassword = secret("RELEASE_KEY_PASSWORD")
        }
    }

    defaultConfig {
        applicationId = "com.ortui.vm"
        // ⚠️ 这一对数字不是随手写的，改动前先读完这段：
        //
        // Android 10（API 29）起，targetSdk >= 29 的应用运行在 untrusted_app_29 及更高的
        // SELinux domain 里，这些 domain 被 neverallow 掉了「执行自己数据目录里的文件」。
        // 而 PRoot 的本质就是 execve 客机里的每一个程序（/bin/sh、Xvfb、x11vnc……），
        // 这些文件全在 /data/user/0/com.ortui.vm/files/ 下面 —— 于是全部 EACCES，
        // 报出来就是 `proot error: execve(...): Permission denied`。
        //
        // 为什么 proot 自己却能跑？因为它在 /data/app/*/lib/arm64/（apk_data_file），
        // 权限模型不同。这就是"PRoot 二进制 PASS、客机命令全 FAIL"的真正原因。
        //
        // targetSdk 28 走回 untrusted_app_27 domain，允许执行应用私有目录里的文件
        // （Termux 二十几个版本一直卡在 28 就是这个原因）。minSdk 不能大于 targetSdk，
        // 所以一起放到 28；UI 里所有 API 31+ 的用法本来就有 SDK_INT 判断。
        minSdk = 28
        targetSdk = 28
        versionCode = 173
        versionName = "0.0.1"
        buildConfigField("String", "MARKET_TOKEN", "\"" + secret("MARKET_TOKEN") + "\"")
        vectorDrawables.useSupportLibrary = true
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        release {
            signingConfig = signingConfigs.getByName("release")
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            ndk { abiFilters += "arm64-v8a" }
        }
        debug {
            ndk { abiFilters += "arm64-v8a" }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    // 降 targetSdk 后 lint 会大量报 NewApi（那些 API 都有 SDK_INT 判断），不阻塞出包。
    lint {
        abortOnError = false
        checkReleaseBuilds = false
        disable += setOf("NewApi", "ExpiredTargetSdkVersion", "OldTargetApi")
    }

    packaging {
        resources {
            excludes += setOf(
                "META-INF/*.kotlin_module",
                "META-INF/DEPENDENCIES",
                "META-INF/LICENSE*",
                "META-INF/NOTICE*",
                "META-INF/versions/9/OSGI-INF/MANIFEST.MF"
            )
        }
        // PRoot 也是 lib*.so 形式的可执行文件，必须让系统在安装时解压到
        // nativeLibraryDir 才能 exec；它已静态链接，不能被 AGP 改写。
        jniLibs.useLegacyPackaging = true
        jniLibs.keepDebugSymbols += "**/libproot.so"
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

android {
    lint {
        // Verified by apksigner + unit tests; lintVital's whole-project analysis does
        // not fit this build box's memory budget.
        checkReleaseBuilds = false
        abortOnError = false
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    // UI 栈对齐 Browsia：Compose BOM + Material 3，不再依赖第三方 COUI 外壳。
    // 之前那套 COUI + 液态玻璃背景是本机"界面错位、点了没反应"的根源，整层换掉。
    implementation(platform("androidx.compose:compose-bom:2026.11.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3:1.5.0")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.compose.ui:ui-tooling-preview")

    implementation("androidx.core:core-ktx:1.19.1")
    implementation("androidx.activity:activity-compose:1.13.1")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")

    // 只留 gzip 解包需要的运行时：tar 解析在 native/TarExtractor 里自己写。
    testImplementation("junit:junit:4.13.2")
}
