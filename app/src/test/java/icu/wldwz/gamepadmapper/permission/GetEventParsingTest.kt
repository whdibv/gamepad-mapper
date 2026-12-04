package icu.wldwz.gamepadmapper.permission

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * getevent 行解析与按键码映射测试（需求书 P0-1，门禁①全键位无漏报误报）。
 */
class GetEventParsingTest {

    @Test
    fun `parses key down line`() {
        val line = "[   1234.567890] /dev/input/event5: EV_KEY   BTN_EAST                DOWN"
        val parsed = InputInjectorService.parseGetEventLine(line)

        assertNotNull(parsed)
        assertEquals(LinuxInputCodes.EV_KEY, parsed!!.first)
        assertEquals(0x131, parsed.second) // BTN_EAST
        assertEquals(1, parsed.third)
    }

    @Test
    fun `parses key up line`() {
        val line = "[   1234.567890] /dev/input/event5: EV_KEY   BTN_EAST                UP"
        val parsed = InputInjectorService.parseGetEventLine(line)

        assertEquals(0, parsed!!.third)
    }

    @Test
    fun `parses abs axis line with numeric value`() {
        val line = "[   1234.567890] /dev/input/event5: EV_ABS   ABS_X                  00000009"
        val parsed = InputInjectorService.parseGetEventLine(line)

        assertEquals(LinuxInputCodes.EV_ABS, parsed!!.first)
        assertEquals(0x00, parsed.second)
        assertEquals(9, parsed.third)
    }

    @Test
    fun `parses syn line`() {
        val line = "[   1234.567890] /dev/input/event5: EV_SYN   SYN_REPORT              00000000"
        val parsed = InputInjectorService.parseGetEventLine(line)

        assertEquals(LinuxInputCodes.EV_SYN, parsed!!.first)
        assertEquals(0, parsed.third)
    }

    @Test
    fun `returns null for non-event line`() {
        assertNull(InputInjectorService.parseGetEventLine("add device 1: /dev/input/event5"))
        assertNull(InputInjectorService.parseGetEventLine(""))
        assertNull(InputInjectorService.parseGetEventLine("  name:     \"Xiaomi Joystick\""))
    }

    @Test
    fun `returns null for unknown event name`() {
        val line = "[   1234.567890] /dev/input/event5: EV_KEY   BTN_UNKNOWN              DOWN"
        assertNull(InputInjectorService.parseGetEventLine(line))
    }
}

/**
 * Linux EV_KEY → Android KeyCode 映射测试。
 * 门禁①要求 A/B/X/Y、十字键、LB/RB、LT/RT、摇杆下压、M 键、Home 键全部正确。
 */
class EvKeyMappingTest {

    @Test
    fun `face buttons map correctly`() {
        // 标准布局：SOUTH=A、EAST=B、WEST=X、NORTH=Y
        assertEquals(android.view.KeyEvent.KEYCODE_BUTTON_A, EvKeyToAndroidKeyCode.map(0x130))
        assertEquals(android.view.KeyEvent.KEYCODE_BUTTON_B, EvKeyToAndroidKeyCode.map(0x131))
        assertEquals(android.view.KeyEvent.KEYCODE_BUTTON_X, EvKeyToAndroidKeyCode.map(0x134))
        assertEquals(android.view.KeyEvent.KEYCODE_BUTTON_Y, EvKeyToAndroidKeyCode.map(0x133))
        assertEquals(android.view.KeyEvent.KEYCODE_BUTTON_C, EvKeyToAndroidKeyCode.map(0x132))
    }

    @Test
    fun `shoulder and trigger map correctly`() {
        assertEquals(android.view.KeyEvent.KEYCODE_BUTTON_L1, EvKeyToAndroidKeyCode.map(0x136))
        assertEquals(android.view.KeyEvent.KEYCODE_BUTTON_R1, EvKeyToAndroidKeyCode.map(0x137))
        assertEquals(android.view.KeyEvent.KEYCODE_BUTTON_L2, EvKeyToAndroidKeyCode.map(0x138))
        assertEquals(android.view.KeyEvent.KEYCODE_BUTTON_R2, EvKeyToAndroidKeyCode.map(0x139))
    }

    @Test
    fun `dpad maps correctly`() {
        assertEquals(android.view.KeyEvent.KEYCODE_DPAD_UP, EvKeyToAndroidKeyCode.map(0x220))
        assertEquals(android.view.KeyEvent.KEYCODE_DPAD_DOWN, EvKeyToAndroidKeyCode.map(0x221))
        assertEquals(android.view.KeyEvent.KEYCODE_DPAD_LEFT, EvKeyToAndroidKeyCode.map(0x222))
        assertEquals(android.view.KeyEvent.KEYCODE_DPAD_RIGHT, EvKeyToAndroidKeyCode.map(0x223))
    }

    @Test
    fun `stick click and function keys map correctly`() {
        assertEquals(android.view.KeyEvent.KEYCODE_BUTTON_THUMBL, EvKeyToAndroidKeyCode.map(0x13d))
        assertEquals(android.view.KeyEvent.KEYCODE_BUTTON_THUMBR, EvKeyToAndroidKeyCode.map(0x13e))
        assertEquals(android.view.KeyEvent.KEYCODE_BUTTON_MODE, EvKeyToAndroidKeyCode.map(0x13c)) // M 键
        assertEquals(android.view.KeyEvent.KEYCODE_BUTTON_START, EvKeyToAndroidKeyCode.map(0x13b))
        assertEquals(android.view.KeyEvent.KEYCODE_BUTTON_SELECT, EvKeyToAndroidKeyCode.map(0x13a))
    }

    @Test
    fun `home key maps correctly`() {
        // KEY_HOMEPAGE = 172 = 0xAC（linux/input-event-codes.h）。
        // 曾经写成 0x172(=370)，那是不存在的键码；文本路径因两处同错而自洽，
        // 但独占通道读到的是数值 evCode 172，必须由 0xAC 命中。
        assertEquals(android.view.KeyEvent.KEYCODE_HOME, EvKeyToAndroidKeyCode.map(0xAC))
        assertEquals(android.view.KeyEvent.KEYCODE_HOME, EvKeyToAndroidKeyCode.map(172))
        // KEY_HOME（部分键盘型 HID）也归一到 KEYCODE_HOME
        assertEquals(android.view.KeyEvent.KEYCODE_HOME, EvKeyToAndroidKeyCode.map(0x66))
    }

    @Test
    fun `bogus legacy home code no longer maps`() {
        // 0x172 = 370 不对应任何标准 Linux 键，绝不能映射到 HOME（否则真正的 0xAC 会被它挤掉）
        assertNull(EvKeyToAndroidKeyCode.map(0x172))
    }

    @Test
    fun `unknown code returns null`() {
        assertNull(EvKeyToAndroidKeyCode.map(0x999))
        assertNull(EvKeyToAndroidKeyCode.map(0))
    }

    @Test
    fun `all required keys are covered`() {
        // 门禁①要求的键位清单
        val required = listOf(
            0x130, 0x131, 0x134, 0x133, // A B X Y（SOUTH/EAST/WEST/NORTH）
            0x220, 0x221, 0x222, 0x223, // 十字键
            0x136, 0x137, 0x138, 0x139, // LB RB LT RT
            0x13d, 0x13e,               // 摇杆下压
            0x13c,                     // M 键
            0xAC,                      // Home 键（KEY_HOMEPAGE = 172 = 0xAC）
        )
        val missing = required.filter { EvKeyToAndroidKeyCode.map(it) == null }
        assertTrue("漏报键位: $missing", missing.isEmpty())
    }
}
