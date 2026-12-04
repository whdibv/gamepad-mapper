package icu.wldwz.gamepadmapper.permission

import android.view.KeyEvent
import android.view.MotionEvent

/**
 * 权限适配层统一接口（需求书 2.1）。
 *
 * 上层业务只面向本接口编程，不感知底层是 Shizuku / su / 无障碍，
 * 也不得直接判断设备型号或调用 su —— 差异只允许存在于各实现内部。
 */
interface PermissionAdapter {

    /** 当前档位，用于主界面徽标与日志。 */
    val tier: PermissionTier

    /** 档位是否仍然可用；Shizuku 被杀掉、su 被撤销时变为 false。 */
    fun isAvailable(): Boolean

    /** 注入按键事件。返回是否成功投递。 */
    fun injectKeyEvent(event: KeyEvent): Boolean

    /**
     * 注入触摸事件。
     * @param action MotionEvent.ACTION_DOWN / ACTION_UP / ACTION_MOVE
     * @param x 屏幕坐标 X
     * @param y 屏幕坐标 Y
     */
    fun injectMotionEvent(action: Int, x: Float, y: Float): Boolean

    /** 执行 shell 命令，返回 stdout；失败返回 null。仅调试与自测用。 */
    fun execShell(cmd: String): String?

    /** 监听全局按键。返回的句柄用于取消监听。 */
    fun registerKeyListener(callback: (KeyEvent) -> Unit): KeyListenerHandle

    /** 释放资源（解绑监听、关闭 shell 通道）。 */
    fun release()
}

/** 监听句柄，避免泄漏。 */
fun interface KeyListenerHandle {
    fun unregister()
}

/**
 * 权限档位。探测优先级：SHIZUKU > ROOT > ACCESSIBILITY > NONE（需求书 2.1）。
 */
enum class PermissionTier(
    val label: String,
    val description: String,
    val canInject: Boolean,
) {
    SHIZUKU(
        label = "Shizuku",
        description = "免 Root 的 shell 级权限，实机唯一授权路径",
        canInject = true,
    ),
    ROOT(
        label = "Root",
        description = "仅模拟器调试桩，禁止进入生产分支",
        canInject = true,
    ),
    ACCESSIBILITY(
        label = "无障碍",
        description = "兜底方案，功能受限（仅手势与全局动作）",
        canInject = false,
    ),
    NONE(
        label = "未授权",
        description = "需引导用户激活 Shizuku 或开启无障碍",
        canInject = false,
    ),
}
