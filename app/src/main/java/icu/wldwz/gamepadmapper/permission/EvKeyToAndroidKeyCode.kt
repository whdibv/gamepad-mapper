package icu.wldwz.gamepadmapper.permission

import android.view.KeyEvent

/**
 * Linux EV_KEY code → Android KeyEvent keyCode 映射。
 *
 * X5 Lite 以原生 HID 上报标准按键码（需求书 1.1），getevent 拿到的是 Linux 层 code，
 * 这里翻译成 Android KeyEvent 供映射引擎使用。
 */
internal object EvKeyToAndroidKeyCode {

    private val map: Map<Int, Int> = buildMap {
        // 面键
        put(0x131, KeyEvent.KEYCODE_BUTTON_A)   // BTN_EAST  → A
        put(0x132, KeyEvent.KEYCODE_BUTTON_C)   // BTN_C     → C
        put(0x133, KeyEvent.KEYCODE_BUTTON_X)   // BTN_NORTH → X
        put(0x134, KeyEvent.KEYCODE_BUTTON_B)   // BTN_WEST  → B
        put(0x135, KeyEvent.KEYCODE_BUTTON_Z)   // BTN_Z     → Z
        // 肩键 / 扳机
        put(0x136, KeyEvent.KEYCODE_BUTTON_L1)  // BTN_TL
        put(0x137, KeyEvent.KEYCODE_BUTTON_R1)  // BTN_TR
        put(0x138, KeyEvent.KEYCODE_BUTTON_L2)  // BTN_TL2
        put(0x139, KeyEvent.KEYCODE_BUTTON_R2)  // BTN_TR2
        // 功能键
        put(0x13a, KeyEvent.KEYCODE_BUTTON_SELECT) // BTN_SELECT
        put(0x13b, KeyEvent.KEYCODE_BUTTON_START)  // BTN_START
        put(0x13c, KeyEvent.KEYCODE_BUTTON_MODE)   // BTN_MODE  → M 键
        // 摇杆下压
        put(0x13d, KeyEvent.KEYCODE_BUTTON_THUMBL) // BTN_THUMBL
        put(0x13e, KeyEvent.KEYCODE_BUTTON_THUMBR) // BTN_THUMBR
        // 十字键
        put(0x220, KeyEvent.KEYCODE_DPAD_UP)
        put(0x221, KeyEvent.KEYCODE_DPAD_DOWN)
        put(0x222, KeyEvent.KEYCODE_DPAD_LEFT)
        put(0x223, KeyEvent.KEYCODE_DPAD_RIGHT)
        // 系统键
        put(0x172, KeyEvent.KEYCODE_HOME)          // KEY_HOMEPAGE → Home 键
        put(0x9e, KeyEvent.KEYCODE_BACK)           // KEY_BACK
        put(0x8b, KeyEvent.KEYCODE_MENU)           // KEY_MENU
    }

    fun map(evKeyCode: Int): Int? = map[evKeyCode]

    /** 反向表，用于日志回显与全键位测试台核对。 */
    fun nameOf(androidKeyCode: Int): String = KeyEvent.keyCodeToString(androidKeyCode)
}
