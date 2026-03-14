package com.signinput.ime

import android.inputmethodservice.InputMethodService
import android.os.Handler
import android.os.HandlerThread
import android.provider.Settings
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.lifecycleScope
import com.signinput.ime.core.GapBuffer
import com.signinput.ime.core.OfflineQueueWorker
import com.signinput.ime.core.OptimizeEngine
import com.signinput.ime.core.VoiceController
import com.signinput.ime.data.local.SignInputDatabase
import com.signinput.ime.data.remote.ApiClient
import com.signinput.ime.data.remote.AuthInterceptor
import com.signinput.ime.data.remote.RegisterRequest
import com.signinput.ime.security.KeystoreManager
import com.signinput.ime.ui.keyboard.KeyboardViewController
import com.signinput.ime.ui.preview.PreviewViewController
import com.signinput.ime.util.InputMode
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import timber.log.Timber
import java.util.concurrent.atomic.AtomicInteger

/**
 * Sign-Input 输入法服务核心入口
 *
 * 架构说明（参考 ARCH §4.6）：
 * - 所有 GapBuffer 写操作通过 [bufferHandler]（HandlerThread）串行化，避免跨线程竞争
 * - [textVersion] 版本号：每次 GapBuffer 写入后自增，优化结果返回时校验版本，过期则丢弃
 * - InputConnection 是 Truth Source，GapBuffer 是"影子缓冲区"，单向同步 IC → GapBuffer
 * - 语音模式与键盘输入互斥：进入语音模式时禁用按键响应
 *
 * 四级缓存初始化：
 * - L1：OptimizeEngine 内部 LRU
 * - L2：Room SQLCipher cacheDao（[initDatabase] 初始化）
 * - L3：BFF 侧 Redis（无需客户端初始化）
 * - L4：BFF 侧 LLM（无需客户端初始化）
 */
class SignInputIME : InputMethodService(), LifecycleOwner {

    // ── Lifecycle（让 Service 支持 Lifecycle 感知组件） ─────────────────────
    private val lifecycleRegistry = LifecycleRegistry(this)
    override val lifecycle: Lifecycle get() = lifecycleRegistry

    // ── GapBuffer 单线程写入模型（ARCH §4.6） ────────────────────────────────
    /** GapBuffer 专用线程，所有文本写操作在此串行执行 */
    private val bufferThread = HandlerThread("GapBufferThread")
    private lateinit var bufferHandler: Handler

    /** 文本缓冲区，仅在 bufferThread 中访问 */
    private val gapBuffer = GapBuffer()

    /** 版本号乐观锁：每次写入后自增，优化结果返回时比对版本 */
    val textVersion = AtomicInteger(0)

    // ── 核心引擎 ─────────────────────────────────────────────────────────────
    private lateinit var optimizeEngine: OptimizeEngine
    private lateinit var voiceController: VoiceController
    /** 离线队列重发工作器（BUG-006 修复，网络恢复时自动触发重发） */
    private lateinit var offlineQueueWorker: OfflineQueueWorker

    // ── UI 控制器 ──────────────────────────────────────────────────────────
    private lateinit var keyboardViewController: KeyboardViewController
    private lateinit var previewViewController: PreviewViewController

    // ── 状态 ──────────────────────────────────────────────────────────────
    /** 当前输入模式：智能语序 or 标准模式 */
    private var currentMode: InputMode = InputMode.SIGN_REORDER

    /** 是否处于语音录制模式（与键盘互斥） */
    private var isVoiceMode: Boolean = false

    // ── 常量 ──────────────────────────────────────────────────────────────
    companion object {
        private const val MAX_TEXT_BEFORE_CURSOR = 200
        private const val OPTIMIZE_DEBOUNCE_MS = 800L

        /** SharedPreferences 存储 JWT Token（BUG-007） */
        private const val PREFS_AUTH = "auth_prefs"
        private const val KEY_JWT_TOKEN = "jwt_token"
    }

    // ────────────────────────────────────────────────────────────────────────
    // Lifecycle
    // ────────────────────────────────────────────────────────────────────────

    override fun onCreate() {
        super.onCreate()
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)

        // 启动 GapBuffer 专用线程
        bufferThread.start()
        bufferHandler = Handler(bufferThread.looper)

        // 初始化加密数据库（L2 缓存，ARCH §4.5）
        val db = initDatabase()

        // 初始化核心引擎
        optimizeEngine = OptimizeEngine(
            context = applicationContext,
            getTextSnapshot = ::getTextSnapshot,
            cacheDao = db?.cacheDao(),
            offlineQueueDao = db?.offlineQueueDao(),
            onTimeoutWarn = {
                // 3s 超时警告：在主线程更新 UI（ARCH §4.2 分级超时）
                mainHandler.post {
                    if (::previewViewController.isInitialized) {
                        previewViewController.showWaitingHint()
                    }
                }
            }
        )

        voiceController = VoiceController(
            onPartialResult = ::onVoicePartialResult,
            onResult = ::onVoiceResult,
            onError = ::onVoiceError
        )

        // 初始化离线队列重发工作器（BUG-006 修复，ARCH §4.4 L3 弱网智能队列）
        // 监听网络恢复事件，自动触发离线队列重发；仅在数据库可用时启动
        val offlineQueueDao = db?.offlineQueueDao()
        if (offlineQueueDao != null) {
            offlineQueueWorker = OfflineQueueWorker(
                context = applicationContext,
                offlineQueueDao = offlineQueueDao,
                optimizeScope = lifecycleScope
            )
            offlineQueueWorker.start()
        }

        // BUG-007 修复：检查 JWT Token，无 Token 时调用注册 API 获取
        checkAndRegisterUser()

        Timber.d("SignInputIME created")
    }

    override fun onCreateInputView(): View {
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_START)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)

        previewViewController = PreviewViewController(this).apply {
            // 应用优化结果：替换 InputConnection 中的文本（ARCH §4.6）
            onApply = { optimizedText ->
                applyOptimizedText(optimizedText)
            }
            // 关闭预览栏
            onDismiss = {
                Timber.d("Preview bar dismissed by user")
            }
        }

        // BUG-001 修复：传入 onDelete 和 onEnter 回调，实现删除键和回车键功能
        keyboardViewController = KeyboardViewController(
            context = this,
            onKey = ::onKeyInput,
            onSpaceLongPress = ::startVoiceInput,
            onModeSwitch = ::switchMode,
            onDelete = ::onDeleteKey,
            onEnter = ::onEnterKey
        )

        // 将预览栏 ComposeView 嵌入到键盘视图上方
        return keyboardViewController.createView(previewViewController.createView())
    }

    override fun onStartInput(attribute: EditorInfo?, restarting: Boolean) {
        super.onStartInput(attribute, restarting)
        // 重置 GapBuffer（新的输入会话开始）
        bufferHandler.post {
            gapBuffer.clear()
            textVersion.incrementAndGet()
        }
        Timber.d("onStartInput: restarting=$restarting")
    }

    override fun onFinishInput() {
        super.onFinishInput()
        // 停止语音（如有）
        if (isVoiceMode) stopVoiceInput()
        // 清空 GapBuffer
        bufferHandler.post {
            gapBuffer.clear()
            textVersion.incrementAndGet()
        }
        // 隐藏预览栏
        if (::previewViewController.isInitialized) {
            previewViewController.hidePreview()
        }
    }

    override fun onUpdateSelection(
        oldSelStart: Int, oldSelEnd: Int,
        newSelStart: Int, newSelEnd: Int,
        candidatesStart: Int, candidatesEnd: Int
    ) {
        super.onUpdateSelection(
            oldSelStart, oldSelEnd,
            newSelStart, newSelEnd,
            candidatesStart, candidatesEnd
        )
        // IC 是 Truth Source，将 IC 状态同步到 GapBuffer（ARCH §4.6）
        val ic: InputConnection = currentInputConnection ?: return
        val textBeforeCursor = ic.getTextBeforeCursor(MAX_TEXT_BEFORE_CURSOR, 0)?.toString() ?: ""

        bufferHandler.post {
            gapBuffer.syncFromInputConnection(textBeforeCursor, newSelStart)
            textVersion.incrementAndGet()
        }
    }

    override fun onDestroy() {
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        // 注销离线队列网络监听（BUG-006 修复）
        if (::offlineQueueWorker.isInitialized) {
            offlineQueueWorker.stop()
        }
        lifecycleScope.cancel()
        bufferThread.quitSafely()
        optimizeEngine.release()
        voiceController.release()
        Timber.d("SignInputIME destroyed")
        super.onDestroy()
    }

    // ────────────────────────────────────────────────────────────────────────
    // BUG-007：用户注册 & JWT Token 初始化
    // ────────────────────────────────────────────────────────────────────────

    /**
     * 检查并执行用户注册
     *
     * 修复 BUG-007：首次使用时调用注册 API 获取 JWT Token，
     * 存储到 SharedPreferences 并注入 AuthInterceptor。
     *
     * 流程：
     * 1. 读取 SharedPreferences 中已存储的 Token
     * 2. 若 Token 存在，直接注入 AuthInterceptor 恢复会话
     * 3. 若 Token 不存在，调用 POST /api/v1/user/register 获取新 Token
     * 4. 存储 Token 到 SharedPreferences，注入 AuthInterceptor
     */
    private fun checkAndRegisterUser() {
        val prefs = getSharedPreferences(PREFS_AUTH, MODE_PRIVATE)
        val savedToken = prefs.getString(KEY_JWT_TOKEN, null)

        if (!savedToken.isNullOrEmpty()) {
            // 已有 Token，恢复到 AuthInterceptor
            AuthInterceptor.setToken(savedToken)
            Timber.d("JWT Token restored from SharedPreferences")
            return
        }

        // 无 Token，调用注册 API
        lifecycleScope.launch {
            try {
                val deviceId = Settings.Secure.getString(
                    contentResolver,
                    Settings.Secure.ANDROID_ID
                ) ?: "unknown"

                val response = ApiClient.userApi.register(
                    RegisterRequest(deviceId = deviceId)
                )

                // 存储 Token 到 SharedPreferences
                prefs.edit()
                    .putString(KEY_JWT_TOKEN, response.jwtToken)
                    .apply()

                // 注入 AuthInterceptor，后续所有请求自动携带 Token
                AuthInterceptor.setToken(response.jwtToken)

                Timber.d("User registered, userId=${response.userId}, token acquired")
            } catch (e: Exception) {
                // 注册失败不影响离线功能（L1 缓存 + 规则引擎仍可用）
                Timber.e(e, "User registration failed, offline mode only")
            }
        }
    }

    // ────────────────────────────────────────────────────────────────────────
    // 按键处理
    // ────────────────────────────────────────────────────────────────────────

    /**
     * 处理键盘按键输入
     * 语音模式下禁止键盘输入（互斥机制，ARCH §4.6）
     */
    private fun onKeyInput(key: Char) {
        if (isVoiceMode) return  // 语音模式互斥

        bufferHandler.post {
            gapBuffer.insert(key)
            val version = textVersion.incrementAndGet()

            // 将字符提交到 InputConnection
            val ic = currentInputConnection ?: return@post
            ic.commitText(key.toString(), 1)

            // 触发防抖优化（在主线程调度）
            mainHandler.removeCallbacksAndMessages(DEBOUNCE_TOKEN)
            mainHandler.postDelayed(DEBOUNCE_TOKEN, OPTIMIZE_DEBOUNCE_MS) {
                triggerOptimize(version)
            }
        }
    }

    /**
     * 处理删除键
     */
    fun onDeleteKey() {
        if (isVoiceMode) return

        bufferHandler.post {
            gapBuffer.delete()
            textVersion.incrementAndGet()

            val ic = currentInputConnection ?: return@post
            ic.deleteSurroundingText(1, 0)
        }
    }

    /**
     * 处理回车/确认键
     */
    fun onEnterKey() {
        currentInputConnection?.sendKeyEvent(
            KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER)
        )
        currentInputConnection?.sendKeyEvent(
            KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER)
        )
    }

    // ────────────────────────────────────────────────────────────────────────
    // 语音输入（与键盘互斥）
    // ────────────────────────────────────────────────────────────────────────

    /**
     * 开始语音输入（长按空格触发）
     * 进入语音模式后，键盘按键响应被禁用
     */
    private fun startVoiceInput() {
        if (isVoiceMode) return
        isVoiceMode = true
        previewViewController.showVoiceState()
        voiceController.startRecording()
        Timber.d("Voice input started, keyboard disabled")
    }

    /**
     * 停止语音输入
     */
    private fun stopVoiceInput() {
        if (!isVoiceMode) return
        voiceController.stopRecording()
    }

    /**
     * 语音部分识别结果（流式更新，ARCH §6.2 partial）
     */
    private fun onVoicePartialResult(partialText: String) {
        // 实时展示部分识别结果（可选 UI 更新）
        Timber.v("Voice partial: \"$partialText\"")
    }

    /**
     * 语音识别最终结果回调
     * @param text 最终识别文本
     */
    private fun onVoiceResult(text: String) {
        isVoiceMode = false  // 退出语音模式，恢复键盘

        bufferHandler.post {
            gapBuffer.setText(text)
            val version = textVersion.incrementAndGet()

            val ic = currentInputConnection ?: return@post
            ic.commitText(text, 1)

            // 识别结果直接触发优化
            mainHandler.post { triggerOptimize(version) }
        }
    }

    /**
     * 语音识别错误回调
     * @param errorCode 错误类型（4001=Token过期, 4002=格式错误, 4003=超时, 4004=服务端错误）
     */
    private fun onVoiceError(errorCode: Int) {
        isVoiceMode = false  // 退出语音模式
        previewViewController.showVoiceError(errorCode)
        Timber.w("Voice error: $errorCode")
    }

    // ────────────────────────────────────────────────────────────────────────
    // 优化引擎触发
    // ────────────────────────────────────────────────────────────────────────

    /**
     * 触发语序优化
     * @param snapshotVersion 触发时的文本版本号，用于结果返回时校验
     */
    private fun triggerOptimize(snapshotVersion: Int) {
        if (currentMode != InputMode.SIGN_REORDER) return

        lifecycleScope.launch {
            previewViewController.showLoading()
            val result = optimizeEngine.optimize(snapshotVersion, currentMode)
            when {
                result == null -> {
                    // 版本号不一致，过期结果，丢弃（ARCH §4.6）
                    Timber.d("Optimize result discarded: stale version")
                    previewViewController.hidePreview()
                }
                result.isSuccess -> {
                    previewViewController.showOptimized(
                        original = result.originalText,
                        optimized = result.optimizedText
                    )
                }
                else -> {
                    // 优化失败，降级显示原文
                    previewViewController.showError()
                }
            }
        }
    }

    /**
     * 将优化后的文本替换到 InputConnection
     * 用于用户点击预览栏"应用"按钮时
     */
    private fun applyOptimizedText(optimizedText: String) {
        val ic = currentInputConnection ?: return

        bufferHandler.post {
            val originalText = gapBuffer.getText()
            val originalLength = originalText.length

            // 删除原文，写入优化结果
            if (originalLength > 0) {
                ic.deleteSurroundingText(originalLength, 0)
            }
            ic.commitText(optimizedText, 1)

            // 同步 GapBuffer
            gapBuffer.setText(optimizedText)
            textVersion.incrementAndGet()

            Timber.d("Applied optimized text: \"$originalText\" → \"$optimizedText\"")
        }
    }

    // ────────────────────────────────────────────────────────────────────────
    // 模式切换
    // ────────────────────────────────────────────────────────────────────────

    /**
     * 切换输入模式（智能语序 ↔ 标准模式）
     */
    private fun switchMode() {
        currentMode = if (currentMode == InputMode.SIGN_REORDER) {
            InputMode.NORMAL
        } else {
            InputMode.SIGN_REORDER
        }
        keyboardViewController.onModeChanged(currentMode)
        previewViewController.onModeChanged(currentMode)
        Timber.d("Mode switched to: $currentMode")
    }

    // ────────────────────────────────────────────────────────────────────────
    // 数据库初始化（L2 SQLite 缓存，ARCH §4.5）
    // ────────────────────────────────────────────────────────────────────────

    /**
     * 初始化加密数据库
     *
     * 修复 BUG-003：使用密钥包装方式代替 key.encoded
     * AndroidKeyStore 保护的密钥 key.encoded 返回 null（硬件安全芯片不暴露原始密钥材料），
     * 改为通过 KeystoreManager.getOrCreateDatabasePassphrase() 获取可直接传给 SQLCipher 的 passphrase
     *
     * @return [SignInputDatabase] 实例；初始化失败时返回 null（降级到无 L2 缓存）
     */
    private fun initDatabase(): SignInputDatabase? {
        return try {
            val passphrase = KeystoreManager.getOrCreateDatabasePassphrase(applicationContext)
            SignInputDatabase.getInstance(applicationContext, passphrase).also {
                Timber.d("Database initialized (SQLCipher encrypted)")
            }
        } catch (e: Exception) {
            Timber.e(e, "Database initialization failed, L2 cache will be unavailable")
            null  // 降级：无 L2 缓存，仍有 L1 + 规则引擎兜底
        }
    }

    // ────────────────────────────────────────────────────────────────────────
    // 线程安全工具
    // ────────────────────────────────────────────────────────────────────────

    /**
     * 获取当前文本快照（线程安全，供 OptimizeEngine 调用）
     * 通过 bufferHandler 投递到 GapBuffer 线程读取，保证线程安全
     * 返回 Pair<文本内容, 当前版本号>
     */
    suspend fun getTextSnapshot(): Pair<String, Int> =
        kotlinx.coroutines.suspendCancellableCoroutine { cont ->
            bufferHandler.post {
                val text = gapBuffer.getText()
                val version = textVersion.get()
                cont.resume(Pair(text, version)) {}
            }
        }

    private val mainHandler = Handler(mainLooper)
    private val DEBOUNCE_TOKEN = Object()
}
