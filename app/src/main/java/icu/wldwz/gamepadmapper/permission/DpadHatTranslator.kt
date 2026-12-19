package icu.wldwz.gamepadmapper.permission

/**
 * 把独占读循环里的 HAT 轴（`EV_ABS` 的 `ABS_HAT0X` / `ABS_HAT0Y`）翻译成合成十字键事件。
 *
 * ## 为什么需要它
 *
 * 手柄十字键在 Android 上有两种上报形态（官方文档）：`KEYCODE_DPAD_*` 按键，或
 * `AXIS_HAT_X/Y` 轴（取值 -1 / 0 / +1）。K40 实测的 GameSir-X5 Lite 走的是**轴**：
 * 独占后读循环只转发 `EV_KEY`，`EV_ABS` 全被丢弃 → 十字键按下毫无事件（0.1.4 日志里
 * 只有面键/肩键，没有 0x220–0x223 也没有「未映射」行）。
 *
 * 这里把 HAT 轴转成合成的 `EV_KEY` 事件（`BTN_DPAD_UP/DOWN/LEFT/RIGHT` = 0x220–0x223），
 * 后面复用既有的按键路由 / 回注 / 映射链路（[EvKeyToAndroidKeyCode] 已把它们映射到
 * `KEYCODE_DPAD_*`）。**不改 AIDL、不改协议、不改 `InterceptRouter` 真值表**。
 *
 * ## 语义
 *
 * - 只处理 `type == EV_ABS(0x03)` 且 `code` 是 `ABS_HAT0X(0x10)` / `ABS_HAT0Y(0x11)`；
 * - 轴值按符号归一（<0 → -1，>0 → +1，0 → 0），±2 之类的越界值不会产生重复事件；
 * - 状态变化才输出：**先旧方向 UP，再新方向 DOWN**（-1→+1 输出 `[LEFT up, RIGHT down]`）；
 * - X / Y 两轴独立，可同时按下（斜向 = 两个方向键）。
 *
 * 纯 Kotlin、无 `android.*` 依赖，可纯 JVM 单测。
 */
internal class DpadHatTranslator {

    /** 一条合成出来的 `EV_KEY` 事件：`value` 1=DOWN / 0=UP。 */
    data class SyntheticKey(val evCode: Int, val value: Int)

    /** HAT0X 当前方向（-1 左 / 0 中 / +1 右）。 */
    private var hatX = 0

    /** HAT0Y 当前方向（-1 上 / 0 中 / +1 下）。 */
    private var hatY = 0

    /**
     * 把一条输入事件转成要写出的合成事件列表。
     *
     * - `EV_KEY`：原样包成一条（调用方读循环对按键与 HAT 轴共用同一个出口）；
     * - 其它类型：交给 [translate]（只有 HAT 轴会产出事件，其余返回空）。
     *
     * Shizuku 的 `InputInjectorService.pumpLoop` 与 Root 的 `RootInjectorMain.pumpLoop`
     * 共用本方法，避免两处接线漂移。
     */
    fun translateEvent(type: Int, code: Int, value: Int): List<SyntheticKey> =
        if (type == LinuxInputCodes.EV_KEY) {
            listOf(SyntheticKey(code, value))
        } else {
            translate(type, code, value)
        }

    /**
     * 翻译一条 `EV_ABS` HAT 轴事件；非 HAT 轴 / 非 `EV_ABS` 返回空列表。
     *
     * 只有方向变化时才输出合成键（同方向重复上报返回空）。
     */
    fun translate(type: Int, code: Int, value: Int): List<SyntheticKey> {
        if (type != LinuxInputCodes.EV_ABS) return emptyList()
        return when (code) {
            LinuxInputCodes.ABS_HAT0X -> {
                val next = sign(value)
                axisChanges(hatX, next, LinuxInputCodes.BTN_DPAD_LEFT, LinuxInputCodes.BTN_DPAD_RIGHT)
                    .also { hatX = next }
            }

            LinuxInputCodes.ABS_HAT0Y -> {
                val next = sign(value)
                axisChanges(hatY, next, LinuxInputCodes.BTN_DPAD_UP, LinuxInputCodes.BTN_DPAD_DOWN)
                    .also { hatY = next }
            }

            else -> emptyList()
        }
    }

    /** 清空两轴状态（下次同方向上报会重新输出 DOWN）。 */
    fun reset() {
        hatX = 0
        hatY = 0
    }

    /**
     * 单轴方向变化 → 合成键序列：先抬旧方向，再按新方向。
     *
     * @param negativeKey 轴值 < 0 对应的键（HAT0X 左 / HAT0Y 上）
     * @param positiveKey 轴值 > 0 对应的键（HAT0X 右 / HAT0Y 下）
     */
    private fun axisChanges(old: Int, next: Int, negativeKey: Int, positiveKey: Int): List<SyntheticKey> {
        if (old == next) return emptyList()
        val out = ArrayList<SyntheticKey>(2)
        when (old) {
            -1 -> out += SyntheticKey(negativeKey, 0)
            1 -> out += SyntheticKey(positiveKey, 0)
        }
        when (next) {
            -1 -> out += SyntheticKey(negativeKey, 1)
            1 -> out += SyntheticKey(positiveKey, 1)
        }
        return out
    }

    /** ±1 以外的值按符号归一（-7 → -1，+2 → +1）。 */
    private fun sign(value: Int): Int = when {
        value < 0 -> -1
        value > 0 -> 1
        else -> 0
    }
}
