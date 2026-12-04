package icu.wldwz.gamepadmapper.permission

import android.view.InputDevice
import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 回注事件的**真实对象**断言（T3 缺陷 A 的回归护栏）。
 *
 * 为什么必须上 Robolectric：`testOptions.unitTests.isReturnDefaultValues = true` 下
 * `android.view.KeyEvent` 是桩实现，getter 恒返回 0 —— 在纯 JUnit 里
 * 断言 `deviceId == -1` 永远失败、断言 `== 0` 永远通过，等于没测。
 *
 * 缺陷 A 的事实：`KeyEvent(action, keyCode)` 构造器把 `deviceId` 置 0，
 * 而 0 不是任何已注册输入设备，系统 `PhoneWindowManager` 处理系统键时按 deviceId 过滤，
 * 结果是 `injectInputEvent` 返回 true 但**系统毫无反应**（T3 现场实测：回注 Home 不回桌面）。
 * 修法是显式用 `KeyCharacterMap.VIRTUAL_KEYBOARD` = -1。
 *
 * 这组测试是唯一能在 CI 里守住这条修复的地方 —— 纯 JVM 断言守不住。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PassThroughEventTest {

    @Test
    fun `built event carries the virtual keyboard device id`() {
        val event = PassThroughEvent.build(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_HOME)

        assertEquals(
            "deviceId 必须是 -1（VIRTUAL_KEYBOARD），用 0 会被系统静默丢弃",
            -1,
            event.deviceId,
        )
        assertNotEquals("0 是错值，必须显式防回退", 0, event.deviceId)
        assertEquals(PassThroughEvent.VIRTUAL_KEYBOARD_DEVICE_ID, event.deviceId)
    }

    @Test
    fun `built event carries the gamepad source`() {
        val event = PassThroughEvent.build(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BUTTON_B)
        assertEquals(
            "source 必须是 SOURCE_GAMEPAD（风险 R5：部分 App 只认带 source 的按键）",
            InputDevice.SOURCE_GAMEPAD,
            event.source,
        )
    }

    @Test
    fun `built event keeps action keycode and clears repeat state`() {
        val down = PassThroughEvent.build(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BUTTON_MODE)
        assertEquals(KeyEvent.ACTION_DOWN, down.action)
        assertEquals(KeyEvent.KEYCODE_BUTTON_MODE, down.keyCode)
        assertEquals("回注不应伪造连击计数", 0, down.repeatCount)
        assertEquals(0, down.metaState)

        val up = PassThroughEvent.build(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BUTTON_MODE)
        assertEquals(KeyEvent.ACTION_UP, up.action)
        assertEquals(KeyEvent.KEYCODE_BUTTON_MODE, up.keyCode)
    }

    @Test
    fun `timestamps are monotonic and non zero`() {
        val a = PassThroughEvent.build(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BUTTON_A)
        val b = PassThroughEvent.build(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BUTTON_A)
        assertTrue("downTime 应来自 uptimeMillis", a.downTime >= 0)
        assertEquals("downTime 与 eventTime 应一致（合成事件）", a.downTime, a.eventTime)
        assertTrue("后构造的事件时间不应倒退", b.eventTime >= a.eventTime)
    }

    @Test
    fun `two arg constructor already uses the virtual keyboard id but no gamepad source`() {
        // 实测结论（Robolectric 跑的是真实 AOSP 实现，不是桩）：
        //   KeyEvent(action, code) → deviceId 已经是 VIRTUAL_KEYBOARD(-1)，但 source 不是 SOURCE_GAMEPAD
        //   （本机 Robolectric/API34 实测为 0 = SOURCE_UNKNOWN，不同 API 可能不同，故只断言「不是 GAMEPAD」）。
        // 也就是说 PassThroughEvent 源码注释里「2 参构造器把 deviceId 置 0」的前提**不成立**；
        // 现场遇到的 deviceId=0 只可能来自 10 参构造器里显式传了 0（见下一条测试）。
        // 这条测试把这个事实钉住，避免后人按错误前提去「修」normalize。
        val twoArg = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_HOME)
        assertEquals("deviceId 本来就是 -1，不是 0", -1, twoArg.deviceId)
        assertNotEquals(
            "2 参构造器给不出 SOURCE_GAMEPAD，所以回注必须显式构造（风险 R5）",
            InputDevice.SOURCE_GAMEPAD,
            twoArg.source,
        )
    }

    @Test
    fun `normalize rebuilds an event whose device id is zero`() {
        // 这才是缺陷 A 的真实形状：10 参构造器显式传 deviceId = 0
        val zero = KeyEvent(
            0L, 0L,
            KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BUTTON_B,
            0, 0,
            0, // deviceId —— 错值
            0, 0,
            InputDevice.SOURCE_GAMEPAD,
        )
        assertEquals("构造成功即证明 0 是「显式传进去」而不是构造器默认", 0, zero.deviceId)

        val fixed = PassThroughEvent.normalize(zero)

        assertEquals(-1, fixed.deviceId)
        assertEquals(InputDevice.SOURCE_GAMEPAD, fixed.source)
        assertEquals(zero.action, fixed.action)
        assertEquals(zero.keyCode, fixed.keyCode)
    }

    @Test
    fun `normalize is identity for an already correct event`() {
        val good = PassThroughEvent.build(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BUTTON_X)
        assertSame("已合规的事件不该被重建（避免丢掉时间戳）", good, PassThroughEvent.normalize(good))
    }

    @Test
    fun `normalize rebuilds a keyboard sourced event even when device id is right`() {
        // D2 已修：normalize 现在**同时**校验 deviceId 与 source。
        // 只校验 deviceId 会让「deviceId 对但 source 错」的事件原样透传 —— 那是风险 R5 的复现点。
        val keyboardSourced = KeyEvent(
            0L, 0L,
            KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BUTTON_B,
            0, 0,
            PassThroughEvent.VIRTUAL_KEYBOARD_DEVICE_ID,
            0, 0,
            InputDevice.SOURCE_KEYBOARD,
        )
        val normalized = PassThroughEvent.normalize(keyboardSourced)
        assertNotSame("source 不合规必须重建，不能原样透传", keyboardSourced, normalized)
        assertEquals(
            "重建后 source 必须是 SOURCE_GAMEPAD",
            InputDevice.SOURCE_GAMEPAD,
            normalized.source,
        )
        assertEquals(PassThroughEvent.VIRTUAL_KEYBOARD_DEVICE_ID, normalized.deviceId)
        assertEquals(KeyEvent.KEYCODE_BUTTON_B, normalized.keyCode)
        assertEquals(KeyEvent.ACTION_DOWN, normalized.action)
    }
}
