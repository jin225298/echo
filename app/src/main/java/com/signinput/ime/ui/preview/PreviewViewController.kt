package com.signinput.ime.ui.preview

import android.content.Context
import android.view.View
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.signinput.ime.util.InputMode

/**
 * 预览栏视图控制器
 *
 * 架构说明（ARCH §3, §11.1, §11.5）：
 * - 使用 Compose 实现，以 ComposeView 嵌入 HeliBoard View 树
 * - 兼容性验证：ARCH §11.1 POC-1 扩展验证
 * - 无障碍：liveRegion 自动播报优化结果（TalkBack，ARCH §11.5 ②④）
 *
 * 预览栏状态机：
 *   HIDDEN → LOADING → OPTIMIZED → HIDDEN
 *                ↓ 超时/失败
 *              ERROR → HIDDEN（3s 后自动消失）
 *             VOICE_RECORDING → HIDDEN（识别完成）
 *             VOICE_ERROR → HIDDEN（3s 后自动消失）
 *
 * 用户交互：
 *   - "应用" 按钮：调用 [onApply] 将优化结果提交到 InputConnection
 *   - "×" 按钮：关闭预览栏（调用 [onDismiss]）
 *   - 点击任意区域：不关闭（防止误触）
 */
class PreviewViewController(private val context: Context) {

    // ── 状态（Compose State，主线程读写）───────────────────────────────────────
    private var uiState by mutableStateOf<PreviewState>(PreviewState.Hidden)

    /**
     * 应用优化结果回调
     * 由 SignInputIME 设置，负责将优化文本提交到 InputConnection
     */
    var onApply: ((optimizedText: String) -> Unit)? = null

    /**
     * 关闭预览栏回调（用户点击 × 按钮）
     */
    var onDismiss: (() -> Unit)? = null

    sealed class PreviewState {
        /** 隐藏（默认状态） */
        object Hidden : PreviewState()

        /** 加载中（正在请求优化） */
        object Loading : PreviewState()

        /** 优化成功：显示原文 + 优化结果 */
        data class Optimized(
            val original: String,
            val optimized: String
        ) : PreviewState()

        /** 优化失败（网络错误、超时等） */
        object Error : PreviewState()

        /** 语音录制中 */
        object VoiceRecording : PreviewState()

        /** 语音识别出错 */
        data class VoiceError(val code: Int) : PreviewState()

        /** 等待超时提示（3s 时触发，仍在请求中） */
        object WaitingHint : PreviewState()
    }

    // ────────────────────────────────────────────────────────────────────────
    // 视图构建
    // ────────────────────────────────────────────────────────────────────────

    /**
     * 创建预览栏 ComposeView
     * 此 View 将被嵌入 KeyboardViewController 的视图树上方
     */
    fun createView(): View {
        return ComposeView(context).apply {
            setContent {
                PreviewBar(
                    state = uiState,
                    onApplyClick = { optimizedText ->
                        onApply?.invoke(optimizedText)
                        hidePreview()
                    },
                    onDismissClick = {
                        onDismiss?.invoke()
                        hidePreview()
                    }
                )
            }
        }
    }

    // ────────────────────────────────────────────────────────────────────────
    // 状态控制（可从任意线程调用，Compose State 是线程安全的）
    // ────────────────────────────────────────────────────────────────────────

    /** 显示加载中 */
    fun showLoading() {
        uiState = PreviewState.Loading
    }

    /** 显示等待超时提示（3s 时调用） */
    fun showWaitingHint() {
        if (uiState is PreviewState.Loading) {
            uiState = PreviewState.WaitingHint
        }
    }

    /** 显示优化结果 */
    fun showOptimized(original: String, optimized: String) {
        uiState = PreviewState.Optimized(original, optimized)
    }

    /** 显示优化失败 */
    fun showError() {
        uiState = PreviewState.Error
    }

    /** 隐藏预览栏 */
    fun hidePreview() {
        uiState = PreviewState.Hidden
    }

    /** 显示语音录制状态 */
    fun showVoiceState() {
        uiState = PreviewState.VoiceRecording
    }

    /** 显示语音识别错误 */
    fun showVoiceError(code: Int) {
        uiState = PreviewState.VoiceError(code)
    }

    /** 模式切换时重置预览栏（语音录制中不重置） */
    fun onModeChanged(mode: InputMode) {
        if (uiState !is PreviewState.VoiceRecording) {
            hidePreview()
        }
    }

    /** 当前是否有优化结果正在展示 */
    fun hasOptimizedResult(): Boolean = uiState is PreviewState.Optimized
}

// ────────────────────────────────────────────────────────────────────────────
// Compose UI
// ────────────────────────────────────────────────────────────────────────────

@Composable
private fun PreviewBar(
    state: PreviewViewController.PreviewState,
    onApplyClick: (optimizedText: String) -> Unit,
    onDismissClick: () -> Unit
) {
    AnimatedVisibility(
        visible = state !is PreviewViewController.PreviewState.Hidden,
        enter = fadeIn() + slideInVertically { -it },
        exit = fadeOut() + slideOutVertically { -it }
    ) {
        Surface(
            modifier = Modifier.fillMaxWidth(),
            color = Color(0xFFF0F4F8),
            shadowElevation = 2.dp,
            shape = RoundedCornerShape(bottomStart = 0.dp, bottomEnd = 0.dp)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                // ── 内容区 ──────────────────────────────────────────────────
                Box(modifier = Modifier.weight(1f)) {
                    when (state) {

                        // 加载中
                        is PreviewViewController.PreviewState.Loading -> {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(16.dp),
                                    strokeWidth = 2.dp,
                                    color = Color(0xFF1976D2)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = "正在优化…",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = Color(0xFF757575)
                                )
                            }
                        }

                        // 等待超时提示（>3s 仍未返回）
                        is PreviewViewController.PreviewState.WaitingHint -> {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(16.dp),
                                    strokeWidth = 2.dp,
                                    color = Color(0xFFFF8F00)
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = "稍候，正在处理…",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = Color(0xFFFF8F00)
                                )
                            }
                        }

                        // 优化成功：显示原文和优化结果
                        is PreviewViewController.PreviewState.Optimized -> {
                            Column(
                                modifier = Modifier
                                    // TalkBack liveRegion：内容变更时自动播报（ARCH §11.5 ②④）
                                    .semantics {
                                        liveRegion = LiveRegionMode.Polite
                                        contentDescription = "原文：${state.original}，优化为：${state.optimized}"
                                    }
                            ) {
                                Text(
                                    text = "原文：${state.original}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = Color(0xFF9E9E9E),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = state.optimized,
                                    style = MaterialTheme.typography.bodyMedium.copy(
                                        fontWeight = FontWeight.Medium,
                                        fontSize = 15.sp
                                    ),
                                    color = Color(0xFF1565C0),
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }

                        // 优化失败
                        is PreviewViewController.PreviewState.Error -> {
                            Text(
                                text = "优化暂时不可用，已使用原文",
                                style = MaterialTheme.typography.bodySmall,
                                color = Color(0xFFE53935),
                                modifier = Modifier.semantics {
                                    liveRegion = LiveRegionMode.Polite
                                    contentDescription = "优化暂时不可用，已使用原文"
                                }
                            )
                        }

                        // 语音录制中
                        is PreviewViewController.PreviewState.VoiceRecording -> {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = "🎙",
                                    fontSize = 16.sp
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = "正在录音，松开停止",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = Color(0xFFE53935),
                                    modifier = Modifier.semantics {
                                        liveRegion = LiveRegionMode.Assertive
                                        contentDescription = "正在录音，松开停止"
                                    }
                                )
                            }
                        }

                        // 语音识别错误
                        is PreviewViewController.PreviewState.VoiceError -> {
                            val msg = when (state.code) {
                                4001 -> "网络中断，请重新录音"
                                4002 -> "音频格式错误，请重新录音"
                                4003 -> "会话超时，请重新录音"
                                else -> "语音识别失败，请重试"
                            }
                            Text(
                                text = msg,
                                style = MaterialTheme.typography.bodySmall,
                                color = Color(0xFFE53935),
                                modifier = Modifier.semantics {
                                    liveRegion = LiveRegionMode.Assertive
                                    contentDescription = msg
                                }
                            )
                        }

                        // Hidden（不渲染，AnimatedVisibility 已处理）
                        else -> {}
                    }
                }

                // ── 操作按钮区 ────────────────────────────────────────────────
                if (state is PreviewViewController.PreviewState.Optimized) {
                    Spacer(modifier = Modifier.width(8.dp))
                    // "应用" 按钮：将优化结果提交到 InputConnection
                    Text(
                        text = "应用",
                        style = MaterialTheme.typography.labelMedium.copy(
                            fontWeight = FontWeight.SemiBold
                        ),
                        color = Color(0xFF1565C0),
                        modifier = Modifier
                            .background(
                                color = Color(0xFFE3F2FD),
                                shape = RoundedCornerShape(4.dp)
                            )
                            .clickable {
                                onApplyClick(state.optimized)
                            }
                            .padding(horizontal = 10.dp, vertical = 4.dp)
                            .semantics {
                                contentDescription = "应用优化结果：${state.optimized}"
                            }
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                }

                // "×" 关闭按钮（非 Loading / VoiceRecording 状态显示）
                if (state !is PreviewViewController.PreviewState.Loading &&
                    state !is PreviewViewController.PreviewState.WaitingHint &&
                    state !is PreviewViewController.PreviewState.VoiceRecording
                ) {
                    Text(
                        text = "×",
                        style = MaterialTheme.typography.bodyMedium,
                        color = Color(0xFFBDBDBD),
                        modifier = Modifier
                            .clickable { onDismissClick() }
                            .padding(4.dp)
                            .semantics {
                                contentDescription = "关闭提示"
                            }
                    )
                }
            }
        }
    }
}
