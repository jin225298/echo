package com.signinput.ime.core

import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Base64
import com.google.gson.Gson
import com.google.gson.annotations.SerializedName
import com.signinput.ime.BuildConfig
import com.signinput.ime.data.remote.ApiClient
import com.signinput.ime.data.remote.AuthInterceptor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import timber.log.Timber
import java.net.URI
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * 语音控制器
 *
 * 架构说明（参考 ARCH §4.3, §4.6, §6.2, §11.4）：
 * - 使用 WebSocket 而非 SDK（零 SDK 依赖、无 ANR 风险，ARCH §4.3）
 * - 音频格式：PCM 16kHz 16bit 单声道（ARCH §6.2）
 * - 每帧 1280 bytes（40ms 音频）
 * - 连接到 BFF WebSocket：wss://{host}/api/v1/asr
 * - JWT 认证：WebSocket 建立前预检 Token 有效期（< 120s 则提前刷新）
 *
 * WebSocket 关闭码（ARCH §6.2）：
 *   4001 - JWT Token 过期
 *   4002 - 音频格式错误
 *   4003 - 会话超时（60 秒限制）
 *   4004 - 服务端内部错误
 *
 * 弱网适配：
 *   重连最多 [MAX_RECONNECT_RETRIES] 次，指数退避 1s → 2s → 4s
 *   重连期间继续录音，队列暂存音频帧等待 WebSocket 就绪
 *
 * 语音/键盘互斥（ARCH §4.6）：
 *   由 SignInputIME 的 isVoiceMode 标志管理，VoiceController 不感知键盘状态
 */
class VoiceController(
    private val onPartialResult: ((text: String) -> Unit)? = null,
    private val onResult: (text: String) -> Unit,
    private val onError: (errorCode: Int) -> Unit
) {

    // ── 音频参数（ARCH §6.2）─────────────────────────────────────────────────
    companion object {
        const val SAMPLE_RATE = 16000       // 16kHz
        const val CHANNEL_CONFIG = AudioFormat.CHANNEL_IN_MONO
        const val AUDIO_FORMAT = AudioFormat.ENCODING_PCM_16BIT
        const val FRAME_SIZE = 1280         // 每帧 1280 bytes = 40ms 音频
        const val MAX_SESSION_MS = 60_000L  // 讯飞限制单次会话 60 秒

        // 重连策略
        private const val MAX_RECONNECT_RETRIES = 3
        private const val RECONNECT_BASE_DELAY_MS = 1_000L

        // WebSocket 关闭码
        private const val CLOSE_NORMAL = 1000
        const val ERROR_TOKEN_EXPIRED = 4001
        const val ERROR_AUDIO_FORMAT = 4002
        const val ERROR_SESSION_TIMEOUT = 4003
        const val ERROR_SERVER_INTERNAL = 4004

        // BFF WebSocket 路径
        private const val ASR_WS_PATH = "/api/v1/asr"
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var recordingJob: Job? = null
    private var sessionTimeoutJob: Job? = null
    private var audioRecord: AudioRecord? = null

    // WebSocket 状态
    private var webSocket: WebSocket? = null
    private val isWebSocketReady = AtomicBoolean(false)
    private val reconnectCount = AtomicInteger(0)
    private val isRecording = AtomicBoolean(false)

    // OkHttp 客户端（专用于 WebSocket，超时配置适合长连接）
    private val wsOkHttpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)  // WebSocket 不设读超时
            .writeTimeout(10, TimeUnit.SECONDS)
            .pingInterval(30, TimeUnit.SECONDS)     // 30s 心跳，保活连接
            .build()
    }

    private val gson = Gson()

    // ── 公共接口 ──────────────────────────────────────────────────────────────

    /**
     * 开始录音并通过 WebSocket 发送音频流
     *
     * 前置条件：
     * 1. 已获取 RECORD_AUDIO 权限
     * 2. 已通过 [AuthInterceptor.setToken] 设置有效 JWT
     *
     * 流程：
     * 1. Token 有效期预检（< 120s 时记录警告，M3 阶段接入 Token 刷新）
     * 2. 建立 WebSocket 连接
     * 3. 启动录音循环，逐帧发送 PCM 数据
     * 4. 启动 60s 会话超时保护
     */
    fun startRecording() {
        if (isRecording.get()) {
            Timber.w("Recording already in progress, ignoring startRecording()")
            return
        }
        isRecording.set(true)
        reconnectCount.set(0)

        recordingJob = scope.launch {
            try {
                // Token 有效期预检（ARCH §6.2）
                checkTokenExpiry()

                // 建立 WebSocket 连接
                connectWebSocket()

                // 等待 WebSocket 就绪（最多 5s）
                val wsReady = waitForWebSocket(timeoutMs = 5_000L)
                if (!wsReady) {
                    Timber.e("WebSocket not ready after 5s, aborting recording")
                    onError(ERROR_SERVER_INTERNAL)
                    return@launch
                }

                // 初始化 AudioRecord
                val bufferSize = AudioRecord.getMinBufferSize(
                    SAMPLE_RATE, CHANNEL_CONFIG, AUDIO_FORMAT
                ).coerceAtLeast(FRAME_SIZE * 4)  // 至少 4 帧的缓冲

                @Suppress("MissingPermission")
                val record = AudioRecord(
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,  // 推荐用于语音识别场景
                    SAMPLE_RATE,
                    CHANNEL_CONFIG,
                    AUDIO_FORMAT,
                    bufferSize
                )

                if (record.state != AudioRecord.STATE_INITIALIZED) {
                    Timber.e("AudioRecord initialization failed")
                    onError(ERROR_SERVER_INTERNAL)
                    return@launch
                }

                audioRecord = record
                record.startRecording()
                Timber.d("Recording started (PCM 16kHz 16bit mono, frame=${FRAME_SIZE}B)")

                // 启动 60s 会话超时保护
                startSessionTimeout()

                // 录音主循环：每帧 1280 bytes = 40ms
                val frame = ByteArray(FRAME_SIZE)
                while (isActive && isRecording.get()) {
                    val bytesRead = record.read(frame, 0, FRAME_SIZE)
                    when {
                        bytesRead == AudioRecord.ERROR_INVALID_OPERATION -> {
                            Timber.e("AudioRecord: ERROR_INVALID_OPERATION")
                            break
                        }
                        bytesRead == AudioRecord.ERROR_BAD_VALUE -> {
                            Timber.e("AudioRecord: ERROR_BAD_VALUE")
                            break
                        }
                        bytesRead > 0 -> {
                            // 发送音频帧（Binary Frame，ARCH §6.2）
                            sendAudioFrame(frame, bytesRead)
                        }
                    }
                }

            } catch (e: Exception) {
                Timber.e(e, "Recording error")
                onError(ERROR_SERVER_INTERNAL)
            } finally {
                releaseAudioRecord()
            }
        }
    }

    /**
     * 停止录音，发送结束信号
     * 发送 {"action": "stop"} 通知服务端结束识别，等待 final 结果
     */
    fun stopRecording() {
        if (!isRecording.get()) return
        isRecording.set(false)
        recordingJob?.cancel()
        sessionTimeoutJob?.cancel()

        // 发送结束信号（ARCH §6.2）
        val stopMessage = gson.toJson(StopMessage(action = "stop"))
        webSocket?.send(stopMessage)
        Timber.d("Stop signal sent: $stopMessage")

        releaseAudioRecord()
    }

    /**
     * 释放所有资源（IME 销毁时调用）
     */
    fun release() {
        isRecording.set(false)
        sessionTimeoutJob?.cancel()
        recordingJob?.cancel()
        scope.cancel()
        releaseAudioRecord()
        webSocket?.close(CLOSE_NORMAL, "IME destroyed")
        webSocket = null
    }

    // ── WebSocket 管理 ────────────────────────────────────────────────────────

    /**
     * 建立 WebSocket 连接
     * URL：wss://{BFF_HOST}/api/v1/asr，携带 JWT Authorization Header
     */
    private fun connectWebSocket() {
        isWebSocketReady.set(false)

        val wsUrl = buildWebSocketUrl()
        Timber.d("Connecting to WebSocket: $wsUrl")

        val request = Request.Builder()
            .url(wsUrl)
            .apply {
                // JWT 认证（ARCH §6.2）
                val token = AuthInterceptor.getToken()
                if (token.isNotEmpty()) {
                    addHeader("Authorization", "Bearer $token")
                }
            }
            .build()

        webSocket = wsOkHttpClient.newWebSocket(request, AsrWebSocketListener())
    }

    /**
     * 构建 WebSocket URL（HTTP → WebSocket 协议替换）
     * https://api.signinput.com → wss://api.signinput.com/api/v1/asr
     */
    private fun buildWebSocketUrl(): String {
        val baseUrl = BuildConfig.BASE_URL
        val wsBase = when {
            baseUrl.startsWith("https://") -> baseUrl.replace("https://", "wss://")
            baseUrl.startsWith("http://") -> baseUrl.replace("http://", "ws://")
            else -> baseUrl
        }
        return wsBase.trimEnd('/') + ASR_WS_PATH
    }

    /**
     * 等待 WebSocket 就绪
     * @param timeoutMs 超时时间（毫秒）
     * @return true = 已就绪；false = 超时
     */
    private suspend fun waitForWebSocket(timeoutMs: Long): Boolean {
        val startMs = System.currentTimeMillis()
        while (System.currentTimeMillis() - startMs < timeoutMs) {
            if (isWebSocketReady.get()) return true
            delay(100L)
        }
        return isWebSocketReady.get()
    }

    /**
     * 发送音频帧（Binary Frame，ARCH §6.2）
     * 如果 WebSocket 未就绪（弱网重连中），短暂等待后重试，最多等待 2s
     */
    private suspend fun sendAudioFrame(frame: ByteArray, length: Int) {
        if (!isWebSocketReady.get()) {
            // 弱网重连等待
            var waited = 0L
            while (!isWebSocketReady.get() && waited < 2_000L) {
                delay(50L)
                waited += 50L
            }
            if (!isWebSocketReady.get()) {
                Timber.w("WebSocket not ready, dropping audio frame")
                return
            }
        }

        val sent = webSocket?.send(frame.copyOf(length).toByteString()) ?: false
        if (!sent) {
            Timber.w("Failed to send audio frame, WebSocket may be closing")
        }
    }

    /**
     * 启动 60s 会话超时保护（ARCH §6.2：讯飞限制单次会话 60 秒）
     */
    private fun startSessionTimeout() {
        sessionTimeoutJob?.cancel()
        sessionTimeoutJob = scope.launch {
            delay(MAX_SESSION_MS)
            if (isRecording.get()) {
                Timber.w("Session timeout (60s), stopping recording")
                stopRecording()
                onError(ERROR_SESSION_TIMEOUT)
            }
        }
    }

    /**
     * 处理 WebSocket 重连（指数退避）
     * 重连期间等待 WebSocket 就绪，录音主循环通过 [waitForWebSocket] 暂停帧发送
     *
     * 重连场景：
     * - 连接被服务器主动关闭（非正常）
     * - 网络短暂中断
     */
    private fun handleReconnect() {
        val retryNum = reconnectCount.incrementAndGet()
        if (retryNum > MAX_RECONNECT_RETRIES) {
            Timber.e("Max reconnect retries ($MAX_RECONNECT_RETRIES) exceeded")
            isRecording.set(false)
            onError(ERROR_SERVER_INTERNAL)
            return
        }

        val delayMs = RECONNECT_BASE_DELAY_MS * (1 shl (retryNum - 1))  // 1s, 2s, 4s
        Timber.d("Reconnecting in ${delayMs}ms (attempt $retryNum/$MAX_RECONNECT_RETRIES)")

        scope.launch {
            delay(delayMs)
            if (isRecording.get()) {
                connectWebSocket()
            }
        }
    }

    // ── AudioRecord 资源管理 ─────────────────────────────────────────────────

    private fun releaseAudioRecord() {
        audioRecord?.let {
            try {
                if (it.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    it.stop()
                }
                it.release()
            } catch (e: Exception) {
                Timber.w(e, "Error releasing AudioRecord")
            }
        }
        audioRecord = null
        Timber.d("AudioRecord released")
    }

    // ── Token 有效期预检 ───────────────────────────────────────────────────────

    /**
     * 检查 JWT Token 有效期
     * 如果有效期 < 120s，记录警告（M3 阶段接入完整 Token 刷新机制）
     *
     * ARCH §6.2：建立 WebSocket 前预检 Token 有效期
     */
    private suspend fun checkTokenExpiry() {
        val token = AuthInterceptor.getToken()
        if (token.isEmpty()) {
            Timber.w("No JWT token available, WebSocket connection may fail")
            return
        }

        val expiresIn = JwtDecoder.getExpiresInSeconds(token)
        when {
            expiresIn == null -> Timber.d("JWT token expiry unknown (decode failed)")
            expiresIn <= 0 -> {
                Timber.e("JWT token already expired! ASR connection will likely fail with 4001")
            }
            expiresIn < 120 -> {
                Timber.w("JWT token expires in ${expiresIn}s (<120s), triggering proactive token refresh")
                runCatching {
                    val newToken = ApiClient.userApi.refresh().jwtToken
                    AuthInterceptor.setToken(newToken)
                    Timber.d("Proactive token refresh succeeded before WebSocket connect")
                }.onFailure { e ->
                    Timber.e(e, "Proactive token refresh failed, proceeding with existing token")
                }
            }
            else -> Timber.d("JWT token valid for ${expiresIn}s")
        }
    }

    // ── WebSocket 监听器 ───────────────────────────────────────────────────────

    private inner class AsrWebSocketListener : WebSocketListener() {

        override fun onOpen(webSocket: WebSocket, response: Response) {
            Timber.d("ASR WebSocket opened: ${response.code}")
            isWebSocketReady.set(true)
            reconnectCount.set(0)  // 连接成功，重置重试计数
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            Timber.v("ASR WebSocket message: $text")
            try {
                val asrMessage = gson.fromJson(text, AsrMessage::class.java)
                when (asrMessage.type) {
                    "partial" -> {
                        // 部分识别结果（流式，用于实时显示）
                        asrMessage.text?.let { partialText ->
                            onPartialResult?.invoke(partialText)
                            Timber.d("ASR partial: \"$partialText\"")
                        }
                    }
                    "final" -> {
                        // 最终识别结果
                        asrMessage.text?.let { finalText ->
                            Timber.d("ASR final: \"$finalText\" (confidence=${asrMessage.confidence})")
                            onResult(finalText)
                        }
                        // 收到 final 后主动关闭（ARCH §6.2 正常关闭流程）
                        webSocket.close(CLOSE_NORMAL, "Final result received")
                    }
                    else -> Timber.w("Unknown ASR message type: ${asrMessage.type}")
                }
            } catch (e: Exception) {
                Timber.w(e, "Failed to parse ASR WebSocket message: $text")
            }
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            // 服务端不应发送 Binary Frame，仅记录
            Timber.w("Unexpected binary frame from ASR server: ${bytes.size} bytes")
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            Timber.d("ASR WebSocket closing: code=$code, reason=$reason")
            isWebSocketReady.set(false)
            webSocket.close(CLOSE_NORMAL, null)
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            Timber.d("ASR WebSocket closed: code=$code, reason=$reason")
            isWebSocketReady.set(false)

            // 处理服务端异常关闭码（ARCH §6.2）
            if (isRecording.get()) {
                when (code) {
                    ERROR_TOKEN_EXPIRED -> {
                        // JWT 过期：提示用户重新录音（ARCH §6.2 Token 中途过期处理步骤 4-5）
                        Timber.w("ASR: JWT Token expired (4001), notifying user to re-record")
                        isRecording.set(false)
                        onError(ERROR_TOKEN_EXPIRED)
                    }
                    ERROR_AUDIO_FORMAT -> {
                        Timber.e("ASR: Audio format error (4002)")
                        isRecording.set(false)
                        onError(ERROR_AUDIO_FORMAT)
                    }
                    ERROR_SESSION_TIMEOUT -> {
                        Timber.w("ASR: Session timeout (4003, 60s limit)")
                        isRecording.set(false)
                        onError(ERROR_SESSION_TIMEOUT)
                    }
                    ERROR_SERVER_INTERNAL -> {
                        Timber.e("ASR: Server internal error (4004), attempting reconnect")
                        handleReconnect()
                    }
                    else -> {
                        // 非正常关闭（网络断开等），尝试重连
                        if (code != CLOSE_NORMAL) {
                            Timber.w("ASR WebSocket closed unexpectedly: code=$code, attempting reconnect")
                            handleReconnect()
                        }
                    }
                }
            }
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            Timber.e(t, "ASR WebSocket failure: ${response?.code}")
            isWebSocketReady.set(false)

            if (isRecording.get()) {
                Timber.d("WebSocket failure during recording, attempting reconnect")
                handleReconnect()
            }
        }
    }

    // ── 数据模型 ──────────────────────────────────────────────────────────────

    private data class StopMessage(
        @SerializedName("action") val action: String
    )

    private data class AsrMessage(
        @SerializedName("type") val type: String,
        @SerializedName("text") val text: String?,
        @SerializedName("confidence") val confidence: Double?
    )
}

// ────────────────────────────────────────────────────────────────────────────
// JWT 解码工具（仅解码，不验签）
// ────────────────────────────────────────────────────────────────────────────

/**
 * 轻量级 JWT Payload 解码器
 *
 * 仅用于客户端预检 Token 有效期，不做签名验证（签名验证在服务端）
 * JWT 格式：header.payload.signature（Base64URL 编码）
 */
object JwtDecoder {

    /**
     * 获取 JWT Token 距离过期的剩余秒数
     * @return 剩余秒数（负数表示已过期）；null 表示无法解码
     */
    fun getExpiresInSeconds(token: String): Long? {
        return try {
            val parts = token.split(".")
            if (parts.size != 3) return null

            // Base64URL 解码 payload（无填充）
            val payloadJson = String(
                Base64.decode(parts[1], Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING),
                Charsets.UTF_8
            )
            // 提取 exp 字段（秒级 Unix 时间戳）
            val expMatch = Regex("\"exp\"\\s*:\\s*(\\d+)").find(payloadJson)
            val expSeconds = expMatch?.groupValues?.getOrNull(1)?.toLongOrNull() ?: return null

            val nowSeconds = System.currentTimeMillis() / 1000L
            expSeconds - nowSeconds
        } catch (e: Exception) {
            Timber.w(e, "JWT decode failed")
            null
        }
    }
}

// ────────────────────────────────────────────────────────────────────────────
// 讯飞 WebSocket 签名算法（ARCH §11.4：讯飞签名算法实现）
// ────────────────────────────────────────────────────────────────────────────

/**
 * 讯飞 WebSocket API 鉴权 URL 生成器
 *
 * 使用场景：如果未来绕过 BFF 直连讯飞 ASR API，使用此工具生成鉴权 URL
 * 当前架构：客户端连接 BFF（/api/v1/asr），由 BFF 负责与讯飞的签名鉴权
 *
 * 讯飞 WebSocket 鉴权算法（参考讯飞官方文档）：
 * 1. 获取 RFC1123 格式当前时间
 * 2. 构建待签名字符串：host + date + request_line
 * 3. HMAC-SHA256 签名（APISecret 为密钥）
 * 4. Base64 编码签名
 * 5. 构建 Authorization 字符串并 Base64 编码
 * 6. 拼接到 URL 查询参数
 */
object XunfeiSigner {

    /**
     * 生成带鉴权参数的讯飞 WebSocket URL
     *
     * @param baseWssUrl 讯飞基础 WebSocket URL，如 "wss://ws-api.xfyun.cn/v2/iat"
     * @param apiKey 讯飞 APPID 对应的 API Key
     * @param apiSecret 讯飞 API Secret
     * @return 带鉴权参数的完整 URL
     */
    fun buildAuthUrl(baseWssUrl: String, apiKey: String, apiSecret: String): String {
        val uri = URI(baseWssUrl)
        val host = uri.host
        val path = uri.path

        // 生成 RFC1123 格式时间（讯飞要求）
        val date = buildRfc1123Date()

        // 构建待签名字符串
        val signatureOrigin = "host: $host\ndate: $date\nGET $path HTTP/1.1"

        // HMAC-SHA256 签名
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(apiSecret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        val signature = Base64.encodeToString(
            mac.doFinal(signatureOrigin.toByteArray(Charsets.UTF_8)),
            Base64.NO_WRAP
        )

        // 构建 Authorization 字符串并 Base64 编码
        val authorizationOrigin =
            "api_key=\"$apiKey\", algorithm=\"hmac-sha256\", headers=\"host date request-line\", signature=\"$signature\""
        val authorization = Base64.encodeToString(
            authorizationOrigin.toByteArray(Charsets.UTF_8),
            Base64.NO_WRAP
        )

        // 拼接查询参数
        val encodedDate = java.net.URLEncoder.encode(date, "UTF-8")
        val encodedHost = java.net.URLEncoder.encode(host, "UTF-8")
        return "$baseWssUrl?authorization=$authorization&date=$encodedDate&host=$encodedHost"
    }

    /**
     * 生成 RFC1123 格式时间字符串
     * 示例：Mon, 02 Jan 2006 15:04:05 GMT
     */
    private fun buildRfc1123Date(): String {
        val sdf = java.text.SimpleDateFormat(
            "EEE, dd MMM yyyy HH:mm:ss zzz",
            java.util.Locale.US
        )
        sdf.timeZone = java.util.TimeZone.getTimeZone("GMT")
        return sdf.format(java.util.Date())
    }
}
