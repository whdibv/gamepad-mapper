package icu.wldwz.gamepadmapper.ui

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver

/**
 * 首次启动权限引导对话框（只弹一次，完成标记持久化在 settings.json）。
 *
 * 逐项列出并解释用途，不阻塞主界面：
 * 1. 通知权限（Android 13+）：点「开启」走系统运行时授权弹窗；
 * 2. 悬浮窗权限：点「去设置」跳 `ACTION_MANAGE_OVERLAY_PERMISSION`（带包名 URI）；
 * 3. Shizuku：纯提示项，不在此直接申请（状态页已有入口）。
 *
 * 底部：「稍后再说」（或点外部 / 返回）与「全部开启 / 完成」都会把
 * `permissionOnboardingDone=true` 写回，之后不再弹。「全部开启」依次请求通知 →
 * 跳一次悬浮窗设置（最多跳一次），不循环弹多个系统页面。
 * 从系统设置返回后用 `Settings.canDrawOverlays` / `checkSelfPermission` 复查状态。
 *
 * @param onDone 引导结束回调（调用方负责把 `permissionOnboardingDone=true` 落盘）。
 */
@Composable
fun PermissionOnboardingDialog(onDone: () -> Unit) {
    val context = LocalContext.current
    val items = remember { permissionItemsForSdk(Build.VERSION.SDK_INT) }

    var notificationsGranted by remember { mutableStateOf(isNotificationGranted(context)) }
    var overlayGranted by remember { mutableStateOf(Settings.canDrawOverlays(context)) }
    // 本次引导是否已经跳过悬浮窗设置页（内存态 + 可跨重建保存）：最多跳一次。
    var overlayRequested by rememberSaveable { mutableStateOf(false) }
    // 「全部开启」先请求通知，结果回调里再决定是否跳悬浮窗设置。
    var pendingOverlayAfterNotification by rememberSaveable { mutableStateOf(false) }

    fun jumpToOverlaySettings() {
        runCatching {
            // 规格三.5：跳系统悬浮窗授权页并带上本包名
            context.startActivity(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:${context.packageName}"),
                ),
            )
        }.onFailure { /* 个别 ROM 不支持该 action：静默失败，不打断用户 */ }
    }

    // 用户从系统设置 / 权限弹窗返回时复查授权状态，状态不撒谎
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                notificationsGranted = isNotificationGranted(context)
                overlayGranted = Settings.canDrawOverlays(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val notificationLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        notificationsGranted = granted
        if (pendingOverlayAfterNotification) {
            pendingOverlayAfterNotification = false
            if (shouldJumpToOverlaySettings(overlayGranted, overlayRequested)) {
                overlayRequested = true
                jumpToOverlaySettings()
            }
            // 一键流程到此结束：之后不再弹引导（从设置页回来即使仍未授权也不重复弹）
            onDone()
        }
    }

    val pendingGrants = hasPendingPermissionGrants(
        sdkInt = Build.VERSION.SDK_INT,
        notificationsGranted = notificationsGranted,
        overlayGranted = overlayGranted,
    )

    fun grantAll() {
        if (shouldRequestNotificationFirst(Build.VERSION.SDK_INT, notificationsGranted)) {
            pendingOverlayAfterNotification = true
            notificationLauncher.launch(PERMISSION_POST_NOTIFICATIONS)
            return
        }
        if (shouldJumpToOverlaySettings(overlayGranted, overlayRequested)) {
            overlayRequested = true
            jumpToOverlaySettings()
        }
        onDone()
    }

    val requestNotification: () -> Unit = {
        notificationLauncher.launch(PERMISSION_POST_NOTIFICATIONS)
    }
    val openOverlaySettings: () -> Unit = {
        overlayRequested = true
        jumpToOverlaySettings()
    }

    AlertDialog(
        onDismissRequest = onDone,
        title = { Text("初次使用需要几个权限") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    "以下权限都只用于提示类功能，拒绝不影响映射注入；随时可在系统设置里补开。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                items.forEach { item ->
                    when (item) {
                        PermissionOnboardingItem.NOTIFICATION -> OnboardingItem(
                            title = "通知权限（Android 13+）",
                            description = "用于前台服务常驻通知、映射 / 暂停状态提示。",
                            status = if (notificationsGranted) "已授权" else "未授权",
                            statusOk = notificationsGranted,
                            actionLabel = if (notificationsGranted) null else "开启",
                            onAction = if (notificationsGranted) null else requestNotification,
                        )

                        PermissionOnboardingItem.OVERLAY -> OnboardingItem(
                            title = "悬浮窗权限",
                            description = "用于状态角标「运行 / 暂停」提示，纯展示不拦截触摸。",
                            status = if (overlayGranted) "已授权" else "未授权",
                            statusOk = overlayGranted,
                            actionLabel = if (overlayGranted) null else "去设置",
                            onAction = if (overlayGranted) null else openOverlaySettings,
                        )

                        PermissionOnboardingItem.SHIZUKU -> OnboardingItem(
                            title = "Shizuku（推荐在状态页申请）",
                            description = "实机推荐在 Shizuku 里授权；状态页有「申请 Shizuku 权限」按钮，本对话框不直接申请。",
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(onClick = { if (pendingGrants) grantAll() else onDone() }) {
                Text(if (pendingGrants) "全部开启" else "完成")
            }
        },
        dismissButton = {
            TextButton(onClick = onDone) { Text("稍后再说") }
        },
    )
}

/** 引导里单个权限项：标题 + 用途说明 +（可选）状态行与操作按钮。 */
@Composable
private fun OnboardingItem(
    title: String,
    description: String,
    status: String? = null,
    statusOk: Boolean = false,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(title, style = MaterialTheme.typography.titleSmall)
        Text(
            description,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (status != null) {
            Text(
                status,
                style = MaterialTheme.typography.bodySmall,
                color = if (statusOk) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
            )
        }
        if (actionLabel != null && onAction != null) {
            OutlinedButton(onClick = onAction) { Text(actionLabel) }
        }
    }
}

/**
 * POST_NOTIFICATIONS 权限名字符串（API 33 引入）。
 * 直接写字符串常量而非 `Manifest.permission.POST_NOTIFICATIONS`：后者在 minSdk<33 下会触发
 * Lint `InlinedApi` 警告（实际就是编译期内联的常量，低版本无副作用）。
 */
private const val PERMISSION_POST_NOTIFICATIONS = "android.permission.POST_NOTIFICATIONS"

/** Android 13+ 检查运行时通知权限；12 及以下无此运行时权限（视为已授予）。 */
private fun isNotificationGranted(context: Context): Boolean =
    Build.VERSION.SDK_INT < NOTIFICATION_RUNTIME_PERMISSION_SDK ||
        ContextCompat.checkSelfPermission(context, PERMISSION_POST_NOTIFICATIONS) ==
        PackageManager.PERMISSION_GRANTED
