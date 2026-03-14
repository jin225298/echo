package com.signinput.ime.core

/**
 * GapBuffer 文本缓冲区
 *
 * 架构说明（参考 ARCH §4.6）：
 * - 此类【仅在 GapBufferThread（HandlerThread）中访问】，不做内部同步
 * - 所有写操作由 SignInputIME 的 bufferHandler 串行投递
 * - InputConnection 是 Truth Source，通过 [syncFromInputConnection] 单向同步
 *
 * GapBuffer 原理：
 * 将字符数组分为"光标前部分"和"光标后部分"，中间留一个 Gap
 * 在光标附近的插入/删除操作是 O(1)，适合文本编辑场景
 *
 * 示例：输入 "hello" 光标在末尾
 *   buffer:  [h][e][l][l][o][ ][ ][ ][ ][ ]
 *                               ^gapStart   ^gapEnd
 */
class GapBuffer(initialCapacity: Int = 64) {

    private var buffer = CharArray(initialCapacity)
    private var gapStart = 0           // Gap 起始位置（即光标位置）
    private var gapEnd = initialCapacity  // Gap 结束位置

    /** 实际文本长度（不含 Gap） */
    val length: Int get() = buffer.size - (gapEnd - gapStart)

    /** 当前光标位置 */
    val cursorPosition: Int get() = gapStart

    /** Gap 可用空间 */
    private val gapSize: Int get() = gapEnd - gapStart

    // ────────────────────────────────────────────────────────────────────────
    // 核心操作（仅在 GapBufferThread 调用）
    // ────────────────────────────────────────────────────────────────────────

    /**
     * 在光标位置插入字符
     * 时间复杂度：均摊 O(1)
     */
    fun insert(c: Char) {
        ensureGapCapacity(1)
        buffer[gapStart] = c
        gapStart++
    }

    /**
     * 在光标位置插入字符串
     * 时间复杂度：O(n)，n 为字符串长度
     */
    fun insert(text: String) {
        ensureGapCapacity(text.length)
        for (c in text) {
            buffer[gapStart] = c
            gapStart++
        }
    }

    /**
     * 删除光标前一个字符（Backspace）
     * 时间复杂度：O(1)
     *
     * @return true 表示删除成功，false 表示光标已在最前面
     */
    fun delete(): Boolean {
        if (gapStart == 0) return false
        gapStart--
        return true
    }

    /**
     * 删除光标后一个字符（Delete/Forward Delete）
     * 时间复杂度：O(1)
     *
     * @return true 表示删除成功，false 表示光标已在最末尾
     */
    fun deleteForward(): Boolean {
        if (gapEnd >= buffer.size) return false
        gapEnd++
        return true
    }

    /**
     * 删除光标前 count 个字符
     *
     * @param count 要删除的字符数
     * @return 实际删除的字符数
     */
    fun deleteBefore(count: Int): Int {
        val toDelete = minOf(count, gapStart)
        gapStart -= toDelete
        return toDelete
    }

    /**
     * 移动光标到指定位置
     * @param newPos 目标位置（0 到 length）
     * 时间复杂度：O(|newPos - cursorPosition|)
     */
    fun moveCursor(newPos: Int) {
        val pos = newPos.coerceIn(0, length)
        when {
            pos < gapStart -> {
                // 光标向左移：将 gap 前的字符移到 gap 后
                val count = gapStart - pos
                System.arraycopy(buffer, pos, buffer, gapEnd - count, count)
                gapStart = pos
                gapEnd -= count
            }
            pos > gapStart -> {
                // 光标向右移：将 gap 后的字符移到 gap 前
                val count = pos - gapStart
                System.arraycopy(buffer, gapEnd, buffer, gapStart, count)
                gapStart = pos
                gapEnd += count
            }
            // pos == gapStart，不需要移动
        }
    }

    /**
     * 替换全部文本（语音输入结果写入使用）
     */
    fun setText(text: String) {
        clear()
        insert(text)
    }

    /**
     * 清空缓冲区（新输入会话开始时调用）
     */
    fun clear() {
        gapStart = 0
        gapEnd = buffer.size
    }

    /**
     * 从 InputConnection 同步文本状态
     * InputConnection 是 Truth Source（ARCH §4.6），此方法保证 GapBuffer 与 IC 一致
     *
     * 同步策略：直接用 IC 提供的光标前文本覆盖 GapBuffer
     * - 支持粘贴、自动更正等外部操作后的状态恢复
     * - 仅同步光标前文本（光标前文本 = 用户当前正在输入的内容）
     *
     * @param textBeforeCursor IC 提供的光标前文本
     * @param cursorPos 新的光标位置（对应 textBeforeCursor.length）
     */
    fun syncFromInputConnection(textBeforeCursor: String, cursorPos: Int) {
        clear()
        insert(textBeforeCursor)
        // 插入后 gapStart == textBeforeCursor.length == cursorPos，已对齐
    }

    /**
     * 获取完整文本内容（不含 Gap）
     * 供 OptimizeEngine 读取快照
     * 时间复杂度：O(n)
     */
    fun getText(): String {
        return buildString(length) {
            // gap 前部分
            append(buffer, 0, gapStart)
            // gap 后部分
            if (buffer.size > gapEnd) {
                append(buffer, gapEnd, buffer.size - gapEnd)
            }
        }
    }

    /**
     * 获取光标前的文本
     * @param maxLength 最大返回长度
     */
    fun getTextBeforeCursor(maxLength: Int = Int.MAX_VALUE): String {
        val count = minOf(gapStart, maxLength)
        return String(buffer, gapStart - count, count)
    }

    /**
     * 获取光标后的文本
     */
    fun getTextAfterCursor(maxLength: Int = Int.MAX_VALUE): String {
        val available = buffer.size - gapEnd
        val count = minOf(available, maxLength)
        return String(buffer, gapEnd, count)
    }

    /**
     * 获取指定逻辑位置的字符（0-indexed）
     * 注意：逻辑位置跨越了 gap，此方法正确映射
     *
     * @param pos 逻辑位置（0 到 length-1）
     */
    fun getChar(pos: Int): Char {
        require(pos in 0 until length) { "Position $pos out of bounds [0, $length)" }
        return if (pos < gapStart) {
            buffer[pos]
        } else {
            buffer[gapEnd + (pos - gapStart)]
        }
    }

    /**
     * 判断缓冲区是否为空
     */
    fun isEmpty(): Boolean = length == 0

    // ────────────────────────────────────────────────────────────────────────
    // 内部工具
    // ────────────────────────────────────────────────────────────────────────

    /**
     * 确保 Gap 空间足够容纳 required 个字符
     * 不足时扩容（当前大小 × 2 + required），采用均摊策略避免频繁扩容
     */
    private fun ensureGapCapacity(required: Int) {
        if (gapSize >= required) return

        val newCapacity = buffer.size * 2 + required
        val newBuffer = CharArray(newCapacity)
        val newGapEnd = newCapacity - (buffer.size - gapEnd)

        // 复制 gap 前部分
        System.arraycopy(buffer, 0, newBuffer, 0, gapStart)
        // 复制 gap 后部分（移到新数组末尾）
        System.arraycopy(buffer, gapEnd, newBuffer, newGapEnd, buffer.size - gapEnd)

        buffer = newBuffer
        gapEnd = newGapEnd
    }

    override fun toString(): String = getText()
}
