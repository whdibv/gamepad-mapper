package icu.wldwz.gamepadmapper.settings

import kotlinx.serialization.Serializable

/**
 * 应用级 UI 设置（T5，落盘为 `settings.json`）。
 *
 * 刻意不塞进 `profiles.json`：方案 JSON 与 PC 端共用协议格式，
 * 而「悬浮窗开不开」纯属本机界面偏好，混进去会让 PC 端读到一堆不认识的字段。
 * 生命周期也不同 —— 换方案不该动悬浮窗设置，反之亦然。
 */
@Serializable
data class AppSettings(
    /** 状态悬浮角标开关（规格三.4）。默认开：角标是「映射是否还在注入」的唯一常显信号。 */
    val showOverlay: Boolean = true,
    /** 角标基准角（规格三.4），取值见 [CORNERS]。默认右上：最不挡游戏 HUD 的位置。 */
    val overlayCorner: String = CORNER_TOP_RIGHT,
) {
    companion object {
        const val CORNER_TOP_RIGHT = "top_right"
        const val CORNER_TOP_LEFT = "top_left"
        const val CORNER_BOTTOM_RIGHT = "bottom_right"
        const val CORNER_BOTTOM_LEFT = "bottom_left"

        /** 合法角位全集；JSON 里出现外的值一律回落默认（不许静默接受未知枚举）。 */
        val CORNERS: List<String> = listOf(
            CORNER_TOP_RIGHT,
            CORNER_TOP_LEFT,
            CORNER_BOTTOM_RIGHT,
            CORNER_BOTTOM_LEFT,
        )

        fun isValidCorner(value: String): Boolean = value in CORNERS
    }
}
