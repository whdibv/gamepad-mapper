package icu.wldwz.gamepadmapper.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import androidx.lifecycle.lifecycleScope
import icu.wldwz.gamepadmapper.GamepadMapperApp
import icu.wldwz.gamepadmapper.mapping.MappingSession
import icu.wldwz.gamepadmapper.mapping.PAUSE_REASON_SCREEN_OFF
import icu.wldwz.gamepadmapper.permission.PermissionTier
import icu.wldwz.gamepadmapper.ui.MainActivity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import icu.wldwz.gamepadmapper.protocol.transport.ConnectionState

/**
 * 前台服务保活（需求书 P1-4 / T5）。
 *
 * 四件事：
 * 1. 通知栏常驻提升进程优先级，通知文案**实时反映真实状态**（规格一.2，纯函数见 [notificationText]）；
 * 2. START_STICKY 被系统杀死后重启（`intent == null`）时自动恢复监听（规格一.3）；
 * 3. 动态注册屏幕开关 receiver → 息屏暂停 / 亮屏恢复（规格二.4；
 *    这两个 action 从 API 26 起静态注册无效，**必须**动态注册）；
 * 4. 驱动状态悬浮角标 + 防烧屏游走（规格三）。
 *
 * ## 生命周期边界（规格一.4）
 *
 * - [onDestroy] **绝不**无条件停 session：用户「划掉通知 / 系统回收」走销毁路径，
 *   这里若顺手 `session.stop()`，会造成「服务停 → session 停 → 又触发服务停」的循环绕晕；
 * - 「用户主动停止」用显式 action [ACTION_STOP_STOP]（通知上的停止按钮）区分：
 *   停 session + 停服务，一步到位。
 */
class MappingForegroundService : LifecycleService() {

    private val tag = "MappingFgService"

    private val app: GamepadMapperApp by lazy { application as GamepadMapperApp }

    /** 主线程 Handler：角标的 View 操作与定时刷新都必须在主线程。 */
    private val mainHandler = Handler(Looper.getMainLooper())

    private lateinit var overlay: StatusOverlay

    private var screenReceiver: BroadcastReceiver? = null

    /** 防烧屏游走的时间锚点（服务创建时刻），保证角标位置随时间连续、重启后从头走圈。 */
    private var burnInAnchor: Long = 0L

    private var overlayTicker: Runnable? = null

    /** 上一次通知文案；不变就不重复 notify，避免每次按键都唤醒通知栏重绘。 */
    private var lastNotificationText: String? = null

    override fun onBind(intent: Intent): IBinder? = super.onBind(intent)

    override fun onCreate() {
        super.onCreate()
        createChannel()
        isRunning = true
        burnInAnchor = SystemClock.elapsedRealtime()
        overlay = StatusOverlay(
            this,
            cornerProvider = { app.settings.value.overlayCorner },
        )
        // 首帧通知用当前真实状态；随后由 flow 驱动更新
        startAsForeground()
        registerScreenReceiver()
        observeState()
        Log.i(tag, "前台服务已创建")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // LifecycleService 的 onStartCommand 带 @CallSuper：必须先回调（其内部只做生命周期记账）
        super.onStartCommand(intent, flags, startId)
        when (intent?.action) {
            ACTION_STOP_STOP -> {
                // 用户主动停止（规格一.4）：停 session（触发 App 层钩子回收服务）+ 停服务兜底
                Log.i(tag, "用户从通知请求停止监听")
                app.mappingSession.stop()
                stopSelf()
                return START_NOT_STICKY
            }

            else -> {
                if (intent == null) {
                    // START_STICKY 重启（规格一.3）：系统杀进程后重建服务，intent 为 null。
                    // 此时必须自己把监听捡回来；权限档位失效导致 start 失败时优雅退出，
                    // 不许崩溃、不许空转占着前台名额。
                    Log.w(tag, "服务被系统回收后重启（intent == null），尝试恢复监听")
                    if (!app.mappingSession.start()) {
                        // 新进程里档位探测（detectAsync）是异步的，此刻大概率还没出结果；
                        // 直接退出会让「系统杀一次就丢监听」。等探测出结果后再试一次，
                        // 超时（真无权限档位）才优雅退出。
                        Log.i(tag, "档位探测尚未完成，等待探测结果后重试恢复")
                        scheduleRecovery()
                    } else {
                        Log.i(tag, "服务重启后监听已恢复")
                    }
                }
                // start() 成功会触发 onSessionStarted 钩子；若钩子又 startForegroundService 了
                // 本服务，这里会再收到一次非空 intent，属于正常幂等路径。
            }
        }
        return START_STICKY
    }

    /**
     * 等待档位探测出结果后重试恢复（限一次，[RECOVERY_WAIT_MS] 超时）。
     *
     * 走 lifecycleScope：服务销毁 / 用户从通知点了停止时，等待自动取消，不会残留。
     */
    private fun scheduleRecovery() {
        lifecycleScope.launch {
            val ok = withTimeoutOrNull(RECOVERY_WAIT_MS) {
                // detectAsync 在新进程启动时已发起；tier 离开 NONE 即探测完成
                app.permissionManager.tier.first { it != PermissionTier.NONE }
                app.mappingSession.start()
            } ?: false
            if (!ok) {
                Log.w(tag, "恢复监听失败（权限档位失效或探测超时），前台服务优雅退出")
                stopSelf()
            } else {
                Log.i(tag, "档位探测完成后监听已恢复")
            }
        }
    }

    override fun onDestroy() {
        stopOverlayTicker()
        unregisterScreenReceiver()
        overlay.release()
        isRunning = false
        Log.i(tag, "前台服务已销毁（不主动停止监听 —— 会话生命周期归调用方管，规格一.4）")
        super.onDestroy()
    }

    // ------------------------------------------------------------ 状态观察 → 通知 / 角标

    private fun observeState() {
        lifecycleScope.launch {
            app.mappingSession.state.collect { refreshNotificationAndOverlay(it) }
        }
        lifecycleScope.launch {
            app.crossfireSession.state.collect { refreshNotification() }
        }
        lifecycleScope.launch {
            app.settings.collect { refreshOverlay() }
        }
    }

    private fun refreshNotificationAndOverlay(state: MappingSession.SessionState) {
        refreshNotification()
        refreshOverlay()
    }

    private fun refreshNotification() {
        val session = app.mappingSession
        val st = session.state.value
        val connected = app.crossfireSession.state.value is ConnectionState.CONNECTED
        val text = notificationText(
            running = st.running,
            paused = st.paused,
            pausedReason = st.pausedReason,
            profileName = st.profileName,
            crossfireConnected = connected,
        )
        if (text == lastNotificationText) return
        lastNotificationText = text
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification(text))
    }

    private fun refreshOverlay() {
        val st = app.mappingSession.state.value
        val show = app.settings.value.showOverlay && st.running
        if (show) {
            overlay.show(st.paused)
            ensureOverlayTicker()
        } else {
            stopOverlayTicker()
            overlay.hide()
        }
    }

    private fun buildNotification(text: String): Notification {
        val stopIntent = PendingIntent.getService(
            this,
            0,
            Intent(this, MappingForegroundService::class.java).setAction(ACTION_STOP_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val contentIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("手柄映射")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_menu_manage)
            .setOngoing(true)
            .setContentIntent(contentIntent)
            // 规格一.5：通知上必须有「停止」，等价于状态页的停止监听
            .addAction(0, "停止", stopIntent)
            .build()
    }

    private fun startAsForeground() {
        val st = app.mappingSession.state.value
        val connected = app.crossfireSession.state.value is ConnectionState.CONNECTED
        val notification = buildNotification(
            notificationText(
                running = st.running,
                paused = st.paused,
                pausedReason = st.pausedReason,
                profileName = st.profileName,
                crossfireConnected = connected,
            ),
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    // ------------------------------------------------------------ 息屏暂停（规格二.4）

    private fun registerScreenReceiver() {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                when (intent?.action) {
                    Intent.ACTION_SCREEN_OFF -> {
                        // 方案级开关现取（规格二.5：切换/保存后立即按新方案生效）
                        val pauseEnabled =
                            app.profileStore.load().active?.pauseOnScreenOff ?: true
                        if (pauseEnabled) {
                            app.mappingSession.pause(PAUSE_REASON_SCREEN_OFF)
                        } else {
                            Log.d(tag, "息屏：当前方案 pauseOnScreenOff=false，不暂停")
                        }
                    }

                    Intent.ACTION_SCREEN_ON -> app.mappingSession.resume()
                }
            }
        }
        val filter = IntentFilter(Intent.ACTION_SCREEN_OFF).apply {
            addAction(Intent.ACTION_SCREEN_ON)
        }
        ContextCompat.registerReceiver(this, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        screenReceiver = receiver
        Log.i(tag, "屏幕开关 receiver 已动态注册")
    }

    private fun unregisterScreenReceiver() {
        screenReceiver?.let { runCatching { unregisterReceiver(it) } }
        screenReceiver = null
    }

    // ------------------------------------------------------------ 防烧屏定时刷新（规格三.3）

    private fun ensureOverlayTicker() {
        if (overlayTicker != null) return
        val tick = object : Runnable {
            override fun run() {
                val st = app.mappingSession.state.value
                overlay.update(
                    paused = st.paused,
                    elapsedMs = SystemClock.elapsedRealtime() - burnInAnchor,
                )
                mainHandler.postDelayed(this, OVERLAY_TICK_MS)
            }
        }
        overlayTicker = tick
        mainHandler.post(tick)
    }

    private fun stopOverlayTicker() {
        overlayTicker?.let { mainHandler.removeCallbacks(it) }
        overlayTicker = null
    }

    // ------------------------------------------------------------ 通知渠道

    private fun createChannel() {
        val mgr = getSystemService(NotificationManager::class.java)
        if (mgr.getNotificationChannel(CHANNEL_ID) == null) {
            mgr.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "手柄映射服务", NotificationManager.IMPORTANCE_LOW),
            )
        }
    }

    companion object {
        private const val CHANNEL_ID = "gpm_mapping"
        private const val NOTIF_ID = 1001

        /**
         * 用户主动停止（规格一.4）：点通知上的「停止」按钮。
         * 与「系统回收」（intent == null，只重建恢复）区分。
         */
        const val ACTION_STOP_STOP = "icu.wldwz.gamepadmapper.action.STOP_STOP"

        /** 防烧屏刷新周期：60s 一圈的轨迹上每秒走 6°。 */
        private const val OVERLAY_TICK_MS = 1000L

        /**
         * 恢复监听时等待档位探测的上限。su 探测要 fork 进程（实测 0.6–8s），
         * 15s 覆盖最慢路径；真无权限的设备到点优雅退出，不会空转。
         */
        private const val RECOVERY_WAIT_MS = 15_000L

        /**
         * 服务是否存活。App 层的 session 钩子用它避免重复 startForegroundService ——
         * 尤其 START_STICKY 重启路径里，服务内部调 `session.start()` 会再触发钩子，
         * 而 Android 12+ 对后台启动前台服务有严格限制，多余的系统调用能省则省。
         * 置位只在 [onCreate] / [onDestroy]（服务自身生命周期），外部只读。
         */
        @Volatile
        var isRunning: Boolean = false
            private set
    }
}
