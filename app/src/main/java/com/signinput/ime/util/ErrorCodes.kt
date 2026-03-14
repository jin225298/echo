package com.signinput.ime.util

/**
 * API 错误码常量（ARCH §12.2）
 */
object ErrorCodes {
    // 优化服务
    const val OPT_001 = "OPT_001"  // 优化服务超时
    const val OPT_002 = "OPT_002"  // 优化服务内部错误

    // 语音识别
    const val ASR_001 = "ASR_001"  // 语音识别失败
    const val ASR_002 = "ASR_002"  // 语音识别超时
    const val ASR_003 = "ASR_003"  // WebSocket 会话超时（60 秒）

    // 认证
    const val AUTH_001 = "AUTH_001"  // Token 无效
    const val AUTH_002 = "AUTH_002"  // Token 过期

    // WebSocket 关闭码（ARCH §6.2）
    const val WS_JWT_EXPIRED = 4001
    const val WS_AUDIO_FORMAT_ERROR = 4002
    const val WS_SESSION_TIMEOUT = 4003
    const val WS_SERVER_ERROR = 4004
}
