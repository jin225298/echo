package com.signinput.ime.security

import android.content.Context
import android.content.SharedPreferences
import com.signinput.ime.BuildConfig
import io.sentry.Sentry
import timber.log.Timber
import okhttp3.CertificatePinner as OkHttpCertificatePinner

/**
 * 证书固定管理器
 *
 * 架构说明（ARCH §4.7）：
 * 限时宽松模式：
 * - 主备证书均失败 → 降级为系统 CA 验证
 * - 最长持续 72 小时（MAX_RELAXED_DURATION_MS）
 * - 72 小时后仍失败 → 完全离线模式 + 提示更新
 * - 每 6 小时自动尝试恢复严格模式
 * - 宽松模式上报 Sentry 事件（cert_pinning_fallback）
 *
 * 证书轮换 SOP：
 * - 提前 30 天将新证书加入备用证书列表
 * - Sentry 告警：cert_pinning_fallback > 100/h → P0 告警
 * - 运维 SLA：4 小时内响应
 */
object CertificatePinner {

    private const val PREFS_NAME = "security_prefs"
    private const val KEY_RELAXED_START = "cert_relaxed_start"
    private const val KEY_RELAXED_ACTIVE = "cert_relaxed_active"

    /** 宽松模式最长持续时间：72 小时（ARCH §4.7） */
    private const val MAX_RELAXED_DURATION_MS = 72 * 60 * 60 * 1000L

    /**
     * 构建 OkHttp 证书固定器
     *
     * 主证书 + 备用证书（证书轮换期间两者都有效）
     *
     * 证书指纹配置说明：
     * - 从 BuildConfig.CERT_FINGERPRINT_PRIMARY / CERT_FINGERPRINT_BACKUP 读取
     * - 这两个字段由 CI/CD 通过环境变量 CERT_FINGERPRINT_PRIMARY / CERT_FINGERPRINT_BACKUP 注入
     * - 本地 Release 构建前需在 shell 中 export 上述环境变量，否则使用占位值（Release 会失败）
     * - 获取真实指纹命令：openssl x509 -noout -fingerprint -sha256 -in your_cert.pem
     *   输出格式转换：将 "SHA256=AB:CD:..." 转为 "sha256/BASE64==" 格式
     */
    fun buildOkHttpPinner(): OkHttpCertificatePinner {
        val primaryFingerprint = BuildConfig.CERT_FINGERPRINT_PRIMARY
        val backupFingerprint = BuildConfig.CERT_FINGERPRINT_BACKUP

        require(primaryFingerprint.startsWith("sha256/")) {
            "CERT_FINGERPRINT_PRIMARY 格式错误，需以 sha256/ 开头。" +
            "请在 CI/CD 中配置真实证书指纹（ARCH §4.7）"
        }
        require(backupFingerprint.startsWith("sha256/")) {
            "CERT_FINGERPRINT_BACKUP 格式错误，需以 sha256/ 开头。" +
            "请在 CI/CD 中配置真实证书指纹（ARCH §4.7）"
        }

        // ✅ 防御占位值（构建阶段 GradleException 应已拦截，此处作为运行时双重保障）
        // 即便占位值通过了格式校验，也无法与真实证书匹配，必须在此处拦截
        val knownPlaceholders = setOf(
            "sha256/AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=",
            "sha256/BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB="
        )
        require(primaryFingerprint !in knownPlaceholders) {
            "CERT_FINGERPRINT_PRIMARY 仍为占位值，Release 构建必须配置真实证书指纹（ARCH §4.7）"
        }
        require(backupFingerprint !in knownPlaceholders) {
            "CERT_FINGERPRINT_BACKUP 仍为占位值，Release 构建必须配置真实证书指纹（ARCH §4.7）"
        }

        return OkHttpCertificatePinner.Builder()
            .add(
                "api.signinput.com",
                primaryFingerprint,   // 主证书，从 BuildConfig 读取
                backupFingerprint     // 备用证书（证书轮换时生效），从 BuildConfig 读取
            )
            .build()
    }

    /**
     * 检查当前是否应使用宽松模式
     *
     * @return true = 使用宽松模式（系统 CA），false = 使用严格模式（证书固定）
     */
    fun shouldUseRelaxedMode(context: Context): Boolean {
        val prefs = getPrefs(context)
        if (!prefs.getBoolean(KEY_RELAXED_ACTIVE, false)) return false

        val startTime = prefs.getLong(KEY_RELAXED_START, 0L)
        val elapsed = System.currentTimeMillis() - startTime

        return if (elapsed <= MAX_RELAXED_DURATION_MS) {
            true  // 仍在 72 小时窗口内
        } else {
            // 超出 72 小时，强制回退到离线模式
            Timber.e("Cert pinning relaxed mode expired (${elapsed}ms > ${MAX_RELAXED_DURATION_MS}ms)")
            deactivateRelaxedMode(context)
            false
        }
    }

    /**
     * 激活宽松模式（主备证书均失败时调用）
     */
    fun activateRelaxedMode(context: Context) {
        val prefs = getPrefs(context)
        if (!prefs.getBoolean(KEY_RELAXED_ACTIVE, false)) {
            // 首次激活，记录开始时间
            prefs.edit()
                .putBoolean(KEY_RELAXED_ACTIVE, true)
                .putLong(KEY_RELAXED_START, System.currentTimeMillis())
                .apply()

            // 上报 Sentry（ARCH §4.7）
            Sentry.captureMessage("cert_pinning_fallback activated")
            Timber.w("Cert pinning: relaxed mode activated (max 72h)")
        }
    }

    /**
     * 尝试恢复严格模式（每次冷启动 + 每 6 小时调用）
     */
    fun tryRestoreStrictMode(context: Context) {
        deactivateRelaxedMode(context)
        Timber.d("Cert pinning: attempting to restore strict mode")
    }

    /**
     * 停用宽松模式
     */
    private fun deactivateRelaxedMode(context: Context) {
        getPrefs(context).edit()
            .remove(KEY_RELAXED_ACTIVE)
            .remove(KEY_RELAXED_START)
            .apply()
    }

    private fun getPrefs(context: Context): SharedPreferences {
        return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }
}
