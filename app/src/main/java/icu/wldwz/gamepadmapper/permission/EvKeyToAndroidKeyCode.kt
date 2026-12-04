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
        // 面键：按 linux/input-event-codes.h + Android 的标准对应关系
        //   BTN_SOUTH(下) = A、BTN_EAST(右) = B、BTN_WEST(左) = X、BTN_NORTH(上) = Y
        // 不能凭「EAST 听起来像 A」去猜，否则真机全键位测试会整体错位。
        put(0x130, KeyEvent.KEYCODE_BUTTON_A)   // BTN_SOUTH
        put(0x131, KeyEvent.KEYCODE_BUTTON_B)   // BTN_EAST
        put(0x132, KeyEvent.KEYCODE_BUTTON_C)   // BTN_C
        put(0x133, KeyEvent.KEYCODE_BUTTON_Y)   // BTN_NORTH
        put(0x134, KeyEvent.KEYCODE_BUTTON_X)   // BTN_WEST
        put(0x135, KeyEvent.KEYCODE_BUTTON_Z)   // BTN_Z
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
        // KEY_HOMEPAGE = 172 = 0xAC（linux/input-event-codes.h）。
        // 曾误写为 0x172(=370)，那是**不存在的键码**：文本路径「KEY_HOMEPAGE → 0x172 → KEYCODE_HOME」
        // 因为两处写成同一个错值而自洽，但独占通道读到的是**数值** evCode 172，
        // map(172) 返回 null 会让 Home 100% 漏报。故此处必须用 0xAC。
        put(0xAC, KeyEvent.KEYCODE_HOME)           // KEY_HOMEPAGE → Home 键
        put(0x66, KeyEvent.KEYCODE_HOME)           // KEY_HOME（部分键盘型 HID 用它）
        put(0x9e, KeyEvent.KEYCODE_BACK)           // KEY_BACK
        put(0x8b, KeyEvent.KEYCODE_MENU)           // KEY_MENU
    }

    fun map(evKeyCode: Int): Int? = map[evKeyCode]

    /** 反向表，用于日志回显与全键位测试台核对。 */
    fun nameOf(androidKeyCode: Int): String = KeyEvent.keyCodeToString(androidKeyCode)

    /** Linux 数值键码的名字（仅用于日志留痕，未知返回 `0x..`）。 */
    fun evNameOf(evKeyCode: Int): String = when (evKeyCode) {
        0xAC -> "KEY_HOMEPAGE"
        0x66 -> "KEY_HOME"
        0x9e -> "KEY_BACK"
        0x8b -> "KEY_MENU"
        0x13C -> "BTN_MODE"
        0x130 -> "BTN_SOUTH"
        0x131 -> "BTN_EAST"
        0x133 -> "BTN_NORTH"
        0x134 -> "BTN_WEST"
        else -> "0x${evKeyCode.toString(16)}"
    }
}
