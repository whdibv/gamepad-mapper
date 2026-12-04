package icu.wldwz.gamepadmapper.permission

import android.content.Context
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * 权限档位管理器（需求书 2.1「运行时检测」）。
 *
 * 按 **Shizuku 可用 > su 可用 > 无障碍已开启** 的顺序自动探测，
 * 选定当前生效档位并对外暴露 StateFlow，主界面徽标据此实时刷新。
 * 上层只通过 [current] 拿适配器，不自己判断环境。
 */
class PermissionManager(
    private val context: Context,
    private val probe: EnvironmentProbe = EnvironmentProbe(),
    private val adapterFactory: AdapterFactory = AdapterFactory(context),
) {

    private val tag = "PermissionManager"

    private val _tier = MutableStateFlow(PermissionTier.NONE)
    val tier: StateFlow<PermissionTier> = _tier.asStateFlow()

    private val _adapter = MutableStateFlow<PermissionAdapter?>(null)
    val adapter: StateFlow<PermissionAdapter?> = _adapter.asStateFlow()

    /** 当前生效档位对应的适配器；未授权时为 null。 */
    val current: PermissionAdapter? get() = _adapter.value

    /**
     * 重新探测档位。App 启动、Shizuku 状态变化、用户从引导页返回时调用。
     *
     * **不得在主线程调用**：su 探测要 fork 进程并可能等待授权弹窗。
     * @return 选定的档位
     */
    fun detect(): PermissionTier {
        releaseCurrent()

        val shizukuAvailable = probe.isShizukuAvailable()
        val suAvailable = probe.isSuAvailable()
        val a11yEnabled = probe.isAccessibilityEnabled(context)

        val tier = when {
            shizukuAvailable -> PermissionTier.SHIZUKU
            suAvailable -> PermissionTier.ROOT
            a11yEnabled -> PermissionTier.ACCESSIBILITY
            else -> PermissionTier.NONE
        }

        _adapter.value = when (tier) {
            PermissionTier.SHIZUKU -> adapterFactory.createShizuku()
            PermissionTier.ROOT -> adapterFactory.createRoot()
            PermissionTier.ACCESSIBILITY -> adapterFactory.createAccessibility()
            PermissionTier.NONE -> null
        }
        _tier.value = tier

        Log.i(
            tag,
            "tier=$tier (shizuku=$shizukuAvailable su=$suAvailable a11y=$a11yEnabled)",
        )
        return tier
    }

    /** 档位是否仍然有效；失效时自动重新探测。 */
    fun refreshIfNeeded(): PermissionTier {
        val a = _adapter.value
        return if (a == null || !a.isAvailable()) detect() else _tier.value
    }

    /** 在后台线程探测，结果通过 [tier] / [adapter] StateFlow 推送。 */
    fun detectAsync() {
        executor.execute { runCatching { detect() } }
    }

    /**
     * 在后台线程**按需**重新探测。
     *
     * 与 [detectAsync] 的区别：档位仍然可用时**不动现有适配器**。
     * 界面每次 `onResume` 都无条件 `detect()` 会 `releaseCurrent()` 掉正在独占的适配器，
     * 把已建立的内核独占顺手拆掉（现象：切回主界面后拦截莫名失效）。
     */
    fun refreshAsync() {
        executor.execute { runCatching { refreshIfNeeded() } }
    }

    /** 释放当前适配器（后台线程调用）。 */
    fun releaseAsync() {
        executor.execute { releaseCurrent() }
    }

    fun releaseCurrent() {
        runCatching { _adapter.value?.release() }
        _adapter.value = null
    }

    companion object {
        private val executor: java.util.concurrent.ExecutorService =
            java.util.concurrent.Executors.newSingleThreadExecutor { r ->
                Thread(r, "gpm-permission").apply { isDaemon = true }
            }
    }
}

/** 环境探测，默认实现走真实系统；单测里换成打桩实现。 */
open class EnvironmentProbe {
    open fun isShizukuAvailable(): Boolean = try {
        rikka.shizuku.Shizuku.pingBinder() &&
            rikka.shizuku.Shizuku.checkSelfPermission() == android.content.pm.PackageManager.PERMISSION_GRANTED
    } catch (t: Throwable) {
        false
    }

    open fun isSuAvailable(): Boolean = RootAdapter().checkSu()

    open fun isAccessibilityEnabled(context: Context): Boolean {
        val expected = "${context.packageName}/${GamepadAccessibilityService::class.java.name}"
        val enabled = android.provider.Settings.Secure.getString(
            context.contentResolver,
            android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
        ) ?: return false
        return enabled.split(':').any { it.equals(expected, ignoreCase = true) }
    }
}

/** 适配器工厂，集中创建位置便于测试替换。 */
open class AdapterFactory(private val context: Context) {
    open fun createShizuku(): PermissionAdapter = ShizukuAdapter(context)
    open fun createRoot(): PermissionAdapter = RootAdapter(context)
    open fun createAccessibility(): PermissionAdapter? =
        AccessibilityServiceHolder.service?.let { AccessibilityAdapter(it) }
}

/** 持有已连接的无障碍服务实例，供 AdapterFactory 取用。 */
object AccessibilityServiceHolder {
    @Volatile
    var service: GamepadAccessibilityService? = null
}
