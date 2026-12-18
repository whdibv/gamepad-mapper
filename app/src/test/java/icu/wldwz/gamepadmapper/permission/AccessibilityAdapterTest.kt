package icu.wldwz.gamepadmapper.permission

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.view.KeyEvent
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAccessibilityService

/**
 * 无障碍兜底档位测试（门禁④）。
 *
 * 覆盖 [AccessibilityAdapter] 与宿主 [GamepadAccessibilityService]：
 * 全局动作映射、手势注入、按键捕获/消费决策、服务连接/销毁的全局槽清理。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class AccessibilityAdapterTest {

    private lateinit var controller: ServiceController<GamepadAccessibilityService>
    private lateinit var service: GamepadAccessibilityService
    private lateinit var shadow: ShadowAccessibilityService
    private lateinit var adapter: AccessibilityAdapter

    @Before
    fun setUp() {
        GamepadAccessibilityService.keyCallback = null
        GamepadAccessibilityService.consumeDecider = null
        AccessibilityServiceHolder.service = null
        controller = Robolectric.buildService(GamepadAccessibilityService::class.java).create()
        service = controller.get()
        shadow = Shadows.shadowOf(service)
        callOnServiceConnected()
        adapter = AccessibilityAdapter(service)
    }

    @After
    fun tearDown() {
        runCatching { adapter.release() }
        runCatching { controller.destroy() }
        GamepadAccessibilityService.keyCallback = null
        GamepadAccessibilityService.consumeDecider = null
        AccessibilityServiceHolder.service = null
    }

    private fun callOnServiceConnected() {
        val method = GamepadAccessibilityService::class.java.getDeclaredMethod("onServiceConnected")
        method.isAccessible = true
        method.invoke(service)
    }

    private fun dispatchKey(event: KeyEvent): Boolean {
        val method = GamepadAccessibilityService::class.java.getDeclaredMethod(
            "onKeyEvent",
            KeyEvent::class.java,
        )
        method.isAccessible = true
        return method.invoke(service, event) as Boolean
    }

    // ── 基础属性 ──

    @Test
    fun `tier is ACCESSIBILITY and always available`() {
        assertEquals(PermissionTier.ACCESSIBILITY, adapter.tier)
        assertTrue(adapter.isAvailable())
        assertFalse(PermissionTier.ACCESSIBILITY.canInject)
    }

    @Test
    fun `execShell has no shell capability`() {
        assertNull(adapter.execShell("id"))
    }

    @Test
    fun `onServiceConnected publishes service into holder`() {
        assertSame(service, AccessibilityServiceHolder.service)
    }

    // ── 全局动作映射 ──

    @Test
    fun `BACK HOME MENU map to global actions on DOWN only`() {
        assertTrue(adapter.injectKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK)))
        assertTrue(adapter.injectKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_HOME)))
        assertTrue(adapter.injectKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MENU)))

        assertEquals(
            listOf(
                AccessibilityService.GLOBAL_ACTION_BACK,
                AccessibilityService.GLOBAL_ACTION_HOME,
                AccessibilityService.GLOBAL_ACTION_NOTIFICATIONS,
            ),
            shadow.globalActionsPerformed,
        )

        // UP 不重复触发全局动作
        assertTrue(adapter.injectKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK)))
        assertEquals(3, shadow.globalActionsPerformed.size)
    }

    @Test
    fun `unmapped key returns false and performs no global action`() {
        assertFalse(adapter.injectKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A)))
        assertTrue(shadow.globalActionsPerformed.isEmpty())
    }

    // ── 手势注入 ──

    @Test
    fun `injectMotionEvent dispatches a gesture`() {
        assertTrue(adapter.injectMotionEvent(android.view.MotionEvent.ACTION_DOWN, 12f, 34f))
        assertEquals(1, shadow.gesturesDispatched.size)
    }

    @Test
    fun `injectSwipe dispatches a gesture`() {
        assertTrue(adapter.injectSwipe(1f, 2f, 30f, 40f, 120L))
        assertEquals(1, shadow.gesturesDispatched.size)
    }

    // ── 按键捕获 / 消费决策 ──

    @Test
    fun `registerKeyListener installs callback and handle unregisters it`() {
        val received = mutableListOf<KeyEvent>()
        val handle = adapter.registerKeyListener { received.add(it) }
        assertNotNull(GamepadAccessibilityService.keyCallback)

        val event = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BUTTON_A)
        dispatchKey(event)
        assertEquals(1, received.size)
        assertEquals(KeyEvent.KEYCODE_BUTTON_A, received[0].keyCode)

        handle.unregister()
        assertNull(GamepadAccessibilityService.keyCallback)
        dispatchKey(event)
        assertEquals(1, received.size)
    }

    @Test
    fun `onKeyEvent without decider returns system default and still notifies callback`() {
        val received = mutableListOf<KeyEvent>()
        adapter.registerKeyListener { received.add(it) }

        val event = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BUTTON_A)
        assertFalse(dispatchKey(event))
        assertEquals(1, received.size)
    }

    @Test
    fun `decider true consumes key and decider false leaves it to system`() {
        val received = mutableListOf<KeyEvent>()
        adapter.registerKeyListener { received.add(it) }
        adapter.setKeyConsumeDecider { true }

        assertTrue(dispatchKey(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BUTTON_B)))
        assertEquals(1, received.size)

        adapter.setKeyConsumeDecider { false }
        assertFalse(dispatchKey(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BUTTON_B)))
        assertEquals(2, received.size)
    }

    @Test
    fun `throwing decider or callback is swallowed`() {
        adapter.setKeyConsumeDecider { error("decider boom") }
        adapter.registerKeyListener { error("callback boom") }
        assertFalse(dispatchKey(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BUTTON_X)))
    }

    @Test
    fun `setKeyConsumeDecider null restores default behaviour`() {
        adapter.setKeyConsumeDecider { true }
        assertTrue(dispatchKey(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BUTTON_Y)))
        adapter.setKeyConsumeDecider(null)
        assertNull(GamepadAccessibilityService.consumeDecider)
        assertFalse(dispatchKey(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BUTTON_Y)))
    }

    // ── 无障碍事件 / 销毁 ──

    @Test
    fun `accessibility event and interrupt are no-ops`() {
        service.onAccessibilityEvent(null)
        service.onInterrupt()
        assertTrue(true)
    }

    @Test
    fun `release clears both global slots`() {
        adapter.registerKeyListener { }
        adapter.setKeyConsumeDecider { true }
        adapter.release()
        assertNull(GamepadAccessibilityService.keyCallback)
        assertNull(GamepadAccessibilityService.consumeDecider)
    }

    @Test
    fun `onDestroy clears holder and global slots`() {
        adapter.registerKeyListener { }
        adapter.setKeyConsumeDecider { true }
        controller.destroy()
        assertNull(AccessibilityServiceHolder.service)
        assertNull(GamepadAccessibilityService.keyCallback)
        assertNull(GamepadAccessibilityService.consumeDecider)
    }

    // ── 工厂 ──

    @Test
    fun `adapter factory creates accessibility adapter only when service connected`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val factory = AdapterFactory(context)

        val created = factory.createAccessibility()
        assertNotNull(created)
        assertTrue(created is AccessibilityAdapter)

        AccessibilityServiceHolder.service = null
        assertNull(factory.createAccessibility())
    }

    @Test
    fun `adapter factory creates root and shizuku adapters`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val factory = AdapterFactory(context)

        assertEquals(PermissionTier.ROOT, factory.createRoot().tier)
        val shizuku = factory.createShizuku()
        try {
            assertEquals(PermissionTier.SHIZUKU, shizuku.tier)
        } finally {
            shizuku.release()
        }
        val requester = factory.createShizukuRequester { }
        assertNotNull(requester)
        runCatching { (requester as? PermissionAdapter)?.release() }
    }
}
