package icu.wldwz.gamepadmapper.intercept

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
 * 两条数据源，优先级从高到低：
 *
 * 1. `getevent -pl`（主路径）：Android 10+ 的 shell 域读不到
 *    `/proc/bus/input/devices`（SELinux 收紧，K40 / Android 13 实测），但同一 shell
 *    能跑 `getevent` 读 `/dev/input/event*` —— 真机上只有这条路能拿到设备表。
 * 2. `/proc/bus/input/devices`（回退）：模拟器（Android 12 permissive）/ root 档位
 *    仍可读，保住既有环境兼容。
 *
 * 解析逻辑（[parse] / [parseGetEventList]）与 IO（[scan]）分离，前者是纯函数，
 * 可真单测 —— 否则这段位图解析只能上机试，而它恰好是最容易写反的地方。
 */
class EvdevDeviceScanner(
    private val execShell: (String) -> String?,
) {

    /**
     * 走 shell 枚举真实设备表。
     *
     * 优先 `getevent -pl`；解析失败或为空时回退 `cat /proc/bus/input/devices`；
     * 两路都失败才返回空列表（由调用方转成 FAILED + 原因）。
     */
    fun scan(): List<EvdevDevice> {
        val getEventText = execShell("getevent -pl")
        if (getEventText != null) {
            val devices = parseGetEventList(getEventText)
            if (devices.isNotEmpty()) return devices
        }
        val procText = execShell("cat /proc/bus/input/devices") ?: return emptyList()
        return parse(procText)
    }

    /**
     * 按优先级挑一个手柄：先按名字命中，再按 KEY 位图命中；命中排除名单的一律跳过。
     *
     * 不做「设备手选」（P2 再说），但把扫到的列表原样暴露给状态页，出问题能直接看到名字。
     */
    fun pick(devices: List<EvdevDevice>): EvdevDevice? {
        val candidates = devices.filter { it.path.isNotBlank() && !isExcluded(it.name) }
        return candidates.firstOrNull { nameLooksLikeGamepad(it.name) }
            ?: candidates.firstOrNull { it.hasGamepadButtons }
    }

    companion object {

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
         */
        private val EXCLUDE_HINTS = listOf(
            "gpio-keys", "touch", "kbd", "keyboard", "xiaomi input",
            "power button", "sleep button", "video bus",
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
