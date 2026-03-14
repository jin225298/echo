package com.signinput.ime.data.remote

import android.content.Context
import com.google.gson.Gson
import com.signinput.ime.BuildConfig
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import timber.log.Timber
import java.util.concurrent.TimeUnit

/**
 * JWT Token 注入拦截器
 *
 * 每次请求自动添加 Authorization Header。
 * 拦截 401 响应，调用 /api/v1/user/refresh 刷新 Token 后重试原请求。
 * 刷新成功后同步更新 SharedPreferences（ARCH §6.2 §6.3）。
 */
object AuthInterceptor : Interceptor {

    private const val PREFS_NAME = "auth_prefs"
    private const val PREFS_KEY_TOKEN = "jwt_token"

    @Volatile private var jwtToken: String = ""
    private var appContext: Context? = null

    /** 防止多线程同时触发刷新的锁 */
    private val refreshLock = Any()

    /**
     * 初始化，注入 Application Context（用于持久化 Token）
     * 由 ApiClient.initialize() 调用
     */
    fun initialize(context: Context) {
        appContext = context.applicationContext
    }

    fun setToken(token: String) {
        jwtToken = token
    }

    /** 获取当前 JWT Token（供 VoiceController 进行有效期预检，ARCH §6.2） */
    fun getToken(): String = jwtToken

    override fun intercept(chain: Interceptor.Chain): Response {
        val originalRequest = chain.request()

        // 注入当前 Token
        val authedRequest = originalRequest.newBuilder()
            .apply {
                if (jwtToken.isNotEmpty()) {
                    addHeader("Authorization", "Bearer $jwtToken")
                }
            }
            .build()

        val response = chain.proceed(authedRequest)

        // 401 自动刷新：跳过 refresh 接口本身，避免无限递归
        if (response.code == 401 && !originalRequest.url.pathSegments.contains("refresh")) {
            response.close()

            val newToken = synchronized(refreshLock) {
                tryRefreshToken()
            } ?: return chain.proceed(authedRequest)  // 刷新失败，透传 401

            // 更新内存 Token 及 SharedPreferences
            setToken(newToken)
            saveTokenToPrefs(newToken)

            // 用新 Token 重试原请求
            val retryRequest = originalRequest.newBuilder()
                .header("Authorization", "Bearer $newToken")
                .build()
            return chain.proceed(retryRequest)
        }

        return response
    }

    // ── Token 刷新 ────────────────────────────────────────────────────────────

    /**
     * 同步调用 POST /api/v1/user/refresh，获取新 Token
     *
     * 使用独立 OkHttpClient（不含 AuthInterceptor），避免递归调用。
     *
     * @return 新 JWT Token 字符串；刷新失败时返回 null
     */
    private fun tryRefreshToken(): String? {
        val token = jwtToken
        if (token.isEmpty()) {
            Timber.w("AuthInterceptor: cannot refresh, no token available")
            return null
        }

        val baseUrl = BuildConfig.BASE_URL.trimEnd('/')
        val refreshUrl = "$baseUrl/api/v1/user/refresh"

        // 独立客户端，无拦截器，避免递归
        val client = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .build()

        val request = Request.Builder()
            .url(refreshUrl)
            .post(ByteArray(0).toRequestBody(null))
            .addHeader("Authorization", "Bearer $token")
            .build()

        return try {
            val response = client.newCall(request).execute()
            if (response.isSuccessful) {
                val body = response.body?.string()
                val refreshResponse = Gson().fromJson(body, TokenRefreshResponse::class.java)
                Timber.d("AuthInterceptor: token refreshed successfully")
                refreshResponse?.jwtToken
            } else {
                Timber.w("AuthInterceptor: token refresh failed, HTTP ${response.code}")
                null
            }
        } catch (e: Exception) {
            Timber.e(e, "AuthInterceptor: token refresh exception")
            null
        }
    }

    // ── 持久化 ────────────────────────────────────────────────────────────────

    /**
     * 将新 Token 持久化到 SharedPreferences
     */
    private fun saveTokenToPrefs(token: String) {
        appContext
            ?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            ?.edit()
            ?.putString(PREFS_KEY_TOKEN, token)
            ?.apply()
    }
}
