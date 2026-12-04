package icu.wldwz.gamepadmapper.intercept

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * KEY 位图**方向**专项测试（T3 独立验收）。
 *
 * `/proc/bus/input/devices` 打印的位图是「高位字在前、低位字在后」，
 * 而位序号从低位算起。写反了不会崩，只会让**所有设备都被判成非手柄**，
 * 现象是「找不到手柄设备」，极难定位。
 *
 * 工程师的 `EvdevDeviceScannerTest` 用的是 MuMu 真实位图（9 个字），
 * 但 9 个字时第 304 位落在**正中间**那个字（下标 4），
 * 正着数和倒着数恰好是同一个下标 —— 这组夹具抓不到方向错误。
 *
 * 本类刻意用 **5 个字**：第 304 位（BTN_SOUTH）只出现在**第一个**打印字里，
 * 倒着数的实现会去看最后一个字（=0），必然判 false。
 */
class EvdevBitmapOrientationTest {

    /**
     * 5 个字的位图，只有第一个字（最高位字）置了 bit 48。
     *
     * 5 个字覆盖 0..319 位：打印下标 p 对应位区间 [(4-p)*64, (4-p)*64+63]。
     * 所以 `words[0]` 的 bit 48 = 绝对第 4*64+48 = **304 = 0x130 = BTN_SOUTH**。
     */
    private val highWordOnly = "1000000000000 0 0 0 0"

    /** 与实现同口径：超过 `Long.MAX_VALUE` 的字（如 `8000000000000000`）要按无符号解析。 */
    private fun words(text: String): List<Long> = text.split(' ')
        .filter { it.isNotEmpty() }
        .map { w -> w.toLongOrNull(16) ?: w.toULong(16).toLong() }

    @Test
    fun `five word bitmap puts BTN_SOUTH in the first printed word`() {
        val w = words(highWordOnly)
        assertEquals(5, w.size)

        assertTrue("BTN_SOUTH(0x130=304) 必须在第 0 个打印字里", EvdevDeviceScanner.bitSet(w, 0x130))
        // 反向实现的直接反证：同一份位图的「最后一个字」是 0，按倒序查必然判 false
        assertEquals(0L, w[4])
        // 第 0 位其实在最后一个字里 —— 倒序实现会误判成「置位」
        assertFalse("第 0 位不该被判置位（倒序实现的典型误判）", EvdevDeviceScanner.bitSet(w, 0))
    }

    @Test
    fun `bit zero lives in the last printed word`() {
        val w = words("0 0 0 0 1")
        assertTrue(EvdevDeviceScanner.bitSet(w, 0))
        assertFalse(EvdevDeviceScanner.bitSet(w, 0x130))
    }

    @Test
    fun `word boundaries are exact at 63 64 and 65`() {
        // 5 个字：bit 63 在 words[4]，bit 64 在 words[3]，bit 65 在 words[3]
        val w = words("0 0 0 3 8000000000000000")
        // words[4] = 0x8000000000000000 → bit 63
        assertTrue(EvdevDeviceScanner.bitSet(w, 63))
        assertFalse(EvdevDeviceScanner.bitSet(w, 62))
        // words[3] = 3 → bits 64, 65
        assertTrue(EvdevDeviceScanner.bitSet(w, 64))
        assertTrue(EvdevDeviceScanner.bitSet(w, 65))
        assertFalse(EvdevDeviceScanner.bitSet(w, 66))
    }

    @Test
    fun `BTN_JOYSTICK in the high word is detected too`() {
        // BTN_JOYSTICK = 0x120 = 288 → 也是第 4 个 64 位字 → words[0] bit 32
        val w = words("100000000 0 0 0 0")
        assertTrue(EvdevDeviceScanner.bitSet(w, 0x120))
        assertFalse(EvdevDeviceScanner.bitSet(w, 0x130))
    }

    @Test
    fun `parse marks the high word only device as a gamepad`() {
        val text = """
            I: Bus=0003 Vendor=2f24 Product=0001 Version=0110
            N: Name="Generic USB Device"
            H: Handlers=event7 
            B: PROP=0
            B: EV=20000f
            B: KEY=$highWordOnly
        """.trimIndent()

        val devices = EvdevDeviceScanner.parse(text)
        assertEquals(1, devices.size)
        val d = devices.single()
        assertEquals("/dev/input/event7", d.path)
        assertTrue("位图方向写反时这条会变红", d.hasGamepadButtons)
        // 名字不像手柄，只能靠位图命中
        assertFalse(EvdevDeviceScanner.nameLooksLikeGamepad(d.name))
        assertTrue(d.looksLikeGamepad)
    }

    @Test
    fun `pick falls back to bitmap only device`() {
        val text = """
            N: Name="Power Button"
            H: Handlers=kbd event0 
            B: KEY=10000000000000 0

            N: Name="Generic USB Device"
            H: Handlers=event7 
            B: KEY=$highWordOnly
        """.trimIndent()
        val picked = EvdevDeviceScanner { null }.pick(EvdevDeviceScanner.parse(text))
        assertNotNull(picked)
        assertEquals("/dev/input/event7", picked!!.path)
    }

    @Test
    fun `device without a KEY line is not a gamepad by bitmap`() {
        val text = """
            N: Name="Generic Sensor"
            H: Handlers=event8 
            B: EV=3
        """.trimIndent()
        val d = EvdevDeviceScanner.parse(text).single()
        assertFalse(d.hasGamepadButtons)
        assertFalse(d.looksLikeGamepad)
    }

    @Test
    fun `empty KEY bitmap is not a gamepad`() {
        val text = """
            N: Name="Generic Sensor"
            H: Handlers=event8 
            B: KEY=
        """.trimIndent()
        val d = EvdevDeviceScanner.parse(text).single()
        assertFalse(d.hasGamepadButtons)
    }

    @Test
    fun `unsigned 64 bit words above Long MAX are still parsed`() {
        // /proc 里最高位字常见 ffffffffffffffff，超过 Long.MAX_VALUE。
        // 解析若只认 toLong(16) 会把这些字整行丢掉（bitSet 越界 → false）。
        val text = """
            N: Name="Generic USB Device"
            H: Handlers=event9 
            B: KEY=ffffffffffffffff ffffffffffffffff ffffffffffffffff ffffffffffffffff ffffffffffffffff
        """.trimIndent()
        val d = EvdevDeviceScanner.parse(text).single()
        assertTrue("全 1 位图必然含 BTN_SOUTH", d.hasGamepadButtons)
    }
}
