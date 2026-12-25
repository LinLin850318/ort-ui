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
        minSdk = 31
        targetSdk = 37
        versionCode = 155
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
