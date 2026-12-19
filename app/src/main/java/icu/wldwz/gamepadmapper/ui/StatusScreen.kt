package icu.wldwz.gamepadmapper.ui

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.input.InputManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import icu.wldwz.gamepadmapper.GamepadMapperApp
import icu.wldwz.gamepadmapper.R
import icu.wldwz.gamepadmapper.diag.LogExporter
import icu.wldwz.gamepadmapper.device.GamepadDetector
import icu.wldwz.gamepadmapper.intercept.InterceptState
import icu.wldwz.gamepadmapper.mapping.MappingSession
import icu.wldwz.gamepadmapper.permission.PermissionManager
import icu.wldwz.gamepadmapper.permission.PermissionTier
import icu.wldwz.gamepadmapper.permission.ShizukuState
import icu.wldwz.gamepadmapper.settings.AppSettings
import kotlinx.coroutines.flow.StateFlow
import java.io.File

/**
 * 入口①：连接状态与权限检测（需求书 P2-6）。
 *
 * 显示手柄连接信息、当前权限档位徽标、映射服务运行状态、**按键拦截状态**，
 * 并提供进入坐标回显测试板的入口（门禁③实测工具）。
 * T5 新增：暂停态展示（不能让用户以为还在注入）与悬浮窗设置卡片。
 */
@Composable
fun StatusScreen(
    manager: PermissionManager,
    session: MappingSession,
    settings: StateFlow<AppSettings>,
    onUpdateSettings: (AppSettings) -> Unit,
    modifier: Modifier = Modifier,
) {
    val tier by manager.tier.collectAsState()
    val shizukuState by manager.shizukuState.collectAsState()
    val state by session.state.collectAsState()
    val context = LocalContext.current

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("连接与权限", style = MaterialTheme.typography.titleLarge)

        GamepadCard()

        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("权限档位", style = MaterialTheme.typography.titleMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    AssistChip(onClick = {}, label = { Text(tier.label) })
                }
                Text(tier.description, style = MaterialTheme.typography.bodyMedium)
                // T7 门禁⑥：Shizuku 三态提示与授权申请入口（实机唯一授权路径）
                when (shizukuState) {
                    ShizukuState.NEED_PERMISSION -> {
                        Button(onClick = { manager.requestShizukuPermission() }) {
                            Text("申请 Shizuku 权限")
                        }
                        Text(
                            "授权后将以 Shizuku 档位运行（优于 Root）",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    ShizukuState.NOT_RUNNING -> {
                        Text(
                            "未检测到 Shizuku，激活后可免 Root 运行",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    ShizukuState.READY -> Unit
                }
                if (!tier.canInject) {
                    Text(
                        "当前档位无法注入触摸事件，请激活 Shizuku 或开启无障碍服务。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                OutlinedButton(onClick = { manager.detectAsync() }) { Text("重新探测") }
            }
        }

        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("映射服务", style = MaterialTheme.typography.titleMedium)
                // T5（规格二.6）：暂停时必须明确显示「已暂停（息屏）」，
                // 不能让用户以为还在注入 —— 措辞与通知文案（notificationText）保持一致。
                val statusText = when {
                    !state.running -> "已停止"
                    state.paused -> "已暂停（${state.pausedReason ?: "未知"}）"
                    else -> "运行中"
                }
                Text(
                    statusText,
                    style = MaterialTheme.typography.bodyMedium,
                    color = when {
                        !state.running -> MaterialTheme.colorScheme.onSurfaceVariant
                        state.paused -> MaterialTheme.colorScheme.tertiary
                        else -> MaterialTheme.colorScheme.primary
                    },
                )
                Text(
                    "当前方案：${state.profileName ?: "未选择"}（${state.bindingCount} 条绑定）",
                    style = MaterialTheme.typography.bodySmall,
                )
                if (state.eventCount > 0) {
                    Text(
                        "最近按键：${state.lastKeyName}　累计 ${state.eventCount} 个事件",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                if (state.pausedSkippedCount > 0) {
                    Text(
                        "暂停期间已跳过注入 ${state.pausedSkippedCount} 次",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { if (state.running) session.stop() else session.start() }) {
                        Text(if (state.running) "停止监听" else "开始监听")
                    }
                    OutlinedButton(onClick = { session.metrics.reset() }) { Text("清零统计") }
                }
                // 通知权限被拒后的 App 内补开入口（首次引导只弹一次，这里兜底）
                NotificationPermissionHint()
            }
        }

        InterceptCard(session)

        OverlayCard(
            settings = settings,
            onUpdateSettings = onUpdateSettings,
        )

        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("坐标回显测试板", style = MaterialTheme.typography.titleMedium)
                Text(
                    "全屏接收注入事件，显示落点坐标与端到端延迟分位数，用于门禁③实测。",
                    style = MaterialTheme.typography.bodySmall,
                )
                OutlinedButton(
                    onClick = { context.startActivity(Intent(context, EchoPadActivity::class.java)) },
                ) { Text("打开测试板") }
            }
        }

        LogExportCard(manager, session, settings)

        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("探测顺序", style = MaterialTheme.typography.titleMedium)
                PermissionTier.entries.filter { it != PermissionTier.NONE }.forEach {
                    Text(
                        text = if (it == tier) "● ${it.label}（当前）" else "○ ${it.label}",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        }
    }
}

/**
 * 「按键拦截」状态卡片（T04）。
 *
 * 措辞必须诚实 —— 这是本需求最容易撒谎的地方：
 * - `ACTIVE` 必须写明「摇杆轴不转发」，否则用户会以为摇杆坏了；
 * - `UNSUPPORTED` / `FAILED` 必须显示原因，并明说「系统键仍会同时响应」；
 * - `IDLE` 且无需独占时说清「本方案无需独占」，避免用户以为功能没生效。
 */
@Composable
private fun InterceptCard(session: MappingSession) {
    val state by session.state.collectAsState()
    val countText = when {
        state.interceptKeyCount < 0 -> stringResource(R.string.intercept_all_keys)
        else -> stringResource(R.string.intercept_key_count_fmt, state.interceptKeyCount)
    }

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(stringResource(R.string.intercept_title), style = MaterialTheme.typography.titleMedium)

            val headline = when (state.interceptState) {
                InterceptState.ACTIVE -> buildString {
                    append(stringResource(R.string.intercept_state_active))
                    state.interceptDevice?.let { append(" · ").append(it) }
                }

                InterceptState.ACQUIRING -> stringResource(R.string.intercept_state_acquiring)
                InterceptState.UNSUPPORTED -> stringResource(R.string.intercept_state_unsupported)
                InterceptState.FAILED -> stringResource(R.string.intercept_state_failed)
                InterceptState.IDLE -> stringResource(R.string.intercept_state_idle)
            }
            Text(
                headline,
                style = MaterialTheme.typography.bodyLarge,
                color = when (state.interceptState) {
                    InterceptState.ACTIVE -> MaterialTheme.colorScheme.primary
                    InterceptState.UNSUPPORTED, InterceptState.FAILED -> MaterialTheme.colorScheme.error
                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                },
            )

            when (state.interceptState) {
                InterceptState.ACTIVE -> {
                    // 取舍必须写在脸上：独占 = 该设备只服务映射
                    Text(
                        stringResource(R.string.intercept_abs_warning),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        stringResource(
                            R.string.intercept_counts_fmt,
                            countText,
                            state.passedThroughCount,
                            state.swallowedCount,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }

                InterceptState.UNSUPPORTED, InterceptState.FAILED -> {
                    state.interceptReason?.let {
                        Text(
                            stringResource(R.string.intercept_reason_fmt, it),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    Text(
                        stringResource(R.string.intercept_degraded_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }

                InterceptState.IDLE -> {
                    Text(
                        if (state.interceptKeyCount == 0) {
                            stringResource(R.string.intercept_no_need)
                        } else {
                            stringResource(R.string.intercept_counts_fmt, countText, 0, 0)
                        },
                        style = MaterialTheme.typography.bodySmall,
                    )
                }

                InterceptState.ACQUIRING -> Text(
                    stringResource(R.string.intercept_counts_fmt, countText, 0, 0),
                    style = MaterialTheme.typography.bodySmall,
                )
            }

            // 回注自激抑制 / 限流的痕迹：只在真的发生时出现，零计数不占版面，
            // 但发生了就绝不藏 —— 这是「回注可能被反射回设备」的唯一可见信号。
            if (state.suppressedEchoCount > 0 || state.rateLimitedCount > 0) {
                Text(
                    stringResource(
                        R.string.intercept_guard_fmt,
                        state.suppressedEchoCount,
                        state.rateLimitedCount,
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            // 看门狗补过 UP 说明确实出现过「注入了 DOWN 却没有 UP」，同样只在 >0 时显示
            if (state.stuckKeyRepairedCount > 0) {
                Text(
                    stringResource(R.string.intercept_stuck_fixed_fmt, state.stuckKeyRepairedCount),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            OutlinedButton(onClick = { session.reapplyIntercept() }) {
                Text(stringResource(R.string.intercept_reapply))
            }
        }
    }
}

/**
 * 通知权限补开提示（Android 13+ 且未授权时显示，已授权 / Android 12 及以下不占版面）。
 *
 * 首次启动引导只弹一次：用户拒绝后前台服务仍可运行，但常驻通知不显示、
 * 也无法从通知栏停止监听 —— 这里给一个 App 内的显式补开入口。
 * 跳 `ACTION_APP_NOTIFICATION_SETTINGS`（带 `EXTRA_APP_PACKAGE`），
 * 从系统设置返回时经 ON_RESUME 复查权限状态，开完即消失。
 */
@Composable
private fun NotificationPermissionHint() {
    val context = LocalContext.current
    var granted by remember { mutableStateOf(isNotificationPermissionGranted(context)) }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                granted = isNotificationPermissionGranted(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    if (!shouldShowNotificationPermissionHint(Build.VERSION.SDK_INT, granted)) return

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            "通知未开启：不会显示常驻通知，也无法从通知栏停止监听",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error,
        )
        OutlinedButton(onClick = {
            runCatching {
                val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                    putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                }
                context.startActivity(intent)
            }.onFailure { /* 个别 ROM 不支持该 action：静默失败，不打断用户 */ }
        }) { Text("去开启") }
    }
}

/** Android 13+ 检查运行时通知权限；12 及以下无此运行时权限（视为已授予）。 */
private fun isNotificationPermissionGranted(context: Context): Boolean =
    Build.VERSION.SDK_INT < NOTIFICATION_RUNTIME_PERMISSION_SDK ||
        ContextCompat.checkSelfPermission(context, PERMISSION_POST_NOTIFICATIONS) ==
        PackageManager.PERMISSION_GRANTED

/**
 * 「状态悬浮窗」设置卡片（T5，规格三.4/3.5）。
 *
 * - `showOverlay` 开关与角位选择，经 [onUpdateSettings] 落盘（settings.json）；
 * - 悬浮窗权限入口：未授权时跳 `ACTION_MANAGE_OVERLAY_PERMISSION`（带包名 URI），
 *   已授权时显示状态；从系统设置页返回时经 ON_RESUME 重新求值，状态不会撒谎。
 */
@Composable
private fun OverlayCard(
    settings: StateFlow<AppSettings>,
    onUpdateSettings: (AppSettings) -> Unit,
) {
    val current by settings.collectAsState()
    val context = LocalContext.current
    var canDrawOverlays by remember { mutableStateOf(Settings.canDrawOverlays(context)) }

    // 用户从系统设置页授权回来时，ON_RESUME 重新读取授权状态
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                canDrawOverlays = Settings.canDrawOverlays(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("状态悬浮窗", style = MaterialTheme.typography.titleMedium)
            Text(
                "屏幕角落的小角标，实时显示「运行 / 暂停」。纯展示，不拦截任何触摸操作。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("显示悬浮角标", style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                Switch(
                    checked = current.showOverlay,
                    onCheckedChange = { checked ->
                        onUpdateSettings(current.copy(showOverlay = checked))
                    },
                )
            }

            if (current.showOverlay) {
                Text("角标位置", style = MaterialTheme.typography.labelLarge)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    AppSettings.CORNERS.forEach { corner ->
                        FilterChip(
                            selected = current.overlayCorner == corner,
                            onClick = { onUpdateSettings(current.copy(overlayCorner = corner)) },
                            label = { Text(cornerName(corner)) },
                        )
                    }
                }
            }

            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    if (canDrawOverlays) "悬浮窗权限：已授权" else "悬浮窗权限：未授权",
                    style = MaterialTheme.typography.bodySmall,
                    color = if (canDrawOverlays) MaterialTheme.colorScheme.onSurfaceVariant
                    else MaterialTheme.colorScheme.error,
                    modifier = Modifier.weight(1f),
                )
                if (!canDrawOverlays) {
                    OutlinedButton(onClick = {
                        // 规格三.5：跳系统悬浮窗授权页并带上本包名
                        val intent = Intent(
                            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            Uri.parse("package:${context.packageName}"),
                        )
                        runCatching { context.startActivity(intent) }
                            .onFailure { /* 个别 ROM 不支持该 action：静默失败，不打断用户 */ }
                    }) { Text("去授权") }
                }
            }
        }
    }
}

private fun cornerName(corner: String): String = when (corner) {
    AppSettings.CORNER_TOP_LEFT -> "左上"
    AppSettings.CORNER_BOTTOM_RIGHT -> "右下"
    AppSettings.CORNER_BOTTOM_LEFT -> "左下"
    else -> "右上"
}


/**
 * 「诊断日志」卡片（T7+）：一键导出真机测试日志。
 *
 * 真机（K40）上没法随手 adb pull，出问题时点一下就能把「设备/档位/会话状态 + 最近应用日志」
 * 落成文件并直接分享。文件在 Android/data/<包名>/files/logs/ 下，不需要存储权限。
 */
@Composable
private fun LogExportCard(
    manager: PermissionManager,
    session: MappingSession,
    settingsFlow: StateFlow<AppSettings>,
) {
    val context = LocalContext.current
    val settings by settingsFlow.collectAsState()
    var result by remember { mutableStateOf<LogExporter.Result?>(null) }
    var exporting by remember { mutableStateOf(false) }

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("诊断日志", style = MaterialTheme.typography.titleMedium)
            Text(
                "一键导出当前档位、Shizuku 状态、会话与最近应用日志，真机测试后可直接分享或 adb pull。",
                style = MaterialTheme.typography.bodySmall,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    enabled = !exporting,
                    onClick = {
                        exporting = true
                        val header = buildLogHeader(context, manager, session, settings)
                        Thread {
                            result = LogExporter.export(context.applicationContext, header)
                            exporting = false
                        }.start()
                    },
                ) { Text(if (exporting) "导出中…" else "导出日志") }

                result?.takeIf { it.ok }?.let { r ->
                    OutlinedButton(onClick = { shareLog(context, r.path) }) { Text("分享") }
                }
            }
            result?.let { r ->
                Text(
                    r.message,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (r.ok) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                )
                if (r.ok) {
                    Text(r.path, style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}

private fun buildLogHeader(
    context: Context,
    manager: PermissionManager,
    session: MappingSession,
    settings: AppSettings,
): String {
    val st = session.state.value
    val app = context.applicationContext as? GamepadMapperApp
    val cf = app?.crossfireSession
    return buildString {
        appendLine("tier         : ${manager.tier.value}")
        appendLine("shizukuState : ${manager.shizukuState.value}")
        appendLine("session      : running=${st.running} paused=${st.paused} profile=${st.profileName} bindings=${st.bindingCount}")
        appendLine("intercept    : state=${st.interceptState} device=${st.interceptDevice} reason=${st.interceptReason} keyCount=${st.interceptKeyCount}")
        appendLine("counters     : events=${st.eventCount} passedThrough=${st.passedThroughCount} swallowed=${st.swallowedCount} skipped=${st.pausedSkippedCount}")
        appendLine("passGuard    : echo=${st.suppressedEchoCount} rateLimited=${st.rateLimitedCount} stuckRepaired=${st.stuckKeyRepairedCount}")
        appendLine("crossfire    : state=${runCatching { cf?.state?.value }.getOrNull()} config=${runCatching { cf?.config?.value }.getOrNull()}")
        appendLine("settings     : $settings")
    }
}

private fun shareLog(context: Context, path: String) {
    runCatching {
        val uri = FileProvider.getUriForFile(context, context.packageName + ".fileprovider", File(path))
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(send, "分享诊断日志"))
    }
}


/**
 * 「手柄」卡片：自动识别当前连接的手柄与连接状态（不再写死机型）。
 *
 * 数据来自系统 `InputManager`：插上什么手柄就显示什么；用 `InputDeviceListener`
 * 监听插拔变化，拔掉立即显示「未检测到手柄」。
 */
@Composable
private fun GamepadCard() {
    val context = LocalContext.current
    var devices by remember { mutableStateOf(GamepadDetector.list(context)) }

    DisposableEffect(context) {
        val im = context.getSystemService(Context.INPUT_SERVICE) as? InputManager
        val listener = object : InputManager.InputDeviceListener {
            override fun onInputDeviceAdded(deviceId: Int) {
                devices = GamepadDetector.list(context)
            }

            override fun onInputDeviceRemoved(deviceId: Int) {
                devices = GamepadDetector.list(context)
            }

            override fun onInputDeviceChanged(deviceId: Int) {
                devices = GamepadDetector.list(context)
            }
        }
        runCatching { im?.registerInputDeviceListener(listener, null) }
        onDispose { runCatching { im?.unregisterInputDeviceListener(listener) } }
    }

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("手柄", style = MaterialTheme.typography.titleMedium)
                Text(
                    if (devices.isEmpty()) "未连接" else "已连接",
                    style = MaterialTheme.typography.bodySmall,
                    color = if (devices.isEmpty()) MaterialTheme.colorScheme.onSurfaceVariant
                    else MaterialTheme.colorScheme.primary,
                )
            }
            if (devices.isEmpty()) {
                Text("未检测到手柄", style = MaterialTheme.typography.bodyMedium)
                Text(
                    "请用 Type-C 线连接 GameSir X5 Lite（原生 HID，无需蓝牙配对）",
                    style = MaterialTheme.typography.bodySmall,
                )
            } else {
                devices.forEach { d ->
                    Text("● ${d.name}", style = MaterialTheme.typography.bodyMedium)
                    Text(
                        if (d.evdevPath != null) {
                            "已连接 · ${d.sourceLabel} · ${d.evdevPath}"
                        } else {
                            "已连接 · ${d.sourceLabel} · id=${d.id} · vendor=0x${Integer.toHexString(d.vendorId)} product=0x${Integer.toHexString(d.productId)}"
                        },
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        }
    }
}
