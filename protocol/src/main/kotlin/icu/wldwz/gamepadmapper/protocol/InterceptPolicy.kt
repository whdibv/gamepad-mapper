package icu.wldwz.gamepadmapper.protocol

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * 按键拦截模式。
 *
 * 默认 [MAPPED] —— 「被映射的键不允许双触发」是需求的默认语义，
 * 用户不做任何配置也应该得到正确行为，不能要求用户先去勾一个开关。
 */
@Serializable
enum class InterceptMode {
    /** 不拦（= T2 的只读捕获行为）。 */
    @SerialName("none")
    NONE,

    /** 只拦有绑定的键（默认）。 */
    @SerialName("mapped")
    MAPPED,

    /** 有绑定的键 + [InterceptPolicy.extraKeys]。 */
    @SerialName("mapped_extra")
    MAPPED_AND_EXTRA,

    /** 该设备所有键全拦（只服务映射，未绑定的直接丢弃）。 */
    @SerialName("all")
    ALL,
}

/**
 * 拦截策略 —— 方案级（不是绑定级）的「哪些键不允许系统同时响应」。
 *
 * 为什么嵌进 [MappingProfile] 而不是塞进 [KeyBinding]：
 * 1. 放进绑定会造成双真相（绑定说拦、策略说不拦），决策点必须唯一；
 * 2. 拦截是方案级语义，随方案切换而变，不该继承上一套的按键级 flag；
 * 3. PC 端读同一份 JSON 时也能理解整套方案的拦截意图。
 *
 * 本类与 [GamepadKeyCodes] 必须保持**纯 JVM**（不 import `android.*`），
 * 这样 PC 端与 `protocol` 模块单测都能直接复用。Android 常量的等价性
 * 由 `app` 侧单测 `KeyCodeMirrorTest` 兜底校验，防止两侧漂移。
 */
@Serializable
data class InterceptPolicy(
    val mode: InterceptMode = InterceptMode.MAPPED,
    /** 额外要拦的 Android keyCode（[InterceptMode.MAPPED_AND_EXTRA] 生效）。 */
    val extraKeys: List<Int> = emptyList(),
    /**
     * 真 Home 键开关：与 [mode] 独立，true 时无条件拦截 [SYSTEM_HOME_KEYS]（仅 `KEYCODE_HOME`）。
     *
     * K40 实测：X5 Lite 左上的 M 键（`BTN_MODE` → `KEYCODE_BUTTON_MODE`）不是 Home，
     * 曾被放进「Home 类系统键」默认吞掉，表现为「按了没反应」→ 0.1.7 移出本集合。
     */
    val interceptHome: Boolean = true,
    /** 独占后是否把未拦截的键回注给系统。关掉 = 设备只服务映射（游戏专用模式）。 */
    val passThrough: Boolean = true,
    /**
     * 手柄「返回类」按键开关：与 [mode] 独立，true 时无条件拦截 [GAMEPAD_BACK_KEYS]（B / Y）。
     *
     * MIUI 等 ROM 会把**回注的** `KEYCODE_BUTTON_B`(97) / `KEYCODE_BUTTON_Y`(100)
     * （`deviceId=-1, source=0x401`）翻译成系统返回键 `KEYCODE_BACK`，表现为「按 B 一路返回
     * 直到桌面」（K40 / Android 13 实测）。默认开启：未绑定时路由落到 SWALLOWED（静音），
     * 已绑定时正常 MAPPED；关掉后恢复旧行为（未拦截的 B/Y 照常回注）。
     *
     * 带默认值，旧 JSON（无该字段）解析为 `true`，[ProfileBundle.CURRENT_VERSION] 保持 1。
     */
    val interceptGamepadBack: Boolean = true,
) {

    /**
     * 该键是否应被拦截（系统不应收到）。
     *
     * 纯函数，无 Android 依赖，可用纯 JVM 单测覆盖全部组合。
     *
     * @param keyCode Android KeyEvent keyCode
     * @param mappedKeys 当前方案已绑定的键集合（见 [MappingProfile.mappedKeys]）
     */
    fun shouldIntercept(keyCode: Int, mappedKeys: Set<Int>): Boolean =
        (interceptHome && keyCode in SYSTEM_HOME_KEYS) ||
            (interceptGamepadBack && keyCode in GAMEPAD_BACK_KEYS) ||
            when (mode) {
                InterceptMode.NONE -> false
                InterceptMode.MAPPED -> keyCode in mappedKeys
                InterceptMode.MAPPED_AND_EXTRA -> keyCode in mappedKeys || keyCode in extraKeys
                InterceptMode.ALL -> true
            }

    /**
     * 是否存在任何需要拦截的键 —— 只有 true 才值得独占设备。
     *
     * 返回 false 时**严禁**调用 `EVIOCGRAB`：没有拦截需求还去独占，
     * 会让手柄对所有 App 失效（零收益、纯副作用）。
     */
    fun hasAnyInterception(mappedKeys: Set<Int>): Boolean = when {
        interceptHome -> true
        interceptGamepadBack -> true
        mode == InterceptMode.NONE -> false
        mode == InterceptMode.ALL -> true
        mode == InterceptMode.MAPPED -> mappedKeys.isNotEmpty()
        // MAPPED_AND_EXTRA：绑定与 extraKeys 任一非空即需要独占
        else -> mappedKeys.isNotEmpty() || extraKeys.isNotEmpty()
    }

    companion object {
        /**
         * 真 Home 键：`KEY_HOMEPAGE`(0xAC) → `Generic.kl` → `KEYCODE_HOME`(3)。
         *
         * 曾包含 `BTN_MODE`(0x13C) → `KEYCODE_BUTTON_MODE`(110)（「厂商常把 Home 做成 M 键」的猜测），
         * 但 K40 实测 X5 Lite 左上的 M 键并不是 Home，被本集合默认吞掉后「按了没反应」
         * （第九份日志 `route=SWALLOWED keyCode=110`）→ 0.1.7 移出默认集合：
         * M 键恢复与未监听时一致的行为（透传），需要时可在方案里绑定映射
         * （[GamepadKeyCodes.BUTTON_MODE] 常量与映射表保留）。
         */
        val SYSTEM_HOME_KEYS: Set<Int> = setOf(GamepadKeyCodes.HOME)

        /**
         * 手柄「返回类」按键：`KEYCODE_BUTTON_B`(97) / `KEYCODE_BUTTON_Y`(100)。
         *
         * MIUI 会把回注的这两类键翻译成系统返回键 `KEYCODE_BACK`，由
         * [InterceptPolicy.interceptGamepadBack] 统一开关（默认拦）。
         */
        val GAMEPAD_BACK_KEYS: Set<Int> = setOf(GamepadKeyCodes.BUTTON_B, GamepadKeyCodes.BUTTON_Y)
    }
}

/**
 * Android `KeyEvent.KEYCODE_*` 常量镜像。
 *
 * `protocol` 是纯 JVM 模块，不能 import `android.view.KeyEvent`，因此在此镜像一份。
 * 等价性由 `app` 模块的 `KeyCodeMirrorTest` 断言，任何一侧改动都会让测试变红。
 */
object GamepadKeyCodes {
    /** `KeyEvent.KEYCODE_HOME` */
    const val HOME = 3

    /** `KeyEvent.KEYCODE_BACK` */
    const val BACK = 4

    /** `KeyEvent.KEYCODE_MENU` */
    const val MENU = 82

    /** `KeyEvent.KEYCODE_BUTTON_MODE` */
    const val BUTTON_MODE = 110

    /** `KeyEvent.KEYCODE_BUTTON_B`（手柄 B 键 / 东面键） */
    const val BUTTON_B = 97

    /** `KeyEvent.KEYCODE_BUTTON_Y`（手柄 Y 键 / 北面键） */
    const val BUTTON_Y = 100
}
