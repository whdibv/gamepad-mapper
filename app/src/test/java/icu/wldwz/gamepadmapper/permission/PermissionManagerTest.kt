package icu.wldwz.gamepadmapper.permission

import android.content.Context
import android.view.KeyEvent
import io.mockk.mockk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * 权限档位探测测试（需求书 2.1 + 门禁④）。
 *
 * 覆盖三种实现各自的分支：Shizuku / Root(su) / 无障碍，
 * 以及优先级顺序 Shizuku > su > 无障碍 > 未授权。
 * T7 门禁⑥：Shizuku 三态（NOT_RUNNING / NEED_PERMISSION / READY）与授权申请链路。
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

    // ── 优先级 ──

    @Test
    fun `shizuku wins over su and accessibility`() {
        probe.state = ShizukuState.READY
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
        probe.state = ShizukuState.NOT_RUNNING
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
        probe.state = ShizukuState.NOT_RUNNING
        probe.su = false
        probe.a11y = true

        val tier = manager.detect()

        assertEquals(PermissionTier.ACCESSIBILITY, tier)
        assertTrue(factory.a11yCreated)
    }

    @Test
    fun `none when nothing available`() {
        probe.state = ShizukuState.NOT_RUNNING
        probe.su = false
        probe.a11y = false

        val tier = manager.detect()

        assertEquals(PermissionTier.NONE, tier)
        assertNull(manager.current)
    }

    // ── 切换与释放 ──

    @Test
    fun `re-detect releases previous adapter`() {
        probe.state = ShizukuState.READY
        manager.detect()
        val first = factory.lastCreated!!

        probe.state = ShizukuState.NOT_RUNNING
        probe.su = true
        manager.detect()

        assertTrue("旧适配器必须 release", first.released)
        assertEquals(PermissionTier.ROOT, manager.tier.value)
    }

    @Test
    fun `refreshIfNeeded re-detects when adapter becomes unavailable`() {
        probe.state = ShizukuState.READY
        manager.detect()
        val adapter = factory.lastCreated!!
        adapter.available = false

        probe.state = ShizukuState.NOT_RUNNING
        probe.su = true
        val tier = manager.refreshIfNeeded()

        assertEquals(PermissionTier.ROOT, tier)
    }

    @Test
    fun `refreshIfNeeded keeps tier when adapter still available`() {
        probe.state = ShizukuState.READY
        manager.detect()
        val adapter = factory.lastCreated!!
        adapter.available = true

        assertEquals(PermissionTier.SHIZUKU, manager.refreshIfNeeded())
        assertEquals(1, factory.createCount)
    }

    // ── 0.1.4：重新探测不拆正在生效的独占 ──

    @Test
    fun `re-detect keeps existing adapter when tier is unchanged and adapter is available`() {
        probe.state = ShizukuState.READY
        manager.detect()
        val first = manager.current!!
        var replaced = 0
        manager.onAdapterReplaced = { replaced++ }

        val tier = manager.detect()

        assertEquals(PermissionTier.SHIZUKU, tier)
        assertSame("同档位且适配器可用：必须保留原适配器，不重建", first, manager.current)
        assertEquals("不应再 create 新适配器", 1, factory.createCount)
        assertFalse("绝不能 release 正在生效的适配器（release 会 ungrab）", (first as FakeAdapter).released)
        assertEquals("保留分支不触发 onAdapterReplaced", 0, replaced)
    }

    @Test
    fun `re-detect rebuilds and notifies when adapter became unavailable`() {
        probe.state = ShizukuState.READY
        manager.detect()
        val first = factory.lastCreated!!
        var replaced = 0
        manager.onAdapterReplaced = { replaced++ }

        first.available = false
        manager.detect()

        assertTrue("不可用的旧适配器必须 release", first.released)
        assertTrue("必须换成新实例", manager.current != null && manager.current !== first)
        assertEquals(2, factory.createCount)
        assertEquals("适配器被替换必须通知上层重新 sync", 1, replaced)
    }

    @Test
    fun `tier switch notifies adapter replacement exactly once`() {
        probe.state = ShizukuState.READY
        manager.detect()
        var replaced = 0
        manager.onAdapterReplaced = { replaced++ }

        probe.state = ShizukuState.NOT_RUNNING
        probe.su = true
        manager.detect()

        assertEquals(PermissionTier.ROOT, manager.tier.value)
        assertEquals("档位切换只触发一次 onAdapterReplaced", 1, replaced)
    }

    // ── 档位元数据 ──

    @Test
    fun `only shizuku and root can inject`() {
        assertTrue(PermissionTier.SHIZUKU.canInject)
        assertTrue(PermissionTier.ROOT.canInject)
        assertFalse(PermissionTier.ACCESSIBILITY.canInject)
        assertFalse(PermissionTier.NONE.canInject)
    }

    // ── Shizuku 三态与授权申请（T7 门禁⑥） ──

    @Test
    fun `shizuku NEED_PERMISSION does not select SHIZUKU tier`() {
        probe.state = ShizukuState.NEED_PERMISSION
        probe.su = true

        val tier = manager.detect()

        assertEquals(PermissionTier.ROOT, tier)
        assertEquals(ShizukuState.NEED_PERMISSION, manager.shizukuState.value)
        assertFalse("未授权不能建 SHIZUKU 适配器", factory.shizukuCreated)
    }

    @Test
    fun `shizuku READY selects SHIZUKU and wins over su`() {
        probe.state = ShizukuState.READY
        probe.su = true

        assertEquals(PermissionTier.SHIZUKU, manager.detect())
        assertEquals(ShizukuState.READY, manager.shizukuState.value)
        assertTrue(factory.shizukuCreated)
    }

    @Test
    fun `shizuku NOT_RUNNING is exposed on state flow`() {
        probe.state = ShizukuState.NOT_RUNNING

        manager.detect()

        assertEquals(ShizukuState.NOT_RUNNING, manager.shizukuState.value)
    }

    @Test
    fun `requestShizukuPermission calls requestAndBind when NEED_PERMISSION`() {
        probe.state = ShizukuState.NEED_PERMISSION
        manager.detect()

        manager.requestShizukuPermission()

        await("requester.requestAndBind 被调用") { factory.requester?.requestCount == 1 }
        assertEquals(1, factory.requesterCreateCount)
        assertEquals(ShizukuState.NEED_PERMISSION, manager.shizukuState.value)
    }

    @Test
    fun `requestShizukuPermission is ignored when not NEED_PERMISSION`() {
        probe.state = ShizukuState.NOT_RUNNING
        manager.detect()

        manager.requestShizukuPermission()

        assertEquals(0, factory.requesterCreateCount)
        assertNull(factory.requester)
    }

    @Test
    fun `duplicate request is ignored while dialog is pending`() {
        probe.state = ShizukuState.NEED_PERMISSION
        manager.detect()
        manager.requestShizukuPermission()
        await("首次申请发出") { factory.requester?.requestCount == 1 }

        manager.requestShizukuPermission()

        assertEquals("弹窗期间的重复点击不能再次 requestAndBind", 1, factory.requester?.requestCount)
        assertEquals(1, factory.requesterCreateCount)
    }

    @Test
    fun `grant callback re-detects and switches tier to SHIZUKU reusing bound requester`() {
        probe.state = ShizukuState.NEED_PERMISSION
        probe.su = true
        assertEquals(PermissionTier.ROOT, manager.detect())

        manager.requestShizukuPermission()
        await("发起授权申请") { factory.requester?.requestCount == 1 }
        val requester = factory.requester!!

        // 用户在系统弹窗点「允许」：ShizukuAdapter bind 完成后回调
        probe.state = ShizukuState.READY
        requester.grant()

        await("授权成功后 tier 变为 SHIZUKU") { manager.tier.value == PermissionTier.SHIZUKU }
        assertEquals(ShizukuState.READY, manager.shizukuState.value)
        assertSame("必须复用已 bound 的申请器，不新建第二个实例", requester, manager.current)
        assertEquals(1, factory.requesterCreateCount)
        assertFalse("复用时不应再 createShizuku", factory.shizukuCreated)
    }

    @Test
    fun `grant callback with failed bind falls back to fresh adapter`() {
        probe.state = ShizukuState.NEED_PERMISSION
        manager.detect()
        manager.requestShizukuPermission()
        await("发起授权申请") { factory.requester?.requestCount == 1 }
        val requester = factory.requester!!

        // 权限允许了，但 UserService 没绑上（isAvailable=false）
        probe.state = ShizukuState.READY
        requester.grant(bound = false)

        await("授权成功后 tier 变为 SHIZUKU") { manager.tier.value == PermissionTier.SHIZUKU }
        assertTrue("绑定失败的旧申请器必须释放（摘监听器）", requester.released)
        assertTrue(factory.shizukuCreated)
        assertTrue(manager.current != null && manager.current !== requester)
    }

    @Test
    fun `denied callback keeps tier and allows immediate retry`() {
        probe.state = ShizukuState.NEED_PERMISSION
        probe.su = true
        assertEquals(PermissionTier.ROOT, manager.detect())
        manager.requestShizukuPermission()
        await("发起授权申请") { factory.requester?.requestCount == 1 }
        val requester = factory.requester!!

        // 用户点「拒绝」：清守卫、不切档位
        requester.deny()
        assertEquals(PermissionTier.ROOT, manager.tier.value)

        // 立刻重试必须能再次走到 requestAndBind（不卡死、不新建 requester）
        manager.requestShizukuPermission()
        await("拒绝后可立即重试") { requester.requestCount == 2 }
        assertEquals(1, factory.requesterCreateCount)
    }

    @Test
    fun `stale NEED_PERMISSION state re-detects instead of requesting`() {
        probe.state = ShizukuState.NEED_PERMISSION
        manager.detect()

        // 状态过期：权限已在别处授予
        probe.state = ShizukuState.READY
        manager.requestShizukuPermission()

        await("直接切到 SHIZUKU") { manager.tier.value == PermissionTier.SHIZUKU }
        assertEquals(0, factory.requesterCreateCount)
        assertTrue(factory.shizukuCreated)
    }

    private fun await(what: String, timeoutMs: Long = 3000, cond: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (cond()) return
            Thread.sleep(5)
        }
        throw AssertionError("等待超时：$what")
    }

    // ── 打桩 ──

    private class FakeProbe : EnvironmentProbe() {
        var state: ShizukuState = ShizukuState.NOT_RUNNING
        var su = false
        var a11y = false

        override fun shizukuState(): ShizukuState = state
        override fun isSuAvailable() = su
        override fun isAccessibilityEnabled(context: Context) = a11y
    }

    private class FakeFactory : AdapterFactory(mockk(relaxed = true)) {
        var shizukuCreated = false
        var rootCreated = false
        var a11yCreated = false
        var createCount = 0
        var lastCreated: FakeAdapter? = null
        var requester: FakeRequester? = null
        var requesterCreateCount = 0

        override fun createShizuku(): PermissionAdapter {
            shizukuCreated = true; createCount++
            return FakeAdapter(PermissionTier.SHIZUKU).also { lastCreated = it }
        }

        override fun createShizukuRequester(
            onPermissionResult: (Boolean) -> Unit,
        ): ShizukuPermissionRequester {
            requesterCreateCount++
            return FakeRequester().also {
                it.onPermissionResult = onPermissionResult
                requester = it
            }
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
        override fun injectKeyEvent(event: KeyEvent) = true
        override fun injectMotionEvent(action: Int, x: Float, y: Float) = true
        override fun execShell(cmd: String): String? = ""
        override fun registerKeyListener(callback: (KeyEvent) -> Unit) = KeyListenerHandle { }
        override fun release() { released = true }
    }

    /** 同时是 [PermissionAdapter] 的授权申请通道：模拟 [ShizukuAdapter] 的双重身份。 */
    private class FakeRequester : PermissionAdapter, ShizukuPermissionRequester {
        override val tier: PermissionTier = PermissionTier.SHIZUKU
        var available = false
        var released = false
        var requestCount = 0
        var onPermissionResult: ((Boolean) -> Unit)? = null

        override fun isAvailable() = available
        override fun injectKeyEvent(event: KeyEvent) = true
        override fun injectMotionEvent(action: Int, x: Float, y: Float) = true
        override fun execShell(cmd: String): String? = ""
        override fun registerKeyListener(callback: (KeyEvent) -> Unit) = KeyListenerHandle { }
        override fun release() { released = true }

        override fun requestAndBind(timeoutMs: Long): Boolean {
            requestCount++
            return false // 未授权：弹窗已发起，结果走回调
        }

        /** 模拟用户在弹窗点「允许」：bind 结果可指定，并回调授权结果。 */
        fun grant(bound: Boolean = true) {
            available = bound
            onPermissionResult?.invoke(true)
        }

        /** 模拟用户在弹窗点「拒绝」。 */
        fun deny() {
            onPermissionResult?.invoke(false)
        }
    }
}
