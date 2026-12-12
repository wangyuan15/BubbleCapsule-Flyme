plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.example.dynamicislandxposed"
    compileSdk = 34

    defaultConfig {
        applicationId = "io.github.wangyuan15.bubblecapsule"
        minSdk = 26
        targetSdk = 34
        versionCode = 516
        versionName = "1.05.16"
        // 只保留中英资源：appcompat 自带几十种语言，用不到却要占 resources.arsc
        resourceConfigurations += listOf("zh", "en")
    }

    buildTypes {
        release {
            // R8：只收缩 androidx / kotlin 这些第三方库，模块自身整包 keep（见 proguard-rules.pro）
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    buildFeatures {
        // 代码里用到 BuildConfig.APPLICATION_ID，AGP 8 默认关闭 BuildConfig
        buildConfig = true
    }
    packaging {
        resources {
            // Kotlin 内建定义/元数据在运行时用不到，dex 里已有一份
            excludes += listOf(
                "kotlin/**",
                "META-INF/*.kotlin_module",
                "META-INF/*.version",
                "DebugProbesKt.bin",
                "**/*.kotlin_metadata"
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
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    // 现代 libxposed API（API 102）：仅编译期使用，运行时由 LSPosed / Vector 提供
    compileOnly(files("libs/libxposed-api-api102.jar"))
    // LSPosed 官方服务：让模块在自己的界面里读写作用域（requestScope / removeScope / getScope）
    // 离线构建，直接放 jar（从 io.github.libxposed:service:101.0.0 的 aar 里取出）
    implementation(files("libs/libxposed-service-101.jar"))
    implementation(files("libs/libxposed-interface-101.jar"))
}
// LSPosed 读取的是 APK 内的 META-INF/xposed/module.prop，不是 AndroidManifest 的 versionCode。
// 两者不一致时，模块管理器会把新包当成旧模块（或直接不重新注入），
// 所以每次 preBuild 先做一次一致性检查，防止只 bump build.gradle 忘了 module.prop。
val xposedModulePropFile = layout.projectDirectory.file("src/main/resources/META-INF/xposed/module.prop")
tasks.register("checkXposedModuleProp") {
    doLast {
        val text = xposedModulePropFile.asFile.readText()
        val propVersion = Regex("(?m)^version=(.+)$").find(text)?.groupValues?.get(1)?.trim()
        val propCode = Regex("(?m)^versionCode=(\\d+)$").find(text)?.groupValues?.get(1)?.trim()?.toIntOrNull()
        val apkVersion = android.defaultConfig.versionName
        val apkCode = android.defaultConfig.versionCode
        if (propVersion != apkVersion || propCode != apkCode) {
            throw GradleException(
                "module.prop 与 APK 版本不一致：prop=$propVersion/$propCode, apk=$apkVersion/$apkCode"
            )
        }
    }
}
tasks.named("preBuild").configure { dependsOn("checkXposedModuleProp") }
