package com.signinput.ime.core

/**
 * 规则引擎（离线降级兜底）
 *
 * 架构说明（参考 ARCH §4.4, §5）：
 * - LLM 超时（>5秒）或离线时的最后兜底
 * - 基于预置 500 条高频场景模板（L2 模板库）
 * - MVP 阶段实现基础规则，v2 扩展
 */
object RuleEngine {

    /**
     * 高频手语语序模板（L2 模板库子集，预置 500 条）
     * Key: 手语语序输入，Value: 自然语序输出
     * TODO: M2 阶段从 Room 数据库 template_library 表加载完整 500 条
     */
    private val templates: Map<String, String> = mapOf(
        // 常见句式
        "我 饭 吃" to "我要吃饭",
        "饭 吃 我" to "我要吃饭",
        "我 医院 去" to "我去医院",
        "医院 我 去" to "我去医院",
        "我 水 喝" to "我要喝水",
        "我 厕所 去" to "我去厕所",
        "帮 我 谢谢" to "谢谢你帮我",
        "明天 我 你 见" to "我明天见你",
        "你 好 吗" to "你好吗",
        "我 好 不" to "我不太好",

        // 紧急场景
        "帮助 需要 我" to "我需要帮助",
        "叫 救护车 快" to "请快叫救护车",
        "警察 打电话 帮" to "请帮我打警察电话",
    )

    /**
     * 应用规则转换
     * 先尝试精确匹配，再尝试模糊匹配
     * @return 转换后的文本，无法转换则返回原文
     */
    fun apply(text: String): String {
        val normalized = text.trim()

        // 精确匹配
        templates[normalized]?.let { return it }

        // 简单分词后重排（基础规则）
        // TODO: M2 阶段实现更完整的规则引擎
        return normalized
    }
}
