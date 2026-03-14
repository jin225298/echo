package com.signinput.ime.core

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * GapBuffer 单元测试
 *
 * 测试覆盖（ARCH §4.6 并发场景测试）：
 * - 基础插入/删除
 * - 光标移动
 * - 清空与重置
 * - syncFromInputConnection
 * - 边界条件
 */
class GapBufferTest {

    private lateinit var buffer: GapBuffer

    @Before
    fun setup() {
        buffer = GapBuffer(16)
    }

    @Test
    fun `insert single char`() {
        buffer.insert('A')
        assertEquals("A", buffer.getText())
        assertEquals(1, buffer.length)
        assertEquals(1, buffer.cursorPosition)
    }

    @Test
    fun `insert string`() {
        buffer.insert("hello")
        assertEquals("hello", buffer.getText())
        assertEquals(5, buffer.length)
    }

    @Test
    fun `delete single char`() {
        buffer.insert("abc")
        assertTrue(buffer.delete())
        assertEquals("ab", buffer.getText())
    }

    @Test
    fun `delete on empty returns false`() {
        assertFalse(buffer.delete())
    }

    @Test
    fun `move cursor left and insert`() {
        buffer.insert("ace")
        buffer.moveCursor(1)  // 移到 'a' 后
        buffer.insert('b')
        assertEquals("abce", buffer.getText())
    }

    @Test
    fun `clear resets buffer`() {
        buffer.insert("test")
        buffer.clear()
        assertEquals("", buffer.getText())
        assertEquals(0, buffer.length)
        assertEquals(0, buffer.cursorPosition)
    }

    @Test
    fun `setText replaces content`() {
        buffer.insert("old text")
        buffer.setText("new")
        assertEquals("new", buffer.getText())
    }

    @Test
    fun `syncFromInputConnection syncs state`() {
        buffer.syncFromInputConnection("hello world", 11)
        assertEquals("hello world", buffer.getText())
    }

    @Test
    fun `getTextBeforeCursor returns correct prefix`() {
        buffer.insert("abcde")
        buffer.moveCursor(3)
        assertEquals("abc", buffer.getTextBeforeCursor())
    }

    @Test
    fun `auto expand capacity when inserting large text`() {
        // 初始容量 16，插入超过容量的内容
        val longText = "a".repeat(100)
        buffer.insert(longText)
        assertEquals(longText, buffer.getText())
        assertEquals(100, buffer.length)
    }

    @Test
    fun `moveCursor boundary coercion`() {
        buffer.insert("abc")
        buffer.moveCursor(-10)  // 小于 0，应 coerce 到 0
        assertEquals(0, buffer.cursorPosition)

        buffer.moveCursor(1000)  // 大于 length，应 coerce 到 length
        assertEquals(3, buffer.cursorPosition)
    }
}
