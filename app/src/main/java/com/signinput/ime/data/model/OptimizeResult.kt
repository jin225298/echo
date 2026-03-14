package com.signinput.ime.data.model

/**
 * 优化结果数据模型（客户端内部流转使用）
 *
 * 注意：此模型不直接持久化到服务端
 * 服务端 OptimizeRecord 已做字段级加密 + 伪匿名化（ARCH §4.1.1）
 */
data class OptimizeResult(
    /** 用户输入的原始文本 */
    val originalText: String,
    /** 优化后的文本 */
    val optimizedText: String,
    /** 是否优化成功 */
    val isSuccess: Boolean,
    /** 置信度（0.0 ~ 1.0，LLM 返回） */
    val confidence: Double = 0.0,
    /** 处理耗时（毫秒） */
    val processingTimeMs: Long = 0L,
    /** 结果来源 */
    val source: Source = Source.ORIGINAL
) {
    enum class Source {
        /** 文本太短，直接使用原文 */
        ORIGINAL,
        /** L1 内存缓存命中 */
        L1_CACHE,
        /** L2 SQLite 缓存命中 */
        L2_CACHE,
        /** LLM 推理结果 */
        LLM,
        /** 规则引擎降级 */
        RULE_ENGINE
    }
}
