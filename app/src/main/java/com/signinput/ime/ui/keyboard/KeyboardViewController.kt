package com.signinput.ime.ui.keyboard

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.Button
import android.widget.LinearLayout
import com.signinput.ime.util.InputMode

/**
 * 键盘视图控制器
 *
 * 架构说明（ARCH §3, §4.3）：
 * - 键盘主体基于 HeliBoard Fork（XML 布局）
 * - 预览栏通过 ComposeView 嵌入（ARCH §11.1）
 *
 * 修复 BUG-001：实现基本的 26 键 QWERTY 键盘布局，
 * 按键点击事件通过回调分发到 SignInputIME
 */
class KeyboardViewController(
    private val context: Context,
    private val onKey: (Char) -> Unit,
    private val onSpaceLongPress: () -> Unit,
    private val onModeSwitch: () -> Unit,
    private val onDelete: () -> Unit = {},
    private val onEnter: () -> Unit = {}
) {

    // QWERTY 键盘字母行布局
    private val ROWS = listOf(
        listOf("Q", "W", "E", "R", "T", "Y", "U", "I", "O", "P"),
        listOf("A", "S", "D", "F", "G", "H", "J", "K", "L"),
        listOf("Z", "X", "C", "V", "B", "N", "M")
    )

    // 键盘颜色主题（类 Android 系统键盘风格）
    private val COLOR_KEYBOARD_BG = Color.parseColor("#D1D9E0")
    private val COLOR_KEY_BG = Color.WHITE
    private val COLOR_SPECIAL_KEY_BG = Color.parseColor("#AEB8C2")
    private val COLOR_KEY_TEXT = Color.parseColor("#1A1A1A")

    /**
     * 创建键盘视图
     * @param previewView 预览栏 View（由 PreviewViewController 提供）
     */
    fun createView(previewView: View): View {
        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)

            // 预览栏（Compose）
            addView(previewView)

            // 键盘主体
            addView(createKeyboardView())
        }
    }

    /**
     * 创建完整 QWERTY 键盘视图
     * 包含字母行（Q-P / A-L / Z-M）+ 删除键行 + 底部功能键行
     */
    private fun createKeyboardView(): View {
        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(COLOR_KEYBOARD_BG)
            setPadding(4.dp, 8.dp, 4.dp, 8.dp)
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)

            // 字母行：Q-P, A-L, Z-M + 删除键
            for ((index, row) in ROWS.withIndex()) {
                val rowView = if (index == ROWS.size - 1) {
                    // 最后一行追加删除键
                    createLetterRowWithDelete(row)
                } else {
                    createLetterRow(row)
                }
                addView(rowView)
            }

            // 底部功能键行：[模式切换] [空格] [回车]
            addView(createBottomRow())
        }
    }

    /**
     * 创建字母按键行
     */
    private fun createLetterRow(keys: List<String>): View {
        return LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                setMargins(0, 3.dp, 0, 3.dp)
            }
            // 居中对齐（第2行 A-L 比第1行短）
            gravity = android.view.Gravity.CENTER_HORIZONTAL

            for (key in keys) {
                addView(createLetterKey(key))
            }
        }
    }

    /**
     * 创建字母键行 + 末尾删除键
     */
    private fun createLetterRowWithDelete(keys: List<String>): View {
        return LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                setMargins(0, 3.dp, 0, 3.dp)
            }
            gravity = android.view.Gravity.CENTER_HORIZONTAL

            for (key in keys) {
                addView(createLetterKey(key))
            }

            // 删除键（⌫）
            addView(createDeleteKey())
        }
    }

    /**
     * 创建单个字母按键
     */
    private fun createLetterKey(label: String): Button {
        return Button(context).apply {
            text = label
            textSize = 16f
            setTextColor(COLOR_KEY_TEXT)
            setTypeface(null, Typeface.BOLD)
            setBackgroundColor(COLOR_KEY_BG)
            layoutParams = LinearLayout.LayoutParams(0, 46.dp, 1f).apply {
                setMargins(3.dp, 0, 3.dp, 0)
            }
            // 移除默认的大写全部转换
            isAllCaps = false
            setPadding(0, 0, 0, 0)

            setOnClickListener {
                // 派发字母输入回调（小写）
                onKey(label.lowercase()[0])
            }
        }
    }

    /**
     * 创建删除键（⌫）
     */
    private fun createDeleteKey(): Button {
        return Button(context).apply {
            text = "⌫"
            textSize = 16f
            setTextColor(COLOR_KEY_TEXT)
            setBackgroundColor(COLOR_SPECIAL_KEY_BG)
            layoutParams = LinearLayout.LayoutParams(0, 46.dp, 1.5f).apply {
                setMargins(3.dp, 0, 3.dp, 0)
            }
            isAllCaps = false
            setPadding(0, 0, 0, 0)
            setOnClickListener { onDelete() }
        }
    }

    /**
     * 创建底部功能键行：[模式切换] [空格（长按=语音）] [回车]
     */
    private fun createBottomRow(): LinearLayout {
        return LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                setMargins(0, 3.dp, 0, 8.dp)
            }

            // 模式切换键
            addView(Button(context).apply {
                text = "模式"
                textSize = 13f
                setTextColor(COLOR_KEY_TEXT)
                setBackgroundColor(COLOR_SPECIAL_KEY_BG)
                layoutParams = LinearLayout.LayoutParams(0, 46.dp, 1.5f).apply {
                    setMargins(3.dp, 0, 3.dp, 0)
                }
                isAllCaps = false
                setPadding(0, 0, 0, 0)
                setOnClickListener { onModeSwitch() }
            })

            // 空格键（长按触发语音输入）
            addView(Button(context).apply {
                text = "空格"
                textSize = 14f
                setTextColor(COLOR_KEY_TEXT)
                setBackgroundColor(COLOR_KEY_BG)
                layoutParams = LinearLayout.LayoutParams(0, 46.dp, 5f).apply {
                    setMargins(3.dp, 0, 3.dp, 0)
                }
                isAllCaps = false
                setPadding(0, 0, 0, 0)
                setOnClickListener { onKey(' ') }
                setOnLongClickListener {
                    onSpaceLongPress()
                    true
                }
            })

            // 回车键
            addView(Button(context).apply {
                text = "↵"
                textSize = 16f
                setTextColor(COLOR_KEY_TEXT)
                setBackgroundColor(COLOR_SPECIAL_KEY_BG)
                layoutParams = LinearLayout.LayoutParams(0, 46.dp, 1.5f).apply {
                    setMargins(3.dp, 0, 3.dp, 0)
                }
                isAllCaps = false
                setPadding(0, 0, 0, 0)
                setOnClickListener { onEnter() }
            })
        }
    }

    /**
     * 响应模式切换（更新键盘 UI 状态）
     */
    fun onModeChanged(mode: InputMode) {
        // TODO: 更新模式切换按钮高亮状态
    }

    private val Int.dp: Int
        get() = (this * context.resources.displayMetrics.density).toInt()
}
