package com.signinput.ime.data.local

import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import android.content.Context
import com.signinput.ime.data.local.entity.CacheEntity
import com.signinput.ime.data.local.entity.OfflineQueueEntity
import com.signinput.ime.data.local.entity.UserPreferenceEntity
import com.signinput.ime.data.local.entity.TemplateEntity
import net.sqlcipher.database.SupportFactory

/**
 * Room 数据库配置
 *
 * SQLCipher 加密边界（ARCH §4.5）：
 * ┌──────────────────────┬──────────┬─────────────────────────────────────┐
 * │ 表名                 │ 加密     │ 理由                                │
 * ├──────────────────────┼──────────┼─────────────────────────────────────┤
 * │ offline_queue        │ ✅ 加密  │ 存储用户待发送原始文本（最敏感）     │
 * │ cache                │ ✅ 加密  │ 存储输入原文 + 优化结果             │
 * │ user_preferences     │ ✅ 加密  │ 存储偏好设置（可推断听障身份）      │
 * │ template_library     │ ❌ 不加密 │ 预置公共数据，不含个人信息         │
 * │ usage_stats_local    │ ❌ 不加密 │ 聚合统计，不含输入内容             │
 * └──────────────────────┴──────────┴─────────────────────────────────────┘
 *
 * 注意：此处使用统一加密数据库（实际项目可拆分为加密库 + 非加密库以优化性能）
 * SQLCipher 写入优化（ARCH §4.5）：
 * - WAL 模式：减少读写锁竞争
 * - 批量写入：cache 攒 10 条或 2 秒批量写入
 * - 所有写操作在 Dispatchers.IO.limitedParallelism(1) 执行
 */
@Database(
    entities = [
        CacheEntity::class,
        OfflineQueueEntity::class,
        UserPreferenceEntity::class,
        TemplateEntity::class,
    ],
    version = 1,
    exportSchema = true
)
abstract class SignInputDatabase : RoomDatabase() {

    abstract fun cacheDao(): CacheDao
    abstract fun offlineQueueDao(): OfflineQueueDao
    abstract fun userPreferenceDao(): UserPreferenceDao
    abstract fun templateDao(): TemplateDao

    companion object {
        private const val DB_NAME = "signinput_encrypted.db"

        @Volatile
        private var INSTANCE: SignInputDatabase? = null

        fun getInstance(context: Context, passphrase: ByteArray): SignInputDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: buildDatabase(context, passphrase).also { INSTANCE = it }
            }
        }

        private fun buildDatabase(context: Context, passphrase: ByteArray): SignInputDatabase {
            // ✅ 直接传入 ByteArray，不经过 String 中转，避免 JVM 字符串常量池缓存明文密钥（ARCH §4.5 内存安全）
            // String 对象在 JVM 中不可变且受常量池管理，无法手动从内存清除，攻击者通过内存 dump 可读取明文密钥
            val factory = SupportFactory(passphrase)
            return Room.databaseBuilder(
                context.applicationContext,
                SignInputDatabase::class.java,
                DB_NAME
            )
                .openHelperFactory(factory)
                // WAL 模式：读写并发，减少锁竞争（ARCH §4.5）
                .setJournalMode(JournalMode.WRITE_AHEAD_LOGGING)
                .build()
        }
    }
}
