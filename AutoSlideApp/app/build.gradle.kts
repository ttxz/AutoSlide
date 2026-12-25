import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// ---------------------------------------------------------------- 版本号（单点定义）
// 改版本只改这两行：APK 文件名、AndroidManifest 里的版本都取自这里。
val appVersionCode = 129
val appVersionName = "1.0.29"

// ---------------------------------------------------------------- 正式签名
// 密码等敏感信息不放这里：存放在 AutoSlideApp/keystore.properties（已在 .gitignore 排除）。
// 该文件不存在时（换机器 / CI）退回系统默认签名，不阻断构建。
val keystorePropsFile = rootProject.file("keystore.properties")
val keystoreProps = Properties().apply {
    if (keystorePropsFile.exists()) keystorePropsFile.inputStream().use { load(it) }
}
val hasKeystore = keystoreProps.getProperty("storeFile") != null

android {
    namespace = "com.ttxz.autoslide"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.ttxz.autoslide"
        minSdk = 30
        targetSdk = 35
        versionCode = appVersionCode
        versionName = appVersionName
        // minSdk 30（Android 11+）真机均为 arm64-v8a；
        // 只打 arm64 可省去 x86/x86_64/armeabi-v7a 的 OCR .so（约 34MB），
        // APK 从 ~56MB 降到 ~22MB，国内更新下载与 Release 跨境同步都快一倍以上。
        ndk { abiFilters += listOf("arm64-v8a") }
    }

    signingConfigs {
        if (hasKeystore) {
            create("ttxz") {
                storeFile = rootProject.file(keystoreProps.getProperty("storeFile"))
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
                enableV1Signing = true
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        // debug 也走同一张证书：这样 debug / release 可以互相覆盖安装，
        // 装到手机上不会因为签名不一致只能卸载重装。
        debug {
            signingConfig = signingConfigs.findByName("ttxz")
        }
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = signingConfigs.findByName("ttxz")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    packaging {
        resources.excludes += setOf(
            "META-INF/AL2.0",
            "META-INF/LGPL2.1",
            "META-INF/DEPENDENCIES"
        )
    }

}

// ---------------------------------------------------------------- 产物命名
// 统一为：AutoSlide-v<版本名>-b<版本号>-<debug|release>.apk
// 例：AutoSlide-v1.0.0-b100-release.apk
@Suppress("DEPRECATION")
android.applicationVariants.all {
    val variant = this
    outputs.all {
        (this as com.android.build.gradle.internal.api.BaseVariantOutputImpl).outputFileName =
            "AutoSlide-v$appVersionName-b$appVersionCode-${variant.buildType.name}.apk"
    }
}

// ---------------------------------------------------------------- 打包命令
//   ./gradlew :app:distAll        → 同时出 debug + release，并复制到 ../dist（推荐）
//   ./gradlew :app:releaseToDist  → 只出已签名 release，复制到 ../dist
//   ./gradlew :app:debugToDist    → 只出已签名 debug，复制到 ../dist
//   ./gradlew :app:assembleRelease（只构建，产物在 app/build/outputs/apk/release/）
val distDir = rootProject.layout.projectDirectory.dir("../dist")
val apkName = { type: String -> "AutoSlide-v$appVersionName-b$appVersionCode-$type.apk" }

tasks.register<Copy>("releaseToDist") {
    group = "distribution"
    description = "构建已签名 release APK 并复制到 ../dist"
    dependsOn("assembleRelease")
    from(layout.buildDirectory.file("outputs/apk/release/${apkName("release")}"))
    into(distDir)
    doLast {
        logger.lifecycle("release APK → ${distDir.file(apkName("release")).asFile.absolutePath}")
    }
}

tasks.register<Copy>("debugToDist") {
    group = "distribution"
    description = "构建已签名 debug APK 并复制到 ../dist"
    dependsOn("assembleDebug")
    from(layout.buildDirectory.file("outputs/apk/debug/${apkName("debug")}"))
    into(distDir)
    doLast {
        logger.lifecycle("debug   APK → ${distDir.file(apkName("debug")).asFile.absolutePath}")
    }
}

tasks.register("distAll") {
    group = "distribution"
    description = "一次产出 debug + release 两个已签名 APK，并复制到 ../dist"
    dependsOn("debugToDist", "releaseToDist")
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("com.google.android.material:material:1.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    // 离线中文 OCR（模型随 APK 打包，不依赖 Google Play 服务）
    implementation("com.google.mlkit:text-recognition-chinese:16.0.1")
}
