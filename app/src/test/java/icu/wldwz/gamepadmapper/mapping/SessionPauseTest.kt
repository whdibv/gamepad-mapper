package icu.wldwz.gamepadmapper.mapping

import android.content.Context
import android.view.KeyEvent
import icu.wldwz.gamepadmapper.intercept.GrabController
import icu.wldwz.gamepadmapper.intercept.EvdevDeviceScanner
import icu.wldwz.gamepadmapper.permission.AdapterFactory
import icu.wldwz.gamepadmapper.permission.EnvironmentProbe
import icu.wldwz.gamepadmapper.permission.KeyListenerHandle
import icu.wldwz.gamepadmapper.permission.PermissionAdapter
import icu.wldwz.gamepadmapper.permission.PermissionManager
import icu.wldwz.gamepadmapper.permission.PermissionTier
import icu.wldwz.gamepadmapper.protocol.ActionType
import icu.wldwz.gamepadmapper.protocol.KeyBinding
import icu.wldwz.gamepadmapper.protocol.MappingProfile
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 暂停状态机测试（T5 规格二.2/二.3）。
 *
 * 用 Robolectric 跑**真实** [MappingSession]（含真实的注入执行器与拦截路由）：
 * - 暂停 = 只停注入（被映射键不转触摸）+ 计数 [MappingSession.SessionState.pausedSkippedCount]；
 * - 捕获、事件统计、互射转发照常；
 * - 与 stop/start 的交互：stop 清暂停标志、保留计数，start 归零计数。
 *
 * 用 HOLD 绑定保证注入时序完全同步（TAP 的 UP 走真实定时器，会让断言变得闪烁）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SessionPauseTest {

    private val keyCode = KeyEvent.KEYCODE_BUTTON_A

    private lateinit var context: Context
    private lateinit var profileStore: ProfileStore
    private var sessionUnderTest: MappingSession? = null

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
    }

    @After
    fun tearDown() {
        sessionUnderTest?.release()
        sessionUnderTest = null
    }

    // ------------------------------------------------------------ 核心语义

    @Test
    fun `pause skips mapped key injection and counts skipped events`() {
        val adapter = CountingAdapter()
        val session = newSession(adapter)
        assertTrue(session.start())

        feed(session, down = true)
        feed(session, down = false)
        assertEquals("暂停前 HOLD DOWN+UP 各注入一次触摸", 2, adapter.motionEvents)

        session.pause(PAUSE_REASON_SCREEN_OFF)
        assertTrue(session.state.value.paused)
        assertEquals(PAUSE_REASON_SCREEN_OFF, session.state.value.pausedReason)

        feed(session, down = true)
        feed(session, down = false)
        assertEquals("暂停期间不得执行注入", 2, adapter.motionEvents)
        assertEquals("DOWN 与 UP 各计一次跳过", 2, session.state.value.pausedSkippedCount)
    }

    @Test
    fun `resume continues injection and keeps the skip count`() {
        val adapter = CountingAdapter()
        val session = newSession(adapter)
        assertTrue(session.start())

        session.pause(PAUSE_REASON_SCREEN_OFF)
        feed(session, down = true)
        feed(session, down = false)
        assertEquals(2, session.state.value.pausedSkippedCount)

        session.resume()
        assertFalse(session.state.value.paused)
        assertNull(session.state.value.pausedReason)

        feed(session, down = true)
        feed(session, down = false)
        // 本用例暂停前没有注入（pause 紧跟 start），恢复后只有 DOWN+UP 各一次注入
        assertEquals("恢复后注入继续", 2, adapter.motionEvents)
        assertEquals("跳过计数不因恢复而清零（按会话统计）", 2, session.state.value.pausedSkippedCount)
    }

    @Test
    fun `event statistics keep counting while paused`() {
        val adapter = CountingAdapter()
        val session = newSession(adapter)
        assertTrue(session.start())
        val before = session.state.value.eventCount

        session.pause(PAUSE_REASON_SCREEN_OFF)
        feed(session, down = true)

        assertEquals("捕获与事件统计照常", before + 1, session.state.value.eventCount)
    }

    @Test
    fun `crossfire forwarding continues while paused`() {
        val adapter = CountingAdapter()
        val session = newSession(adapter)
        val forwarded = mutableListOf<Pair<Int, Boolean>>()
        session.setCrossfireSink { code, down -> forwarded.add(code to down) }
        assertTrue(session.start())

        session.pause(PAUSE_REASON_SCREEN_OFF)
        feed(session, down = true)

        assertEquals("暂停期间互射转发照常（规格二.3）", listOf(keyCode to true), forwarded)
        assertEquals(0, adapter.motionEvents)
    }

    // ------------------------------------------------------------ 状态机边界

    @Test
    fun `pause is ignored when session is not running`() {
        val adapter = CountingAdapter()
        val session = newSession(adapter)

        session.pause(PAUSE_REASON_SCREEN_OFF)

        assertFalse("未运行时暂停是 no-op", session.state.value.paused)
        assertNull(session.state.value.pausedReason)
    }

    @Test
    fun `pause is idempotent but reason updates`() {
        val adapter = CountingAdapter()
        val session = newSession(adapter)
        assertTrue(session.start())

        session.pause(PAUSE_REASON_SCREEN_OFF)
        session.pause(PAUSE_REASON_SCREEN_OFF)
        assertTrue(session.state.value.paused)
        assertEquals(PAUSE_REASON_SCREEN_OFF, session.state.value.pausedReason)

        session.pause("手动")
        assertEquals("重复暂停允许更新原因", "手动", session.state.value.pausedReason)
    }

    @Test
    fun `resume without pause is a no-op`() {
        val adapter = CountingAdapter()
        val session = newSession(adapter)
        assertTrue(session.start())

        session.resume()

        assertFalse(session.state.value.paused)
        assertNull(session.state.value.pausedReason)
    }

    @Test
    fun `stop clears the paused flag but keeps the skip count until next start`() {
        val adapter = CountingAdapter()
        val session = newSession(adapter)
        assertTrue(session.start())

        session.pause(PAUSE_REASON_SCREEN_OFF)
        feed(session, down = true)
        assertEquals(1, session.state.value.pausedSkippedCount)

        session.stop()
        assertFalse("停止后不存在「暂停中」", session.state.value.paused)
        assertNull(session.state.value.pausedReason)
        assertEquals("计数按会话口径保留到下一次 start", 1, session.state.value.pausedSkippedCount)

        assertTrue(session.start())
        assertEquals("新一轮会话计数归零（D5 一致精神）", 0, session.state.value.pausedSkippedCount)
        assertFalse(session.state.value.paused)
    }

    // ------------------------------------------------------------ 方案切换联动（规格二.5）

    @Test
    fun `switching to pauseOnScreenOff=false profile releases screen-off pause`() {
        val adapter = CountingAdapter()
        val session = newSession(adapter)
        assertTrue(session.start())

        session.pause(PAUSE_REASON_SCREEN_OFF)
        assertTrue(session.state.value.paused)

        profileStore.saveProfile(
            profileStore.load().active!!.copy(pauseOnScreenOff = false),
        )
        session.onProfileChanged()

        assertFalse("新方案不要息屏暂停 → 立即解除", session.state.value.paused)
        assertNull(session.state.value.pausedReason)
    }

    @Test
    fun `screen-off pause persists when new profile still wants it`() {
        val adapter = CountingAdapter()
        val session = newSession(adapter)
        assertTrue(session.start())

        session.pause(PAUSE_REASON_SCREEN_OFF)
        assertTrue(session.state.value.paused)

        profileStore.saveProfile(
            profileStore.load().active!!.copy(pauseOnScreenOff = true),
        )
        session.onProfileChanged()

        assertTrue("新方案仍要求息屏暂停 → 保持暂停", session.state.value.paused)
    }

    // ------------------------------------------------------------ 装配与打桩

    private fun newSession(adapter: CountingAdapter): MappingSession {
        profileStore = ProfileStore(context, "profiles-pause-${System.nanoTime()}.json")
        profileStore.saveProfile(
            MappingProfile(
                id = "p1",
                name = "测试方案",
                bindings = listOf(
                    KeyBinding(keyCode = keyCode, action = ActionType.HOLD, x = 0.5f, y = 0.5f),
                ),
            ),
        )
        val manager = PermissionManager(context, FakeProbe(), FakeFactory(adapter))
        manager.detect()
        val session = MappingSession(
            profileStore = profileStore,
            permissionManager = manager,
            screenSize = { 1000 to 2000 },
            grabController = GrabController(
                adapterProvider = { manager.current },
                // 扫描永远返回空：不触碰真实 evdev，独占链路自然降级为 IDLE
                scanner = EvdevDeviceScanner { null },
                onEvent = { },
            ),
        )
        sessionUnderTest = session
        return session
    }

    private fun feed(session: MappingSession, down: Boolean) {
        val event = KeyEvent(
            if (down) KeyEvent.ACTION_DOWN else KeyEvent.ACTION_UP,
            keyCode,
        )
        session.dispatchCapturedKeyAndWait(event)
    }

    private class CountingAdapter : PermissionAdapter {
        override val tier: PermissionTier = PermissionTier.ROOT
        var motionEvents = 0
        var keyEvents = 0

        override fun isAvailable(): Boolean = true

        override fun injectKeyEvent(event: KeyEvent): Boolean {
            keyEvents++
            return true
        }

        override fun injectMotionEvent(action: Int, x: Float, y: Float): Boolean {
            motionEvents++
            return true
        }

        override fun execShell(cmd: String): String? = null

        override fun registerKeyListener(callback: (KeyEvent) -> Unit): KeyListenerHandle =
            KeyListenerHandle { }

        override fun release() = Unit
    }

    private class FakeProbe : EnvironmentProbe() {
        override fun isShizukuAvailable(): Boolean = false
        override fun isSuAvailable(): Boolean = true
        override fun isAccessibilityEnabled(context: Context): Boolean = false
    }

    private class FakeFactory(private val adapter: PermissionAdapter) :
        AdapterFactory(ApplicationProvider.getApplicationContext()) {
        override fun createShizuku(): PermissionAdapter = adapter
        override fun createRoot(): PermissionAdapter = adapter
        override fun createAccessibility(): PermissionAdapter = adapter
    }
}
