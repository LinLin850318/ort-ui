import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

// Prefer the aggregated QEMU runtime in third_party/qemu; CI falls back to the
// downloaded/cropped dist in build/qemu-dist (see scripts/qemu/prepare-qemu-dist.py).
fun qemuDist(abi: String): java.io.File =
    file("$rootDir/third_party/qemu/$abi").takeIf { it.isDirectory }
        ?: file("$rootDir/build/qemu-dist/$abi")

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
        versionCode = 131
        versionName = "0.0.1"
        buildConfigField("String", "MARKET_TOKEN", "\"" + secret("MARKET_TOKEN") + "\"")
        vectorDrawables.useSupportLibrary = true
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    // Instrumentation APK is only built for the variant that runs on the CI emulator.
    testBuildType = "emulator"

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
        // x86_64 test variant for the CI Android emulator; the QEMU runtime for
        // this ABI is prepared by scripts/qemu/prepare-qemu-dist.py.
        create("emulator") {
            initWith(getByName("debug"))
            isDebuggable = true
            applicationIdSuffix = ".emulator"
            ndk {
                abiFilters.clear()
                abiFilters += "x86_64"
            }
        }
    }

    sourceSets {
        getByName("main") {
            assets.srcDir(rootProject.file("config"))
            // vendored noVNC (MPL-2.0), copied from third_party/novnc by syncNovncAssets
            assets.srcDir(layout.buildDirectory.get().asFile.resolve("novnc-assets"))
        }
        getByName("release") {
            jniLibs.srcDir(qemuDist("arm64-v8a").resolve("jniLibs"))
            assets.srcDir(qemuDist("arm64-v8a").resolve("assets"))
        }
        getByName("debug") {
            jniLibs.srcDir(qemuDist("arm64-v8a").resolve("jniLibs"))
            assets.srcDir(qemuDist("arm64-v8a").resolve("assets"))
        }
        getByName("emulator") {
            jniLibs.srcDir(qemuDist("x86_64").resolve("jniLibs"))
            assets.srcDir(qemuDist("x86_64").resolve("assets"))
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
        // QEMU 是 lib*.so 形式的可执行文件，必须让系统在安装时解压到
        // nativeLibraryDir 才能 exec；useLegacyPackaging=false 会改为直接从
        // APK 加载，nativeLibraryDir 为空，自检就会报“未打包到 APK”。
        // 16 KB 支持由 guest boot 头与 ELF 段对齐保证，而不是靠 APK 内不压缩。
        jniLibs.useLegacyPackaging = true
        // QEMU executables are prebuilt and already stripped; never let AGP
        // rewrite them (they are only renamed, never modified).
        jniLibs.keepDebugSymbols += "**/libqemu-*.so"
        // 容器路线的宿主工具（静态 PIE 可执行文件）也放进 jniLibs，
        // 借 apk_data_file 的 execute 权限绕开部分 ROM 对 app_data_file 的 noexec。
        // 它们是 prebuilt，绝不能让 AGP 去 strip/改写。
        jniLibs.keepDebugSymbols += "**/libandbox*.so"
        jniLibs.keepDebugSymbols += "**/libnexec.so"
        jniLibs.keepDebugSymbols += "**/libgapp.so"
        jniLibs.keepDebugSymbols += "**/libbinder_bus.so"
        jniLibs.keepDebugSymbols += "**/libseccompshim.so"
        jniLibs.keepDebugSymbols += "**/libhalstub.so"
        jniLibs.keepDebugSymbols += "**/libpropsvc.so"
        jniLibs.keepDebugSymbols += "**/libmagiskctl.so"
        jniLibs.keepDebugSymbols += "**/liblspdctl.so"
        jniLibs.keepDebugSymbols += "**/libsentry.so"
        jniLibs.keepDebugSymbols += "**/libselabel.so"
        jniLibs.keepDebugSymbols += "**/libboxprobe.so"
        jniLibs.keepDebugSymbols += "**/libldcfg.so"
        jniLibs.keepDebugSymbols += "**/libgfxstreamd.so"
        jniLibs.keepDebugSymbols += "**/libzipinst.so"
        jniLibs.keepDebugSymbols += "**/libelfpat.so"
        jniLibs.keepDebugSymbols += "**/libimgfs.so"
        jniLibs.keepDebugSymbols += "**/liberofs.so"
        jniLibs.keepDebugSymbols += "**/libmocomp.so"
        jniLibs.keepDebugSymbols += "**/libfbtool.so"
        jniLibs.keepDebugSymbols += "**/libsepolicy.so"
        jniLibs.keepDebugSymbols += "**/libsuperimg.so"
        jniLibs.keepDebugSymbols += "**/libbinderproxy.so"
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

val syncNovncAssets by tasks.registering(Sync::class) {
    from("$rootDir/third_party/novnc")
    into(layout.buildDirectory.dir("novnc-assets/novnc"))
}

android {
    lint {
        // Verified by apksigner + unit tests; lintVital's whole-project analysis does
        // not fit this build box's memory budget.
        checkReleaseBuilds = false
        abortOnError = false
    }
}

tasks.named("preBuild").configure { dependsOn(syncNovncAssets) }

// The QEMU engine, every build. Payload layout and rationale: qemu-engine/README.md.
// qemu-engine/arm64-v8a/libqemu-*.so are executables renamed lib*.so (Android only execs
// from nativeLibraryDir); share/qemu holds BIOS and keymaps; deps/ holds their libraries.
val qemuEngineDir = rootProject.layout.projectDirectory.dir("qemu-engine")
val syncQemuEngine by tasks.registering {
    doLast {
        val src = qemuEngineDir.asFile
        if (!src.isDirectory) {
            logger.lifecycle("[qemu] no engine payload at " + src.path + ": the APK ships without QEMU")
            return@doLast
        }
        val abi = "arm64-v8a"
        val from = File(src, abi)
        val to = File(projectDir, "src/main/jniLibs/" + abi)
        to.mkdirs()
        var copied = 0
        from.listFiles { f -> f.isFile && f.name.startsWith("lib") && f.name.endsWith(".so") }?.forEach { f ->
            f.copyTo(File(to, f.name), overwrite = true)
            f.setExecutable(true)
            copied++
        }
        val shareFrom = File(src, "share/qemu")
        if (shareFrom.isDirectory) {
            shareFrom.copyRecursively(File(projectDir, "src/main/assets/qemu/share/qemu"), overwrite = true)
        }
        val deps = File(src, abi + "/deps")
        if (deps.isDirectory) {
            deps.copyRecursively(File(projectDir, "src/main/assets/qemu/" + abi + "/lib"), overwrite = true)
        }
        logger.lifecycle("[qemu] bundled " + copied + " executables and their data")
    }
}
tasks.named("preBuild").configure { dependsOn(syncQemuEngine) }

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation("io.github.itoseo:coui:17.0.0")
    implementation("io.github.itoseo:coui-icons:17.0.0")

    implementation("androidx.core:core-ktx:1.19.1")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")

    implementation("org.apache.commons:commons-compress:1.27.1")
    implementation("org.brotli:dec:0.1.2")
    implementation("org.tukaani:xz:1.9")
    // 卡刷包的 .new.dat.zst：zstd 帧解码，纯本地解，不联网。
    implementation("com.github.luben:zstd-jni:1.5.7-16")

    androidTestImplementation("androidx.test.ext:junit:1.1.5")
    androidTestImplementation("androidx.test:runner:1.5.2")
    androidTestImplementation("junit:junit:4.13.2")
    testImplementation("junit:junit:4.13.2")
}
