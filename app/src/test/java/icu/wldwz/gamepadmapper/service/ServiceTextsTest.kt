package icu.wldwz.gamepadmapper.service

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * 通知与悬浮窗文案纯函数测试（T5 规格一.2 / 三.1）。
 *
 * 文案是「状态是否诚实」的第一道门：规格点名的三种组合
 * （监听中 / 已暂停（息屏）/ 互射附加）必须逐字钉死，防止后人改文案时悄悄撒谎。
 */
class ServiceTextsTest {

    // ------------------------------------------------------------ 通知正文

    @Test
    fun `running shows listening plus profile name`() {
        assertEquals(
            "监听中 · 默认方案",
            notificationText(running = true, paused = false, pausedReason = null, profileName = "默认方案", crossfireConnected = false),
        )
    }

    @Test
    fun `running without profile omits the profile segment`() {
        assertEquals(
            "监听中",
            notificationText(running = true, paused = false, pausedReason = null, profileName = null, crossfireConnected = false),
        )
        assertEquals(
            "监听中",
            notificationText(running = true, paused = false, pausedReason = null, profileName = "", crossfireConnected = false),
        )
        assertEquals(
            "监听中",
            notificationText(running = true, paused = false, pausedReason = null, profileName = "   ", crossfireConnected = false),
        )
    }

    @Test
    fun `paused shows the reason verbatim`() {
        assertEquals(
            "已暂停（息屏）",
            notificationText(running = true, paused = true, pausedReason = "息屏", profileName = "默认方案", crossfireConnected = false),
        )
    }

    @Test
    fun `paused without reason falls back to unknown`() {
        assertEquals(
            "已暂停（未知）",
            notificationText(running = true, paused = true, pausedReason = null, profileName = null, crossfireConnected = false),
        )
    }

    @Test
    fun `crossfire connected appends suffix to both states`() {
        assertEquals(
            "监听中 · 默认方案 · 互射:已连接",
            notificationText(running = true, paused = false, pausedReason = null, profileName = "默认方案", crossfireConnected = true),
        )
        assertEquals(
            "已暂停（息屏） · 互射:已连接",
            notificationText(running = true, paused = true, pausedReason = "息屏", profileName = null, crossfireConnected = true),
        )
    }

    @Test
    fun `stopped wins over everything`() {
        assertEquals(
            "已停止",
            notificationText(running = false, paused = true, pausedReason = "息屏", profileName = "默认方案", crossfireConnected = true),
        )
    }

    // ------------------------------------------------------------ 悬浮窗短文字

    @Test
    fun `overlay label switches between running and paused`() {
        assertEquals("● 运行", overlayLabel(paused = false))
        assertEquals("● 暂停", overlayLabel(paused = true))
    }
}
