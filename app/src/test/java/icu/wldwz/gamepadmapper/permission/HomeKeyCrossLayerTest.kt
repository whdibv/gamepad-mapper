package icu.wldwz.gamepadmapper.permission

import icu.wldwz.gamepadmapper.protocol.InterceptPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Home 键的**跨层回归**测试（T3 独立验收）。
 *
 * T3 之前有一处错值：`KEY_HOMEPAGE` 被写成 `0x172`(=370)，而 Linux 里它是 **172 = 0xAC**。
 * 因为「文本路径」两处写成同一个错值而自洽，测试全绿；但独占通道读到的是**数值** evCode，
 * `map(172)` 返回 null → Home 100% 漏报 —— 而 Home 正是 T3 的验收头号键。
 *
 * 单看 `map(0xAC)==KEYCODE_HOME` 还不够：真正决定「Home 会不会被拦」的是
 * **evCode → keyCode → 策略判定**这条链。本类把三层串起来断言，
 * 任何一层改坏（映射表、常量镜像、默认策略）都会在这里变红。
 */
class HomeKeyCrossLayerTest {

    /** 真正映射成 KEYCODE_HOME 的两条上报路径（设计文档 R8）。 */
    private val homeEvCodes = listOf(
        0xAC to "KEY_HOMEPAGE", // 真系统键，Generic.kl → KEYCODE_HOME
        0x66 to "KEY_HOME", // 键盘型 HID
    )

    @Test
    fun `every home ev code maps and is intercepted by the default policy`() {
        // 默认策略 = MAPPED 模式 + interceptHome=true + interceptGamepadBack=true，
        // 用户什么都不配也要拦得住 Home
        val policy = InterceptPolicy()
        for ((ev, name) in homeEvCodes) {
            val keyCode = EvKeyToAndroidKeyCode.map(ev)
            assertNotNull("$name(0x${ev.toString(16)}) 必须能映射到 Android keyCode", keyCode)
            assertTrue(
                "$name(0x${ev.toString(16)}) → keyCode=$keyCode 未被默认策略拦截，Home 会漏拦",
                policy.shouldIntercept(keyCode!!, emptySet()),
            )
        }
    }

    @Test
    fun `BTN_MODE is no longer intercepted by the default policy`() {
        // 0.1.7：K40 实测 X5 Lite 左上的 M 键（BTN_MODE → BUTTON_MODE）不是 Home，
        // 被 0.1.3 的「Home 类系统键」默认吞掉后按了没反应（route=SWALLOWED keyCode=110）
        // → 移出 SYSTEM_HOME_KEYS，恢复透传；需要时可在方案里绑定映射。
        assertEquals(android.view.KeyEvent.KEYCODE_BUTTON_MODE, EvKeyToAndroidKeyCode.map(0x13C))
        assertFalse(
            "M 键不应再被默认策略拦截",
            InterceptPolicy().shouldIntercept(android.view.KeyEvent.KEYCODE_BUTTON_MODE, emptySet()),
        )
        assertFalse(
            "interceptHome=false 时同样不拦",
            InterceptPolicy(interceptHome = false)
                .shouldIntercept(android.view.KeyEvent.KEYCODE_BUTTON_MODE, emptySet()),
        )
    }

    @Test
    fun `KEY_HOMEPAGE is 172 decimal and maps to KEYCODE_HOME`() {
        assertEquals(0xAC, 172) // 常量自身的十进制/十六进制一致性
        assertEquals(android.view.KeyEvent.KEYCODE_HOME, EvKeyToAndroidKeyCode.map(172))
        assertEquals(android.view.KeyEvent.KEYCODE_HOME, EvKeyToAndroidKeyCode.map(0xAC))
    }

    @Test
    fun `KEY_HOME also lands on KEYCODE_HOME`() {
        assertEquals(android.view.KeyEvent.KEYCODE_HOME, EvKeyToAndroidKeyCode.map(0x66))
        assertEquals(102, 0x66) // 0x66 = 102
    }

    @Test
    fun `BTN_MODE maps to BUTTON_MODE not HOME`() {
        // M 键必须保持独立身份：映射成 HOME 会让「只想拦 M 键」的用户被迫连 Home 一起拦
        assertEquals(android.view.KeyEvent.KEYCODE_BUTTON_MODE, EvKeyToAndroidKeyCode.map(0x13C))
    }

    @Test
    fun `the legacy bogus value 0x172 must never map`() {
        // 反向断言，防回退：0x172 = 370 不对应任何标准 Linux 键
        assertEquals(370, 0x172)
        assertNull("0x172 是曾经的错值，绝不能再映射", EvKeyToAndroidKeyCode.map(0x172))
        assertNull(EvKeyToAndroidKeyCode.map(370))
    }

    @Test
    fun `home switch off releases all home paths`() {
        // 反向：关掉 Home 开关后，Home 的两条路径都不该被拦（否则用户关不掉）
        val policy = InterceptPolicy(interceptHome = false)
        for ((ev, name) in homeEvCodes) {
            val keyCode = EvKeyToAndroidKeyCode.map(ev)!!
            assertTrue(
                "$name 在 interceptHome=false 时仍被判要拦",
                !policy.shouldIntercept(keyCode, emptySet()),
            )
        }
    }

    @Test
    fun `ev name helper agrees with the mapping table`() {
        // 日志留痕用，写错会让现场排障直接走错方向
        assertEquals("KEY_HOMEPAGE", EvKeyToAndroidKeyCode.evNameOf(0xAC))
        assertEquals("KEY_HOME", EvKeyToAndroidKeyCode.evNameOf(0x66))
        assertEquals("BTN_MODE", EvKeyToAndroidKeyCode.evNameOf(0x13C))
        assertEquals("0x999", EvKeyToAndroidKeyCode.evNameOf(0x999))
    }
}
