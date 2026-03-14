package com.signinput.ime.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import com.signinput.ime.data.local.entity.CacheEntity
import com.signinput.ime.data.local.entity.OfflineQueueEntity
import com.signinput.ime.data.local.entity.UserPreferenceEntity
import com.signinput.ime.data.local.entity.TemplateEntity

/**
 * 缓存表 DAO（L2 本地缓存，ARCH §4.2）
 * 容量上限 500 条，超出时删除最久未使用的记录
 */
@Dao
interface CacheDao {

    @Query("SELECT * FROM cache WHERE original_text = :text LIMIT 1")
    suspend fun queryByText(text: String): CacheEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(entity: CacheEntity)

    /** 更新命中次数和最后使用时间 */
    @Query("UPDATE cache SET hit_count = hit_count + 1, last_used_at = :now WHERE original_text = :text")
    suspend fun updateHit(text: String, now: Long = System.currentTimeMillis())

    /** 获取缓存总数 */
    @Query("SELECT COUNT(*) FROM cache")
    suspend fun count(): Int

    /** 删除最久未使用的记录（超出容量时调用） */
    @Query("DELETE FROM cache WHERE id IN (SELECT id FROM cache ORDER BY last_used_at ASC LIMIT :count)")
    suspend fun deleteOldest(count: Int)

    @Query("DELETE FROM cache")
    suspend fun clearAll()
}

/**
 * 离线队列 DAO（ARCH §4.4 L3 弱网智能队列）
 */
@Dao
interface OfflineQueueDao {

    @Query("SELECT * FROM offline_queue ORDER BY created_at ASC")
    suspend fun getAll(): List<OfflineQueueEntity>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(entity: OfflineQueueEntity)

    @Query("DELETE FROM offline_queue WHERE id = :id")
    suspend fun deleteById(id: String)

    /** 删除已过期记录 */
    @Query("DELETE FROM offline_queue WHERE expires_at < :now")
    suspend fun deleteExpired(now: Long = System.currentTimeMillis())

    @Query("SELECT COUNT(*) FROM offline_queue")
    suspend fun count(): Int

    @Update
    suspend fun update(entity: OfflineQueueEntity)
}

/**
 * 用户偏好 DAO
 */
@Dao
interface UserPreferenceDao {

    @Query("SELECT value FROM user_preferences WHERE `key` = :key LIMIT 1")
    suspend fun get(key: String): String?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun set(entity: UserPreferenceEntity)

    @Query("DELETE FROM user_preferences WHERE `key` = :key")
    suspend fun delete(key: String)
}

/**
 * 模板库 DAO（L2 高频场景模板，ARCH §4.4）
 */
@Dao
interface TemplateDao {

    @Query("SELECT * FROM template_library WHERE sign_text = :signText LIMIT 1")
    suspend fun queryExact(signText: String): TemplateEntity?

    @Query("SELECT * FROM template_library ORDER BY frequency DESC LIMIT :limit")
    suspend fun getTopTemplates(limit: Int = 50): List<TemplateEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(templates: List<TemplateEntity>)
}
