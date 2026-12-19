package icu.wldwz.gamepadmapper.intercept

import icu.wldwz.gamepadmapper.protocol.InterceptMode
import icu.wldwz.gamepadmapper.protocol.InterceptPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 路由决策真值表测试（T03 验收核心）。
 *
 * 这是 T3 里唯一能**完整自动化**的部分：`InterceptRouter` 是纯函数，
 * 因此六种组合必须逐行钉死，不允许实现自由发挥。
 */
class InterceptRouterTest {

    private val boundKey = 96 // 普通面键
    private val home = 3 // KeyEvent.KEYCODE_HOME
    private val buttonMode = 110 // KeyEvent.KEYCODE_BUTTON_MODE

    private fun router(policy: InterceptPolicy, mapped: Set<Int> = setOf(boundKey)) =
        InterceptRouter(policyProvider = { policy }, mappedKeysProvider = { mapped })

    // ------------------------------------------------------------ 六行真值表

    @Test
    fun `row1 intercepted and mapped is MAPPED regardless of grab`() {
        val p = InterceptPolicy(mode = InterceptMode.MAPPED)
        assertEquals(Route.MAPPED, router(p).route(boundKey, exclusiveActive = true))
        // 没独占也能映射 —— 但此时是双触发，UI 必须标出来（不是本类的职责）
        assertEquals(Route.MAPPED, router(p).route(boundKey, exclusiveActive = false))
    }

    @Test
    fun `row2 intercepted but unmapped is SWALLOWED while grabbing`() {
        // interceptHome=true 但 Home 没有绑定 → 静音（防误触回桌面）
        val p = InterceptPolicy(mode = InterceptMode.MAPPED, interceptHome = true)
        assertEquals(Route.SWALLOWED, router(p).route(home, exclusiveActive = true))
    }

    @Test
    fun `row3 intercepted but unmapped without grab is IGNORED`() {
        // 没独占就吃不掉，绝不能假装拦住了
        val p = InterceptPolicy(mode = InterceptMode.MAPPED, interceptHome = true)
        assertEquals(Route.IGNORED, router(p).route(home, exclusiveActive = false))
    }

    @Test
    fun `row4 not intercepted while grabbing follows passThrough`() {
        val passing = InterceptPolicy(
            mode = InterceptMode.MAPPED,
            interceptHome = false,
            passThrough = true,
        )
        assertEquals(Route.PASS_THROUGH, router(passing).route(home, exclusiveActive = true))

        val silent = passing.copy(passThrough = false)
        assertEquals(Route.SWALLOWED, router(silent).route(home, exclusiveActive = true))
    }

    // ===== 0.1.7：M 键（BUTTON_MODE）移出默认 Home 类拦截集合 =====

    @Test
    fun `button mode passes through under the default policy`() {
        // K40 实测 X5 Lite 左上的 M 键不是 Home：被默认「防 Home 类误触」吞掉后按了没反应。
        // 0.1.7 起恢复与未监听时一致的行为（透传），需要时可在方案里绑定映射。
        val p = InterceptPolicy()
        val r = router(p, mapped = emptySet())
        assertFalse(r.shouldIntercept(buttonMode))
        assertEquals(Route.PASS_THROUGH, r.route(buttonMode, exclusiveActive = true))
        assertEquals(Route.IGNORED, r.route(buttonMode, exclusiveActive = false))

        // 绑定后走 MAPPED（绑定编辑器已有「M」选项）
        val bound = router(p, mapped = setOf(buttonMode))
        assertEquals(Route.MAPPED, bound.route(buttonMode, exclusiveActive = true))
        assertEquals(Route.MAPPED, bound.route(buttonMode, exclusiveActive = false))
    }

    @Test
    fun `row5 not intercepted without grab is IGNORED`() {
        val p = InterceptPolicy(mode = InterceptMode.MAPPED, interceptHome = false, passThrough = true)
        assertEquals(Route.IGNORED, router(p).route(home, exclusiveActive = false))
        assertEquals(Route.IGNORED, router(p).route(4242, exclusiveActive = false))
    }

    @Test
    fun `row6 unmapped ordinary key while grabbing passes through`() {
        val p = InterceptPolicy(mode = InterceptMode.MAPPED, interceptHome = true, passThrough = true)
        assertEquals(Route.PASS_THROUGH, router(p).route(200, exclusiveActive = true))
    }

    // ------------------------------------------------------------ 边界

    @Test
    fun `mode ALL swallows unmapped keys but still maps bound ones`() {
        val p = InterceptPolicy(mode = InterceptMode.ALL)
        assertEquals(Route.MAPPED, router(p).route(boundKey, exclusiveActive = true))
        assertEquals(Route.SWALLOWED, router(p).route(200, exclusiveActive = true))
        assertEquals(Route.MAPPED, router(p).route(boundKey, exclusiveActive = false))
        assertEquals(Route.IGNORED, router(p).route(200, exclusiveActive = false))
    }

    @Test
    fun `mode NONE with home off lets everything through while grabbing`() {
        val p = InterceptPolicy(mode = InterceptMode.NONE, interceptHome = false, passThrough = true)
        assertEquals(Route.PASS_THROUGH, router(p).route(boundKey, exclusiveActive = true))
        assertEquals(Route.IGNORED, router(p).route(boundKey, exclusiveActive = false))
    }

    @Test
    fun `mapped_extra intercepts extra keys as SWALLOWED`() {
        val p = InterceptPolicy(
            mode = InterceptMode.MAPPED_AND_EXTRA,
            extraKeys = listOf(4, 82), // BACK / MENU
            interceptHome = false,
        )
        val r = router(p)
        assertEquals(Route.MAPPED, r.route(boundKey, exclusiveActive = true))
        assertEquals(Route.SWALLOWED, r.route(4, exclusiveActive = true))
        assertEquals(Route.PASS_THROUGH, r.route(200, exclusiveActive = true))
    }

    @Test
    fun `policy and mapped keys are re-read on every call`() {
        // 方案切换后必须立刻生效，不能缓存
        var policy = InterceptPolicy(mode = InterceptMode.MAPPED, interceptHome = false)
        var mapped: Set<Int> = emptySet()
        val r = InterceptRouter({ policy }, { mapped })

        assertEquals(Route.IGNORED, r.route(boundKey, exclusiveActive = false))

        mapped = setOf(boundKey)
        assertEquals(Route.MAPPED, r.route(boundKey, exclusiveActive = false))

        policy = policy.copy(mode = InterceptMode.NONE)
        assertEquals(Route.IGNORED, r.route(boundKey, exclusiveActive = false))
    }

    // ------------------------------------------------------------ needsExclusiveGrab

    @Test
    fun `needsExclusiveGrab true when home interception is on`() {
        // 默认策略就拦 Home：即使一条绑定都没有，也值得独占（防误触回桌面）
        assertTrue(InterceptRouter({ InterceptPolicy() }, { emptySet() }).needsExclusiveGrab())
    }

    @Test
    fun `needsExclusiveGrab false only when nothing would be intercepted`() {
        val p = InterceptPolicy(mode = InterceptMode.NONE, interceptHome = false, interceptGamepadBack = false)
        assertFalse(InterceptRouter({ p }, { emptySet() }).needsExclusiveGrab())
        // 有绑定但 mode=NONE 且不拦 Home / B/Y → 仍然不需要独占
        assertFalse(InterceptRouter({ p }, { setOf(boundKey) }).needsExclusiveGrab())
    }

    @Test
    fun `needsExclusiveGrab true for bindings extra keys and mode all`() {
        val mappedOnly = InterceptPolicy(
            mode = InterceptMode.MAPPED,
            interceptHome = false,
            interceptGamepadBack = false,
        )
        assertTrue(InterceptRouter({ mappedOnly }, { setOf(boundKey) }).needsExclusiveGrab())
        assertFalse(InterceptRouter({ mappedOnly }, { emptySet() }).needsExclusiveGrab())

        val extraOnly = InterceptPolicy(
            mode = InterceptMode.MAPPED_AND_EXTRA,
            extraKeys = listOf(4),
            interceptHome = false,
            interceptGamepadBack = false,
        )
        assertTrue(InterceptRouter({ extraOnly }, { emptySet() }).needsExclusiveGrab())

        val all = InterceptPolicy(mode = InterceptMode.ALL, interceptHome = false, interceptGamepadBack = false)
        assertTrue(InterceptRouter({ all }, { emptySet() }).needsExclusiveGrab())
    }

    // ===== 手柄返回类按键（B / Y）：默认拦截，防 MIUI 把回注翻成返回键 =====

    @Test
    fun `default policy swallows unmapped button b and y while grabbing`() {
        // 默认策略 + 无绑定 + 独占中：B/Y 被拦但没绑定 → 静音（不回注、不返回）；
        // A(96) 不在返回类集合 → 照常回注。
        val p = InterceptPolicy()
        val r = router(p, mapped = emptySet())
        assertEquals(Route.SWALLOWED, r.route(97, exclusiveActive = true))
        assertEquals(Route.SWALLOWED, r.route(100, exclusiveActive = true))
        assertEquals(Route.PASS_THROUGH, r.route(96, exclusiveActive = true))
        assertEquals(Route.IGNORED, r.route(97, exclusiveActive = false))
    }

    @Test
    fun `bound button b is MAPPED instead of swallowed`() {
        val p = InterceptPolicy()
        val r = router(p, mapped = setOf(97))
        assertEquals(Route.MAPPED, r.route(97, exclusiveActive = true))
        assertEquals(Route.MAPPED, r.route(97, exclusiveActive = false))
        // Y 仍未绑定 → 独占中静音
        assertEquals(Route.SWALLOWED, r.route(100, exclusiveActive = true))
    }

    @Test
    fun `interceptGamepadBack off restores pass through for button b`() {
        val p = InterceptPolicy(mode = InterceptMode.MAPPED, interceptGamepadBack = false)
        val r = router(p, mapped = emptySet())
        assertEquals(Route.PASS_THROUGH, r.route(97, exclusiveActive = true))
        assertEquals(Route.PASS_THROUGH, r.route(100, exclusiveActive = true))
    }

    @Test
    fun `shouldIntercept delegates to the policy`() {
        val p = InterceptPolicy(mode = InterceptMode.MAPPED, interceptHome = true)
        val r = router(p)
        assertTrue(r.shouldIntercept(boundKey))
        assertTrue(r.shouldIntercept(home))
        assertFalse("M 键已移出 Home 集合，不再被默认拦截", r.shouldIntercept(buttonMode))
        assertFalse(r.shouldIntercept(200))
        assertEquals(p, r.policy())
        assertEquals(setOf(boundKey), r.mappedKeys())
    }
}
