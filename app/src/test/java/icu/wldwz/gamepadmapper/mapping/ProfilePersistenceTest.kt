package icu.wldwz.gamepadmapper.mapping

import android.content.Context
import icu.wldwz.gamepadmapper.intercept.EvdevDeviceScanner
import icu.wldwz.gamepadmapper.intercept.GrabController
import icu.wldwz.gamepadmapper.intercept.InterceptState
import icu.wldwz.gamepadmapper.permission.PermissionManager
import icu.wldwz.gamepadmapper.protocol.ActionType
import icu.wldwz.gamepadmapper.protocol.KeyBinding
import icu.wldwz.gamepadmapper.protocol.MappingProfile
import io.mockk.every
import io.mockk.mockk
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * 「映射方案可保存并在下次启动生效」闭环测试（需求书 P2-6 / T6）。
 *
 * 用真实 [ProfileStore]（临时目录 + 打桩 Context）验证：
 * 1. 改名与 SWIPE 绑定（含终点 x2/y2、时长）落盘后，**新建的** ProfileStore 实例
 *    （模拟下次启动的新进程）能原样读回，activeId 不丢；
 * 2. UI 与 [MappingSession] 共用同一个 store 实例时，UI 改名后会话立刻读到新名字
 *    （若各持一个实例，会话缓存仍是旧名 —— 这就是要避免的缓存不一致）。
 */
class ProfilePersistenceTest {

    private lateinit var tempDir: File
    private lateinit var context: Context
    private var sessionUnderTest: MappingSession? = null

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("gpm-profile-persist").toFile()
        context = mockk(relaxed = true)
        every { context.filesDir } returns tempDir
    }

    @After
    fun tearDown() {
        sessionUnderTest?.release()
        sessionUnderTest = null
        tempDir.deleteRecursively()
    }

    @Test
    fun `renamed profile and swipe binding survive a fresh store on next launch`() {
        val first = ProfileStore(context)
        val swipe = KeyBinding(
            keyCode = 96,
            action = ActionType.SWIPE,
            x = 0.2f,
            y = 0.3f,
            x2 = 0.8f,
            y2 = 0.7f,
            holdMs = 60,
            durationMs = 350,
        )
        first.saveProfile(MappingProfile(id = "p1", name = "旧名").upsert(swipe))
        // 改名：UI 走 saveProfile(profile.copy(name = ...))
        first.saveProfile(first.load().profiles.first().copy(name = "改过的名字"))

        // 模拟下次启动：新进程、新 ProfileStore 实例，从磁盘读回
        val second = ProfileStore(context)
        val loaded = second.load()

        assertEquals("改过的名字", loaded.profiles.single().name)
        assertEquals("p1", loaded.activeId)
        assertEquals(swipe, loaded.profiles.single().find(96))
    }

    @Test
    fun `active profile choice persists across restart`() {
        val first = ProfileStore(context)
        first.saveProfile(MappingProfile("a", "方案A"))
        first.saveProfile(MappingProfile("b", "方案B"))
        first.activate("b")

        val second = ProfileStore(context)
        assertEquals("b", second.load().activeId)
        assertEquals("方案B", second.load().active?.name)
    }

    @Test
    fun `session built on the shared store sees the rename immediately`() {
        val store = ProfileStore(context)
        store.saveProfile(
            MappingProfile(
                id = "p1",
                name = "旧名",
                bindings = listOf(KeyBinding(keyCode = 96, x = 0.5f, y = 0.5f)),
            ),
        )
        val session = newSession(store, newGrabController())
        sessionUnderTest = session
        session.onProfileChanged()
        assertEquals("旧名", session.state.value.profileName)
        assertEquals(1, session.state.value.bindingCount)

        // UI 与 MappingSession 共用 GamepadMapperApp.profileStore 单例：
        // UI 改名落盘后会话立刻读到新名字
        store.saveProfile(store.load().profiles.first().copy(name = "新名字"))
        session.onProfileChanged()

        assertEquals("新名字", session.state.value.profileName)
        assertEquals(1, session.state.value.bindingCount)
    }

    // ── 冷启动初始状态（T6 设备复验发现的 UI 不一致） ──────────────

    @Test
    fun `new session shows the persisted active profile before start is called`() {
        val store = ProfileStore(context)
        store.saveProfile(
            MappingProfile(
                id = "p1",
                name = "T6TEST",
                bindings = listOf(
                    KeyBinding(keyCode = 96, x = 0.5f, y = 0.5f),
                    KeyBinding(keyCode = 97, x = 0.6f, y = 0.6f),
                ),
            ),
        )

        // 冷启动：构造 MappingSession 后不调用 start()/onProfileChanged()
        val grab = newGrabController()
        val session = newSession(store, grab)
        sessionUnderTest = session

        assertEquals("未点开始监听时也应显示当前方案", "T6TEST", session.state.value.profileName)
        assertEquals(2, session.state.value.bindingCount)
        assertFalse("构造不得启动会话", session.state.value.running)
        assertEquals("构造不得触发独占", InterceptState.IDLE, session.state.value.interceptState)
        assertFalse("构造不得发起 grab", grab.isGrabbing)
    }

    @Test
    fun `new session shows unselected when store has no active profile`() {
        val store = ProfileStore(context)
        val session = newSession(store, newGrabController())
        sessionUnderTest = session

        assertNull("空方案时保持「未选择」", session.state.value.profileName)
        assertEquals(0, session.state.value.bindingCount)
        assertFalse(session.state.value.running)
    }

    private fun newGrabController(): GrabController = GrabController(
        adapterProvider = { null },
        // 扫描永远返回空：不触碰真实 evdev，独占链路自然降级
        scanner = EvdevDeviceScanner { null },
        onEvent = {},
    )

    private fun newSession(store: ProfileStore, grab: GrabController): MappingSession =
        MappingSession(
            profileStore = store,
            permissionManager = mockk<PermissionManager>(relaxed = true),
            screenSize = { 1080 to 1920 },
            grabController = grab,
        )
}
