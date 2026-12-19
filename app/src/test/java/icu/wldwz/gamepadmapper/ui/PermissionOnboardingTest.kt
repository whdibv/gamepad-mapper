package icu.wldwz.gamepadmapper.ui

import icu.wldwz.gamepadmapper.settings.AppSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 首次启动权限引导纯逻辑测试。
 *
 * 钉死的边界：只弹一次（完成标记持久化在 AppSettings）、通知项只在 Android 13+ 出现、
 * 「全部开启」最多跳一次悬浮窗设置、拒绝授权不阻塞主流程（仅剩提示，不反复弹）。
 */
class PermissionOnboardingTest {

    @Test
    fun `onboarding shows only before it is marked done`() {
        assertTrue("默认配置应弹引导", shouldShowPermissionOnboarding(AppSettings()))
        assertFalse(
            "完成标记为 true 后不再弹",
            shouldShowPermissionOnboarding(AppSettings(permissionOnboardingDone = true)),
        )
    }

    @Test
    fun `android 13 and above shows notification overlay and shizuku`() {
        assertEquals(
            listOf(
                PermissionOnboardingItem.NOTIFICATION,
                PermissionOnboardingItem.OVERLAY,
                PermissionOnboardingItem.SHIZUKU,
            ),
            permissionItemsForSdk(33),
        )
        assertEquals("Android 14 同样三项", permissionItemsForSdk(33), permissionItemsForSdk(34))
    }

    @Test
    fun `android 12 and below hides notification item`() {
        assertEquals(
            listOf(PermissionOnboardingItem.OVERLAY, PermissionOnboardingItem.SHIZUKU),
            permissionItemsForSdk(32),
        )
        assertEquals(
            listOf(PermissionOnboardingItem.OVERLAY, PermissionOnboardingItem.SHIZUKU),
            permissionItemsForSdk(30),
        )
    }

    @Test
    fun `notification is requested first only on android 13 plus when not granted`() {
        assertTrue(shouldRequestNotificationFirst(33, notificationsGranted = false))
        assertTrue(shouldRequestNotificationFirst(34, notificationsGranted = false))
        assertFalse(shouldRequestNotificationFirst(33, notificationsGranted = true))
        assertFalse(
            "Android 12 及以下无运行时通知权限，不请求",
            shouldRequestNotificationFirst(32, notificationsGranted = false),
        )
    }

    @Test
    fun `overlay settings jump happens at most once`() {
        assertTrue(shouldJumpToOverlaySettings(overlayGranted = false, overlayAlreadyRequested = false))
        assertFalse(
            "本次引导已跳过悬浮窗设置，不再重复跳",
            shouldJumpToOverlaySettings(overlayGranted = false, overlayAlreadyRequested = true),
        )
        assertFalse(
            "已授权无需跳设置",
            shouldJumpToOverlaySettings(overlayGranted = true, overlayAlreadyRequested = false),
        )
    }

    @Test
    fun `pending grants decide primary button`() {
        // Android 13：通知与悬浮窗任一未授权 → 仍有可申请项（主按钮「全部开启」）
        assertTrue(hasPendingPermissionGrants(33, notificationsGranted = false, overlayGranted = false))
        assertTrue(hasPendingPermissionGrants(33, notificationsGranted = false, overlayGranted = true))
        assertTrue(hasPendingPermissionGrants(33, notificationsGranted = true, overlayGranted = false))
        assertFalse(
            "两项都已授权 → 主按钮「完成」",
            hasPendingPermissionGrants(33, notificationsGranted = true, overlayGranted = true),
        )
        // Android 12：通知项不显示，只看悬浮窗
        assertTrue(hasPendingPermissionGrants(32, notificationsGranted = false, overlayGranted = false))
        assertFalse(hasPendingPermissionGrants(32, notificationsGranted = false, overlayGranted = true))
    }

    @Test
    fun `notification hint shows only on android 13 plus when not granted`() {
        assertTrue(
            "Android 13+ 未授权 → 状态页显示补开提示",
            shouldShowNotificationPermissionHint(33, granted = false),
        )
        assertTrue(shouldShowNotificationPermissionHint(34, granted = false))
        assertFalse(
            "已授权不占版面",
            shouldShowNotificationPermissionHint(33, granted = true),
        )
        assertFalse(
            "Android 12 及以下系统自动授予，不显示提示",
            shouldShowNotificationPermissionHint(32, granted = false),
        )
        assertFalse(shouldShowNotificationPermissionHint(30, granted = false))
    }
}
