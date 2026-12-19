package icu.wldwz.gamepadmapper.intercept

import icu.wldwz.gamepadmapper.protocol.InterceptMode
import icu.wldwz.gamepadmapper.protocol.InterceptPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 路由决策的**穷举矩阵**测试（T3 独立验收，与工程师的 `InterceptRouterTest` 互为补充）。
 *
 * `InterceptRouterTest` 是按「六行」逐条点射；本类是把
 * `mode × interceptHome × interceptGamepadBack × passThrough × 是否绑定 × 是否独占 × 键种类`
 * 的全组合跑一遍，逐格对照**手写的六行表**。
 *
 * 为什么值得再写一遍：点射测试容易漏掉「某两个维度的交互」，
 * 而漏掉的那一格恰好是「Home 开关关掉 + ALL 模式 + 未独占」这类现实组合。
 */
class InterceptRouteMatrixTest {

    private val boundKey = 97 // KEYCODE_BUTTON_B
    private val extraKey = 4 // KEYCODE_BACK
    private val homeKey = 3 // KEYCODE_HOME
    private val modeKey = 110 // KEYCODE_BUTTON_MODE
    private val otherKey = 200

    /** 全组合里用到的键：绑定键 / 额外键 / 真 Home 键 / M 键（0.1.7 起不再算 Home 类）/ 一个完全无关键。 */
    private val probeKeys = listOf(boundKey, extraKey, homeKey, modeKey, otherKey)

    /**
     * 设计文档 §3.4 的六行真值表，**逐行手写**（不用 when 折叠，方便对照文档）。
     *
     * 与文档唯一的有意差异：文档第二行写「被拦 + 未绑定 → SWALLOWED（任意独占态）」，
     * 实现收紧为「未独占时 IGNORED」——没有独占就吃不掉键，标成 SWALLOWED 会虚报静音数。
     * 这里按实现（更诚实）的口径断言，差异已记录在 QA 报告中。
     */
    private fun expected(
        intercepted: Boolean,
        mapped: Boolean,
        exclusive: Boolean,
        passThrough: Boolean,
    ): Route = when {
        intercepted && mapped -> Route.MAPPED
        intercepted && !mapped && exclusive -> Route.SWALLOWED
        intercepted && !mapped && !exclusive -> Route.IGNORED
        !intercepted && exclusive && passThrough -> Route.PASS_THROUGH
        !intercepted && exclusive && !passThrough -> Route.SWALLOWED
        else -> Route.IGNORED // !intercepted && !exclusive
    }

    private fun router(policy: InterceptPolicy, mapped: Set<Int>) =
        InterceptRouter(policyProvider = { policy }, mappedKeysProvider = { mapped })

    @Test
    fun `every combination matches the six row truth table`() {
        var checked = 0
        for (mode in InterceptMode.entries) {
            for (interceptHome in listOf(true, false)) {
                for (interceptGamepadBack in listOf(true, false)) {
                    for (passThrough in listOf(true, false)) {
                        val policy = InterceptPolicy(
                            mode = mode,
                            extraKeys = listOf(extraKey),
                            interceptHome = interceptHome,
                            passThrough = passThrough,
                            interceptGamepadBack = interceptGamepadBack,
                        )
                        for (mapped in listOf(setOf(boundKey), emptySet())) {
                            val r = router(policy, mapped)
                            for (key in probeKeys) {
                                val intercepted = policy.shouldIntercept(key, mapped)
                                for (exclusive in listOf(true, false)) {
                                    val expected = expected(
                                        intercepted = intercepted,
                                        mapped = key in mapped,
                                        exclusive = exclusive,
                                        passThrough = passThrough,
                                    )
                                    assertEquals(
                                        "mode=$mode home=$interceptHome back=$interceptGamepadBack " +
                                            "pass=$passThrough mapped=$mapped key=$key exclusive=$exclusive",
                                        expected,
                                        r.route(key, exclusive),
                                    )
                                    checked++
                                }
                            }
                        }
                    }
                }
            }
        }
        // 4 模式 × 2 home × 2 back × 2 pass × 2 绑定集 × 5 键 × 2 独占 = 640 格
        assertEquals(640, checked)
    }

    // ------------------------------------------------------------ 零副作用硬约束

    /**
     * 「没有任何键需要拦」⇒ 绝不 grab ⇒ 实际传进 route 的 exclusive 恒为 false
     * ⇒ 每个键都必须是 IGNORED（不注入、不回注、不计数）。
     *
     * 这是设计 Shared Knowledge 第 1 条的安全阀：没有拦截需求却独占，
     * 会让手柄对所有 App 失效；而没有独占却回注，会让每个键双触发。
     */
    @Test
    fun `no interception need never routes anything but IGNORED`() {
        val policies = listOf(
            InterceptPolicy(
                mode = InterceptMode.NONE,
                interceptHome = false,
                passThrough = true,
                interceptGamepadBack = false,
            ),
            InterceptPolicy(
                mode = InterceptMode.NONE,
                interceptHome = false,
                passThrough = false,
                interceptGamepadBack = false,
            ),
            // 无绑定
            InterceptPolicy(mode = InterceptMode.MAPPED, interceptHome = false, interceptGamepadBack = false),
            // 无绑定无 extra
            InterceptPolicy(
                mode = InterceptMode.MAPPED_AND_EXTRA,
                interceptHome = false,
                interceptGamepadBack = false,
            ),
        )
        for (policy in policies) {
            val r = router(policy, emptySet())
            assertFalse("该策略不应需要独占: $policy", r.needsExclusiveGrab())
            for (key in probeKeys + listOf(-1, Int.MAX_VALUE, 0)) {
                // 未独占（因为根本不会去 grab）时，唯一合法结果是不做任何事
                assertEquals("policy=$policy key=$key", Route.IGNORED, r.route(key, exclusiveActive = false))
            }
        }
    }

    @Test
    fun `mode NONE never intercepts any key even when home switch is on`() {
        // interceptHome 与 mode 是「或」关系：关掉 Home 开关后 NONE 必须彻底不拦
        val off = InterceptPolicy(mode = InterceptMode.NONE, interceptHome = false, interceptGamepadBack = false)
        val r = router(off, setOf(boundKey, homeKey, modeKey))
        for (key in probeKeys + listOf(0, 26, 115, 1000)) {
            assertFalse("mode=NONE 不该拦 key=$key", r.shouldIntercept(key))
        }
        assertFalse(r.needsExclusiveGrab())

        // 但 Home 开关是独立维度：mode=NONE + interceptHome=true 仍要拦 Home 类键
        // （0.1.7 起 Home 类只剩真 Home 键，M 键已移出）
        val on = off.copy(interceptHome = true)
        val r2 = router(on, setOf(boundKey))
        assertTrue(r2.shouldIntercept(homeKey))
        assertFalse("M 键（BUTTON_MODE）已移出 Home 类集合", r2.shouldIntercept(modeKey))
        assertFalse(r2.shouldIntercept(boundKey))
        assertTrue("有 Home 要拦就必须独占", r2.needsExclusiveGrab())
    }

    @Test
    fun `mode ALL intercepts every key including unmapped ones`() {
        val policy = InterceptPolicy(mode = InterceptMode.ALL, interceptHome = false)
        val r = router(policy, setOf(boundKey))
        assertTrue(r.needsExclusiveGrab())
        for (key in listOf(-1, 0, 3, 4, 97, 110, 1000, Int.MAX_VALUE)) {
            assertTrue("mode=ALL 必须拦 key=$key", r.shouldIntercept(key))
            // 有绑定 → MAPPED；无绑定 → SWALLOWED。绝不可能是 PASS_THROUGH（否则等于没拦）
            val route = r.route(key, exclusiveActive = true)
            if (key == boundKey) {
                assertEquals(Route.MAPPED, route)
            } else {
                assertEquals(Route.SWALLOWED, route)
            }
        }
    }

    @Test
    fun `mode ALL with passThrough still never passes unmapped keys through`() {
        // passThrough 只对「未拦截」的键有意义；ALL 模式下不存在未拦截的键
        val policy = InterceptPolicy(mode = InterceptMode.ALL, interceptHome = false, passThrough = true)
        val r = router(policy, emptySet())
        assertFalse(
            "ALL + passThrough=true 绝不能产生 PASS_THROUGH",
            (0..400).any { r.route(it, exclusiveActive = true) == Route.PASS_THROUGH },
        )
    }

    @Test
    fun `mapped and extra intercepts extra keys only when listed`() {
        val listed = InterceptPolicy(
            mode = InterceptMode.MAPPED_AND_EXTRA,
            extraKeys = listOf(extraKey),
            interceptHome = false,
        )
        val r = router(listed, setOf(boundKey))
        assertTrue("extraKeys 里的键必须被拦", r.shouldIntercept(extraKey))
        assertTrue(r.needsExclusiveGrab())
        assertEquals(Route.SWALLOWED, r.route(extraKey, exclusiveActive = true))
        assertEquals(Route.PASS_THROUGH, r.route(otherKey, exclusiveActive = true))

        val notListed = listed.copy(extraKeys = listOf(82)) // MENU，不是 probeKeys 里的 BACK
        val r2 = router(notListed, setOf(boundKey))
        assertFalse("未列入 extraKeys 的键不该被拦", r2.shouldIntercept(extraKey))
        assertEquals(Route.PASS_THROUGH, r2.route(extraKey, exclusiveActive = true))
    }

    @Test
    fun `needsExclusiveGrab is exactly hasAnyInterception of the live policy`() {
        // 逐格交叉验证：needsExclusiveGrab 与 shouldIntercept 在「全键空间」上必须自洽
        for (mode in InterceptMode.entries) {
            for (interceptHome in listOf(true, false)) {
                for (interceptGamepadBack in listOf(true, false)) {
                    for (mapped in listOf(setOf(boundKey), emptySet())) {
                        val policy = InterceptPolicy(
                            mode = mode,
                            extraKeys = listOf(extraKey),
                            interceptHome = interceptHome,
                            interceptGamepadBack = interceptGamepadBack,
                        )
                        val r = router(policy, mapped)
                        val anyIntercepted = (probeKeys + listOf(-1, Int.MAX_VALUE)).any { r.shouldIntercept(it) }
                        assertEquals(
                            "mode=$mode home=$interceptHome back=$interceptGamepadBack mapped=$mapped",
                            anyIntercepted,
                            r.needsExclusiveGrab(),
                        )
                    }
                }
            }
        }
    }

    @Test
    fun `route is a total function over extreme key codes`() {
        // 真机上 evCode 翻译失败时会传进各种垃圾值，路由不许抛异常
        val r = router(InterceptPolicy(), setOf(boundKey))
        for (key in listOf(Int.MIN_VALUE, -1, 0, Int.MAX_VALUE)) {
            for (exclusive in listOf(true, false)) {
                r.route(key, exclusive)
            }
        }
    }
}
