package com.signinput.ime.core

import android.content.Context
import com.signinput.ime.data.local.CacheDao
import com.signinput.ime.data.local.OfflineQueueDao
import com.signinput.ime.data.local.entity.CacheEntity
import com.signinput.ime.data.local.entity.OfflineQueueEntity
import com.signinput.ime.data.model.OptimizeResult
import com.signinput.ime.data.remote.ApiClient
import com.signinput.ime.data.remote.OptimizeRequest
import com.signinput.ime.util.InputMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLPeerUnverifiedException
import java.util.UUID

/**
 * 语序优化引擎
 *
 * 架构说明（参考 ARCH §4.2, §4.4, §4.6）：
 *
 * 四级缓存架构：
 *   L1 内存 LRU（100 条）→ L2 SQLite 持久缓存（500 条）
 *   → L3 Redis（跨用户，BFF 侧）→ L4 LLM 推理
 *
 * 版本号乐观锁（ARCH §4.6）：
 *   优化完成后比对 [snapshotVersion] 与当前 [getTextSnapshot] 返回的版本
 *   版本不一致说明用户已继续输入，丢弃过期结果，不污染 UI
 *
 * 降级策略（分级超时，ARCH §4.2）：
 *   3 秒 → 回调 [onTimeoutWarn] 提示用户等待
 *   5 秒 → 降级为规则引擎兜底
 *   离线 → L1/L2 缓存 + 规则引擎
 *
 * L2 写入策略（ARCH §4.5）：
 *   攒够 [L2_BATCH_SIZE] 条 或 间隔 [L2_BATCH_INTERVAL_MS] 毫秒，批量写入
 *   所有 L2 写操作在 Dispatchers.IO.limitedParallelism(1) 执行
 */
class OptimizeEngine(
    private val context: Context,
    /** 获取当前文本快照（线程安全，由 SignInputIME 提供） */
    private val getTextSnapshot: suspend () -> Pair<String, Int>,
    /** L2 SQLite 缓存 DAO（可选，null 时跳过 L2 缓存） */
    private val cacheDao: CacheDao? = null,
    /** 离线队列 DAO（可选，null 时不入队） */
    private val offlineQueueDao: OfflineQueueDao? = null,
    /** 3s 超时警告回调（在主线程调用，通知 UI 显示"稍候"提示） */
    private val onTimeoutWarn: (() -> Unit)? = null
) {

    // L1 内存 LRU 缓存（容量 100）
    private val l1Cache = LruCache<String, String>(L1_MAX_SIZE)

    // L2 批量写入缓冲（攒够 10 条或每 2 秒批量写入，ARCH §4.5）
    private val l2WriteChannel = Channel<CacheEntity>(capacity = Channel.UNLIMITED)

    // L2 专用单线程调度器（ARCH §4.5：所有 SQLCipher 写操作在同一线程）
    private val l2Dispatcher = Dispatchers.IO.limitedParallelism(1)

    // 引擎生命周期 Scope（release() 时 cancel，停止 L2 批量写入协程）
    private val engineScope = CoroutineScope(SupervisorJob() + l2Dispatcher)

    companion object {
        private const val L1_MAX_SIZE = 100
        private const val L2_MAX_SIZE = 500
        private const val L2_BATCH_SIZE = 10
        private const val L2_BATCH_INTERVAL_MS = 2_000L
        private const val TIMEOUT_WARN_MS = 3_000L
        private const val TIMEOUT_FALLBACK_MS = 5_000L
        private const val MIN_TEXT_LENGTH = 2  // 少于 2 个字符不触发优化
        private const val OFFLINE_QUEUE_MAX = 50  // 离线队列上限 50 条（ARCH §4.4）
    }

    init {
        // 启动 L2 批量写入协程
        startL2BatchWriter()
    }

    /**
     * 执行语序优化（四级缓存 + 乐观锁）
     *
     * @param snapshotVersion 触发优化时的文本版本号
     * @param mode 输入模式（影响 API 请求的 mode 字段）
     * @return [OptimizeResult] 成功结果；
     *         null 表示版本过期（用户已继续输入），调用方应忽略；
     *         抛出异常表示意外错误
     */
    suspend fun optimize(
        snapshotVersion: Int,
        mode: InputMode = InputMode.SIGN_REORDER
    ): OptimizeResult? = withContext(Dispatchers.IO) {
        // ── 1. 获取文本快照（线程安全，投递到 GapBufferThread 读取）──────────
        val (text, currentVersion) = getTextSnapshot()

        // 版本校验：触发时版本 vs 读取时版本
        if (snapshotVersion != currentVersion) {
            Timber.d("Optimize skipped: version mismatch (snapshot=$snapshotVersion, current=$currentVersion)")
            return@withContext null  // 版本过期，丢弃
        }

        // 文本太短，不触发优化
        if (text.trim().length < MIN_TEXT_LENGTH) {
            return@withContext OptimizeResult(
                originalText = text,
                optimizedText = text,
                isSuccess = true,
                source = OptimizeResult.Source.ORIGINAL
            )
        }

        val normalizedText = text.trim()

        // ── 2. L1 内存缓存命中 ───────────────────────────────────────────────
        l1Cache[normalizedText]?.let { cached ->
            Timber.d("L1 cache hit: \"$normalizedText\" → \"$cached\"")
            return@withContext OptimizeResult(
                originalText = normalizedText,
                optimizedText = cached,
                isSuccess = true,
                source = OptimizeResult.Source.L1_CACHE
            )
        }

        // ── 3. L2 SQLite 持久缓存命中 ────────────────────────────────────────
        if (cacheDao != null) {
            val l2Entity = try {
                cacheDao.queryByText(normalizedText)
            } catch (e: Exception) {
                Timber.w(e, "L2 cache query failed, skipping")
                null
            }

            if (l2Entity != null) {
                Timber.d("L2 cache hit: \"$normalizedText\" → \"${l2Entity.optimizedText}\"")
                // 更新命中次数（fire-and-forget，不阻塞主流程）
                engineScope.launch {
                    try { cacheDao.updateHit(normalizedText) } catch (e: Exception) { /* 忽略 */ }
                }
                // 回写到 L1
                l1Cache.put(normalizedText, l2Entity.optimizedText)
                return@withContext OptimizeResult(
                    originalText = normalizedText,
                    optimizedText = l2Entity.optimizedText,
                    isSuccess = true,
                    source = OptimizeResult.Source.L2_CACHE
                )
            }
        }

        // ── 4. 网络 API 调用（L3 Redis + L4 LLM 在 BFF 侧处理）────────────────
        // 3s 超时警告 + 5s 降级兜底（ARCH §4.2 分级超时）
        return@withContext try {
            coroutineScope {
                // 3s 超时警告协程
                val warnJob = launch {
                    delay(TIMEOUT_WARN_MS)
                    Timber.d("Optimize timeout warning (3s): showing waiting hint")
                    onTimeoutWarn?.invoke()
                }

                // 5s 内完成 API 调用
                val response = withTimeoutOrNull(TIMEOUT_FALLBACK_MS) {
                    ApiClient.optimizeApi.optimize(
                        OptimizeRequest(
                            text = normalizedText,
                            mode = mode.apiValue,
                            context = null
                        )
                    )
                }

                warnJob.cancel()  // 取消警告（已拿到结果或已超时）

                if (response == null) {
                    // 5s 超时，降级到规则引擎
                    Timber.w("Optimize API timeout (5s), falling back to rule engine")
                    val fallbackText = RuleEngine.apply(normalizedText)
                    OptimizeResult(
                        originalText = normalizedText,
                        optimizedText = fallbackText,
                        isSuccess = fallbackText != normalizedText,
                        source = OptimizeResult.Source.RULE_ENGINE
                    )
                } else {
                    // ── 5. 结果返回后再次校验版本号 ──────────────────────────────
                    // 网络请求耗时 500-2000ms，期间用户可能继续输入
                    val (_, latestVersion) = getTextSnapshot()
                    if (snapshotVersion != latestVersion) {
                        Timber.d("Optimize result discarded after network: stale version (snapshot=$snapshotVersion, latest=$latestVersion)")
                        return@coroutineScope null  // 版本过期，丢弃
                    }

                    // 写入 L1 缓存
                    l1Cache.put(normalizedText, response.optimized)

                    // 异步写入 L2 缓存（批量写入，不阻塞当前协程）
                    enqueueL2Write(normalizedText, response.optimized)

                    OptimizeResult(
                        originalText = normalizedText,
                        optimizedText = response.optimized,
                        confidence = response.confidence,
                        processingTimeMs = response.processingTimeMs,
                        isSuccess = true,
                        source = OptimizeResult.Source.LLM
                    )
                }
            }
        } catch (e: UnknownHostException) {
            // 无网络连接
            Timber.w("No network, using rule engine fallback")
            handleOffline(normalizedText, mode)
        } catch (e: SSLPeerUnverifiedException) {
            // 证书固定验证失败（主备证书均不匹配，ARCH §4.7 宽松模式激活路径）
            Timber.w(e, "Cert pinning failure detected, activating relaxed mode")
            ApiClient.handleCertPinningFailure()  // 激活宽松模式 + 重建客户端，下次请求生效
            // 此次请求降级到规则引擎兜底
            val fallbackText = RuleEngine.apply(normalizedText)
            OptimizeResult(
                originalText = normalizedText,
                optimizedText = fallbackText,
                isSuccess = fallbackText != normalizedText,
                source = OptimizeResult.Source.RULE_ENGINE
            )
        } catch (e: SocketTimeoutException) {
            // Socket 超时（理论上已被 withTimeoutOrNull 覆盖，双重保护）
            Timber.w(e, "Socket timeout, falling back to rule engine")
            val fallbackText = RuleEngine.apply(normalizedText)
            OptimizeResult(
                originalText = normalizedText,
                optimizedText = fallbackText,
                isSuccess = fallbackText != normalizedText,
                source = OptimizeResult.Source.RULE_ENGINE
            )
        } catch (e: Exception) {
            Timber.w(e, "Optimize API failed, falling back to rule engine")
            val fallbackText = RuleEngine.apply(normalizedText)
            OptimizeResult(
                originalText = normalizedText,
                optimizedText = fallbackText,
                isSuccess = fallbackText != normalizedText,
                source = OptimizeResult.Source.RULE_ENGINE
            )
        }
    }

    // ── 离线处理：入队 + 规则引擎兜底 ──────────────────────────────────────

    /**
     * 离线时：
     * 1. 将文本加入离线队列（网络恢复后重发）
     * 2. 规则引擎兜底返回结果
     */
    private suspend fun handleOffline(text: String, mode: InputMode): OptimizeResult {
        // 入队离线队列（ARCH §4.4 L3 弱网智能队列）
        offlineQueueDao?.let { dao ->
            try {
                val count = dao.count()
                if (count < OFFLINE_QUEUE_MAX) {
                    dao.insert(
                        OfflineQueueEntity(
                            id = UUID.randomUUID().toString(),
                            text = text,
                            mode = mode.apiValue
                        )
                    )
                    Timber.d("Text queued offline: \"$text\" (queue size: ${count + 1})")
                } else {
                    Timber.w("Offline queue full ($OFFLINE_QUEUE_MAX), dropping item")
                }
            } catch (e: Exception) {
                Timber.w(e, "Failed to add to offline queue")
            }
        }

        // 规则引擎降级兜底
        val fallbackText = RuleEngine.apply(text)
        return OptimizeResult(
            originalText = text,
            optimizedText = fallbackText,
            isSuccess = fallbackText != text,
            source = OptimizeResult.Source.RULE_ENGINE
        )
    }

    // ── L2 批量写入 ───────────────────────────────────────────────────────────

    /**
     * 将优化结果加入 L2 写入队列（非阻塞）
     */
    private fun enqueueL2Write(originalText: String, optimizedText: String) {
        if (cacheDao == null) return
        l2WriteChannel.trySend(
            CacheEntity(
                originalText = originalText,
                optimizedText = optimizedText
            )
        )
    }

    /**
     * 启动 L2 批量写入协程
     * 策略：攒够 [L2_BATCH_SIZE] 条 或 超过 [L2_BATCH_INTERVAL_MS] 毫秒，批量写入
     * 所有写操作在 [l2Dispatcher]（单线程）执行（ARCH §4.5）
     */
    private fun startL2BatchWriter() {
        if (cacheDao == null) return

        // 使用 engineScope 确保随引擎生命周期一起取消
        engineScope.launch {
            val batch = mutableListOf<CacheEntity>()
            var lastFlushMs = System.currentTimeMillis()

            while (true) {
                // 非阻塞读取可用条目
                var item = l2WriteChannel.tryReceive().getOrNull()
                while (item != null) {
                    batch.add(item)
                    if (batch.size >= L2_BATCH_SIZE) break
                    item = l2WriteChannel.tryReceive().getOrNull()
                }

                val now = System.currentTimeMillis()
                val shouldFlush = batch.size >= L2_BATCH_SIZE ||
                        (batch.isNotEmpty() && now - lastFlushMs >= L2_BATCH_INTERVAL_MS)

                if (shouldFlush) {
                    flushL2Batch(batch)
                    batch.clear()
                    lastFlushMs = now
                }

                // 等待下一个周期（避免空转消耗 CPU）
                delay(200L)
            }
        }
    }

    /**
     * 执行批量 L2 写入（包括容量管理）
     */
    private suspend fun flushL2Batch(batch: List<CacheEntity>) {
        val dao = cacheDao ?: return
        if (batch.isEmpty()) return

        try {
            val currentCount = dao.count()
            val overflow = currentCount + batch.size - L2_MAX_SIZE
            if (overflow > 0) {
                // 删除最久未使用的记录，腾出空间
                dao.deleteOldest(overflow)
                Timber.d("L2 evicted $overflow oldest entries to make room")
            }
            // 批量写入
            batch.forEach { entity ->
                dao.insert(entity)
            }
            Timber.d("L2 batch write: ${batch.size} entries flushed")
        } catch (e: Exception) {
            Timber.w(e, "L2 batch write failed")
        }
    }

    /**
     * 清空 L1 内存缓存（切换账号/语言时调用）
     */
    fun clearL1Cache() {
        l1Cache.clear()
    }

    /**
     * 释放资源（IME 销毁时调用）
     * 停止 L2 批量写入协程，关闭写入 Channel
     */
    fun release() {
        l2WriteChannel.close()
        engineScope.cancel()
        Timber.d("OptimizeEngine released")
    }
}

/**
 * 简单 LRU 缓存（Java LinkedHashMap 实现）
 * accessOrder=true：按访问顺序淘汰，保证最久未使用的条目被优先删除
 */
private class LruCache<K, V>(private val maxSize: Int) :
    LinkedHashMap<K, V>(maxSize + 1, 0.75f, true) {
    override fun removeEldestEntry(eldest: Map.Entry<K, V>?) = size > maxSize
}
