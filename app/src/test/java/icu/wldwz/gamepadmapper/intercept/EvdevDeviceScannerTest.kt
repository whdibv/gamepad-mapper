package icu.wldwz.gamepadmapper.intercept

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `/proc/bus/input/devices` 解析与选设备测试（T03 验收）。
 *
 * 用**真实抓取的 MuMu 片段**做夹具：位图是高位字在前，写反了会把所有设备判成非手柄，
 * 而这种错误在真机上只表现为「找不到手柄」，极难定位 —— 必须靠单测钉住。
 */
class EvdevDeviceScannerTest {

    /** 真实片段，来自 MuMu（Android 12 / x86_64 转译），`Xiaomi Joystick` 即手柄。 */
    private val mumuProcText = """
        I: Bus=0019 Vendor=0000 Product=0001 Version=0000
        N: Name="Power Button"
        P: Phys=LNXPWRBN/button/input0
        S: Sysfs=/devices/LNXSYSTM:00/LNXPWRBN:00/input/input0
        U: Uniq=
        H: Handlers=kbd event0 
        B: PROP=0
        B: EV=3
        B: KEY=10000000000000 0

        I: Bus=0019 Vendor=0000 Product=0003 Version=0000
        N: Name="Sleep Button"
        H: Handlers=kbd event1 
        B: EV=3
        B: KEY=4000 0 0

        I: Bus=0001 Vendor=80ee Product=cafe Version=0601
        N: Name="Xiaomi mouse integration"
        H: Handlers=event3 
        B: EV=b
        B: KEY=10000 0 0 c000000000000 0
        B: ABS=3

        I: Bus=0000 Vendor=1234 Product=0001 Version=0001
        N: Name="Xiaomi Input"
        H: Handlers=rfkill kbd mouse0 event4 
        B: EV=f
        B: KEY=10 0 0 0 420 ff0000 ffffffffffffffff ffffffffffffffff ffffffffffffffff fffffffffffffffe
        B: REL=143

        I: Bus=0000 Vendor=1235 Product=0002 Version=0001
        N: Name="Xiaomi Joystick"
        H: Handlers=mouse1 event5 
        B: EV=20000f
        B: KEY=f00000000 0 0 200000000 7fff0000000103ff 0 0 0 0
        B: REL=3
        B: ABS=3003f
        B: FF=10000 0
    """.trimIndent()

    // ------------------------------------------------------------ 解析

    @Test
    fun `parse extracts name path and gamepad flag`() {
        val devices = EvdevDeviceScanner.parse(mumuProcText)
        assertEquals(5, devices.size)

        val joystick = devices.first { it.name == "Xiaomi Joystick" }
        assertEquals("/dev/input/event5", joystick.path)
        assertTrue("KEY 位图含 BTN_SOUTH，应判定为手柄按键", joystick.hasGamepadButtons)
        assertTrue(joystick.looksLikeGamepad)
        assertEquals("Xiaomi Joystick (/dev/input/event5)", joystick.displayName)
    }

    @Test
    fun `parse ignores blocks without both name and event handler`() {
        val text = """
            I: Bus=0019 Vendor=0000 Product=0001 Version=0000
            N: Name="Only Name"
            B: KEY=0
        """.trimIndent()
        assertTrue(EvdevDeviceScanner.parse(text).isEmpty())
    }

    @Test
    fun `parse handles missing trailing blank line`() {
        val text = """
            N: Name="Xiaomi Joystick"
            H: Handlers=event5 
            B: KEY=7fff0000000103ff
        """.trimIndent()
        val devices = EvdevDeviceScanner.parse(text)
        assertEquals(1, devices.size)
        assertEquals("/dev/input/event5", devices.first().path)
    }

    @Test
    fun `parse picks event handler out of a mixed handler list`() {
        val text = """
            N: Name="Xiaomi Input"
            H: Handlers=rfkill kbd mouse0 event4 
            B: KEY=0
        """.trimIndent()
        assertEquals("/dev/input/event4", EvdevDeviceScanner.parse(text).first().path)
    }

    // ------------------------------------------------------------ 位图（高位字在前）

    @Test
    fun `bitSet treats words as high word first`() {
        // 打印顺序是高位字在前：words[0] 是最高位字
        val words = listOf(0x1L, 0x0L)
        assertFalse("第 0 位在最后一个字里", EvdevDeviceScanner.bitSet(words, 0))
        assertTrue("第 64 位在第一个字里", EvdevDeviceScanner.bitSet(words, 64))
        assertFalse(EvdevDeviceScanner.bitSet(words, 1))
    }

    @Test
    fun `bitSet finds BTN_SOUTH in the real MuMu bitmap`() {
        // KEY=f00000000 0 0 200000000 7fff0000000103ff 0 0 0 0 （9 个字，高位在前）
        val words = "f00000000 0 0 200000000 7fff0000000103ff 0 0 0 0"
            .split(' ')
            .map { it.toLong(16) }
        assertEquals(9, words.size)
        assertTrue("BTN_SOUTH(0x130=304)", EvdevDeviceScanner.bitSet(words, 0x130))
        assertTrue("BTN_MODE(0x13C=316)", EvdevDeviceScanner.bitSet(words, 0x13C))
        assertTrue("BTN_TL(0x136=310)", EvdevDeviceScanner.bitSet(words, 0x136))
    }

    @Test
    fun `bitSet is false for out of range and negative`() {
        assertFalse(EvdevDeviceScanner.bitSet(emptyList(), 0x130))
        assertFalse(EvdevDeviceScanner.bitSet(listOf(0x1L), -1))
        assertFalse(EvdevDeviceScanner.bitSet(listOf(0x1L), 4096))
    }

    // ------------------------------------------------------------ 选设备

    @Test
    fun `pick selects the joystick and excludes touch and acpi buttons`() {
        val scanner = EvdevDeviceScanner { null }
        val devices = EvdevDeviceScanner.parse(mumuProcText)
        val picked = scanner.pick(devices)

        assertNotNull(picked)
        assertEquals("Xiaomi Joystick", picked!!.name)
        assertEquals("/dev/input/event5", picked.path)
    }

    @Test
    fun `pick excludes Xiaomi Input even when its bitmap looks like a gamepad`() {
        // 触摸注入设备的 KEY 位图可能含手柄位；若只按位图判定会被误选，抢它会把触摸层搞坏。
        // 这里刻意给它一份「像手柄」的位图，验证名字排除优先于位图命中。
        val text = """
            N: Name="Xiaomi Input"
            H: Handlers=rfkill kbd mouse0 event4 
            B: KEY=f00000000 0 0 200000000 7fff0000000103ff 0 0 0 0

            N: Name="Xiaomi Joystick"
            H: Handlers=mouse1 event5 
            B: KEY=f00000000 0 0 200000000 7fff0000000103ff 0 0 0 0
        """.trimIndent()
        val devices = EvdevDeviceScanner.parse(text)
        val xiaomiInput = devices.first { it.name == "Xiaomi Input" }
        assertTrue("位图确实会被误判成手柄", xiaomiInput.hasGamepadButtons)
        assertTrue(EvdevDeviceScanner.isExcluded("Xiaomi Input"))
        assertEquals("Xiaomi Joystick", EvdevDeviceScanner { null }.pick(devices)!!.name)
    }

    @Test
    fun `pick prefers name match over bitmap match`() {
        val text = """
            N: Name="Generic Buttons"
            H: Handlers=event1 
            B: KEY=f00000000 0 0 200000000 7fff0000000103ff 0 0 0 0

            N: Name="GameSir X5 Lite"
            H: Handlers=event9 
            B: KEY=0
        """.trimIndent()
        val picked = EvdevDeviceScanner { null }.pick(EvdevDeviceScanner.parse(text))
        assertEquals("GameSir X5 Lite", picked!!.name)
    }

    @Test
    fun `pick falls back to bitmap when no name matches`() {
        val text = """
            N: Name="Generic Buttons"
            H: Handlers=event1 
            B: KEY=f00000000 0 0 200000000 7fff0000000103ff 0 0 0 0
        """.trimIndent()
        val picked = EvdevDeviceScanner { null }.pick(EvdevDeviceScanner.parse(text))
        assertNotNull(picked)
        assertEquals("/dev/input/event1", picked!!.path)
    }

    @Test
    fun `pick returns null when nothing looks like a gamepad`() {
        val text = """
            N: Name="Power Button"
            H: Handlers=kbd event0 
            B: KEY=10000000000000 0
        """.trimIndent()
        assertNull(EvdevDeviceScanner { null }.pick(EvdevDeviceScanner.parse(text)))
    }

    @Test
    fun `scan returns empty when shell is unavailable`() {
        // 无障碍档位没有 shell：必须诚实返回空，由 GrabController 转成 FAILED + 原因
        assertTrue(EvdevDeviceScanner { null }.scan().isEmpty())
    }

    @Test
    fun `scan reads through the shell provider`() {
        val scanner = EvdevDeviceScanner { cmd ->
            assertEquals("cat /proc/bus/input/devices", cmd)
            mumuProcText
        }
        assertEquals(5, scanner.scan().size)
    }

    @Test
    fun `name hints are case insensitive`() {
        assertTrue(EvdevDeviceScanner.nameLooksLikeGamepad("GameSir X5 Lite"))
        assertTrue(EvdevDeviceScanner.nameLooksLikeGamepad("Xbox Wireless Controller"))
        assertTrue(EvdevDeviceScanner.nameLooksLikeGamepad("USB GAMEPAD"))
        assertFalse(EvdevDeviceScanner.nameLooksLikeGamepad("Power Button"))
    }
}
