package icu.wldwz.gamepadmapper.permission

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 门禁④ 分支覆盖索引：权限适配层的两条真实注入分支。
 *
 * ## su 分支（`su -c` / root 常驻进程）
 * - [RootAdapterTest]（用例前缀 `su 分支 - `）：`su -c id` 探测、降级 `input` 命令、
 *   常驻 socket 命令通道、独占（OP_GRAB / OP_UNGRAB / 卡键补 UP）、getevent 捕获、事件帧分发、release
 * - [RootInjectorMainTest]（用例前缀 `su 分支 - `）：常驻进程入口、命令循环、Injector 反射注入、
 *   Grabber 失败上报 / 释放 / 心跳看门狗
 * - [EvdevIoctlTest]：`EVIOCGRAB` 三种 ioctl 形状、errno → GrabResult、GrabbedDevice 释放、
 *   EvdevEventPump 事件解码（root 常驻进程与 Shizuku UserService 共用的内核层）
 *
 * ## Shizuku 分支（AIDL 注入 / shell 进程）
 * - [ShizukuAdapterTest]（用例前缀 `Shizuku 分支 - `）：AIDL 注入转发、独占、
 *   捕获与事件分发、授权回调（granted / denied / 非本请求码）、ServiceConnection 绑定/断开、release
 * - [IInputInjectorBinderTest]：`IInputInjector` / `IEventCallback` AIDL Stub/Proxy 往返
 * - [InputInjectorServiceTest]：shell 进程内 InputManager 反射注入与 `input` 命令降级、
 *   getevent 捕获、grabDevice 失败路径
 * - [ShizukuStateTest] / [PermissionManagerTest]：Shizuku 三态判定与档位优先级
 *
 * 两条分支都归属 [PermissionAdapter] 的不同 [PermissionTier] 实现，本用例额外钉住
 * tier 归属与「无 binder 时 Shizuku 档位不可用」的降级契约。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AdapterBranchCoverageTest {

    @Test
    fun `su 分支 - root adapter reports ROOT tier and is available with fake su`() {
        val adapter = RootAdapter { fakeProcess("uid=0(root) gid=0(root)\n") }

        assertEquals(PermissionTier.ROOT, adapter.tier)
        assertTrue(adapter.isAvailable())
        assertTrue(PermissionTier.ROOT.canInject)
    }

    @Test
    fun `Shizuku 分支 - shizuku adapter reports SHIZUKU tier and degrades without binder`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val adapter = ShizukuAdapter(context)
        try {
            assertEquals(PermissionTier.SHIZUKU, adapter.tier)
            assertFalse(adapter.isAvailable())
            assertFalse(adapter.requestAndBind(50))
        } finally {
            adapter.release()
        }
    }
}
