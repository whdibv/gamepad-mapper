package icu.wldwz.gamepadmapper.permission

import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream

/**
 * HAT 轴 → 合成十字键翻译测试（0.1.5）。
 *
 * K40 实测 GameSir-X5 Lite 的十字键走 `EV_ABS` 的 `ABS_HAT0X/Y`（不是 `BTN_DPAD_*` 按键）；
 * 独占读循环只转发 `EV_KEY` 会把它整个丢掉。本类钉死 [DpadHatTranslator] 的全部语义：
 * 按下/抬起、换向顺序（先 UP 后 DOWN）、同值去重、斜向两轴独立、越界归一、reset。
 */
class DpadHatTranslatorTest {

    private val abs = LinuxInputCodes.EV_ABS
    private val hatX = LinuxInputCodes.ABS_HAT0X
    private val hatY = LinuxInputCodes.ABS_HAT0Y

    private fun key(evCode: Int, value: Int) = DpadHatTranslator.SyntheticKey(evCode, value)

    // ── HAT0X：左右 ──

    @Test
    fun `hat0x negative presses left and zero releases it`() {
        val t = DpadHatTranslator()
        assertEquals(listOf(key(0x222, 1)), t.translate(abs, hatX, -1))
        assertEquals(listOf(key(0x222, 0)), t.translate(abs, hatX, 0))
        assertTrue("已在中间位置，再次 0 不产生事件", t.translate(abs, hatX, 0).isEmpty())
    }

    @Test
    fun `hat0x positive presses right and zero releases it`() {
        val t = DpadHatTranslator()
        assertEquals(listOf(key(0x223, 1)), t.translate(abs, hatX, 1))
        assertEquals(listOf(key(0x223, 0)), t.translate(abs, hatX, 0))
    }

    // ── HAT0Y：上下 ──

    @Test
    fun `hat0y negative is up and positive is down`() {
        val t = DpadHatTranslator()
        assertEquals(listOf(key(0x220, 1)), t.translate(abs, hatY, -1))
        assertEquals(listOf(key(0x220, 0)), t.translate(abs, hatY, 0))
        assertEquals(listOf(key(0x221, 1)), t.translate(abs, hatY, 1))
        assertEquals(listOf(key(0x221, 0)), t.translate(abs, hatY, 0))
    }

    // ── 换向顺序 ──

    @Test
    fun `direction flip releases old key before pressing new one`() {
        val t = DpadHatTranslator()
        assertEquals(listOf(key(0x222, 1)), t.translate(abs, hatX, -1))
        assertEquals(
            "左→右：先 LEFT up 再 RIGHT down",
            listOf(key(0x222, 0), key(0x223, 1)),
            t.translate(abs, hatX, 1),
        )
        assertEquals(
            "右→左：先 RIGHT up 再 LEFT down",
            listOf(key(0x223, 0), key(0x222, 1)),
            t.translate(abs, hatX, -1),
        )
        // Y 轴同理：上→下
        assertEquals(listOf(key(0x220, 1)), t.translate(abs, hatY, -1))
        assertEquals(
            listOf(key(0x220, 0), key(0x221, 1)),
            t.translate(abs, hatY, 1),
        )
    }

    @Test
    fun `repeated same value produces nothing`() {
        val t = DpadHatTranslator()
        assertEquals(listOf(key(0x220, 1)), t.translate(abs, hatY, -1))
        assertTrue(t.translate(abs, hatY, -1).isEmpty())
        assertTrue("归一后仍是 -1，同方向不重复", t.translate(abs, hatY, -5).isEmpty())
        assertTrue("从未按下的轴上报 0 不产生事件", t.translate(abs, hatX, 0).isEmpty())
    }

    // ── 斜向（X / Y 两轴独立） ──

    @Test
    fun `x and y axes are independent and can press diagonally`() {
        val t = DpadHatTranslator()
        assertEquals(listOf(key(0x222, 1)), t.translate(abs, hatX, -1))
        assertEquals(listOf(key(0x220, 1)), t.translate(abs, hatY, -1))
        // 斜向按住后只松开 X：只发 LEFT up，UP 保持按下
        assertEquals(listOf(key(0x222, 0)), t.translate(abs, hatX, 0))
        assertEquals(listOf(key(0x220, 0)), t.translate(abs, hatY, 0))
    }

    @Test
    fun `diagonal press emits two separate keys`() {
        val t = DpadHatTranslator()
        val out = t.translate(abs, hatX, 1) + t.translate(abs, hatY, 1)
        assertEquals(listOf(key(0x223, 1), key(0x221, 1)), out)
        // 松开顺序相反也各自只发自己的 UP
        assertEquals(listOf(key(0x221, 0)), t.translate(abs, hatY, 0))
        assertEquals(listOf(key(0x223, 0)), t.translate(abs, hatX, 0))
    }

    // ── 忽略非 HAT 输入 ──

    @Test
    fun `non hat abs axes are ignored`() {
        val t = DpadHatTranslator()
        assertTrue(t.translate(abs, 0x00, 100).isEmpty()) // ABS_X
        assertTrue(t.translate(abs, 0x01, -100).isEmpty()) // ABS_Y
        assertTrue(t.translate(abs, 0x02, 1).isEmpty()) // ABS_Z
        assertTrue(t.translate(abs, 0x3f, 1).isEmpty()) // 未知轴
    }

    @Test
    fun `ev key and other event types are ignored by translate`() {
        val t = DpadHatTranslator()
        assertTrue(t.translate(LinuxInputCodes.EV_KEY, 0x131, 1).isEmpty())
        assertTrue(t.translate(LinuxInputCodes.EV_SYN, 0x00, 0).isEmpty())
        assertTrue(t.translate(0x02, hatX, -1).isEmpty()) // EV_REL
    }

    // ── 越界值按符号归一 ──

    @Test
    fun `out of range values are normalized by sign`() {
        val t = DpadHatTranslator()
        assertEquals(listOf(key(0x223, 1)), t.translate(abs, hatX, 2))
        assertTrue("+2 与 +1 同方向，不重复输出", t.translate(abs, hatX, 1).isEmpty())
        assertEquals(
            listOf(key(0x223, 0), key(0x222, 1)),
            t.translate(abs, hatX, -2),
        )
        assertEquals(listOf(key(0x222, 0)), t.translate(abs, hatX, 0))
        assertEquals(listOf(key(0x220, 1)), t.translate(abs, hatY, -7))
    }

    // ── reset ──

    @Test
    fun `reset clears axis state so the same direction emits down again`() {
        val t = DpadHatTranslator()
        assertEquals(listOf(key(0x222, 1)), t.translate(abs, hatX, -1))
        assertEquals(listOf(key(0x220, 1)), t.translate(abs, hatY, -1))

        t.reset()

        assertTrue("reset 后没有旧状态可抬，不会补发 UP", t.translate(abs, hatX, 0).isEmpty())
        assertEquals("reset 后同方向再次上报必须重新输出 DOWN", listOf(key(0x222, 1)), t.translate(abs, hatX, -1))
        assertEquals(listOf(key(0x220, 1)), t.translate(abs, hatY, -1))
    }

    // ── translateEvent：EV_KEY 原样透传，其余走 HAT 翻译 ──

    @Test
    fun `translateEvent passes ev key through and translates hat abs`() {
        val t = DpadHatTranslator()
        assertEquals(listOf(key(0x131, 1)), t.translateEvent(LinuxInputCodes.EV_KEY, 0x131, 1))
        assertEquals(listOf(key(0x222, 1)), t.translateEvent(abs, hatX, -1))
        assertTrue(t.translateEvent(LinuxInputCodes.EV_SYN, 0x00, 0).isEmpty())
        assertTrue(t.translateEvent(abs, 0x00, 123).isEmpty())
    }

    // ── 常量 / 映射 ──

    @Test
    fun `linux input constants match linux input-event-codes`() {
        assertEquals(0x03, LinuxInputCodes.EV_ABS)
        assertEquals(0x10, LinuxInputCodes.ABS_HAT0X)
        assertEquals(0x11, LinuxInputCodes.ABS_HAT0Y)
        assertEquals(0x220, LinuxInputCodes.BTN_DPAD_UP)
        assertEquals(0x221, LinuxInputCodes.BTN_DPAD_DOWN)
        assertEquals(0x222, LinuxInputCodes.BTN_DPAD_LEFT)
        assertEquals(0x223, LinuxInputCodes.BTN_DPAD_RIGHT)
    }

    @Test
    fun `hat name lookup uses the corrected linux codes`() {
        // 旧值 0x08 / 0x09 是 ABS_WHEEL / ABS_GAS，会把 ABS_HAT0X/Y 解析成错误的轴号
        assertEquals(0x10, LinuxInputCodes.lookup("ABS_HAT0X"))
        assertEquals(0x11, LinuxInputCodes.lookup("ABS_HAT0Y"))
        assertEquals(0x09, LinuxInputCodes.lookup("ABS_GAS"))
        assertEquals(0x0a, LinuxInputCodes.lookup("ABS_BRAKE"))
    }

    @Test
    fun `synthetic dpad keys map to android dpad key codes`() {
        assertEquals(KeyEvent.KEYCODE_DPAD_UP, EvKeyToAndroidKeyCode.map(LinuxInputCodes.BTN_DPAD_UP))
        assertEquals(KeyEvent.KEYCODE_DPAD_DOWN, EvKeyToAndroidKeyCode.map(LinuxInputCodes.BTN_DPAD_DOWN))
        assertEquals(KeyEvent.KEYCODE_DPAD_LEFT, EvKeyToAndroidKeyCode.map(LinuxInputCodes.BTN_DPAD_LEFT))
        assertEquals(KeyEvent.KEYCODE_DPAD_RIGHT, EvKeyToAndroidKeyCode.map(LinuxInputCodes.BTN_DPAD_RIGHT))
    }

    // ── Root 路径：合成键按既有 RawEventFrame.Key 帧格式推给 App ──

    @Test
    fun `root path writes synthetic hat keys as standard key frames`() {
        // RootInjectorMain.pumpLoop 把 translateEvent 的结果按 RawEventFrame.writeKey(EV_KEY, evCode, value)
        // 写出；这里验证该帧格式能原样读回合成 DPAD 键（读循环本身依赖真实 fd，宿主无法构造）。
        val t = DpadHatTranslator()
        val keys = t.translateEvent(abs, hatX, -1)
        assertFalse(keys.isEmpty())

        val bytes = ByteArrayOutputStream()
        val out = DataOutputStream(bytes)
        for (k in keys) {
            RawEventFrame.writeKey(out, LinuxInputCodes.EV_KEY, k.evCode, k.value, 42L)
        }
        out.flush()

        val frame = RawEventFrame.read(DataInputStream(ByteArrayInputStream(bytes.toByteArray())))
        assertTrue("必须是 KEY 帧", frame is RawEventFrame.Frame.Key)
        val f = frame as RawEventFrame.Frame.Key
        assertEquals(LinuxInputCodes.EV_KEY, f.evType)
        assertEquals(LinuxInputCodes.BTN_DPAD_LEFT, f.evCode)
        assertEquals(1, f.evValue)
        assertEquals(42L, f.uptimeMs)
    }
}
