package com.signinput.ime.data.remote

import com.google.gson.annotations.SerializedName

/**
 * 语序优化 API 请求体（ARCH §6.1）
 *
 * POST /api/v1/optimize
 */
data class OptimizeRequest(
    /** 用户输入的文本（手语语序） */
    @SerializedName("text")
    val text: String,

    /**
     * 优化模式
     * - "sign_reorder": 语序重排（智能语序模式）
     * - "normal": 标准模式
     */
    @SerializedName("mode")
    val mode: String,

    /** 上下文（可选，提升优化质量） */
    @SerializedName("context")
    val context: String? = null
)

/**
 * 语序优化 API 响应体（ARCH §6.1）
 */
data class OptimizeResponse(
    /** 优化后的文本 */
    @SerializedName("optimized")
    val optimized: String,

    /** 置信度 0.0 ~ 1.0 */
    @SerializedName("confidence")
    val confidence: Double,

    /** 处理耗时（毫秒） */
    @SerializedName("processing_time_ms")
    val processingTimeMs: Long
)

/**
 * 用户注册 API 请求体（ARCH §6.3）
 *
 * POST /api/v1/user/register
 */
data class RegisterRequest(
    @SerializedName("device_id")
    val deviceId: String,

    @SerializedName("preferences")
    val preferences: Map<String, Any> = emptyMap()
)

/**
 * 用户注册 API 响应体（ARCH §6.3）
 */
data class RegisterResponse(
    @SerializedName("user_id")
    val userId: String,

    @SerializedName("jwt_token")
    val jwtToken: String
)

/**
 * Token 刷新 API 响应体（ARCH §6.3）
 *
 * POST /api/v1/user/refresh
 */
data class TokenRefreshResponse(
    @SerializedName("jwt_token")
    val jwtToken: String
)

/**
 * 统一错误响应格式（ARCH §12.2）
 */
data class ApiError(
    @SerializedName("error")
    val error: ErrorDetail
)

data class ErrorDetail(
    /** 错误码，格式：<DOMAIN>_<CODE>，如 OPT_001, AUTH_002 */
    @SerializedName("code")
    val code: String,

    /** 用户可见的错误提示 */
    @SerializedName("message")
    val message: String
)
