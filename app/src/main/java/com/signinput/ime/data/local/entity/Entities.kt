package com.signinput.ime.data.local.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * L2 缓存表（加密，ARCH §4.5）
 * 存储用户输入原文 + 优化结果，容量 500 条
 */
@Entity(
    tableName = "cache",
    indices = [Index(value = ["original_text"], unique = true)]
)
data class CacheEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0,

    @ColumnInfo(name = "original_text")
    val originalText: String,

    @ColumnInfo(name = "optimized_text")
    val optimizedText: String,

    @ColumnInfo(name = "hit_count")
    val hitCount: Int = 1,

    @ColumnInfo(name = "created_at")
    val createdAt: Long = System.currentTimeMillis(),

    @ColumnInfo(name = "last_used_at")
    val lastUsedAt: Long = System.currentTimeMillis()
)

/**
 * 离线队列表（加密，ARCH §4.5）
 * 保留 24 小时，队列上限 50 条（ARCH §4.4 L3 弱网智能队列）
 */
@Entity(tableName = "offline_queue")
data class OfflineQueueEntity(
    @PrimaryKey
    val id: String,  // UUID

    @ColumnInfo(name = "text")
    val text: String,  // 待发送的原始文本（最敏感数据，必须加密）

    @ColumnInfo(name = "mode")
    val mode: String,

    @ColumnInfo(name = "retry_count")
    val retryCount: Int = 0,

    @ColumnInfo(name = "created_at")
    val createdAt: Long = System.currentTimeMillis(),

    /** 过期时间 = createdAt + 24 小时 */
    @ColumnInfo(name = "expires_at")
    val expiresAt: Long = createdAt + 24 * 60 * 60 * 1000L
)

/**
 * 用户偏好设置表（加密，ARCH §4.5）
 * 存储模式选择等偏好（可间接推断听障身份，必须加密）
 */
@Entity(tableName = "user_preferences")
data class UserPreferenceEntity(
    @PrimaryKey
    val key: String,

    val value: String,

    @ColumnInfo(name = "updated_at")
    val updatedAt: Long = System.currentTimeMillis()
)

/**
 * 高频场景模板库（不加密，ARCH §4.5）
 * 预置 500 条公共数据，不含用户个人信息
 */
@Entity(
    tableName = "template_library",
    indices = [Index(value = ["sign_text"])]
)
data class TemplateEntity(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0,

    /** 手语语序输入 */
    @ColumnInfo(name = "sign_text")
    val signText: String,

    /** 自然语序输出 */
    @ColumnInfo(name = "natural_text")
    val naturalText: String,

    /** 使用频率权重（用于排序） */
    @ColumnInfo(name = "frequency")
    val frequency: Int = 0
)
