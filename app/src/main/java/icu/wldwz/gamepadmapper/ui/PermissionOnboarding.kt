package icu.wldwz.gamepadmapper.ui

import icu.wldwz.gamepadmapper.settings.AppSettings

/**
 * 首次启动权限引导的纯逻辑（不依赖 Compose / Context，可直接单测）。
 *
 * 引导只在「从未完成过」时弹一次：是否完成由 [AppSettings.permissionOnboardingDone]
 * 持久化 —— 拒绝授权也算完成，不反复弹窗；降级路径由状态页 / 服务侧兜底。
 */
enum class PermissionOnboardingItem {
    /** Android 13+ 运行时通知权限（POST_NOTIFICATIONS）：前台服务常驻通知、映射 / 暂停状态提示。 */
    NOTIFICATION,

    /** 悬浮窗权限（SYSTEM_ALERT_WINDOW）：状态角标「运行 / 暂停」。 */
    OVERLAY,

    /** Shizuku 授权：纯提示项，不在本对话框内直接申请（状态页已有「申请 Shizuku 权限」入口）。 */
    SHIZUKU,
}

/** Android 13（TIRAMISU）起 POST_NOTIFICATIONS 才是运行时权限；12 及以下系统自动授予。 */
const val NOTIFICATION_RUNTIME_PERMISSION_SDK: Int = 33

/**
 * POST_NOTIFICATIONS 权限名字符串（API 33 引入）。
 * 直接写字符串常量而非 `Manifest.permission.POST_NOTIFICATIONS`：后者在 minSdk<33 下会触发
 * Lint `InlinedApi` 警告（实际就是编译期内联的常量，低版本无副作用）。
 */
const val PERMISSION_POST_NOTIFICATIONS: String = "android.permission.POST_NOTIFICATIONS"

/** 首次启动是否还要弹权限引导：仅在完成标记为 false 时弹一次。 */
fun shouldShowPermissionOnboarding(settings: AppSettings): Boolean =
    !settings.permissionOnboardingDone

/** 该 Android 版本应展示的权限项：通知只在 Android 13+ 出现，悬浮窗与 Shizuku 恒有。 */
fun permissionItemsForSdk(sdkInt: Int): List<PermissionOnboardingItem> = buildList {
    if (sdkInt >= NOTIFICATION_RUNTIME_PERMISSION_SDK) add(PermissionOnboardingItem.NOTIFICATION)
    add(PermissionOnboardingItem.OVERLAY)
    add(PermissionOnboardingItem.SHIZUKU)
}

/** 「全部开启」第一步：是否先请求通知权限（Android 13+ 且尚未授权）。 */
fun shouldRequestNotificationFirst(sdkInt: Int, notificationsGranted: Boolean): Boolean =
    sdkInt >= NOTIFICATION_RUNTIME_PERMISSION_SDK && !notificationsGranted

/**
 * 「全部开启」/ 通知结果回调后的第二步：是否跳悬浮窗系统设置页。
 * 未授权且本次引导尚未跳过时才跳 —— 最多跳一次，不循环弹系统页面。
 */
fun shouldJumpToOverlaySettings(overlayGranted: Boolean, overlayAlreadyRequested: Boolean): Boolean =
    !overlayGranted && !overlayAlreadyRequested

/** 是否还有可一键申请的权限项（决定主按钮是「全部开启」还是「完成」；Shizuku 为提示项不计入）。 */
fun hasPendingPermissionGrants(
    sdkInt: Int,
    notificationsGranted: Boolean,
    overlayGranted: Boolean,
): Boolean = shouldRequestNotificationFirst(sdkInt, notificationsGranted) || !overlayGranted

/**
 * 状态页是否显示「通知权限未授权」补开提示：
 * 仅 Android 13+ 且未授权时显示（12 及以下系统自动授予，无需提示；已授权不占版面）。
 *
 * 首次启动引导只弹一次：用户拒绝后前台服务仍可运行，但常驻通知不显示、
 * 也无法从通知栏停止监听 —— 必须给一个 App 内的显式补开入口。
 */
fun shouldShowNotificationPermissionHint(sdkInt: Int, granted: Boolean): Boolean =
    sdkInt >= NOTIFICATION_RUNTIME_PERMISSION_SDK && !granted
