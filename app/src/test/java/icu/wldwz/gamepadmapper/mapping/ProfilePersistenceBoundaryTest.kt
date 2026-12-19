package icu.wldwz.gamepadmapper.mapping

import android.content.Context
import android.view.KeyEvent
import androidx.test.core.app.ApplicationProvider
import icu.wldwz.gamepadmapper.intercept.EvdevDeviceScanner
import icu.wldwz.gamepadmapper.intercept.GrabController
import icu.wldwz.gamepadmapper.permission.AdapterFactory
import icu.wldwz.gamepadmapper.permission.EnvironmentProbe
import icu.wldwz.gamepadmapper.permission.KeyListenerHandle
import icu.wldwz.gamepadmapper.permission.PermissionAdapter
import icu.wldwz.gamepadmapper.permission.PermissionManager
import icu.wldwz.gamepadmapper.permission.PermissionTier
import icu.wldwz.gamepadmapper.protocol.ActionType
import icu.wldwz.gamepadmapper.protocol.InterceptMode
import icu.wldwz.gamepadmapper.protocol.InterceptPolicy
import icu.wldwz.gamepadmapper.protocol.KeyBinding
import icu.wldwz.gamepadmapper.protocol.MappingProfile
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * T6 QA 独立持久化测试（P0-2「映射方案可保存并在下次启动生效」）。
 *
 * 与工程师的 ProfilePersistenceTest 互补，用 Robolectric 的真实 filesDir：
 * - 全字段（SWIPE x2/y2/durationMs/holdMs + intercept 全字段 + pauseOnScreenOff=false）
 *   跨 ProfileStore 实例读回，整包数据类相等；
 * - 旧版 JSON（缺 T3/T5/T6 新字段）解析出逐字段默认值（向后兼容）；
 * - 损坏 JSON / 结构错误 JSON 回落空方案 + `.bad` 备份，之后仍能正常保存；
 * - 共享 store 上 add / edit / rename / activate / delete 后 [MappingSession.onProfileChanged]
 *   的 profileName / bindingCount 逐态核对；
 * - 重启后（新 store + 新 session）会话直接看到落盘的生效方案。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ProfilePersistenceBoundaryTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private var sessionUnderTest: MappingSession? = null

    @After
    fun tearDown() {
        sessionUnderTest?.release()
        sessionUnderTest = null
    }

    /** 每个用例独立文件名，避免 Robolectric 复用 filesDir 时的串扰。 */
    private fun newFileName(): String = "profiles-qa-${System.nanoTime()}.json"

    private fun fileOf(fileName: String): File = File(context.filesDir, fileName)

    private fun buildSession(store: ProfileStore): MappingSession {
        // 用真实的 PermissionManager + 空档位（不 detect，current == null），不依赖 mock 框架
        val manager = PermissionManager(context, FakeProbe(), FakeFactory(NoopAdapter()))
        val grab = GrabController(
            adapterProvider = { manager.current },
            // 扫描永远为空：不触碰真实 evdev
            scanner = EvdevDeviceScanner { null },
            onEvent = {},
        )
        val session = MappingSession(
            profileStore = store,
            permissionManager = manager,
            screenSize = { 1080 to 1920 },
            grabController = grab,
        )
        sessionUnderTest = session
        return session
    }

    // ── 全字段跨实例读回 ──────────────────────────────────────────

    @Test
    fun `full field bundle survives a fresh ProfileStore instance`() {
        val fileName = newFileName()
        val swipe = KeyBinding(
            keyCode = 96,
            action = ActionType.SWIPE,
            x = 0.1234f,
            y = 0.5678f,
            x2 = 0.8765f,
            y2 = 0.4321f,
            holdMs = 61,
            durationMs = 351,
        )
        val tap = KeyBinding(
            keyCode = 97,
            action = ActionType.TAP,
            x = 0.1f,
            y = 0.2f,
            holdMs = 77,
            durationMs = 250,
        )
        val hold = KeyBinding(keyCode = 98, action = ActionType.HOLD, x = 0.3f, y = 0.4f)
        val policy = InterceptPolicy(
            mode = InterceptMode.MAPPED_AND_EXTRA,
            extraKeys = listOf(4, 82),
            interceptHome = false,
            passThrough = false,
        )
        val p1 = MappingProfile(
            id = "p1",
            name = "全字段方案",
            bindings = listOf(swipe, tap, hold),
            intercept = policy,
            pauseOnScreenOff = false,
        )
        val p2 = MappingProfile(id = "p2", name = "默认方案")

        val first = ProfileStore(context, fileName)
        first.saveProfile(p1)
        first.saveProfile(p2)
        first.activate("p2")
        val saved = first.load()
        assertEquals("p2", saved.activeId)
        assertEquals(listOf(p1, p2), saved.profiles)

        // 文件里必须真的写了这些字段（防止只是内存对象相等）
        val raw = fileOf(fileName).readText()
        for (token in listOf("\"x2\"", "\"y2\"", "\"durationMs\"", "\"holdMs\"", "\"extraKeys\"", "\"pauseOnScreenOff\": false", "\"interceptHome\": false", "\"passThrough\": false", "\"interceptGamepadBack\": true")) {
            assertTrue("落盘 JSON 缺少 $token", raw.contains(token))
        }
        assertFalse("保存后不应残留 .tmp", File(context.filesDir, "$fileName.tmp").exists())

        // 模拟下次启动：全新 ProfileStore 实例，无缓存
        val second = ProfileStore(context, fileName)
        val loaded = second.load()

        assertEquals("整包数据类应完全相等", saved, loaded)
        assertEquals("p2", loaded.activeId)
        val loadedP1 = loaded.profiles.first { it.id == "p1" }
        assertEquals(swipe, loadedP1.find(96))
        assertEquals(tap, loadedP1.find(97))
        assertEquals(hold, loadedP1.find(98))
        assertEquals(policy, loadedP1.intercept)
        assertFalse(loadedP1.pauseOnScreenOff)
        assertTrue("未显式设置的第二套方案应保持默认 true", loaded.profiles.first { it.id == "p2" }.pauseOnScreenOff)
        assertEquals("激活切换后再次新建实例也要读回", "p2", ProfileStore(context, fileName).load().activeId)
    }

    @Test
    fun `activating another profile then restarting keeps the new active id`() {
        val fileName = newFileName()
        val first = ProfileStore(context, fileName)
        first.saveProfile(MappingProfile("a", "A"))
        first.saveProfile(MappingProfile("b", "B"))
        assertEquals("首次保存自动成为生效方案", "a", first.load().activeId)

        first.activate("b")
        val second = ProfileStore(context, fileName)
        assertEquals("b", second.load().activeId)
        assertEquals("B", second.load().active?.name)

        // activate 不存在的 id 不改 activeId（既有语义）
        second.activate("ghost")
        assertEquals("b", second.load().activeId)
        assertEquals("b", ProfileStore(context, fileName).load().activeId)
    }

    // ── 旧 JSON 向后兼容 ─────────────────────────────────────────

    @Test
    fun `legacy json without t3 t5 t6 fields decodes with documented defaults`() {
        val fileName = newFileName()
        // 旧版格式：无 intercept、无 pauseOnScreenOff、无 x2/y2、无 holdMs/durationMs
        val legacy = """
            {
              "version": 1,
              "profiles": [
                {
                  "id": "old",
                  "name": "旧方案",
                  "bindings": [
                    { "keyCode": 96, "action": "tap", "x": 0.25, "y": 0.75 },
                    { "keyCode": 97, "action": "swipe", "x": 0.1, "y": 0.2 }
                  ]
                }
              ],
              "activeId": "old"
            }
        """.trimIndent()
        fileOf(fileName).writeText(legacy)

        val loaded = ProfileStore(context, fileName).load()

        assertEquals("old", loaded.activeId)
        val profile = loaded.active
        assertNotNull(profile)
        assertEquals("旧方案", profile!!.name)

        val tap = profile.find(96)!!
        assertEquals(ActionType.TAP, tap.action)
        assertEquals(0.25f, tap.x, 0f)
        assertEquals(0.75f, tap.y, 0f)
        assertEquals("x2 缺省应回填起点", 0.25f, tap.x2, 0f)
        assertEquals(0.75f, tap.y2, 0f)
        assertEquals(KeyBinding.DEFAULT_TAP_HOLD_MS, tap.holdMs)
        assertEquals(KeyBinding.DEFAULT_SWIPE_DURATION_MS, tap.durationMs)

        val swipe = profile.find(97)!!
        assertEquals(ActionType.SWIPE, swipe.action)
        assertEquals("swipe 旧 JSON 的终点缺省也回填起点", 0.1f, swipe.x2, 0f)
        assertEquals(0.2f, swipe.y2, 0f)

        assertEquals("intercept 缺省应为默认策略", InterceptPolicy(), profile.intercept)
        assertEquals(InterceptMode.MAPPED, profile.intercept.mode)
        assertTrue(profile.intercept.interceptHome)
        assertTrue(profile.intercept.passThrough)
        assertTrue("interceptGamepadBack 缺省应为 true", profile.intercept.interceptGamepadBack)
        assertEquals(emptyList<Int>(), profile.intercept.extraKeys)
        assertTrue("pauseOnScreenOff 缺省应为 true", profile.pauseOnScreenOff)

        // 读旧文件后照常保存 → 新实例读回仍然一致（写升级不丢数据）
        val store = ProfileStore(context, fileName)
        store.saveProfile(profile.copy(name = "旧方案改名"))
        val reread = ProfileStore(context, fileName).load()
        assertEquals("旧方案改名", reread.active?.name)
        assertEquals(tap, reread.active?.find(96))
        assertEquals(swipe, reread.active?.find(97))
    }

    @Test
    fun `partially specified intercept falls back per field defaults`() {
        val fileName = newFileName()
        fileOf(fileName).writeText(
            """
            {
              "version": 1,
              "profiles": [
                { "id": "p", "name": "半截策略", "bindings": [], "intercept": { "mode": "all" } }
              ],
              "activeId": "p"
            }
            """.trimIndent(),
        )

        val loaded = ProfileStore(context, fileName).load().active!!
        assertEquals(InterceptMode.ALL, loaded.intercept.mode)
        assertTrue("未写的 interceptHome 走默认 true", loaded.intercept.interceptHome)
        assertTrue("未写的 interceptGamepadBack 走默认 true", loaded.intercept.interceptGamepadBack)
        assertTrue("未写的 passThrough 走默认 true", loaded.intercept.passThrough)
        assertEquals(emptyList<Int>(), loaded.intercept.extraKeys)
        assertTrue(loaded.pauseOnScreenOff)
    }

    @Test
    fun `unknown future fields are ignored instead of failing the whole file`() {
        val fileName = newFileName()
        fileOf(fileName).writeText(
            """
            {
              "version": 1,
              "profiles": [
                { "id": "p", "name": "未来字段", "bindings": [], "someFutureField": { "a": 1 } }
              ],
              "activeId": "p",
              "anotherFutureField": [1, 2, 3]
            }
            """.trimIndent(),
        )
        val loaded = ProfileStore(context, fileName).load()
        assertEquals("未来字段", loaded.active?.name)
        assertEquals("p", loaded.activeId)
    }

    // ── 损坏 JSON 回落 + 备份 ────────────────────────────────────

    @Test
    fun `corrupted json falls back to empty bundle and keeps a bad backup`() {
        val fileName = newFileName()
        val corrupt = "{ this is not json"
        fileOf(fileName).writeText(corrupt)

        val store = ProfileStore(context, fileName)
        val loaded = store.load()

        assertTrue("损坏必须回落空方案", loaded.profiles.isEmpty())
        assertNull(loaded.activeId)
        assertNull(loaded.active)

        val bad = File(context.filesDir, "$fileName.bad")
        assertTrue(".bad 备份应存在", bad.exists())
        assertEquals("备份内容应与损坏原文一致", corrupt, bad.readText())

        // 回落之后仍可正常保存，且新实例能读回
        store.saveProfile(MappingProfile("new", "新方案"))
        val reread = ProfileStore(context, fileName).load()
        assertEquals(1, reread.profiles.size)
        assertEquals("新方案", reread.active?.name)
        assertEquals("new", reread.activeId)
    }

    @Test
    fun `structurally wrong json also falls back without crashing`() {
        val fileName = newFileName()
        fileOf(fileName).writeText("""{"version":1,"profiles":"oops","activeId":123}""")

        val loaded = ProfileStore(context, fileName).load()

        assertTrue(loaded.profiles.isEmpty())
        assertNull(loaded.activeId)
        assertTrue(File(context.filesDir, "$fileName.bad").exists())
    }

    @Test
    fun `empty file falls back to empty bundle`() {
        val fileName = newFileName()
        fileOf(fileName).writeText("")

        val loaded = ProfileStore(context, fileName).load()

        assertTrue(loaded.profiles.isEmpty())
        assertNull(loaded.activeId)
    }

    // ── 共享 store + MappingSession.onProfileChanged ─────────────

    @Test
    fun `session state follows add edit rename activate delete on the shared store`() {
        val store = ProfileStore(context, newFileName())
        val session = buildSession(store)

        // 1) 新建首个方案 → 自动生效
        val b1 = KeyBinding(keyCode = 96, x = 0.5f, y = 0.5f)
        val b2 = KeyBinding(keyCode = 97, action = ActionType.SWIPE, x = 0.2f, y = 0.3f, x2 = 0.8f, y2 = 0.7f, durationMs = 300)
        store.saveProfile(MappingProfile("p1", "甲", bindings = listOf(b1)))
        session.onProfileChanged()
        assertEquals("甲", session.state.value.profileName)
        assertEquals(1, session.state.value.bindingCount)

        // 2) 绑定编辑（多一条）后 onProfileChanged → bindingCount 立即变
        store.saveProfile(store.load().profiles.first().copy(bindings = listOf(b1, b2)))
        session.onProfileChanged()
        assertEquals("甲", session.state.value.profileName)
        assertEquals(2, session.state.value.bindingCount)
        assertEquals(b2, session.currentBinding(97))

        // 3) 重命名
        store.saveProfile(store.load().profiles.first().copy(name = "乙"))
        session.onProfileChanged()
        assertEquals("乙", session.state.value.profileName)
        assertEquals(2, session.state.value.bindingCount)

        // 4) 新增第二套方案不抢走 activeId
        store.saveProfile(MappingProfile("p2", "丙", bindings = listOf(b1)))
        session.onProfileChanged()
        assertEquals("仍应生效第一套", "乙", session.state.value.profileName)
        assertEquals(2, session.state.value.bindingCount)

        // 5) 切到第二套
        store.activate("p2")
        session.onProfileChanged()
        assertEquals("丙", session.state.value.profileName)
        assertEquals(1, session.state.value.bindingCount)

        // 6) 删除生效方案 → activeId 回落到剩下的第一套
        store.deleteProfile("p2")
        session.onProfileChanged()
        assertEquals("乙", session.state.value.profileName)
        assertEquals(2, session.state.value.bindingCount)
        assertEquals("p1", store.load().activeId)

        // 7) 删光 → 会话读到空
        store.deleteProfile("p1")
        session.onProfileChanged()
        assertNull(session.state.value.profileName)
        assertEquals(0, session.state.value.bindingCount)
        assertNull(store.load().activeId)
    }

    @Test
    fun `fresh session on a fresh store after restart sees the persisted active profile`() {
        val fileName = newFileName()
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
        val first = ProfileStore(context, fileName)
        first.saveProfile(MappingProfile("p1", "重启后生效", bindings = listOf(swipe)))

        // 模拟下次启动：新 ProfileStore + 新 MappingSession
        val secondStore = ProfileStore(context, fileName)
        val session = buildSession(secondStore)
        session.onProfileChanged()

        assertEquals("重启后生效", session.state.value.profileName)
        assertEquals(1, session.state.value.bindingCount)
        assertEquals(swipe, session.currentBinding(96))
    }

    // ── 最小假件（不依赖 mock 框架，Robolectric 下最稳） ──────────

    private class NoopAdapter : PermissionAdapter {
        override val tier: PermissionTier = PermissionTier.ROOT
        override fun isAvailable(): Boolean = true
        override fun injectKeyEvent(event: KeyEvent): Boolean = true
        override fun injectMotionEvent(action: Int, x: Float, y: Float): Boolean = true
        override fun execShell(cmd: String): String? = null
        override fun registerKeyListener(callback: (KeyEvent) -> Unit): KeyListenerHandle =
            KeyListenerHandle { }

        override fun release() = Unit
    }

    private class FakeProbe : EnvironmentProbe() {
        override fun isShizukuAvailable(): Boolean = false
        override fun isSuAvailable(): Boolean = false
        override fun isAccessibilityEnabled(context: Context): Boolean = false
    }

    private class FakeFactory(private val adapter: PermissionAdapter) :
        AdapterFactory(ApplicationProvider.getApplicationContext()) {
        override fun createShizuku(): PermissionAdapter = adapter
        override fun createRoot(): PermissionAdapter = adapter
        override fun createAccessibility(): PermissionAdapter = adapter
    }
}
