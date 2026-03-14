package com.signinput.ime

import android.app.Application
import com.signinput.ime.data.remote.ApiClient
import timber.log.Timber
import io.sentry.android.core.SentryAndroid

/**
 * Application 入口
 * - 初始化日志框架
 * - 初始化 Sentry 监控（仅 Release）
 */
class SignInputApplication : Application() {

    override fun onCreate() {
        super.onCreate()

        // 日志初始化
        if (BuildConfig.DEBUG) {
            Timber.plant(Timber.DebugTree())
        }

        // Sentry 监控（生产环境）
        if (BuildConfig.ENABLE_SENTRY) {
            SentryAndroid.init(this) { options ->
                options.dsn = BuildConfig.SENTRY_DSN
                options.tracesSampleRate = 0.1
                // 不采集用户个人信息
                options.isSendDefaultPii = false
            }
        }

        Timber.d("SignInput Application started")

        // 初始化 ApiClient（BUG-002：shouldUseRelaxedMode 需要 context）
        ApiClient.initialize(this)
    }
}
