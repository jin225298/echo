package com.signinput.ime.data.remote

import android.content.Context
import com.signinput.ime.BuildConfig
import com.signinput.ime.security.CertificatePinner
import okhttp3.OkHttpClient
import okhttp3.logging.HttpLoggingInterceptor
import retrofit2.Retrofit
import retrofit2.converter.gson.GsonConverterFactory
import timber.log.Timber
import java.util.concurrent.TimeUnit

/**
 * API 客户端单例
 *
 * 安全配置（ARCH §4.7）：
 * - 证书固定：Release 构建开启严格模式，Debug 关闭
 * - 宽松模式：主备证书均失败时降级，最长 72 小时
 * - 修复 BUG-002：shouldUseRelaxedMode() 现在在构建 OkHttpClient 时被调用
 * - 修复 BUG-005：handleCertPinningFailure() 激活宽松模式后重建客户端
 * - 需要在 Application.onCreate() 中调用 ApiClient.initialize(context) 完成初始化
 *
 * 超时配置（ARCH §4.2 分级超时）：
 * - Connect: 10s
 * - Read: 10s（优化接口 3s 提示 + 5s 降级在上层处理）
 */
object ApiClient {

    /** Application Context，由 initialize() 注入 */
    private var appContext: Context? = null

    /**
     * 初始化 ApiClient
     * 必须在 Application.onCreate() 中调用，早于任何 API 请求
     *
     * @param context Application Context
     */
    fun initialize(context: Context) {
        appContext = context.applicationContext
        // 注入 Context 到 AuthInterceptor，用于 Token 刷新后持久化
        AuthInterceptor.initialize(context)
        // 每次冷启动尝试恢复严格模式（ARCH §4.7）
        CertificatePinner.tryRestoreStrictMode(context)
        Timber.d("ApiClient initialized, cert pinning strict=${BuildConfig.CERT_PINNING_STRICT}")
    }

    // ── 可重建的客户端组件（BUG-005：证书固定失败后重建，支持宽松模式切换） ──────

    @Volatile private var _okHttpClient: OkHttpClient? = null
    @Volatile private var _retrofit: Retrofit? = null
    @Volatile private var _optimizeApi: OptimizeApiService? = null
    @Volatile private var _userApi: UserApiService? = null

    private val okHttpClient: OkHttpClient
        get() = _okHttpClient ?: buildOkHttpClient().also { _okHttpClient = it }

    private val retrofit: Retrofit
        get() = _retrofit ?: buildRetrofit().also { _retrofit = it }

    val optimizeApi: OptimizeApiService
        get() = _optimizeApi ?: retrofit.create(OptimizeApiService::class.java).also { _optimizeApi = it }

    val userApi: UserApiService
        get() = _userApi ?: retrofit.create(UserApiService::class.java).also { _userApi = it }

    /**
     * 构建 OkHttpClient
     * 根据当前宽松模式状态决定是否启用证书固定
     */
    private fun buildOkHttpClient(): OkHttpClient {
        val ctx = appContext
        // 检查宽松模式：主备证书均失败时跳过证书固定（ARCH §4.7）
        val useRelaxedMode = ctx != null && CertificatePinner.shouldUseRelaxedMode(ctx)

        if (useRelaxedMode) {
            Timber.w("ApiClient: cert pinning bypassed (relaxed mode active)")
        }

        return OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            // JWT Token 注入拦截器
            .addInterceptor(AuthInterceptor)
            // 证书固定（ARCH §4.7）：严格模式且未触发宽松降级时启用
            .apply {
                if (BuildConfig.CERT_PINNING_STRICT && !useRelaxedMode) {
                    certificatePinner(CertificatePinner.buildOkHttpPinner())
                }
            }
            // Debug 日志
            .apply {
                if (BuildConfig.DEBUG) {
                    addInterceptor(HttpLoggingInterceptor { msg ->
                        Timber.tag("OkHttp").d(msg)
                    }.apply {
                        level = HttpLoggingInterceptor.Level.BODY
                    })
                }
            }
            .build()
    }

    /**
     * 构建 Retrofit 实例
     */
    private fun buildRetrofit(): Retrofit {
        return Retrofit.Builder()
            .baseUrl(BuildConfig.BASE_URL)
            .client(okHttpClient)
            .addConverterFactory(GsonConverterFactory.create())
            .build()
    }

    /**
     * 证书固定失败后激活宽松模式并重建客户端（BUG-005 修复）
     *
     * 当 OkHttp 抛出 SSLPeerUnverifiedException 时由 OptimizeEngine 调用：
     * 1. 激活宽松模式（持久化到 SharedPreferences）
     * 2. 清空所有缓存的客户端实例，强制下次请求重建
     * 3. 重建后的客户端将跳过证书固定，使用系统 CA 验证
     */
    fun handleCertPinningFailure() {
        val ctx = appContext ?: return
        CertificatePinner.activateRelaxedMode(ctx)
        // 清空所有客户端缓存，下次请求时触发重建（使用宽松模式）
        synchronized(this) {
            _okHttpClient = null
            _retrofit = null
            _optimizeApi = null
            _userApi = null
        }
        Timber.w("ApiClient rebuilt in relaxed mode after cert pinning failure")
    }
}
