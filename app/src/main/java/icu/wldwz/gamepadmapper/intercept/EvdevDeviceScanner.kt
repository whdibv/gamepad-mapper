package icu.wldwz.gamepadmapper.intercept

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
 * 从 `/proc/bus/input/devices` 枚举输入设备并挑出手柄。
 *
 * shell 与 root 都能读这个文件，因此三个档位里只要有 shell 能力就能用；
 * 无障碍档位没有 shell（[execShell] 返回 null）→ 扫描为空 → 诚实降级为 FAILED。
 *
 * 解析逻辑（[parse]）与 IO（[scan]）分离，前者是纯函数，可真单测 —— 否则这段
 * 位图解析只能上机试，而它恰好是最容易写反的地方。
 */
class EvdevDeviceScanner(
    private val execShell: (String) -> String?,
) {

    /** 走 shell 读真实设备表。失败返回空列表（由调用方转成 FAILED + 原因）。 */
    fun scan(): List<EvdevDevice> {
        val text = execShell("cat /proc/bus/input/devices") ?: return emptyList()
        return parse(text)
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
