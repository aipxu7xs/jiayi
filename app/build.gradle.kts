import java.util.Properties

plugins {
    id("com.android.application")
}

// 本机私有默认值（local.properties 不入库）。开源仓库里不含任何真实地址或密码。
val localProps = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

android {
    namespace = "com.dpadtv.client"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "com.dpadtv.client"
        // 23 = Android 6.0：Media3 的下限之上，老盒子都能装
        minSdk = 23
        targetSdk = 37
        versionCode = 142
        versionName = "1.4.37-mod"
    }

    // release 签名从 local.properties 读（keystore 与密码都不入库）；
    // 没配置时退回未签名构建，不阻塞流水线
    val ksPath = localProps.getProperty("dpadtv.keystore")
    val ksStorePass = localProps.getProperty("dpadtv.storePassword")
    val ksKeyAlias = localProps.getProperty("dpadtv.keyAlias")
    val ksKeyPass = localProps.getProperty("dpadtv.keyPassword")
    val hasSigning = !ksPath.isNullOrBlank() && !ksStorePass.isNullOrBlank() &&
        !ksKeyAlias.isNullOrBlank() && !ksKeyPass.isNullOrBlank() &&
        rootProject.file(ksPath).exists()

    signingConfigs {
        if (hasSigning) {
            create("release") {
                storeFile = rootProject.file(ksPath)
                storePassword = ksStorePass
                keyAlias = ksKeyAlias
                keyPassword = ksKeyPass
            }
        }
    }

    buildTypes {
        release {
            optimization {
                enable = false
            }
            if (hasSigning) signingConfig = signingConfigs.getByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    buildFeatures {
        buildConfig = true
    }

    // 加 -Pdpadtv.release=true 构建就不带"测试版"字样；平时构建默认是测试版
    defaultConfig {
        buildConfigField(
            "boolean",
            "TEST_BUILD",
            if (project.findProperty("dpadtv.release") == "true") "false" else "true",
        )
    }

    defaultConfig {
        buildConfigField("String", "DEFAULT_URL", "\"${localProps.getProperty("dpadtv.defaultUrl") ?: ""}\"")
        buildConfigField("String", "DEFAULT_PASSWORD", "\"${localProps.getProperty("dpadtv.defaultPassword") ?: ""}\"")
        // 清单地址随包内置：自用版本第一次打开不用手输任何东西（逗号分隔，靠前的优先，缺项回退）
        buildConfigField("String", "MANIFEST_URL", "\"${localProps.getProperty("dpadtv.manifestUrl") ?: ""}\"")
        // 默认订阅（逗号分隔），本地一条订阅都没有时自动落库
        buildConfigField("String", "DEFAULT_SUBS", "\"${localProps.getProperty("dpadtv.defaultSubscriptions") ?: ""}\"")
        // 第一选择的订阅（逗号分隔）：它的片源有结果就直接用，没结果再查其它源
        buildConfigField("String", "PRIORITY_SUBS", "\"${localProps.getProperty("dpadtv.prioritySubscriptions") ?: ""}\"")
        // 内置 Tailscale 隧道：auth key 与目标地址从 local.properties 读，不入库
        buildConfigField("String", "TS_AUTH_KEY", "\"${localProps.getProperty("dpadtv.tailscaleAuthKey") ?: ""}\"")
        buildConfigField("String", "TS_REMOTE_HOST", "\"${localProps.getProperty("dpadtv.tailscaleRemoteHost") ?: ""}\"")
        buildConfigField("long", "TS_REMOTE_PORT", (localProps.getProperty("dpadtv.tailscaleRemotePort") ?: "18096").toInt().toString() + "L")
        buildConfigField("long", "TS_LOCAL_PORT", (localProps.getProperty("dpadtv.tailscaleLocalPort") ?: "38999").toInt().toString() + "L")
        buildConfigField("String", "TS_HOSTNAME", "\"${localProps.getProperty("dpadtv.tailscaleHostname") ?: "jiayi-tv"}\"")
    }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }
}

dependencies {
    // 内置 Tailscale 隧道（tsnet userspace WireGuard，无需 VpnService/root）
    implementation(files("libs/tailnet.aar"))
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    // FileProvider（应用内更新把 APK 交给系统安装器，Android 7+ 不能用 file://）
    implementation("androidx.core:core:1.13.1")
    // 原生播放：ExoPlayer 对 HLS 的容错远好于 MediaPlayer，H.265 取决于 SoC 硬解
    implementation("androidx.media3:media3-exoplayer:1.9.4")
    implementation("androidx.media3:media3-exoplayer-hls:1.9.4")
    implementation("androidx.media3:media3-ui:1.9.4")
    // 二维码生成（纯 Java，仅 core，不含 Android 集成包）
    implementation("com.google.zxing:core:3.5.3")
}






