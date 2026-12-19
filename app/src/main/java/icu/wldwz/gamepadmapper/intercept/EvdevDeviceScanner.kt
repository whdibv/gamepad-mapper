package icu.wldwz.gamepadmapper.intercept

import android.util.Log
import icu.wldwz.gamepadmapper.permission.LinuxInputCodes

/**
 * 一个 evdev 输入设备。
 *
 * [path] 形如 `/dev/input/event5`，是 `EVIOCGRAB` 的入参。
 */
data class EvdevDevice(
    val path: String,
    val name: String,
    /** KEY 位图里是否含 `BTN_SOUTH`(0x130)/`BTN_GAMEPAD`/`BTN_JOYSTICK`，即「有手柄按键」。 */
    val hasGamepadButtons: Boolean,
) {
    /** 名字像手柄，或位图证明它有手柄按键。 */
    val looksLikeGamepad: Boolean
        get() = hasGamepadButtons || EvdevDeviceScanner.nameLooksLikeGamepad(name)

    /** 状态页展示用：`Xiaomi Joystick (/dev/input/event5)` */
    val displayName: String get() = "$name ($path)"
}

/**
 * 枚举输入设备并挑出手柄。
 *
 * 三条数据源，优先级从高到低（任一解析出设备即返回）：
 *
 * 1. `getevent -pl`（主路径）：Android 10+ 的 shell 域读不到
 *    `/proc/bus/input/devices`（SELinux 收紧，K40 / Android 13 实测），但同一 shell
 *    能跑 `getevent` 读 `/dev/input/event*`。
 * 2. `dumpsys input`（第二路）：MIUI / 部分 ROM 上 shell 域对 `getevent` 也可能受限，
 *    但 `dumpsys` 是系统服务 dump，shell 域通常可用；设备路径在 `Event Hub State`
 *    的 `Devices:` 段，手柄判定看 `Classes`（GAMEPAD/JOYSTICK）与 `Sources` 位。
 * 3. `/proc/bus/input/devices`（回退）：模拟器（Android 12 permissive）/ root 档位
 *    仍可读，保住既有环境兼容。
 *
 * 每路命令都会打一条 `gpm-diag` 日志（命令 / 返回长度 / 解析出几个设备 / 失败原因）——
 * 真机日志里「没有任何 grab 线索」的排查盲区不能再出现。
 *
 * 解析逻辑（[parse] / [parseGetEventList] / [parseDumpsysInput]）与 IO（[scan]）分离，
 * 前者是纯函数，可真单测 —— 否则这段位图解析只能上机试，而它恰好是最容易写反的地方。
 */
class EvdevDeviceScanner(
    private val execShell: (String) -> String?,
) {

    /**
     * 走 shell 枚举真实设备表。
     *
     * 顺序：`getevent -pl` → `dumpsys input` → `cat /proc/bus/input/devices`；
     * 三路都失败才返回空列表（由调用方转成 FAILED + 原因）。
     */
    fun scan(): List<EvdevDevice> {
        attempt(GETEVENT_CMD) { parseGetEventList(it) }.let { if (it.isNotEmpty()) return it }
        attempt(DUMPSYS_CMD) { parseDumpsysInput(it) }.let { if (it.isNotEmpty()) return it }
        attempt(PROC_CMD) { parse(it) }.let { if (it.isNotEmpty()) return it }
        Log.i(DIAG_TAG, "scan: 三路（$GETEVENT_CMD / $DUMPSYS_CMD / $PROC_CMD）均未拿到设备，返回空设备表")
        return emptyList()
    }

    /**
     * 执行一路设备发现命令并解析；无论成功、为空、抛异常都打一条 `gpm-diag` 日志。
     *
     * 返回空列表表示这一路「没拿到设备」，由 [scan] 继续尝试下一路。
     */
    private fun attempt(cmd: String, parse: (String) -> List<EvdevDevice>): List<EvdevDevice> {
        val text = try {
            execShell(cmd)
        } catch (t: Throwable) {
            Log.i(DIAG_TAG, "scan: `$cmd` 抛异常 ${t.javaClass.simpleName}: ${t.message}")
            return emptyList()
        }
        if (text == null) {
            Log.i(DIAG_TAG, "scan: `$cmd` 返回 null（无 shell 权限 / IPC 失败 / 命令不存在）")
            return emptyList()
        }
        val devices = try {
            parse(text)
        } catch (t: Throwable) {
            Log.i(
                DIAG_TAG,
                "scan: `$cmd` 返回 ${text.length} 字符，解析异常 ${t.javaClass.simpleName}: ${t.message}",
            )
            return emptyList()
        }
        if (devices.isEmpty()) {
            val preview = text.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }
                ?.take(160) ?: "<空输出>"
            Log.i(DIAG_TAG, "scan: `$cmd` 返回 ${text.length} 字符，解析出 0 个设备（首行: $preview）")
            return emptyList()
        }
        Log.i(DIAG_TAG, "scan: `$cmd` 返回 ${text.length} 字符，解析出 ${devices.size} 个设备，采用")
        return devices
    }

    /**
     * 按优先级挑一个手柄（位图优先、名字兜底）：
     *
     * 1. 既有手柄按键位图、名字又像手柄的；
     * 2. 只有手柄按键位图的（名字不像也能靠位图认出来）；
     * 3. 只有名字像的（最后兜底）。
     *
     * 命中排除名单的一律跳过。
     *
     * **为什么位图优先于名字**：K40 上 `GameSir-X5 Lite` 会拆成多个 evdev 节点 ——
     * 真手柄节点有 `BTN_SOUTH` 位图，而 `GameSir-X5 Lite Consumer Control` 是附属的
     * 多媒体键节点（只有 KEY_* 位图，不产生手柄按键），名字同样命中 "gamesir"/"x5"。
     * 旧逻辑「名字优先」按设备表顺序先撞上 Consumer Control 就抢了它，真节点照常给系统送键，
     * B 键于是仍被翻译成 KEYCODE_BACK 退回桌面。
     *
     * 不做「设备手选」（P2 再说），但把扫到的列表原样暴露给状态页，出问题能直接看到名字。
     */
    fun pick(devices: List<EvdevDevice>): EvdevDevice? {
        val candidates = devices.filter { it.path.isNotBlank() && !isExcluded(it.name) }
        return candidates.firstOrNull { it.hasGamepadButtons && nameLooksLikeGamepad(it.name) }
            ?: candidates.firstOrNull { it.hasGamepadButtons }
            ?: candidates.firstOrNull { nameLooksLikeGamepad(it.name) }
    }

    companion object {

        /** 诊断日志 tag：独立于业务 tag，导出日志时一眼能看到设备发现链路。 */
        private const val DIAG_TAG = "gpm-diag"

        /** 三路设备发现命令（顺序即优先级）。 */
        internal const val GETEVENT_CMD = "getevent -pl"
        internal const val DUMPSYS_CMD = "dumpsys input"
        internal const val PROC_CMD = "cat /proc/bus/input/devices"

        /** 名字命中即认为是手柄（不区分大小写）。 */
        private val NAME_HINTS = listOf(
            "joystick", "gamepad", "controller", "gamesir", "x5", "x-box", "xbox",
            "wireless controller",
        )

        /**
         * 排除名单。
         *
         * `Xiaomi Input` 是 MuMu 的**触摸注入**设备（`Handlers` 含 `mouse0`），
         * 抢它会把整个触摸层搞坏；`Power Button` / `Sleep Button` / `Video Bus`
         * 是 ACPI 虚拟按键，抢了没有意义还会吞掉电源键。
         * `Consumer Control` 是手柄拆出来的多媒体键附属节点（K40 实测 `GameSir-X5 Lite
         * Consumer Control`，只有 KEY_* 位图、没有手柄按键），名字与真节点同样命中
         * "gamesir"/"x5"，必须按名字直接排除，不能让它抢走独占。
         */
        private val EXCLUDE_HINTS = listOf(
            "gpio-keys", "touch", "kbd", "keyboard", "xiaomi input",
            "power button", "sleep button", "video bus", "consumer control",
        )

        /** `BTN_SOUTH` / `BTN_GAMEPAD`（同一个码）。 */
        private const val BTN_SOUTH = 0x130

        /** `BTN_JOYSTICK` / `BTN_TRIGGER`：部分老摇杆只置这一个。 */
        private const val BTN_JOYSTICK = 0x120

        internal fun nameLooksLikeGamepad(name: String): Boolean {
            val lower = name.lowercase()
            return NAME_HINTS.any { lower.contains(it) }
        }

        internal fun isExcluded(name: String): Boolean {
            val lower = name.lowercase()
            return EXCLUDE_HINTS.any { lower.contains(it) }
        }

        /**
         * 解析 `/proc/bus/input/devices`。
         *
         * 文件由若干「空行分隔的块」组成，每块形如：
         * ```
         * I: Bus=0000 Vendor=1235 Product=0002 Version=0001
         * N: Name="Xiaomi Joystick"
         * H: Handlers=mouse1 event5
         * B: KEY=f00000000 0 0 200000000 7fff0000000103ff 0 0 0 0
         * ```
         */
        fun parse(procText: String): List<EvdevDevice> {
            val out = ArrayList<EvdevDevice>()
            var name: String? = null
            var path: String? = null
            var keyWords: List<Long> = emptyList()

            fun flush() {
                val n = name
                val p = path
                if (n != null && p != null) {
                    out += EvdevDevice(
                        path = p,
                        name = n,
                        hasGamepadButtons = bitSet(keyWords, BTN_SOUTH) ||
                            bitSet(keyWords, BTN_JOYSTICK),
                    )
                }
                name = null
                path = null
                keyWords = emptyList()
            }

            procText.lineSequence().forEach { raw ->
                val line = raw.trim()
                when {
                    line.isEmpty() -> flush()

                    line.startsWith("N: Name=") -> {
                        name = line.substringAfter("N: Name=").trim().trim('"')
                    }

                    line.startsWith("H: Handlers=") -> {
                        // Handlers 里可能同时有 kbd / mouse0 / rfkill，只取 eventN
                        path = line.substringAfter("H: Handlers=")
                            .split(' ')
                            .firstOrNull { it.startsWith("event") }
                            ?.let { "/dev/input/$it" }
                    }

                    line.startsWith("B: KEY=") -> {
                        keyWords = line.substringAfter("B: KEY=")
                            .trim()
                            .split(' ')
                            .filter { it.isNotEmpty() }
                            .mapNotNull { w -> w.toLongOrNull(16) ?: w.toULongOrNull(16)?.toLong() }
                    }
                }
            }
            flush()
            return out
        }

        /** 事件段标题行：`KEY (0001):` / `REL (0002):` / `ABS (0003):` / `FF  (0015):`。 */
        private val SECTION_HEADER = Regex("^[A-Z]{2,5}\\s*\\(")

        /**
         * 解析 `getevent -pl` 输出。
         *
         * 输出形如：
         * ```
         * add device 1: /dev/input/event5
         *   name:     "GameSir X5 Lite"
         *   events:
         *     KEY (0001): BTN_SOUTH   BTN_EAST   BTN_NORTH   BTN_WEST
         *                 BTN_TL      BTN_TR     BTN_GAMEPAD
         *     REL (0002): REL_X       REL_Y
         *   input props:
         *     <none>
         * ```
         *
         * 注意 KEY 行**会跨多行**（续行以空白缩进开头，没有 `KEY` 前缀），必须并入
         * 同一设备的键位集合，只取第一行会漏掉 `BTN_GAMEPAD` 这类关键位。
         *
         * 无 `-l` 的 `getevent -p` 会把每个键码按 4 位十六进制打印（`0130` = BTN_SOUTH），
         * 这里也一并兼容；若 KEY 段给的是十六进制**位图字**（与 `/proc` 同为高位字在前），
         * 走 [bitSet] 判定方向。
         */
        fun parseGetEventList(text: String): List<EvdevDevice> {
            val out = ArrayList<EvdevDevice>()
            var path: String? = null
            var name: String? = null
            val keyTokens = ArrayList<String>()
            var inKeySection = false

            fun flush() {
                val p = path
                val n = name
                if (p != null && n != null) {
                    out += EvdevDevice(
                        path = p,
                        name = n,
                        hasGamepadButtons = keyTokensHaveGamepadButtons(keyTokens),
                    )
                }
                path = null
                name = null
                keyTokens.clear()
                inKeySection = false
            }

            text.lineSequence().forEach { raw ->
                val line = raw.trim()
                if (line.isEmpty()) return@forEach
                when {
                    line.startsWith("add device ") -> {
                        flush()
                        // "add device 1: /dev/input/event5"
                        path = line.substringAfter(':').trim()
                    }

                    line.startsWith("name:") -> {
                        name = line.substringAfter("name:").trim().trim('"')
                    }

                    line.startsWith("KEY (") -> {
                        inKeySection = true
                        keyTokens += tokensOf(line)
                    }

                    inKeySection && isContinuation(raw, line) -> {
                        // KEY 段的缩进续行：并入同一设备的键位集合
                        keyTokens += tokensOf(line)
                    }

                    else -> {
                        if (line.startsWith("input props:") || SECTION_HEADER.containsMatchIn(line)) {
                            inKeySection = false
                        }
                    }
                }
            }
            flush()
            return out
        }

        /** `KEY (0001): a b c` → 冒号后的空白分隔 token；续行同理。 */
        private fun tokensOf(line: String): List<String> =
            line.substringAfter(':').trim().split(Regex("\\s+")).filter { it.isNotEmpty() }

        /** 是否 KEY 段的缩进续行（排除新的段标题 / 设备头 / 属性段）。 */
        private fun isContinuation(raw: String, trimmed: String): Boolean {
            if (raw.isEmpty() || !raw.first().isWhitespace()) return false
            if (SECTION_HEADER.containsMatchIn(trimmed)) return false
            return !trimmed.startsWith("input props:") &&
                !trimmed.startsWith("add device ") &&
                !trimmed.startsWith("name:") &&
                !trimmed.startsWith("events:")
        }

        /**
         * 解析 `dumpsys input` 输出（第二路设备发现，MIUI / Android 13 的兜底）。
         *
         * 设备路径只出现在 `Event Hub State` 的 `Devices:` 段：
         * ```
         * Event Hub State:
         *   Devices:
         *     1: GameSir-X5 Lite
         *       Classes: KEYBOARD | GAMEPAD | JOYSTICK | ...
         *       Path: /dev/input/event12
         *       ...
         *     -1: Virtual
         *       Classes: KEYBOARD | ALPHAKEY | DPAD | VIRTUAL
         *       Path: <virtual>
         * ```
         * 而 `Input Reader State` 段的 `Device N: <name>` 带 `Sources:`（如 `0x01002713`），
         * 其中 `SOURCE_CLASS_JOYSTICK(0x10)` / `SOURCE_GAMEPAD(0x401)` 置位即手柄。
         *
         * 两段按**设备名**关联（`Event Hub` 的序号与 `Input Reader` 的 `Device N` 不是同一编号）。
         * `Path: <virtual>` 不是 evdev 节点，丢弃；没有 `Path` 的设备无法 `EVIOCGRAB`，同样丢弃。
         */
        fun parseDumpsysInput(text: String): List<EvdevDevice> {
            val hub = parseDumpsysHubDevices(text)
            if (hub.isEmpty()) return emptyList()
            val sourcesByName = parseDumpsysSources(text)
            return hub.mapNotNull { entry ->
                val path = entry.path ?: return@mapNotNull null
                if (!path.startsWith("/dev/input/")) return@mapNotNull null
                val sources = sourcesByName[entry.name]
                EvdevDevice(
                    path = path,
                    name = entry.name,
                    hasGamepadButtons = classesIndicateGamepad(entry.classes) ||
                        (sources != null && sourcesIndicateGamepad(sources)),
                )
            }
        }

        /** `Event Hub State` 的 `Devices:` 段里的一条设备记录。 */
        private data class DumpsysHubDevice(
            val name: String,
            val classes: List<String>,
            val path: String?,
        )

        /** Event Hub 设备头：`    1: <name>`（id 可为 `-1`，即 Virtual）。 */
        private val HUB_DEVICE_HEADER = Regex("^(-?\\d+):\\s*(.+?)\\s*$")

        /** Input Reader 设备头：`  Device 4: <name>`。 */
        private val READER_DEVICE_HEADER = Regex("^\\s*Device\\s+(-?\\d+):\\s*(.+?)\\s*$")

        /** `InputDevice.SOURCE_CLASS_JOYSTICK`。 */
        private const val SOURCE_CLASS_JOYSTICK = 0x10L

        /** `InputDevice.SOURCE_GAMEPAD`。 */
        private const val SOURCE_GAMEPAD = 0x401L

        /**
         * 从 `Event Hub State` 的 `Devices:` 段取 name / Classes / Path。
         *
         * 设备头缩进 4 空格、属性缩进 6 空格；缩进回到 <= 2 即离开该段
         * （下一个字段如 `Unattached video devices:`）。
         */
        private fun parseDumpsysHubDevices(text: String): List<DumpsysHubDevice> {
            val out = ArrayList<DumpsysHubDevice>()
            var inDevices = false
            var name: String? = null
            var classes: List<String> = emptyList()
            var path: String? = null

            fun flush() {
                val n = name
                if (n != null) out += DumpsysHubDevice(n, classes, path)
                name = null
                classes = emptyList()
                path = null
            }

            text.lineSequence().forEach { raw ->
                val trimmed = raw.trim()
                if (!inDevices) {
                    if (trimmed == "Devices:") inDevices = true
                    return@forEach
                }
                if (trimmed.isEmpty()) return@forEach
                val indent = raw.length - raw.trimStart().length
                if (indent <= 2) {
                    // 离开 Devices 段（如 Unattached video devices:）
                    flush()
                    inDevices = false
                    return@forEach
                }
                if (indent <= 5) {
                    val header = HUB_DEVICE_HEADER.matchEntire(trimmed)
                    if (header != null) {
                        flush()
                        name = header.groupValues[2].trim()
                        return@forEach
                    }
                }
                if (name == null) return@forEach
                when {
                    trimmed.startsWith("Classes:") -> {
                        classes = trimmed.substringAfter("Classes:")
                            .split('|')
                            .map { it.trim() }
                            .filter { it.isNotEmpty() }
                    }

                    trimmed.startsWith("Path:") -> {
                        path = trimmed.substringAfter("Path:").trim()
                    }
                }
            }
            flush()
            return out
        }

        /**
         * 从 `Input Reader State` 的 `Device N: <name>` 块取 `Sources:`（十六进制）。
         * 返回 设备名 → Sources 位图。
         */
        private fun parseDumpsysSources(text: String): Map<String, Long> {
            val out = HashMap<String, Long>()
            var name: String? = null
            text.lineSequence().forEach { raw ->
                val trimmed = raw.trim()
                if (trimmed.isEmpty()) return@forEach
                val indent = raw.length - raw.trimStart().length
                if (indent <= 2) {
                    val header = READER_DEVICE_HEADER.matchEntire(raw)
                    name = header?.groupValues?.get(2)?.trim()
                    return@forEach
                }
                val currentName = name
                if (currentName != null && trimmed.startsWith("Sources:")) {
                    val hex = trimmed.substringAfter("Sources:").trim()
                        .removePrefix("0x").removePrefix("0X")
                    val value = hex.toLongOrNull(16)
                    if (value != null) out[currentName] = value
                }
            }
            return out
        }

        /** `Classes:` 里出现 `GAMEPAD` / `JOYSTICK` 即视为手柄。 */
        private fun classesIndicateGamepad(classes: List<String>): Boolean =
            classes.any {
                it.equals("GAMEPAD", ignoreCase = true) || it.equals("JOYSTICK", ignoreCase = true)
            }

        /**
         * `Sources` 位图是否指向手柄。
         *
         * 只看 `SOURCE_CLASS_JOYSTICK(0x10)` 与 `SOURCE_GAMEPAD(0x401)` 两类位：
         * 键盘(0x101)、鼠标(0x2002)、触摸屏(0x1002) 都不置这两个位。
         */
        internal fun sourcesIndicateGamepad(sources: Long): Boolean =
            (sources and SOURCE_CLASS_JOYSTICK) == SOURCE_CLASS_JOYSTICK ||
                (sources and SOURCE_GAMEPAD) == SOURCE_GAMEPAD

        private fun isHexNumber(token: String): Boolean =
            token.isNotEmpty() && token.all { c ->
                c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F'
            }

        private fun parseHexWord(token: String): Long? =
            token.toLongOrNull(16) ?: token.toULongOrNull(16)?.toLong()

        /**
         * KEY 段的 token 是否含手柄按键。
         *
         * 三种形态都兼容：
         * 1. **符号名**（`getevent -pl`）：`BTN_SOUTH` / `BTN_GAMEPAD` / `BTN_JOYSTICK`
         *    用 [LinuxInputCodes] 反查数值；
         * 2. **4 位十六进制键码**（`getevent -p` 无 `-l`）：`0130` = BTN_SOUTH；
         * 3. **十六进制位图字**（与 `/proc/bus/input/devices` 相同，高位字在前）：
         *    用 [bitSet] 判定，方向写反会把所有设备判成非手柄。
         */
        internal fun keyTokensHaveGamepadButtons(tokens: List<String>): Boolean {
            if (tokens.isEmpty()) return false

            // 1) 符号名
            for (token in tokens) {
                if (token.isEmpty() || token[0].isDigit()) continue
                val code = LinuxInputCodes.lookup(token)
                if (code == BTN_SOUTH || code == BTN_JOYSTICK) return true
            }

            val hexTokens = tokens.filter { isHexNumber(it) }
            if (hexTokens.isEmpty()) return false

            val hasBitmapWords = hexTokens.any { it.length > 4 }
            if (hasBitmapWords) {
                // 3) 位图字：高位字在前，复用 /proc 同款方向逻辑
                val words = hexTokens.mapNotNull { parseHexWord(it) }
                if (bitSet(words, BTN_SOUTH) || bitSet(words, BTN_JOYSTICK)) return true

                // 旧版 getevent 把 4 位键码无分隔拼成长串（长度 > 16，不可能是单个 64 位字）
                for (token in hexTokens) {
                    if (token.length > 16 && token.length % 4 == 0) {
                        for (i in 0 until token.length step 4) {
                            val code = token.substring(i, i + 4).toIntOrNull(16) ?: continue
                            if (code == BTN_SOUTH || code == BTN_JOYSTICK) return true
                        }
                    }
                }
                return false
            }

            // 2) 全是短十六进制 token → 视为单个键码（getevent -p 无 -l）
            for (token in hexTokens) {
                val code = token.toIntOrNull(16) ?: continue
                if (code == BTN_SOUTH || code == BTN_JOYSTICK) return true
            }
            return false
        }

        /**
         * 判断位图第 [n] 位是否置位。
         *
         * **经典坑**：`/proc/bus/input/devices` 打印的位图是**高位字在前**，
         * 而位序号是从低位算的。设共 W 个字，则第 n 位落在
         * 打印下标 `W - 1 - n/64` 的第 `n % 64` 位上。写反了会把所有设备判成非手柄。
         */
        internal fun bitSet(words: List<Long>, n: Int): Boolean {
            if (words.isEmpty() || n < 0) return false
            val wordFromLsb = n / 64
            val printedIndex = words.size - 1 - wordFromLsb
            if (printedIndex !in words.indices) return false
            return (words[printedIndex] ushr (n % 64)) and 1L == 1L
        }
    }
}
