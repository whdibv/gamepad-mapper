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
    fun `pick prefers bitmap match over name only match`() {
        // 新语义（位图优先、名字兜底）：有位图的手柄节点胜过只有名字匹配的节点。
        // 旧逻辑「名字优先」会把只有名字的附属节点（如 Consumer Control）先抢走。
        val text = """
            N: Name="Generic Buttons"
            H: Handlers=event1 
            B: KEY=f00000000 0 0 200000000 7fff0000000103ff 0 0 0 0

            N: Name="GameSir X5 Lite"
            H: Handlers=event9 
            B: KEY=0
        """.trimIndent()
        val devices = EvdevDeviceScanner.parse(text)
        assertFalse("名字节点没有手柄位图", devices.first { it.name == "GameSir X5 Lite" }.hasGamepadButtons)
        assertTrue("Generic Buttons 有 BTN_SOUTH 位图", devices.first { it.name == "Generic Buttons" }.hasGamepadButtons)

        val picked = EvdevDeviceScanner { null }.pick(devices)
        assertEquals("有位图的手柄节点必须胜过只有名字匹配的节点", "Generic Buttons", picked!!.name)
        assertEquals("/dev/input/event1", picked.path)
    }

    @Test
    fun `pick prefers bitmap plus name over everything else`() {
        val text = """
            N: Name="Generic Buttons"
            H: Handlers=event1 
            B: KEY=f00000000 0 0 200000000 7fff0000000103ff 0 0 0 0

            N: Name="GameSir X5 Lite"
            H: Handlers=event9 
            B: KEY=f00000000 0 0 200000000 7fff0000000103ff 0 0 0 0
        """.trimIndent()
        val picked = EvdevDeviceScanner { null }.pick(EvdevDeviceScanner.parse(text))
        assertEquals("位图 + 名字双命中的节点优先", "GameSir X5 Lite", picked!!.name)
    }

    @Test
    fun `pick skips GameSir consumer control node and selects the real gamepad node`() {
        // K40 实测形态：手柄拆成两个 evdev 节点，Consumer Control 排在前面且名字同样命中
        // "gamesir"/"x5"，但它没有 BTN_SOUTH 位图；真节点排在后面、有位图。
        val text = """
            N: Name="GameSir-X5 Lite Consumer Control"
            H: Handlers=event12 
            B: KEY=0

            N: Name="GameSir-X5 Lite"
            H: Handlers=event16 
            B: KEY=f00000000 0 0 200000000 7fff0000000103ff 0 0 0 0
        """.trimIndent()
        val devices = EvdevDeviceScanner.parse(text)
        assertEquals(2, devices.size)

        val consumer = devices.first { it.name == "GameSir-X5 Lite Consumer Control" }
        assertTrue("Consumer Control 名字同样命中手柄关键词", EvdevDeviceScanner.nameLooksLikeGamepad(consumer.name))
        assertFalse("Consumer Control 没有手柄按键位图", consumer.hasGamepadButtons)
        assertTrue("必须按排除名单直接跳过 Consumer Control", EvdevDeviceScanner.isExcluded(consumer.name))

        val real = devices.first { it.name == "GameSir-X5 Lite" }
        assertTrue("真手柄节点有 BTN_SOUTH 位图", real.hasGamepadButtons)
        assertFalse(EvdevDeviceScanner.isExcluded(real.name))

        val picked = EvdevDeviceScanner { null }.pick(devices)
        assertEquals("GameSir-X5 Lite", picked!!.name)
        assertEquals("/dev/input/event16", picked.path)
    }

    @Test
    fun `pick from dumpsys input skips consumer control node`() {
        // dumpsys input 形态的同场景：Consumer Control 只有 KEYBOARD 类、Sources 0x101，排在前
        val text = """
            Event Hub State:
              Devices:
                12: GameSir-X5 Lite Consumer Control
                  Classes: KEYBOARD
                  Path: /dev/input/event12
                16: GameSir-X5 Lite
                  Classes: KEYBOARD | GAMEPAD | JOYSTICK
                  Path: /dev/input/event16
            Input Reader State (Nums of device: 2):
              Device 12: GameSir-X5 Lite Consumer Control
                Sources: 0x00000101
              Device 16: GameSir-X5 Lite
                Sources: 0x01002713
        """.trimIndent()
        val devices = EvdevDeviceScanner.parseDumpsysInput(text)
        assertEquals(2, devices.size)
        assertFalse(devices.first { it.name == "GameSir-X5 Lite Consumer Control" }.hasGamepadButtons)
        assertTrue(devices.first { it.name == "GameSir-X5 Lite" }.hasGamepadButtons)

        val picked = EvdevDeviceScanner { null }.pick(devices)
        assertEquals("/dev/input/event16", picked!!.path)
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
        // 兼容旧行为：getevent / dumpsys 路径不可解析时回退到 /proc（模拟器 / 老系统）
        val commands = mutableListOf<String>()
        val scanner = EvdevDeviceScanner { cmd ->
            commands += cmd
            if (cmd == "getevent -pl") "getevent: cannot open /dev/input/event0" else mumuProcText
        }
        assertEquals(5, scanner.scan().size)
        assertEquals(
            listOf("getevent -pl", "dumpsys input", "cat /proc/bus/input/devices"),
            commands,
        )
    }

    @Test
    fun `scan prefers getevent -pl and skips proc when it yields devices`() {
        val commands = mutableListOf<String>()
        val scanner = EvdevDeviceScanner { cmd ->
            commands += cmd
            when (cmd) {
                "getevent -pl" -> mumuGetEventText
                else -> mumuProcText
            }
        }
        val devices = scanner.scan()
        assertEquals("真实 getevent -pl 夹具应有 6 个设备", 6, devices.size)
        assertEquals("getevent 成功时不应再走后续路径", listOf("getevent -pl"), commands)
        assertEquals("/dev/input/event5", scanner.pick(devices)!!.path)
    }

    @Test
    fun `scan falls back to dumpsys input when getevent yields no devices`() {
        val commands = mutableListOf<String>()
        val scanner = EvdevDeviceScanner { cmd ->
            commands += cmd
            when (cmd) {
                "getevent -pl" -> "getevent: cannot open /dev/input/event0"
                "dumpsys input" -> mumuDumpsysText
                else -> mumuProcText
            }
        }
        val devices = scanner.scan()
        assertEquals("真实 dumpsys input 夹具应有 3 个 evdev 设备（Virtual 的 <virtual> 被过滤）", 3, devices.size)
        assertEquals("getevent 为空时应走 dumpsys，拿到设备后不再读 /proc", listOf("getevent -pl", "dumpsys input"), commands)
        assertEquals("/dev/input/event5", scanner.pick(devices)!!.path)
    }

    @Test
    fun `scan falls back to proc when getevent and dumpsys both yield nothing`() {
        val commands = mutableListOf<String>()
        val scanner = EvdevDeviceScanner { cmd ->
            commands += cmd
            when (cmd) {
                "getevent -pl" -> "getevent: cannot open /dev/input/event0"
                "dumpsys input" -> "dumpsys: not found"
                else -> mumuProcText
            }
        }
        assertEquals(5, scanner.scan().size)
        assertEquals(
            listOf("getevent -pl", "dumpsys input", "cat /proc/bus/input/devices"),
            commands,
        )
    }

    @Test
    fun `scan returns empty when all three paths are unavailable`() {
        val commands = mutableListOf<String>()
        val scanner = EvdevDeviceScanner { cmd ->
            commands += cmd
            null
        }
        assertTrue(scanner.scan().isEmpty())
        assertEquals(
            listOf("getevent -pl", "dumpsys input", "cat /proc/bus/input/devices"),
            commands,
        )
    }

    @Test
    fun `name hints are case insensitive`() {
        assertTrue(EvdevDeviceScanner.nameLooksLikeGamepad("GameSir X5 Lite"))
        assertTrue(EvdevDeviceScanner.nameLooksLikeGamepad("Xbox Wireless Controller"))
        assertTrue(EvdevDeviceScanner.nameLooksLikeGamepad("USB GAMEPAD"))
        assertFalse(EvdevDeviceScanner.nameLooksLikeGamepad("Power Button"))
    }

    // ------------------------------------------------------------ getevent -pl 解析（Android 10+ shell 域主路径）

    @Test
    fun `parseGetEventList parses the real MuMu fixture`() {
        val devices = EvdevDeviceScanner.parseGetEventList(mumuGetEventText)
        assertEquals(6, devices.size)

        val gamepad = devices.first { it.path == "/dev/input/event5" }
        assertEquals("Xiaomi Joystick", gamepad.name)
        assertTrue("真实夹具含 BTN_GAMEPAD / BTN_SOUTH（跨行续行）", gamepad.hasGamepadButtons)
        assertTrue(gamepad.looksLikeGamepad)
        assertEquals("Xiaomi Joystick (/dev/input/event5)", gamepad.displayName)

        // Xiaomi Input 是键盘（KEY_ESC / KEY_1…），不能靠 KEY 位图误判为手柄
        val keyboard = devices.first { it.path == "/dev/input/event4" }
        assertEquals("Xiaomi Input", keyboard.name)
        assertFalse(keyboard.hasGamepadButtons)
        assertFalse(keyboard.looksLikeGamepad)
        assertTrue(EvdevDeviceScanner.isExcluded(keyboard.name))

        // 鼠标 / 电源键等一律非手柄
        assertFalse(devices.first { it.path == "/dev/input/event3" }.hasGamepadButtons)
        assertFalse(devices.first { it.path == "/dev/input/event1" }.hasGamepadButtons)
        assertFalse(devices.first { it.path == "/dev/input/event2" }.hasGamepadButtons)
        assertFalse(devices.first { it.path == "/dev/input/event0" }.hasGamepadButtons)

        assertEquals("/dev/input/event5", EvdevDeviceScanner { null }.pick(devices)!!.path)
    }

    @Test
    fun `parseGetEventList detects gamepad from symbolic KEY names across continuation lines`() {
        // KEY 行跨两行：BTN_GAMEPAD 在续行里 —— 只取第一行会漏判
        val text = """
            add device 1: /dev/input/event5
              name:     "Generic USB Device"
              events:
                KEY (0001): BTN_MISC              BTN_1                 BTN_2
                            BTN_3                 BTN_GAMEPAD           BTN_EAST
                REL (0002): REL_X                 REL_Y
              input props:
                <none>
        """.trimIndent()
        val d = EvdevDeviceScanner.parseGetEventList(text).single()
        assertEquals("/dev/input/event5", d.path)
        assertFalse("名字不像手柄，只能靠按键判定", EvdevDeviceScanner.nameLooksLikeGamepad(d.name))
        assertTrue(d.hasGamepadButtons)
        assertTrue(d.looksLikeGamepad)
    }

    @Test
    fun `parseGetEventList detects BTN_SOUTH and BTN_JOYSTICK symbolic names`() {
        val south = """
            add device 1: /dev/input/event6
              name:     "Generic USB Device"
              events:
                KEY (0001): BTN_SOUTH
        """.trimIndent()
        assertTrue(EvdevDeviceScanner.parseGetEventList(south).single().hasGamepadButtons)

        val joystick = """
            add device 1: /dev/input/event6
              name:     "Generic USB Device"
              events:
                KEY (0001): BTN_TRIGGER
                            BTN_JOYSTICK
        """.trimIndent()
        assertTrue(EvdevDeviceScanner.parseGetEventList(joystick).single().hasGamepadButtons)
    }

    @Test
    fun `parseGetEventList detects gamepad from 4-digit hex key codes`() {
        // getevent -p 无 -l：每个键码按 4 位十六进制打印，0130 = BTN_SOUTH
        val text = """
            add device 1: /dev/input/event7
              name:     "Generic USB Device"
              events:
                KEY (0001): 0001  0002  0003  0130  0131  0136
                            013b  013c  013d
                REL (0002): 0000  0001
              input props:
                <none>
        """.trimIndent()
        val d = EvdevDeviceScanner.parseGetEventList(text).single()
        assertTrue("0130 = BTN_SOUTH 应识别为手柄按键", d.hasGamepadButtons)
        assertTrue(d.looksLikeGamepad)
    }

    @Test
    fun `parseGetEventList does not flag hex keyboard codes as gamepad`() {
        val text = """
            add device 1: /dev/input/event4
              name:     "Xiaomi Input"
              events:
                KEY (0001): 0001  0002  0003  000e  001e  0020  0030
                            0110  0111  0112
        """.trimIndent()
        val d = EvdevDeviceScanner.parseGetEventList(text).single()
        assertFalse(d.hasGamepadButtons)
        assertFalse(d.looksLikeGamepad)
    }

    @Test
    fun `parseGetEventList detects gamepad from hex bitmap with high word first`() {
        // 5 个 64 位字，高位字在前：words[0] bit 48 = 第 4*64+48 = 304 = 0x130 = BTN_SOUTH
        val text = """
            add device 1: /dev/input/event7
              name:     "Generic USB Device"
              events:
                KEY (0001): 1000000000000 0 0 0 0
              input props:
                <none>
        """.trimIndent()
        val d = EvdevDeviceScanner.parseGetEventList(text).single()
        assertTrue("位图方向写反时这条会变红", d.hasGamepadButtons)
        assertTrue(d.looksLikeGamepad)
    }

    @Test
    fun `parseGetEventList hex bitmap orientation is not reversed`() {
        // 同一份位图倒序放：bit 48 落在最低字（绝对第 48 位），不是 BTN_SOUTH
        val text = """
            add device 1: /dev/input/event7
              name:     "Generic USB Device"
              events:
                KEY (0001): 0 0 0 0 1000000000000
              input props:
                <none>
        """.trimIndent()
        val d = EvdevDeviceScanner.parseGetEventList(text).single()
        assertFalse("倒序实现的典型误判", d.hasGamepadButtons)
    }

    @Test
    fun `parseGetEventList detects BTN_JOYSTICK bit in a hex bitmap`() {
        // words[0] bit 32 → 第 4*64+32 = 288 = 0x120 = BTN_JOYSTICK
        val text = """
            add device 1: /dev/input/event7
              name:     "Generic USB Device"
              events:
                KEY (0001): 100000000 0 0 0 0
        """.trimIndent()
        assertTrue(EvdevDeviceScanner.parseGetEventList(text).single().hasGamepadButtons)
    }

    @Test
    fun `parseGetEventList handles multiple devices names with spaces and mouse without KEY line`() {
        val text = """
            add device 1: /dev/input/event2
              name:     "Logitech Wireless Mouse"
              events:
                REL (0002): REL_X                 REL_Y
                ABS (0003): ABS_X                 : value 0, min 0, max 65535, fuzz 0, flat 0, resolution 0
              input props:
                <none>
            add device 2: /dev/input/event5
              name:     "Xbox Wireless Controller"
              events:
                KEY (0001): BTN_SOUTH             BTN_EAST
              input props:
                <none>
        """.trimIndent()
        val devices = EvdevDeviceScanner.parseGetEventList(text)
        assertEquals(2, devices.size)

        val mouse = devices.first { it.path == "/dev/input/event2" }
        assertEquals("Logitech Wireless Mouse", mouse.name)
        assertFalse("无 KEY 行的鼠标不应被判为手柄按键", mouse.hasGamepadButtons)
        assertFalse(mouse.looksLikeGamepad)

        val pad = devices.first { it.path == "/dev/input/event5" }
        assertEquals("Xbox Wireless Controller", pad.name)
        assertTrue(pad.hasGamepadButtons)
        assertEquals("/dev/input/event5", EvdevDeviceScanner { null }.pick(devices)!!.path)
    }

    @Test
    fun `parseGetEventList returns empty for empty garbage or nameless output`() {
        assertTrue(EvdevDeviceScanner.parseGetEventList("").isEmpty())
        assertTrue(EvdevDeviceScanner.parseGetEventList("   \n\n").isEmpty())
        assertTrue(
            EvdevDeviceScanner.parseGetEventList(
                "getevent: No such file or directory\nsh: getevent: not found\n",
            ).isEmpty(),
        )
        val noName = """
            add device 1: /dev/input/event5
              events:
                KEY (0001): BTN_SOUTH
        """.trimIndent()
        assertTrue("只有 add device 没有 name 不构成设备", EvdevDeviceScanner.parseGetEventList(noName).isEmpty())
    }

    // ===== dumpsys input 解析（第二路设备发现，K40 / Android 13 兜底） =====

    @Test
    fun `parseDumpsysInput parses the real MuMu fixture`() {
        val devices = EvdevDeviceScanner.parseDumpsysInput(mumuDumpsysText)
        assertEquals("Event Hub 4 个设备里 Virtual(Path=<virtual>) 应被过滤", 3, devices.size)

        val gamepad = devices.first { it.path == "/dev/input/event5" }
        assertEquals("Xiaomi Joystick", gamepad.name)
        assertTrue("Classes 含 GAMEPAD | JOYSTICK，应判定为手柄按键", gamepad.hasGamepadButtons)
        assertTrue(gamepad.looksLikeGamepad)
        assertEquals("Xiaomi Joystick (/dev/input/event5)", gamepad.displayName)

        val touch = devices.first { it.path == "/dev/input/event4" }
        assertEquals("Xiaomi Input", touch.name)
        assertFalse("触摸键盘设备的 Classes / Sources 都不含手柄位", touch.hasGamepadButtons)
        assertFalse(touch.looksLikeGamepad)

        val mouse = devices.first { it.path == "/dev/input/event3" }
        assertEquals("Xiaomi mouse integration", mouse.name)
        assertFalse(mouse.hasGamepadButtons)

        assertTrue("Path=<virtual> 不是 evdev 节点，必须过滤", devices.none { it.name == "Virtual" })
        assertEquals("/dev/input/event5", EvdevDeviceScanner { null }.pick(devices)!!.path)
    }

    @Test
    fun `parseDumpsysInput detects gamepad from Sources when Classes lack gamepad tokens`() {
        // 有些 ROM 的 Classes 只标 KEYBOARD，手柄能力要靠 Input Reader 的 Sources 位判定
        val text = """
            Event Hub State:
              Devices:
                7: Generic HID Device
                  Classes: KEYBOARD
                  Path: /dev/input/event7
                  Enabled: true
              Unattached video devices:
                <none>
            Input Reader State (Nums of device: 1):
              Device 7: Generic HID Device
                Sources: 0x01002713
        """.trimIndent()
        val d = EvdevDeviceScanner.parseDumpsysInput(text).single()
        assertEquals("/dev/input/event7", d.path)
        assertEquals("Generic HID Device", d.name)
        assertFalse("名字不像手柄，只能靠 Sources 位", EvdevDeviceScanner.nameLooksLikeGamepad(d.name))
        assertTrue("Sources 0x01002713 含 SOURCE_CLASS_JOYSTICK", d.hasGamepadButtons)
        assertTrue(d.looksLikeGamepad)
    }

    @Test
    fun `parseDumpsysInput detects gamepad from Classes when Sources are absent`() {
        val text = """
            Event Hub State:
              Devices:
                2: GameSir-X5 Lite
                  Classes: KEYBOARD | GAMEPAD | JOYSTICK
                  Path: /dev/input/event12
                  Enabled: true
        """.trimIndent()
        val d = EvdevDeviceScanner.parseDumpsysInput(text).single()
        assertEquals("/dev/input/event12", d.path)
        assertTrue(d.hasGamepadButtons)
        assertTrue(d.looksLikeGamepad)
    }

    @Test
    fun `parseDumpsysInput filters virtual pathless and non gamepad devices`() {
        val text = """
            Event Hub State:
              Devices:
                1: gpio-keys
                  Classes: KEYBOARD | DPAD
                  Path: /dev/input/event0
                -1: Virtual
                  Classes: KEYBOARD | GAMEPAD | VIRTUAL
                  Path: <virtual>
                5: No Path Device
                  Classes: GAMEPAD
              Unattached video devices:
                <none>
            Input Reader State (Nums of device: 3):
              Device 1: gpio-keys
                Sources: 0x00000101
              Device 9: Touch Screen
                Sources: 0x00001002
        """.trimIndent()
        val devices = EvdevDeviceScanner.parseDumpsysInput(text)
        assertEquals("只保留有 /dev/input/ 路径的设备", 1, devices.size)
        assertEquals("/dev/input/event0", devices.single().path)
        assertFalse("键盘 Sources 0x101 不是手柄", devices.single().hasGamepadButtons)
    }

    @Test
    fun `parseDumpsysInput returns empty for garbage or missing Devices section`() {
        assertTrue(EvdevDeviceScanner.parseDumpsysInput("").isEmpty())
        assertTrue(EvdevDeviceScanner.parseDumpsysInput("   \n\n").isEmpty())
        assertTrue(EvdevDeviceScanner.parseDumpsysInput("dumpsys: not found\n").isEmpty())
        assertTrue("没有 Devices 段（如 /proc 输出）不应误解析", EvdevDeviceScanner.parseDumpsysInput(mumuProcText).isEmpty())
    }

    @Test
    fun `sourcesIndicateGamepad matches joystick class and gamepad source only`() {
        assertTrue("MuMu 手柄 Sources=0x01002713", EvdevDeviceScanner.sourcesIndicateGamepad(0x01002713L))
        assertTrue("纯 joystick class=0x01000010", EvdevDeviceScanner.sourcesIndicateGamepad(0x01000010L))
        assertTrue("SOURCE_GAMEPAD=0x401", EvdevDeviceScanner.sourcesIndicateGamepad(0x401L))
        assertFalse("Xiaomi Input 0x3103", EvdevDeviceScanner.sourcesIndicateGamepad(0x00003103L))
        assertFalse("键盘 0x101", EvdevDeviceScanner.sourcesIndicateGamepad(0x00000101L))
        assertFalse("触摸屏 0x1002", EvdevDeviceScanner.sourcesIndicateGamepad(0x00001002L))
        assertFalse("鼠标 0x2002", EvdevDeviceScanner.sourcesIndicateGamepad(0x00002002L))
    }

    private companion object {
        /**
         * 真实 `getevent -pl` 输出（MuMu 实例 1 实跑，2026-12-19），
         * 原文件在 `test-reports/t8/getevent-pl.txt`。
         */
        val mumuGetEventText: String = checkNotNull(
            EvdevDeviceScannerTest::class.java.classLoader?.getResourceAsStream("getevent-pl.txt"),
        ) { "缺少夹具 app/src/test/resources/getevent-pl.txt" }.bufferedReader().use { it.readText() }

        /**
         * 真实 `dumpsys input` 输出（MuMu 实例 1 实跑，2026-12-19），
         * 原文件在 `test-reports/t8/dumpsys-input.txt`。
         */
        val mumuDumpsysText: String = checkNotNull(
            EvdevDeviceScannerTest::class.java.classLoader?.getResourceAsStream("dumpsys-input.txt"),
        ) { "缺少夹具 app/src/test/resources/dumpsys-input.txt" }.bufferedReader().use { it.readText() }
    }
}
