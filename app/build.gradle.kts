plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.ksp)
}

android {
    namespace = "com.signinput.ime"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.signinput.ime"
        minSdk = 24
        targetSdk = 34
        versionCode = 1
        versionName = "1.0.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        // Room 数据库导出 Schema
        ksp {
            arg("room.schemaLocation", "$projectDir/schemas")
            arg("room.incremental", "true")
        }
    }

    buildTypes {
        debug {
            isDebuggable = true
            applicationIdSuffix = ".debug"
            buildConfigField("String", "BASE_URL", "\"https://dev-api.signinput.com\"")
            buildConfigField("boolean", "ENABLE_SENTRY", "false")
            buildConfigField("String", "SENTRY_DSN", "\"\"")
            // Debug 不启用证书固定
            buildConfigField("boolean", "CERT_PINNING_STRICT", "false")
            // Debug 证书指纹留空（证书固定关闭时不使用）
            buildConfigField("String", "CERT_FINGERPRINT_PRIMARY", "\"\"")
            buildConfigField("String", "CERT_FINGERPRINT_BACKUP", "\"\"")
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            buildConfigField("String", "BASE_URL", "\"https://api.signinput.com\"")
            buildConfigField("boolean", "ENABLE_SENTRY", "true")
            // TODO: 替换为真实 Sentry DSN（从 CI/CD 环境变量注入）
            buildConfigField("String", "SENTRY_DSN", "\"${System.getenv("SENTRY_DSN") ?: ""}\"")
            // 证书固定：Release 构建开启严格模式
            buildConfigField("boolean", "CERT_PINNING_STRICT", "true")
            // 证书指纹：Release 构建必须从 CI/CD 环境变量注入，禁止使用占位值
            // 获取指纹命令：openssl x509 -noout -fingerprint -sha256 -in your_cert.pem
            // 格式转换：将 "SHA256=AB:CD:..." 转为 "sha256/BASE64==" 格式
            val certPrimary = System.getenv("CERT_FINGERPRINT_PRIMARY")
                ?: throw GradleException(
                    "Release 构建失败：环境变量 CERT_FINGERPRINT_PRIMARY 未设置。\n" +
                    "请在 CI/CD 中配置，或本地执行 export CERT_FINGERPRINT_PRIMARY=sha256/... 后重试。\n" +
                    "获取指纹命令：openssl x509 -noout -fingerprint -sha256 -in your_cert.pem"
                )
            val certBackup = System.getenv("CERT_FINGERPRINT_BACKUP")
                ?: throw GradleException(
                    "Release 构建失败：环境变量 CERT_FINGERPRINT_BACKUP 未设置。\n" +
                    "请在 CI/CD 中配置备用证书指纹（证书轮换时使用）。"
                )
            buildConfigField("String", "CERT_FINGERPRINT_PRIMARY", "\"$certPrimary\"")
            buildConfigField("String", "CERT_FINGERPRINT_BACKUP", "\"$certBackup\"")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
        freeCompilerArgs += listOf(
            "-opt-in=kotlinx.coroutines.ExperimentalCoroutinesApi",
            "-opt-in=androidx.compose.material3.ExperimentalMaterial3Api"
        )
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    // AndroidX Core
    implementation(libs.androidx.core.ktx)

    // Lifecycle
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.viewmodel.ktx)
    implementation(libs.androidx.lifecycle.service)

    // Compose BOM 2024.x
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.ui)
    implementation(libs.androidx.ui.graphics)
    implementation(libs.androidx.ui.tooling.preview)
    implementation(libs.androidx.material3)
    implementation(libs.androidx.compose.runtime)
    implementation(libs.androidx.activity.compose)
    debugImplementation(libs.androidx.ui.tooling)

    // Coroutines
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.coroutines.core)

    // OkHttp + Retrofit
    implementation(libs.okhttp)
    implementation(libs.okhttp.logging)
    implementation(libs.retrofit)
    implementation(libs.retrofit.converter.gson)

    // Room + SQLCipher
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)
    implementation(libs.sqlcipher.android)

    // Serialization
    implementation(libs.kotlinx.serialization.json)

    // 监控
    implementation(libs.sentry.android)
    implementation(libs.timber)

    // Test
    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    androidTestImplementation(libs.androidx.test.ext.junit)
}
