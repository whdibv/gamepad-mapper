package icu.wldwz.gamepadmapper.device

import android.content.Context
import android.hardware.input.InputManager
import android.util.Log
import android.view.InputDevice
import icu.wldwz.gamepadmapper.intercept.EvdevDeviceScanner
import java.io.File

/**
 * 当前连接的手柄/摇杆设备信息。
 */
data class GamepadInfo(
    val id: Int,
    val name: String,
    val sources: Int,
    val vendorId: Int,
    val productId: Int,
    /** 回退路径（InputManager 拿不到时，来自 /proc/bus/input/devices）里的 evdev 路径。 */
    val evdevPath: String? = null,
) {
    /** 来源能力的中文简述（用于 UI 小字）。 */
    val sourceLabel: String
        get() = when {
            sources == 0 && evdevPath != null -> "evdev 手柄"
            else -> buildList {
                if ((sources and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD) add("手柄")
                if ((sources and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK) add("摇杆")
                if ((sources and InputDevice.SOURCE_KEYBOARD) == InputDevice.SOURCE_KEYBOARD) add("键盘")
            }.joinToString("+").ifEmpty { "未知来源" }
        }
}

/**
 * 自动识别当前连接的手柄（状态页「手柄」卡片不再写死机型）。
 *
 * 数据来自两路：
 * 1. **首选** 系统 `InputManager`（真机手柄的标准路径）；
 * 2. **回退** `/proc/bus/input/devices`（[EvdevDeviceScanner.parse]），
 *    用于个别模拟器/ROM 上 `InputDevice.getSources()` 不报手柄位的情况
 *    （MuMu 的 `Xiaomi Joystick` 实测 `getSources()` 只有 0x3，而 dumpsys 里是 0x01002713）。
 *
 * 用 `InputManager.InputDeviceListener` 监听插拔变化即可实时刷新。
 */
object GamepadDetector {

    private const val TAG = "GamepadDetector"

    /** 列出当前连接的手柄/摇杆输入设备（不含纯键盘/鼠标/触摸屏）。 */
    fun list(context: Context): List<GamepadInfo> {
        val fromInputManager = listFromInputManager(context)
        if (fromInputManager.isNotEmpty()) return fromInputManager
        return listFromEvdev()
    }

    private fun listFromInputManager(context: Context): List<GamepadInfo> {
        val im = context.getSystemService(Context.INPUT_SERVICE) as? InputManager ?: return emptyList()
        return try {
            val out = ArrayList<GamepadInfo>()
            for (id in im.inputDeviceIds) {
                val d = im.getInputDevice(id) ?: continue
                toInfo(d)?.let { out.add(it) }
            }
            Log.d(TAG, "InputManager pads=" + out.map { it.name })
            out
        } catch (t: Throwable) {
            Log.w(TAG, "InputManager list failed", t)
            emptyList()
        }
    }

    /** 回退：直接读 /proc/bus/input/devices，用 EvdevDeviceScanner 的纯解析判断手柄按键位图。 */
    private fun listFromEvdev(): List<GamepadInfo> {
        return try {
            val f = File("/proc/bus/input/devices")
            if (!f.exists() || !f.canRead()) return emptyList()
            val devices = EvdevDeviceScanner.parse(f.readText())
                .filter { it.looksLikeGamepad }
                .map {
                    GamepadInfo(
                        id = -1,
                        name = it.name,
                        sources = 0,
                        vendorId = 0,
                        productId = 0,
                        evdevPath = it.path,
                    )
                }
            Log.d(TAG, "evdev fallback pads=" + devices.map { it.name + "@" + it.evdevPath })
            devices
        } catch (t: Throwable) {
            Log.w(TAG, "evdev fallback failed", t)
            emptyList()
        }
    }

    /** 把 InputDevice 转成 GamepadInfo；非手柄/摇杆返回 null。 */
    internal fun toInfo(d: InputDevice): GamepadInfo? {
        val sources = d.sources
        val isPad = (sources and InputDevice.SOURCE_GAMEPAD) == InputDevice.SOURCE_GAMEPAD ||
            (sources and InputDevice.SOURCE_JOYSTICK) == InputDevice.SOURCE_JOYSTICK
        if (!isPad) return null
        return GamepadInfo(
            id = d.id,
            name = d.name?.takeIf { it.isNotBlank() } ?: "未命名设备",
            sources = sources,
            vendorId = d.vendorId,
            productId = d.productId,
        )
    }

    /** 纯函数：手柄列表 → 状态页要显示的一行摘要（便于单测）。 */
    fun summary(devices: List<GamepadInfo>): String =
        when {
            devices.isEmpty() -> "未检测到手柄"
            devices.size == 1 -> "${devices[0].name} · 已连接"
            else -> "${devices.size} 个手柄已连接"
        }
}
