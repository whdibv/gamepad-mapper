package icu.wldwz.gamepadmapper.mapping

import android.content.Context
import icu.wldwz.gamepadmapper.intercept.EvdevDeviceScanner
import icu.wldwz.gamepadmapper.intercept.GrabController
import icu.wldwz.gamepadmapper.permission.PermissionManager
import icu.wldwz.gamepadmapper.protocol.InterceptMode
import icu.wldwz.gamepadmapper.protocol.InterceptPolicy
import icu.wldwz.gamepadmapper.protocol.KeyBinding
import icu.wldwz.gamepadmapper.protocol.MappingProfile
import io.mockk.every
import io.mockk.mockk
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * `SessionState.interceptKeyCount` 的语义测试（T3 独立验收）。
 *
 * 这个数字直接显示在状态页（「被拦 N 个键」/「全部按键」），算错就是**对用户撒谎**：
 * - `InterceptMode.ALL` 无法枚举 → 必须是 `-1` 哨兵（UI 显示「全部按键」）；
 * - 其余模式必须是「绑定键 ∪ extraKeys ∪ Home 键 ∪ B/Y 返回类键」的**去重**计数；
 * - `NONE` + 不拦 Home → 必须是 0（UI 显示「本方案无需独占」）。
 *
 * 用的是真实 [ProfileStore]（临时目录）+ 真实 [GrabController]，只把 `Context` 打桩，
 * 这样 `activeProfile()` 走的是真的 JSON 反序列化路径，而不是桩对象。
 */
class InterceptKeyCountTest {

    private lateinit var tempDir: File

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("gpm-intercept-count").toFile()
    }

    @After
    fun tearDown() {
        tempDir.deleteRecursively()
    }

    private fun session(policy: InterceptPolicy, bindings: List<KeyBinding>): MappingSession {
        val context = mockk<Context>(relaxed = true)
        every { context.filesDir } returns tempDir

        val store = ProfileStore(context)
        val profile = MappingProfile(
            id = "p1",
            name = "验收方案",
            bindings = bindings,
            intercept = policy,
        )
        store.save(store.load().upsert(profile).activate("p1"))

        val manager = mockk<PermissionManager>(relaxed = true)
        val grab = GrabController(
            adapterProvider = { null },
            scanner = EvdevDeviceScanner { null },
            onEvent = {},
        )
        return MappingSession(
            profileStore = store,
            permissionManager = manager,
            screenSize = { 1080 to 1920 },
            grabController = grab,
        )
    }

    private fun binding(keyCode: Int) = KeyBinding(keyCode = keyCode, x = 0.5f, y = 0.5f)

    @Test
    fun `mode ALL uses the -1 sentinel no matter how many bindings`() {
        val s = session(InterceptPolicy(mode = InterceptMode.ALL), listOf(binding(97)))
        s.onProfileChanged()
        assertEquals("ALL 无法枚举，必须是 -1 哨兵", -1, s.state.value.interceptKeyCount)
        assertTrue("UI 靠 < 0 判定「全部按键」", s.state.value.interceptKeyCount < 0)
    }

    @Test
    fun `mode ALL with zero bindings still uses the sentinel`() {
        val s = session(InterceptPolicy(mode = InterceptMode.ALL, interceptHome = false), emptyList())
        s.onProfileChanged()
        assertEquals(-1, s.state.value.interceptKeyCount)
    }

    @Test
    fun `nothing to intercept counts zero`() {
        val s = session(
            InterceptPolicy(mode = InterceptMode.NONE, interceptHome = false, interceptGamepadBack = false),
            emptyList(),
        )
        s.onProfileChanged()
        assertEquals(
            "没有可拦的键时必须是 0，UI 才会显示「本方案无需独占」",
            0,
            s.state.value.interceptKeyCount,
        )
    }

    @Test
    fun `home switch alone counts the home key`() {
        val s = session(
            InterceptPolicy(mode = InterceptMode.NONE, interceptHome = true, interceptGamepadBack = false),
            emptyList(),
        )
        s.onProfileChanged()
        // 0.1.7 起 Home 类只剩 KEYCODE_HOME(3)：M 键（BUTTON_MODE）已移出默认拦截集合
        assertEquals(1, s.state.value.interceptKeyCount)
    }

    @Test
    fun `bindings plus home keys are counted and deduplicated`() {
        // 绑定里刻意放一个 KEYCODE_HOME(3)，验证与 Home 集合取并集时不会重复计数
        val s = session(
            InterceptPolicy(mode = InterceptMode.MAPPED, interceptHome = true, interceptGamepadBack = false),
            listOf(binding(97), binding(3)),
        )
        s.onProfileChanged()
        // {97, 3} ∪ {3} = 2
        assertEquals(2, s.state.value.interceptKeyCount)
    }

    @Test
    fun `bindings without home switch are counted as is`() {
        val s = session(
            InterceptPolicy(mode = InterceptMode.MAPPED, interceptHome = false, interceptGamepadBack = false),
            listOf(binding(97), binding(98), binding(99)),
        )
        s.onProfileChanged()
        assertEquals(3, s.state.value.interceptKeyCount)
    }

    @Test
    fun `extra keys are only counted in mapped_and_extra mode`() {
        val s = session(
            InterceptPolicy(
                mode = InterceptMode.MAPPED_AND_EXTRA,
                extraKeys = listOf(4, 82),
                interceptHome = false,
                interceptGamepadBack = false,
            ),
            listOf(binding(97)),
        )
        s.onProfileChanged()
        // {97} ∪ {4, 82} = 3
        assertEquals(3, s.state.value.interceptKeyCount)
    }

    @Test
    fun `extra keys are ignored by mode MAPPED`() {
        // extraKeys 只在 MAPPED_AND_EXTRA 生效；MAPPED 模式下算了就会虚报
        val s = session(
            InterceptPolicy(
                mode = InterceptMode.MAPPED,
                extraKeys = listOf(4, 82),
                interceptHome = false,
                interceptGamepadBack = false,
            ),
            listOf(binding(97)),
        )
        s.onProfileChanged()
        assertEquals(1, s.state.value.interceptKeyCount)
    }

    // ===== 手柄返回类按键开关（默认 true，MIUI 防误返回） =====

    @Test
    fun `gamepad back switch on counts b and y by default`() {
        val s = session(
            InterceptPolicy(mode = InterceptMode.NONE, interceptHome = false),
            emptyList(),
        )
        s.onProfileChanged()
        // 默认 interceptGamepadBack=true → {BUTTON_B(97), BUTTON_Y(100)}
        assertEquals(2, s.state.value.interceptKeyCount)
    }

    @Test
    fun `default policy counts union of bindings home and back keys`() {
        val s = session(
            InterceptPolicy(mode = InterceptMode.MAPPED, interceptHome = true),
            listOf(binding(97), binding(3)),
        )
        s.onProfileChanged()
        // {3, 97} ∪ {3} ∪ {97, 100} = {3, 97, 100} = 3
        assertEquals(3, s.state.value.interceptKeyCount)
    }

    @Test
    fun `turning off gamepad back switch restores the original count`() {
        val off = InterceptPolicy(
            mode = InterceptMode.MAPPED,
            interceptHome = true,
            interceptGamepadBack = false,
        )
        val s = session(off, listOf(binding(97), binding(3)))
        s.onProfileChanged()
        // {3, 97} ∪ {3} = 2，回到开关引入前的语义
        assertEquals(2, s.state.value.interceptKeyCount)
    }

    @Test
    fun `button mode is no longer counted by the default home interception`() {
        // 0.1.7：M 键（BUTTON_MODE=110）移出 Home 类集合 → 默认策略只数 Home(3)。
        // 绑定了 M 键仍按 MAPPED 语义计数（那是绑定，不是默认拦截）。
        val s = session(
            InterceptPolicy(mode = InterceptMode.NONE, interceptHome = true, interceptGamepadBack = false),
            emptyList(),
        )
        s.onProfileChanged()
        assertEquals(1, s.state.value.interceptKeyCount)

        val bound = session(
            InterceptPolicy(mode = InterceptMode.MAPPED, interceptHome = true, interceptGamepadBack = false),
            listOf(binding(110)),
        )
        bound.onProfileChanged()
        assertEquals("绑定的 M 键按 MAPPED 语义计数", 2, bound.state.value.interceptKeyCount)
    }

    @Test
    fun `count follows profile switches immediately`() {
        val context = mockk<Context>(relaxed = true)
        every { context.filesDir } returns tempDir
        val store = ProfileStore(context)
        val a = MappingProfile(
            "a",
            "A",
            listOf(binding(97)),
            InterceptPolicy(interceptHome = false, interceptGamepadBack = false),
        )
        val b = MappingProfile(
            "b",
            "B",
            listOf(binding(98), binding(99)),
            InterceptPolicy(interceptHome = false, interceptGamepadBack = false),
        )
        store.save(store.load().upsert(a).upsert(b).activate("a"))

        val s = MappingSession(
            profileStore = store,
            permissionManager = mockk(relaxed = true),
            screenSize = { 1080 to 1920 },
            grabController = GrabController({ null }, EvdevDeviceScanner { null }, onEvent = {}),
        )

        s.onProfileChanged()
        assertEquals(1, s.state.value.interceptKeyCount)

        store.activate("b")
        s.onProfileChanged()
        assertEquals("切换方案后必须立刻按新方案计数", 2, s.state.value.interceptKeyCount)
    }
}
