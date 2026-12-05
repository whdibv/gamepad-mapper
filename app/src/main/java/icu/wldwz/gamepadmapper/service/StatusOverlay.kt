package icu.wldwz.gamepadmapper.service

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.WindowManager
import android.widget.TextView
import icu.wldwz.gamepadmapper.settings.AppSettings

/**
 * 状态悬浮角标（T5，规格三）。
 *
 * 显示「状态色点 + 短文字」（`● 运行` / `● 暂停`），尺寸约 60×28dp。
 *
 * ## 硬约束（验收会实测穿透）
 *
 * 窗口标志必须是
 * `FLAG_NOT_TOUCHABLE or FLAG_NOT_FOCUSABLE or FLAG_NOT_TOUCH_MODAL` ——
 * 纯展示、绝不拦截触摸：角标位置上的点击必须落到下层（游戏 / 回显板）。
 * 任何标志的增减都可能让角标吃掉一次开枪，这里不允许「顺手优化」。
 *
 * ## 防烧屏
 *
 * 位置 = 基准点 + [burnInOffset]：基准点由 [AppSettings.overlayCorner] 决定
 * （默认屏幕右上角、向内留出状态栏高度与边距），偏移由服务的定时器每秒喂入。
 *
 * ## 权限
 *
 * 未授予 `SYSTEM_ALERT_WINDOW` 时静默不显示（只打一条日志），**不崩溃、不弹系统窗**；
 * 授权状态变化由外部（重新 [show]）触发重试。
 *
 * 线程模型：所有公开方法都必须在**主线程**调用（服务经主线程 Handler 派发）。
 */
class StatusOverlay(
    private val context: Context,
    /** 每次布局时现取角位，设置热更新即时生效。 */
    private val cornerProvider: () -> String = { AppSettings.CORNER_TOP_RIGHT },
) {

    private val tag = "StatusOverlay"

    private val windowManager =
        context.getSystemService(Context.WINDOW_SERVICE) as WindowManager

    private var view: TextView? = null
    private var attached = false
    private var permissionWarned = false

    /** 运行态：绿。 */
    private val runningColor = Color.rgb(0x2E, 0xC7, 0x5E)

    /** 暂停态：琥珀 —— 必须和「运行中」一眼可区分，否则暂停形同虚设。 */
    private val pausedColor = Color.rgb(0xFF, 0xB3, 0x00)

    /**
     * 显示（或刷新）角标。未授权时静默返回；重复调用安全（等价 update）。
     */
    fun show(paused: Boolean) {
        if (!Settings.canDrawOverlays(context)) {
            if (!permissionWarned) {
                permissionWarned = true
                Log.i(tag, "未授予悬浮窗权限（SYSTEM_ALERT_WINDOW），角标不显示；可在设置页跳转授权")
            }
            return
        }
        permissionWarned = false
        val tv = view ?: createView().also { view = it }
        update(paused, elapsedMs = 0L)
        if (!attached) {
            runCatching { windowManager.addView(tv, tv.layoutParams) }
                .onFailure { Log.w(tag, "角标添加失败（权限可能在半途被收回）", it) }
                .onSuccess { attached = true }
        }
    }

    /**
     * 刷新状态与防烧屏位置。角标从未创建时是 no-op。
     */
    fun update(paused: Boolean, elapsedMs: Long) {
        val tv = view ?: return
        tv.text = overlayLabel(paused)
        tv.setTextColor(if (paused) pausedColor else runningColor)
        if (!attached) return
        val params = tv.layoutParams as WindowManager.LayoutParams
        applyPosition(params, elapsedMs)
        runCatching { windowManager.updateViewLayout(tv, params) }
            .onFailure { Log.w(tag, "角标位置更新失败", it) }
    }

    /**
     * 移除角标。未显示时是 no-op；App 退出（session stop → 服务销毁）必须调用，不能残留。
     */
    fun hide() {
        val tv = view ?: return
        if (attached) {
            runCatching { windowManager.removeView(tv) }
                .onFailure { Log.w(tag, "角标移除失败", it) }
        }
        attached = false
    }

    /**
     * 服务销毁时调用：移除窗口并释放 View 引用。
     * 与 [hide] 的区别是连复用缓存一起清掉，避免跨服务实例持有旧 View。
     */
    fun release() {
        hide()
        view = null
    }

    // ------------------------------------------------------------ 内部构造

    private fun createView(): TextView {
        val density = context.resources.displayMetrics.density
        val tv = TextView(context)
        tv.gravity = Gravity.CENTER
        tv.textSize = 12f
        // 半透明深色圆角底：任何游戏画面上都可读，又不过分显眼
        tv.background = GradientDrawable().apply {
            setColor(Color.argb(0xD9, 0x1C, 0x1B, 0x1F))
            cornerRadius = 14f * density
        }
        tv.layoutParams = buildParams()
        return tv
    }

    private fun buildParams(): WindowManager.LayoutParams {
        val density = context.resources.displayMetrics.density
        return WindowManager.LayoutParams(
            (OVERLAY_WIDTH_DP * density).toInt(),
            (OVERLAY_HEIGHT_DP * density).toInt(),
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT,
        ).also { params ->
            applyPosition(params, elapsedMs = 0L)
        }
    }

    /**
     * 按角位计算基准点并叠加 [burnInOffset]。
     *
     * 基准点 = 屏幕角落向内留「边距 + 游走半径」；顶部两角再额外让出状态栏高度
     * （规格三.3：基准点默认右上角向内留出状态栏高度）。
     * 底部两角以同样思路让出导航手势区（用状态栏高度对称处理，避免贴到手势条）。
     */
    private fun applyPosition(params: WindowManager.LayoutParams, elapsedMs: Long) {
        val corner = cornerProvider()
        params.gravity = gravityFor(corner)
        val density = context.resources.displayMetrics.density
        val radius = (BURN_IN_RADIUS_DP * density).toInt()
        val margin = (CORNER_MARGIN_DP * density).toInt()
        val inset = statusBarHeightPx()
        val (dx, dy) = burnInOffset(elapsedMs, radius)
        when (corner) {
            AppSettings.CORNER_TOP_LEFT -> {
                params.x = margin + radius + dx
                params.y = inset + margin + radius + dy
            }

            AppSettings.CORNER_BOTTOM_RIGHT -> {
                params.x = margin + radius - dx
                params.y = inset + margin + radius + dy
            }

            AppSettings.CORNER_BOTTOM_LEFT -> {
                params.x = margin + radius + dx
                params.y = inset + margin + radius + dy
            }

            // 默认右上（含未知值兜底）
            else -> {
                params.x = margin + radius - dx
                params.y = inset + margin + radius + dy
            }
        }
    }

    private fun gravityFor(corner: String): Int = when (corner) {
        AppSettings.CORNER_TOP_LEFT -> Gravity.TOP or Gravity.LEFT
        AppSettings.CORNER_BOTTOM_RIGHT -> Gravity.BOTTOM or Gravity.RIGHT
        AppSettings.CORNER_BOTTOM_LEFT -> Gravity.BOTTOM or Gravity.LEFT
        else -> Gravity.TOP or Gravity.RIGHT
    }

    /** 系统状态栏高度；取不到时回落 24dp（非常规 ROM 的兜底）。 */
    private fun statusBarHeightPx(): Int {
        val id = context.resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (id > 0) {
            context.resources.getDimensionPixelSize(id)
        } else {
            (24 * context.resources.displayMetrics.density).toInt()
        }
    }

    private companion object {
        /** 角标尺寸（规格三.1：约 60×28dp）。 */
        const val OVERLAY_WIDTH_DP = 60
        const val OVERLAY_HEIGHT_DP = 28

        /** 游走半径（规格三.3 建议 8dp）。 */
        const val BURN_IN_RADIUS_DP = 8

        /** 基准点距屏幕边缘的固定边距。 */
        const val CORNER_MARGIN_DP = 4
    }
}
