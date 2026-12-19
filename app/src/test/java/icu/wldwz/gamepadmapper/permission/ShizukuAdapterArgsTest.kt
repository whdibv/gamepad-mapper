package icu.wldwz.gamepadmapper.permission

import android.content.Context
import android.os.Bundle
import androidx.test.core.app.ApplicationProvider
import icu.wldwz.gamepadmapper.BuildConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import rikka.shizuku.Shizuku

/**
 * Shizuku UserService 参数回归测试（T7-⑥b 设备实测抓到的第二个断点）。
 *
 * 真机现象：授权弹窗点「始终允许」、tier=SHIZUKU 也切了，但 bindUserService 报
 * `NullPointerException: process name suffix must not be null`（Shizuku 13.x
 * `UserServiceArgs.forAdd` 对 daemon UserService 强制要求 processNameSuffix）。
 * 本测试钉住：
 * 1. `userServiceArgs()` 带 processNameSuffix；
 * 2. 真实走一遍 `forAdd()` 不再 NPE 且 Bundle 里带进程名；
 * 3. 每次调用生成的 args（bind 与 unbind 各拿一份）tag / 后缀一致 ——
 *    Shizuku 以 tag 作为连接缓存键，两处必须同参。
 * 4. **version 必须随发版变化**（绑 [BuildConfig.VERSION_CODE]）：daemon UserService 进程
 *    生命周期长于 App，升级安装不会杀掉它；version 不变 Shizuku 就复用旧进程跑旧代码
 *    （0.1.5 的十字键 HAT 翻译因此没生效，K40 实测；Shizuku-API issue #89）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ShizukuAdapterArgsTest {

    @Test
    fun `userServiceArgs carries processNameSuffix and survives forAdd`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val adapter = ShizukuAdapter(context)
        try {
            val args = invokeUserServiceArgs(adapter)

            // 1) 字段直接断言：processNameSuffix 非空
            val suffixField = Shizuku.UserServiceArgs::class.java.getDeclaredField("processName")
            suffixField.isAccessible = true
            assertEquals("gpm", suffixField.get(args))

            // 2) 真实调用 forAdd()：修复前此处抛 NPE（process name suffix must not be null）
            val forAdd = Shizuku.UserServiceArgs::class.java.getDeclaredMethod("forAdd")
            forAdd.isAccessible = true
            val bundle = forAdd.invoke(args) as? Bundle
            assertNotNull("forAdd() 必须返回 Bundle", bundle)
            assertEquals("gpm", bundle!!.getString("shizuku:user-service-arg-process-name"))
            assertEquals(
                "version 必须随发版变化（绑 BuildConfig.VERSION_CODE），否则 Shizuku 复用旧 UserService 跑旧代码",
                BuildConfig.VERSION_CODE,
                bundle.getInt("shizuku:user-service-arg-version-code"),
            )
            assertTrue(
                "version 必须是正数（Shizuku 以 version 变化判定需要重建 UserService）",
                bundle.getInt("shizuku:user-service-arg-version-code") > 0,
            )

            // 3) bind / unbind 各自调一次 userServiceArgs()：tag 与后缀必须一致
            val unbindArgs = invokeUserServiceArgs(adapter)
            val tagField = Shizuku.UserServiceArgs::class.java.getDeclaredField("tag")
            tagField.isAccessible = true
            assertEquals("gpm-injector", tagField.get(args))
            assertEquals(tagField.get(args), tagField.get(unbindArgs))
            assertEquals(suffixField.get(args), suffixField.get(unbindArgs))
        } finally {
            adapter.release()
        }
    }

    private fun invokeUserServiceArgs(adapter: ShizukuAdapter): Shizuku.UserServiceArgs {
        val method = ShizukuAdapter::class.java.getDeclaredMethod("userServiceArgs")
        method.isAccessible = true
        return method.invoke(adapter) as Shizuku.UserServiceArgs
    }
}
