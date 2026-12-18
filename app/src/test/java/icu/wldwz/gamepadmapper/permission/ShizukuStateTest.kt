package icu.wldwz.gamepadmapper.permission

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Shizuku 三态判定纯函数测试（T7 门禁⑥）。
 *
 * 三态映射规则与静态 [rikka.shizuku.Shizuku] 调用解耦后，直接在 JVM 上覆盖：
 * binder 不在 / pre-v11 → NOT_RUNNING；已授权 → READY；在跑但未授权 → NEED_PERMISSION。
 */
class ShizukuStateTest {

    @Test
    fun `binder not alive is NOT_RUNNING`() {
        assertEquals(
            ShizukuState.NOT_RUNNING,
            classifyShizukuState(binderAlive = false, preV11 = false, permissionGranted = false),
        )
    }

    @Test
    fun `binder not alive stays NOT_RUNNING even if permission flag is true`() {
        assertEquals(
            ShizukuState.NOT_RUNNING,
            classifyShizukuState(binderAlive = false, preV11 = false, permissionGranted = true),
        )
    }

    @Test
    fun `pre v11 is NOT_RUNNING`() {
        assertEquals(
            ShizukuState.NOT_RUNNING,
            classifyShizukuState(binderAlive = true, preV11 = true, permissionGranted = false),
        )
    }

    @Test
    fun `pre v11 is NOT_RUNNING even when permission flag is true`() {
        assertEquals(
            ShizukuState.NOT_RUNNING,
            classifyShizukuState(binderAlive = true, preV11 = true, permissionGranted = true),
        )
    }

    @Test
    fun `alive without permission is NEED_PERMISSION`() {
        assertEquals(
            ShizukuState.NEED_PERMISSION,
            classifyShizukuState(binderAlive = true, preV11 = false, permissionGranted = false),
        )
    }

    @Test
    fun `alive and granted is READY`() {
        assertEquals(
            ShizukuState.READY,
            classifyShizukuState(binderAlive = true, preV11 = false, permissionGranted = true),
        )
    }
}
