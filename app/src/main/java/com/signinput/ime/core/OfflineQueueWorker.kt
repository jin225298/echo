package com.signinput.ime.core

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import com.signinput.ime.data.local.OfflineQueueDao
import com.signinput.ime.data.remote.ApiClient
import com.signinput.ime.data.remote.OptimizeRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import timber.log.Timber
import java.net.UnknownHostException

/**
 * 离线队列重发工作器（BUG-006 修复）
 *
 * 架构说明（ARCH §4.4 L3 弱网智能队列）：
 * - 监听网络恢复事件（ConnectivityManager.NetworkCallback）
 * - 网络恢复时自动触发 [replayOfflineQueue] 重发离线队列中的条目
 * - 重发成功后从数据库删除对应条目
 * - 过期条目（expires_at 超时）在每次重发前清理
 * - 网络再次断开时安全退出重发循环（不崩溃）
 *
 * 生命周期：
 * - 在 SignInputIME.onCreate() 中调用 [start]
 * - 在 SignInputIME.onDestroy() 中调用 [stop] 注销监听，释放资源
 */
class OfflineQueueWorker(
    private val context: Context,
    private val offlineQueueDao: OfflineQueueDao,
    private val optimizeScope: CoroutineScope
) {

    private val connectivityManager =
        context.getSystemService(ConnectivityManager::class.java)

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            // 网络恢复，触发离线队列重发
            Timber.d("OfflineQueueWorker: network available, starting replay")
            optimizeScope.launch {
                replayOfflineQueue()
            }
        }
    }

    /**
     * 注册网络恢复监听
     * 在 SignInputIME.onCreate() 中调用
     */
    fun start() {
        val request = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        connectivityManager.registerNetworkCallback(request, networkCallback)
        Timber.d("OfflineQueueWorker started, listening for network recovery")
    }

    /**
     * 注销网络监听，释放资源
     * 在 SignInputIME.onDestroy() 中调用
     */
    fun stop() {
        try {
            connectivityManager.unregisterNetworkCallback(networkCallback)
            Timber.d("OfflineQueueWorker stopped")
        } catch (e: IllegalArgumentException) {
            // 未注册过（start 未被调用或已注销），安全忽略
            Timber.w("OfflineQueueWorker: unregister called without prior register, ignoring")
        }
    }

    /**
     * 离线队列重发逻辑
     *
     * 执行步骤：
     * 1. 删除已过期条目（expires_at < now），防止过期数据重发
     * 2. 获取所有待重发条目（按 created_at 升序，保证先进先出）
     * 3. 逐条串行重发（避免并发打爆 API）
     * 4. 成功后删除对应条目；网络中断时安全退出循环
     */
    private suspend fun replayOfflineQueue() {
        // 1. 清理过期条目
        try {
            offlineQueueDao.deleteExpired()
        } catch (e: Exception) {
            Timber.w(e, "OfflineQueueWorker: failed to delete expired entries")
        }

        // 2. 获取待重发条目
        val pending = try {
            offlineQueueDao.getAll()
        } catch (e: Exception) {
            Timber.w(e, "OfflineQueueWorker: failed to fetch offline queue")
            return
        }

        if (pending.isEmpty()) {
            Timber.d("OfflineQueueWorker: offline queue is empty, nothing to replay")
            return
        }

        Timber.d("OfflineQueueWorker: replaying ${pending.size} queued item(s)")

        // 3. 逐条串行重发
        for (item in pending) {
            try {
                val response = ApiClient.optimizeApi.optimize(
                    OptimizeRequest(
                        text = item.text,
                        mode = item.mode,
                        context = null
                    )
                )
                // 重发成功：从队列删除
                offlineQueueDao.deleteById(item.id)
                Timber.d("OfflineQueueWorker: replayed item ${item.id}: \"${item.text}\" → \"${response.optimized}\"")
            } catch (e: UnknownHostException) {
                // 网络再次断开，停止重发，等待下次 onAvailable 回调
                Timber.w("OfflineQueueWorker: network lost during replay, stopping (will retry on next network recovery)")
                break
            } catch (e: Exception) {
                // 其他错误（服务端 5xx 等）：保留条目，下次网络恢复时重试
                Timber.w(e, "OfflineQueueWorker: failed to replay item ${item.id}, will retry later")
            }
        }
    }
}
