package icu.wldwz.gamepadmapper.permission

import android.view.InputDevice
import android.view.KeyEvent
import icu.wldwz.gamepadmapper.protocol.GamepadKeyCodes
import icu.wldwz.gamepadmapper.protocol.InterceptPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `protocol` 模块的常量镜像与 Android 真实常量的一致性校验（T3 设计 Shared Knowledge 第 5 条）。
 *
 * `protocol` 是纯 JVM 模块，不能 import `android.*`，所以 `GamepadKeyCodes` 是手抄的镜像。
 * 手抄就会漂移 —— 这条测试是唯一防线：任何一侧改动都会在这里变红。
 *
 * `KeyEvent.KEYCODE_*` 是 `public static final int`，编译期常量会被内联，
 * 因此不需要 Robolectric 也能断言。
 */
class KeyCodeMirrorTest {

    @Test
    fun `gamepad key code mirrors match android constants`() {
        assertEquals(KeyEvent.KEYCODE_HOME, GamepadKeyCodes.HOME)
        assertEquals(KeyEvent.KEYCODE_BACK, GamepadKeyCodes.BACK)
        assertEquals(KeyEvent.KEYCODE_MENU, GamepadKeyCodes.MENU)
        assertEquals(KeyEvent.KEYCODE_BUTTON_MODE, GamepadKeyCodes.BUTTON_MODE)
        assertEquals(KeyEvent.KEYCODE_BUTTON_B, GamepadKeyCodes.BUTTON_B)
        assertEquals(KeyEvent.KEYCODE_BUTTON_Y, GamepadKeyCodes.BUTTON_Y)
    }

    @Test
    fun `system home keys use the mirrored constants`() {
        assertTrue(InterceptPolicy.SYSTEM_HOME_KEYS.contains(KeyEvent.KEYCODE_HOME))
        // 0.1.7：M 键（BUTTON_MODE）不是 Home，移出默认 Home 类集合（K40 实测被吞掉没反应）
        assertFalse(InterceptPolicy.SYSTEM_HOME_KEYS.contains(KeyEvent.KEYCODE_BUTTON_MODE))
    }

    @Test
    fun `gamepad back keys use the mirrored button b and y constants`() {
        assertTrue(InterceptPolicy.GAMEPAD_BACK_KEYS.contains(KeyEvent.KEYCODE_BUTTON_B))
        assertTrue(InterceptPolicy.GAMEPAD_BACK_KEYS.contains(KeyEvent.KEYCODE_BUTTON_Y))
        assertEquals(
            setOf(KeyEvent.KEYCODE_BUTTON_B, KeyEvent.KEYCODE_BUTTON_Y),
            InterceptPolicy.GAMEPAD_BACK_KEYS,
        )
    }

    // ------------------------------------------------------------ EVIOCGRAB

    @Test
    fun `eviocgrab value matches linux iow encoding`() {
        // _IOW('E', 0x90, int) = (1 shl 30) or (4 shl 16) or (0x45 shl 8) or 0x90
        val expected = (1 shl 30) or (4 shl 16) or (0x45 shl 8) or 0x90
        assertEquals(expected, EvdevIoctl.EVIOCGRAB)
        assertEquals(0x40044590, EvdevIoctl.EVIOCGRAB)
    }

    @Test
    fun `input event struct size is 16 or 24 bytes depending on pointer width`() {
        // 32 位 timeval = 2×4 → 16；64 位 timeval = 2×8 → 24。搞错会让事件整体错位。
        assertTrue(EvdevIoctl.eventSizeBytes() in setOf(16, 24))
        assertEquals(EvdevIoctl.eventSizeBytes() - 8, EvdevIoctl.typeOffset())
    }

    // ------------------------------------------------------------ errno → GrabResult

    @Test
    fun `errno mapping follows the design table`() {
        // 用字面值断言：android.system.OsConstants 的字段不是编译期常量（无初始值），
        // 在 JVM 单测里一律取到 0，用它断言等于没断言。
        assertEquals(GrabResult.NO_PERMISSION, EvdevIoctl.errnoToResult(13)) // EACCES
        assertEquals(GrabResult.NO_PERMISSION, EvdevIoctl.errnoToResult(1)) // EPERM
        assertEquals(GrabResult.DEVICE_NOT_FOUND, EvdevIoctl.errnoToResult(2)) // ENOENT
        assertEquals(GrabResult.DEVICE_NOT_FOUND, EvdevIoctl.errnoToResult(19)) // ENODEV
        assertEquals(GrabResult.DEVICE_NOT_FOUND, EvdevIoctl.errnoToResult(6)) // ENXIO
        assertEquals(GrabResult.BUSY, EvdevIoctl.errnoToResult(16)) // EBUSY
        assertEquals(GrabResult.FAILED, EvdevIoctl.errnoToResult(22)) // EINVAL
        assertEquals(GrabResult.FAILED, EvdevIoctl.errnoToResult(9)) // EBADF
    }

    @Test
    fun `grab result codes are stable for the wire protocol`() {
        assertEquals(0, GrabResult.SUCCESS.code)
        assertEquals(1, GrabResult.UNSUPPORTED.code)
        assertEquals(2, GrabResult.DEVICE_NOT_FOUND.code)
        assertEquals(3, GrabResult.NO_PERMISSION.code)
        assertEquals(4, GrabResult.BUSY.code)
        assertEquals(5, GrabResult.FAILED.code)
    }

    @Test
    fun `grab result from code never throws and falls back to FAILED`() {
        assertEquals(GrabResult.SUCCESS, GrabResult.fromCode(0))
        assertEquals(GrabResult.FAILED, GrabResult.fromCode(5))
        assertEquals(GrabResult.FAILED, GrabResult.fromCode(99))
        assertEquals(GrabResult.FAILED, GrabResult.fromCode(-1))
    }

    // ------------------------------------------------------------ 卡键台账

    @Test
    fun `held key tracker flushes up only for keys still held`() {
        val tracker = HeldKeyTracker()
        tracker.record(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BUTTON_B)
        tracker.record(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BUTTON_A)
        tracker.record(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BUTTON_A)

        val flushed = mutableListOf<Int>()
        val count = tracker.flushUps { flushed += it }

        assertEquals(1, count)
        assertEquals(listOf(KeyEvent.KEYCODE_BUTTON_B), flushed)
        assertEquals("flush 后必须清空，避免重复补 UP", 0, tracker.size)
    }

    @Test
    fun `held key tracker flush on empty set is a no-op`() {
        val tracker = HeldKeyTracker()
        assertEquals(0, tracker.flushUps { })
    }

    // ------------------------------------------------------------ 回注事件

    @Test
    fun `pass through events use the virtual keyboard device id`() {
        // 回归护栏：deviceId 必须 -1。0 不是已注册设备，系统会静默丢弃
        // （T3 实测：回注 Home 完全不生效），是最容易误判的坑。
        // KeyEvent 在纯 JVM 单测里是桩实现（getter 返回 0），所以这里只能钉常量，
        // 真实行为由设备验证兜底（见 T05 报告）。
        assertEquals(-1, PassThroughEvent.VIRTUAL_KEYBOARD_DEVICE_ID)
    }

    @Test
    fun `normalize rebuilds when device id is wrong`() {
        assertTrue(PassThroughEvent.needsRebuild(deviceId = 0, source = InputDevice.SOURCE_GAMEPAD))
        assertTrue(PassThroughEvent.needsRebuild(deviceId = 7, source = InputDevice.SOURCE_GAMEPAD))
    }

    @Test
    fun `normalize rebuilds when source is wrong`() {
        // R5 的潜在复现点：deviceId 对但 source 错，事件同样会被部分 App 忽略，
        // 所以校验必须覆盖 source，不能只看 deviceId。
        assertTrue(
            PassThroughEvent.needsRebuild(
                deviceId = PassThroughEvent.VIRTUAL_KEYBOARD_DEVICE_ID,
                source = InputDevice.SOURCE_KEYBOARD,
            ),
        )
        assertTrue(
            PassThroughEvent.needsRebuild(
                deviceId = PassThroughEvent.VIRTUAL_KEYBOARD_DEVICE_ID,
                source = InputDevice.SOURCE_UNKNOWN,
            ),
        )
    }

    @Test
    fun `normalize keeps a correctly built event`() {
        assertEquals(
            false,
            PassThroughEvent.needsRebuild(
                deviceId = PassThroughEvent.VIRTUAL_KEYBOARD_DEVICE_ID,
                source = InputDevice.SOURCE_GAMEPAD,
            ),
        )
    }
}
