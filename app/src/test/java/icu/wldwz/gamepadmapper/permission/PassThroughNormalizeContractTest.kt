package icu.wldwz.gamepadmapper.permission

import android.view.InputDevice
import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * `PassThroughEvent.normalize()` 的行为**契约**测试（第二轮 D2 修复的独立复核）。
 *
 * 背景：工程师把 `normalize()` 从「只校验 deviceId」改成「deviceId 或 source 任一不合规都重建」，
 * 并改写了我上一轮那条「断言旧行为」的用例。本类不复用那条用例，而是把
 * **四种 (deviceId, source) 组合**的期望行为独立钉一遍 ——
 * 这样即使有人再改断言，契约本身仍有一份独立的守卫。
 *
 * 为什么「source 不合规也要重建」是对的：
 * 1. [PassThroughEvent.build] 是回注事件的唯一合法构造入口，它固定给出 `-1` + `SOURCE_GAMEPAD`；
 * 2. 风险 R5：部分 App 只处理带正确 source 的按键事件，source 错等于「注入成功但无效果」，
 *    与 deviceId=0 是同一类静默失效；
 * 3. 重建只会丢掉原始时间戳，而回注事件本来就是合成事件（`MappingSession.passThrough`
 *    每次都用 `build()` 新建），不存在「丢掉真实时间」的损失。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PassThroughNormalizeContractTest {

    private fun keyEvent(deviceId: Int, source: Int): KeyEvent = KeyEvent(
        0L, 0L,
        KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BUTTON_B,
        0, 0,
        deviceId, 0, 0,
        source,
    )

    @Test
    fun `correct event is passed through untouched`() {
        val good = keyEvent(PassThroughEvent.VIRTUAL_KEYBOARD_DEVICE_ID, InputDevice.SOURCE_GAMEPAD)
        assertSame(good, PassThroughEvent.normalize(good))
        assertEquals(-1, PassThroughEvent.normalize(good).deviceId)
    }

    @Test
    fun `wrong device id is rebuilt`() {
        for (bad in listOf(0, 1, 7, -2, Int.MIN_VALUE)) {
            val event = keyEvent(bad, InputDevice.SOURCE_GAMEPAD)
            val fixed = PassThroughEvent.normalize(event)
            assertNotSame("deviceId=$bad 必须重建", event, fixed)
            assertEquals(-1, fixed.deviceId)
            assertEquals(InputDevice.SOURCE_GAMEPAD, fixed.source)
        }
    }

    @Test
    fun `wrong source is rebuilt even when device id is already correct`() {
        // D2 的修复点：只校验 deviceId 的实现会在这里原样透传
        for (bad in listOf(
            InputDevice.SOURCE_KEYBOARD,
            InputDevice.SOURCE_UNKNOWN,
            InputDevice.SOURCE_JOYSTICK,
            InputDevice.SOURCE_DPAD,
        )) {
            val event = keyEvent(PassThroughEvent.VIRTUAL_KEYBOARD_DEVICE_ID, bad)
            val fixed = PassThroughEvent.normalize(event)
            assertNotSame("source=$bad 必须重建", event, fixed)
            assertEquals(InputDevice.SOURCE_GAMEPAD, fixed.source)
            assertEquals(-1, fixed.deviceId)
        }
    }

    @Test
    fun `both wrong is rebuilt once with all fields normalised`() {
        val event = keyEvent(0, InputDevice.SOURCE_KEYBOARD)
        val fixed = PassThroughEvent.normalize(event)
        assertEquals(-1, fixed.deviceId)
        assertEquals(InputDevice.SOURCE_GAMEPAD, fixed.source)
        assertEquals(KeyEvent.ACTION_DOWN, fixed.action)
        assertEquals(KeyEvent.KEYCODE_BUTTON_B, fixed.keyCode)
        assertEquals("回注事件不应伪造连击", 0, fixed.repeatCount)
    }

    @Test
    fun `needsRebuild truth table`() {
        // 纯函数版本，与上面基于真实对象的断言互为交叉验证
        assertEquals(false, PassThroughEvent.needsRebuild(-1, InputDevice.SOURCE_GAMEPAD))
        assertEquals(true, PassThroughEvent.needsRebuild(0, InputDevice.SOURCE_GAMEPAD))
        assertEquals(true, PassThroughEvent.needsRebuild(-1, InputDevice.SOURCE_KEYBOARD))
        assertEquals(true, PassThroughEvent.needsRebuild(-1, InputDevice.SOURCE_UNKNOWN))
        assertEquals(true, PassThroughEvent.needsRebuild(5, InputDevice.SOURCE_JOYSTICK))
    }
}
