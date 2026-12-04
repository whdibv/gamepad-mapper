package icu.wldwz.gamepadmapper.permission

import android.content.Context
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 权限档位探测测试（需求书 2.1 + 门禁④）。
 *
 * 覆盖三种实现各自的分支：Shizuku / Root(su) / 无障碍，
 * 以及优先级顺序 Shizuku > su > 无障碍 > 未授权。
 */
class PermissionManagerTest {

    private lateinit var probe: FakeProbe
    private lateinit var factory: FakeFactory
    private lateinit var manager: PermissionManager

    private val context = mockk<Context>(relaxed = true)

    @Before
    fun setUp() {
        probe = FakeProbe()
        factory = FakeFactory()
        manager = PermissionManager(context, probe, factory)
    }

    // ------------------------------------------------------------ 优先级

    @Test
    fun `shizuku wins over su and accessibility`() {
        probe.shizuku = true
        probe.su = true
        probe.a11y = true

        val tier = manager.detect()

        assertEquals(PermissionTier.SHIZUKU, tier)
        assertTrue(factory.shizukuCreated)
        assertFalse(factory.rootCreated)
        assertFalse(factory.a11yCreated)
    }

    @Test
    fun `su wins over accessibility when shizuku unavailable`() {
        probe.shizuku = false
        probe.su = true
        probe.a11y = true

        val tier = manager.detect()

        assertEquals(PermissionTier.ROOT, tier)
        assertTrue(factory.rootCreated)
        assertFalse(factory.shizukuCreated)
        assertFalse(factory.a11yCreated)
    }

    @Test
    fun `accessibility used when neither shizuku nor su`() {
        probe.shizuku = false
        probe.su = false
        probe.a11y = true

        val tier = manager.detect()

        assertEquals(PermissionTier.ACCESSIBILITY, tier)
        assertTrue(factory.a11yCreated)
    }

    @Test
    fun `none when nothing available`() {
        probe.shizuku = false
        probe.su = false
        probe.a11y = false

        val tier = manager.detect()

        assertEquals(PermissionTier.NONE, tier)
        assertNull(manager.current)
    }

    // ------------------------------------------------------------ 切换与释放

    @Test
    fun `re-detect releases previous adapter`() {
        probe.shizuku = true
        manager.detect()
        val first = factory.lastCreated!!

        probe.shizuku = false
        probe.su = true
        manager.detect()

        assertTrue("旧适配器必须 release", first.released)
        assertEquals(PermissionTier.ROOT, manager.tier.value)
    }

    @Test
    fun `refreshIfNeeded re-detects when adapter becomes unavailable`() {
        probe.shizuku = true
        manager.detect()
        val adapter = factory.lastCreated!!
        adapter.available = false

        probe.shizuku = false
        probe.su = true
        val tier = manager.refreshIfNeeded()

        assertEquals(PermissionTier.ROOT, tier)
    }

    @Test
    fun `refreshIfNeeded keeps tier when adapter still available`() {
        probe.shizuku = true
        manager.detect()
        val adapter = factory.lastCreated!!
        adapter.available = true

        assertEquals(PermissionTier.SHIZUKU, manager.refreshIfNeeded())
        assertEquals(1, factory.createCount)
    }

    // ------------------------------------------------------------ 档位元数据

    @Test
    fun `only shizuku and root can inject`() {
        assertTrue(PermissionTier.SHIZUKU.canInject)
        assertTrue(PermissionTier.ROOT.canInject)
        assertFalse(PermissionTier.ACCESSIBILITY.canInject)
        assertFalse(PermissionTier.NONE.canInject)
    }

    // ------------------------------------------------------------ 打桩

    private class FakeProbe : EnvironmentProbe() {
        var shizuku = false
        var su = false
        var a11y = false

        override fun isShizukuAvailable() = shizuku
        override fun isSuAvailable() = su
        override fun isAccessibilityEnabled(context: Context) = a11y
    }

    private class FakeFactory : AdapterFactory(mockk(relaxed = true)) {
        var shizukuCreated = false
        var rootCreated = false
        var a11yCreated = false
        var createCount = 0
        var lastCreated: FakeAdapter? = null

        override fun createShizuku(): PermissionAdapter {
            shizukuCreated = true; createCount++
            return FakeAdapter(PermissionTier.SHIZUKU).also { lastCreated = it }
        }

        override fun createRoot(): PermissionAdapter {
            rootCreated = true; createCount++
            return FakeAdapter(PermissionTier.ROOT).also { lastCreated = it }
        }

        override fun createAccessibility(): PermissionAdapter {
            a11yCreated = true; createCount++
            return FakeAdapter(PermissionTier.ACCESSIBILITY).also { lastCreated = it }
        }
    }

    private class FakeAdapter(override val tier: PermissionTier) : PermissionAdapter {
        var available = true
        var released = false

        override fun isAvailable() = available
        override fun injectKeyEvent(event: android.view.KeyEvent) = true
        override fun injectMotionEvent(action: Int, x: Float, y: Float) = true
        override fun execShell(cmd: String): String? = ""
        override fun registerKeyListener(callback: (android.view.KeyEvent) -> Unit) = KeyListenerHandle { }
        override fun release() { released = true }
    }
}
