package com.signinput.ime.util

/**
 * 输入模式枚举
 *
 * 隐私说明（ARCH §11.3）：
 * - UI 层显示文案为"智能语序"（非"手语模式"），避免暴露用户身份
 * - API 请求中 mode 字段仅用于服务端路由，不存储到 OptimizeRecord
 */
enum class InputMode(
    /** 用户可见的显示名称（语义模糊化处理） */
    val displayName: String,
    /** API 请求中的 mode 值（ARCH §12.1） */
    val apiValue: String
) {
    /** 智能语序模式（手语语序重排） */
    SIGN_REORDER(
        displayName = "智能语序",
        apiValue = "sign_reorder"
    ),

    /** 标准输入模式 */
    NORMAL(
        displayName = "标准模式",
        apiValue = "normal"
    );

    companion object {
        fun fromApiValue(value: String): InputMode {
            return values().find { it.apiValue == value } ?: NORMAL
        }
    }
}
