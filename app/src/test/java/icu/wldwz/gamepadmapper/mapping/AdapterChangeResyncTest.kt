package icu.wldwz.gamepadmapper.mapping

import android.content.Context
import android.view.KeyEvent
import icu.wldwz.gamepadmapper.intercept.EvdevDeviceScanner
import icu.wldwz.gamepadmapper.intercept.GrabController
import icu.wldwz.gamepadmapper.intercept.InterceptState
import icu.wldwz.gamepadmapper.permission.AdapterFactory
import icu.wldwz.gamepadmapper.permission.EnvironmentProbe
import icu.wldwz.gamepadmapper.permission.ExclusiveGrabber
import icu.wldwz.gamepadmapper.permission.GrabResult
import icu.wldwz.gamepadmapper.permission.KeyListenerHandle
import icu.wldwz.gamepadmapper.permission.PermissionAdapter
import icu.wldwz.gamepadmapper.permission.PermissionManager
import icu.wldwz.gamepadmapper.permission.PermissionTier
import icu.wldwz.gamepadmapper.permission.ShizukuState
import io.mockk.every
import io.mockk.mockk
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * 权限适配器被替换后的自动重新独占回归测试（0.1.4）。
 *
 * K40 实测：点「重新探测」→ `PermissionManager.detect()` 无条件 `releaseCurrent()` →
 * `ShizukuAdapter.release()` → `stopExclusive()` 把正在生效的独占拆掉；新适配器不继承独占，
 * 会话却仍停在「本地 ACTIVE」的假象里 → `isGrabbing=false` → B 键落到 IGNORED →
 * 系统收到物理 B → MIUI 翻成返回键。
 *
 * 本类把 `PermissionManager`（真实）→ `onAdapterReplaced` → `MappingSession.onPermissionAdapterChanged`
 * → `GrabController.sync` → 新适配器 `startExclusive` 这条恢复链路整条串起来。
 */
class AdapterChangeResyncTest {

    private lateinit var tempDir: File
    private lateinit var probe: FakeProbe
    private lateinit var factory: FakeFactory
    private lateinit var manager: PermissionManager
    private lateinit var grab: GrabController

    /** 与 `GrabControllerTest` 同款：一台名字像手柄、位图也像手柄的设备。 */
    private val procFixture = """
        N: Name="Xiaomi Joystick"
        H: Handlers=mouse1 event5 
        B: KEY=f00000000 0 0 200000000 7fff0000000103ff 0 0 0 0
    """.trimIndent()

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("gpm-adapter-change").toFile()
        probe = FakeProbe()
        factory = FakeFactory()
        val context = mockk<Context>(relaxed = true)
        every { context.filesDir } returns tempDir
        manager = PermissionManager(context, probe, factory)
        grab = GrabController(
            adapterProvider = { manager.current },
            scanner = EvdevDeviceScanner { cmd ->
                if (cmd == "cat /proc/bus/input/devices") procFixture else ""
            },
            onEvent = {},
        )
    }

    @After
    fun tearDown() {
        tempDir.deleteRecursively()
    }

    private fun newSession(): MappingSession {
        val context = mockk<Context>(relaxed = true)
        every { context.filesDir } returns tempDir
        return MappingSession(
            profileStore = ProfileStore(context),
            permissionManager = manager,
            screenSize = { 1080 to 1920 },
            grabController = grab,
        )
    }

    @Test
    fun `adapter replacement during running session re-grabs automatically`() {
        probe.state = ShizukuState.READY
        manager.detect()
        val first = factory.created.single()

        val session = newSession()
        manager.onAdapterReplaced = { session.onPermissionAdapterChanged() }

        assertTrue(session.start())
        await("首次独占生效") { grab.state.value == InterceptState.ACTIVE && grab.isGrabbing }
        assertEquals("/dev/input/event5", first.startedPath)

        // 模拟「重新探测」发现旧适配器不可用 → detect() 重建适配器（旧适配器 release → ungrab）
        first.available = false
        manager.detect()

        assertTrue("旧适配器必须被 release", first.released)
        assertTrue("旧适配器必须 stopExclusive", first.stopCount >= 1)
        assertEquals("必须创建了新适配器", 2, factory.created.size)
        val second = factory.created.last()
        assertTrue("新适配器应是另一个实例", second !== first)

        await("新适配器自动重新独占") { grab.state.value == InterceptState.ACTIVE && grab.isGrabbing }
        assertEquals("/dev/input/event5", second.startedPath)

        session.stop()
    }

    @Test
    fun `adapter change does not grab when session is not running`() {
        probe.state = ShizukuState.READY
        manager.detect()
        val first = factory.created.single()

        val session = newSession()
        manager.onAdapterReplaced = { session.onPermissionAdapterChanged() }

        first.available = false
        manager.detect()

        assertEquals(2, factory.created.size)
        val second = factory.created.last()
        Thread.sleep(200)
        assertFalse("会话未运行：不得发起独占", grab.isGrabbing)
        assertNull("会话未运行：新适配器不应被 startExclusive", second.startedPath)
        assertFalse("旧适配器已失去独占", first.exclusiveActive)
        assertEquals(InterceptState.IDLE, grab.state.value)
    }

    private fun await(what: String, timeoutMs: Long = 5_000, cond: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (cond()) return
            Thread.sleep(5)
        }
        throw AssertionError("等待超时：$what")
    }

    private class FakeProbe : EnvironmentProbe() {
        var state: ShizukuState = ShizukuState.NOT_RUNNING
        var su = false
        var a11y = false

        override fun shizukuState(): ShizukuState = state
        override fun isSuAvailable() = su
        override fun isAccessibilityEnabled(context: Context) = a11y
    }

    private class FakeFactory : AdapterFactory(mockk(relaxed = true)) {
        val created = mutableListOf<FakeGrabberAdapter>()

        override fun createShizuku(): PermissionAdapter = FakeGrabberAdapter().also { created += it }
        override fun createRoot(): PermissionAdapter = FakeGrabberAdapter().also { created += it }
        override fun createAccessibility(): PermissionAdapter = FakeGrabberAdapter().also { created += it }
    }

    /** 同时是 `PermissionAdapter` 与 `ExclusiveGrabber`：模拟 ShizukuAdapter 的独占能力。 */
    private class FakeGrabberAdapter : PermissionAdapter, ExclusiveGrabber {
        override val tier: PermissionTier = PermissionTier.SHIZUKU
        @Volatile var available = true
        @Volatile var released = false
        @Volatile var stopCount = 0
        @Volatile override var exclusiveActive = false
        @Volatile var startedPath: String? = null

        override fun isAvailable() = available
        override fun injectKeyEvent(event: KeyEvent) = true
        override fun injectMotionEvent(action: Int, x: Float, y: Float) = true
        override fun execShell(cmd: String): String? = null

        override fun registerKeyListener(callback: (KeyEvent) -> Unit): KeyListenerHandle =
            KeyListenerHandle { }

        override fun release() {
            released = true
            // 与 ShizukuAdapter.release() 一致：先真正 ungrab（stopExclusive）
            stopExclusive()
        }

        override fun startExclusive(devicePath: String): GrabResult {
            startedPath = devicePath
            exclusiveActive = true
            return GrabResult.SUCCESS
        }

        override fun stopExclusive() {
            stopCount++
            exclusiveActive = false
        }
    }
}
