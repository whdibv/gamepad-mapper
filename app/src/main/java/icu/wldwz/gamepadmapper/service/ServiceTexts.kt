package icu.wldwz.gamepadmapper.service

/**
 * T5 通知与悬浮窗文案 —— **纯函数、无 Android 依赖**，便于单测覆盖全部状态组合。
 *
 * 规格一.2 要求通知文案必须反映真实状态，不能写死「手柄映射运行中」：
 * - 监听中 → `监听中 · <方案名>`
 * - 暂停中 → `已暂停（<原因>）`（息屏暂停即 `已暂停（息屏）`）
 * - 互射已连接 → 追加 ` · 互射:已连接`
 * - 未运行 → `已停止`
 */
const val CROSSFIRE_CONNECTED_SUFFIX = "互射:已连接"

/**
 * 组装通知正文。
 *
 * @param running 会话是否运行中（[icu.wldwz.gamepadmapper.mapping.MappingSession.SessionState.running]）
 * @param paused 是否暂停中
 * @param pausedReason 暂停原因（如 `息屏`）；仅 [paused] 为 true 时参与文案
 * @param profileName 当前方案名；空/空白时不追加方案段
 * @param crossfireConnected 互射链路是否处于 CONNECTED（其余状态一律不写「已连接」，
 *   与 `ConnectionState` 的诚实文案原则一致）
 */
fun notificationText(
    running: Boolean,
    paused: Boolean,
    pausedReason: String?,
    profileName: String?,
    crossfireConnected: Boolean,
): String {
    if (!running) return "已停止"
    val base = if (paused) {
        "已暂停（${pausedReason?.takeIf { it.isNotBlank() } ?: "未知"}）"
    } else {
        buildString {
            append("监听中")
            if (!profileName.isNullOrBlank()) append(" · ").append(profileName)
        }
    }
    return if (crossfireConnected) "$base · $CROSSFIRE_CONNECTED_SUFFIX" else base
}

/**
 * 悬浮窗短文字（规格三.1）：`● 运行` / `● 暂停`。
 *
 * 前缀圆点即「状态色点」：渲染时按状态着色（运行绿 / 暂停琥珀），
 * 文字内容本身保持极短 —— 角标只有 60×28dp，塞不下更多词。
 */
fun overlayLabel(paused: Boolean): String = if (paused) "● 暂停" else "● 运行"
