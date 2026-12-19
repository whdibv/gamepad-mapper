package icu.wldwz.gamepadmapper.protocol

import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 拦截策略真值表 + 旧 JSON 兼容测试（T3 T01 验收）。
 *
 * 这里覆盖的是「哪些键不允许系统同时响应」这一唯一决策点的**全部**组合，
 * 因为它是 T3 唯一能完整自动化验证的部分（设备侧行为只能上机验）。
 */
class InterceptPolicyTest {

    private val mapped = setOf(96, 97) // KEYCODE_BUTTON_A / BUTTON_B 之类
    private val empty = emptySet<Int>()

    // ------------------------------------------------------------ shouldIntercept 真值表

    @Test
    fun `mode none never intercepts ordinary keys`() {
        val p = InterceptPolicy(mode = InterceptMode.NONE, interceptHome = false)
        assertFalse(p.shouldIntercept(96, mapped))
        assertFalse(p.shouldIntercept(1234, mapped))
        assertFalse(p.shouldIntercept(1234, empty))
    }

    @Test
    fun `mode mapped intercepts only bound keys`() {
        val p = InterceptPolicy(mode = InterceptMode.MAPPED, interceptHome = false)
        assertTrue(p.shouldIntercept(96, mapped))
        assertFalse(p.shouldIntercept(98, mapped))
    }

    @Test
    fun `mode mapped_extra intercepts bindings and extra keys`() {
        val p = InterceptPolicy(
            mode = InterceptMode.MAPPED_AND_EXTRA,
            extraKeys = listOf(4, 82), // BACK / MENU
            interceptHome = false,
        )
        assertTrue("绑定键", p.shouldIntercept(96, mapped))
        assertTrue("extraKeys 中的键", p.shouldIntercept(4, mapped))
        assertFalse("都不在集合里", p.shouldIntercept(200, mapped))
    }

    @Test
    fun `mode all intercepts everything`() {
        val p = InterceptPolicy(mode = InterceptMode.ALL, interceptHome = false)
        assertTrue(p.shouldIntercept(96, mapped))
        assertTrue(p.shouldIntercept(9999, empty))
    }

    @Test
    fun `interceptHome overrides mode none for home keys`() {
        val p = InterceptPolicy(mode = InterceptMode.NONE, interceptHome = true)
        assertTrue("KEYCODE_HOME", p.shouldIntercept(GamepadKeyCodes.HOME, empty))
        assertFalse("KEYCODE_BUTTON_MODE(M 键) 已移出 Home 集合，不再被默认吞掉", p.shouldIntercept(GamepadKeyCodes.BUTTON_MODE, empty))
        assertFalse("普通键仍不拦", p.shouldIntercept(96, empty))
    }

    @Test
    fun `interceptHome false lets home through when not mapped`() {
        val p = InterceptPolicy(mode = InterceptMode.MAPPED, interceptHome = false)
        assertFalse(p.shouldIntercept(GamepadKeyCodes.HOME, empty))
        // 但一旦 Home 被显式绑定，MAPPED 语义下依然要拦
        assertTrue(p.shouldIntercept(GamepadKeyCodes.HOME, setOf(GamepadKeyCodes.HOME)))
    }

    @Test
    fun `back and menu are not home keys`() {
        val p = InterceptPolicy(mode = InterceptMode.NONE, interceptHome = true)
        assertFalse(p.shouldIntercept(GamepadKeyCodes.BACK, empty))
        assertFalse(p.shouldIntercept(GamepadKeyCodes.MENU, empty))
    }

    // ------------------------------------------------------------ hasAnyInterception

    @Test
    fun `hasAnyInterception is true whenever home is intercepted`() {
        // interceptHome 默认 true → 即使没有任何绑定也值得独占（防误触回桌面）
        assertTrue(InterceptPolicy(mode = InterceptMode.NONE).hasAnyInterception(empty))
        assertTrue(InterceptPolicy(mode = InterceptMode.MAPPED).hasAnyInterception(empty))
    }

    @Test
    fun `hasAnyInterception false means must not grab`() {
        assertFalse(
            InterceptPolicy(mode = InterceptMode.NONE, interceptHome = false, interceptGamepadBack = false)
                .hasAnyInterception(empty),
        )
        assertFalse(
            InterceptPolicy(mode = InterceptMode.MAPPED, interceptHome = false, interceptGamepadBack = false)
                .hasAnyInterception(empty),
        )
        assertFalse(
            InterceptPolicy(
                mode = InterceptMode.MAPPED_AND_EXTRA,
                interceptHome = false,
                interceptGamepadBack = false,
            ).hasAnyInterception(empty),
        )
    }

    @Test
    fun `hasAnyInterception true for non-empty bindings or extra keys`() {
        assertTrue(
            InterceptPolicy(mode = InterceptMode.MAPPED, interceptHome = false, interceptGamepadBack = false)
                .hasAnyInterception(mapped),
        )
        assertTrue(
            InterceptPolicy(mode = InterceptMode.ALL, interceptHome = false, interceptGamepadBack = false)
                .hasAnyInterception(empty),
        )
        assertTrue(
            InterceptPolicy(
                mode = InterceptMode.MAPPED_AND_EXTRA,
                extraKeys = listOf(4),
                interceptHome = false,
                interceptGamepadBack = false,
            ).hasAnyInterception(empty),
        )
    }

    // ------------------------------------------------------------ 手柄返回类按键（B / Y）

    @Test
    fun `default policy intercepts button b and button y even without bindings`() {
        val p = InterceptPolicy()
        assertTrue("KEYCODE_BUTTON_B(97)", p.shouldIntercept(97, empty))
        assertTrue("KEYCODE_BUTTON_Y(100)", p.shouldIntercept(100, empty))
        assertFalse("KEYCODE_BUTTON_A(96) 不在返回类集合", p.shouldIntercept(96, empty))
    }

    @Test
    fun `interceptGamepadBack off lets button b and y through when unmapped`() {
        val p = InterceptPolicy(mode = InterceptMode.MAPPED, interceptGamepadBack = false)
        assertFalse(p.shouldIntercept(97, empty))
        assertFalse(p.shouldIntercept(100, empty))
        // 显式绑定了仍然按 MAPPED 拦
        assertTrue(p.shouldIntercept(97, setOf(97)))
    }

    @Test
    fun `interceptGamepadBack alone needs exclusive grab even with mode none`() {
        val p = InterceptPolicy(mode = InterceptMode.NONE, interceptHome = false, interceptGamepadBack = true)
        assertTrue(p.hasAnyInterception(empty))
        val off = p.copy(interceptGamepadBack = false)
        assertFalse(off.hasAnyInterception(empty))
    }

    @Test
    fun `gamepad back keys contain button b and button y`() {
        assertEquals(setOf(97, 100), InterceptPolicy.GAMEPAD_BACK_KEYS)
    }

    // ------------------------------------------------------------ 默认值

    @Test
    fun `default policy is mapped plus home interception plus pass through`() {
        val p = InterceptPolicy()
        assertEquals(InterceptMode.MAPPED, p.mode)
        assertTrue(p.interceptHome)
        assertTrue(p.interceptGamepadBack)
        assertTrue(p.passThrough)
        assertTrue(p.extraKeys.isEmpty())
    }

    @Test
    fun `system home keys only contain the real home key`() {
        // 0.1.7：M 键（BUTTON_MODE）不是 Home —— K40 实测被默认吞掉导致「按了没反应」，移出默认集合
        assertEquals(setOf(GamepadKeyCodes.HOME), InterceptPolicy.SYSTEM_HOME_KEYS)
        assertFalse(InterceptPolicy.SYSTEM_HOME_KEYS.contains(GamepadKeyCodes.BUTTON_MODE))
    }

    // ------------------------------------------------------------ 序列化 / 版本兼容

    @Test
    fun `old json without intercept field decodes to default policy`() {
        // T3 之前落盘的 JSON：profile 里没有 intercept 字段
        val oldJson = """
            {
              "version": 1,
              "profiles": [
                {
                  "id": "p1",
                  "name": "旧方案",
                  "bindings": [
                    {"keyCode": 96, "action": "tap", "x": 0.5, "y": 0.5}
                  ]
                }
              ],
              "activeId": "p1"
            }
        """.trimIndent()

        val decoded = ProfileBundle.decode(oldJson)
        assertNotNull(decoded)
        val profile = decoded!!.active
        assertNotNull(profile)
        assertEquals(InterceptPolicy(), profile!!.intercept)
        assertEquals(ProfileBundle.CURRENT_VERSION, decoded.version)
        assertEquals(setOf(96), profile.mappedKeys())
    }

    @Test
    fun `new json round trips intercept policy`() {
        val original = ProfileBundle().upsert(
            MappingProfile(
                id = "p1",
                name = "拦截方案",
                bindings = listOf(KeyBinding(keyCode = 96, x = 0.2f, y = 0.8f)),
                intercept = InterceptPolicy(
                    mode = InterceptMode.MAPPED_AND_EXTRA,
                    extraKeys = listOf(4, 82),
                    interceptHome = false,
                    passThrough = false,
                    interceptGamepadBack = false,
                ),
            ),
        )

        val decoded = ProfileBundle.decode(ProfileBundle.encode(original))
        assertNotNull(decoded)
        assertEquals(original, decoded)
        assertEquals(InterceptMode.MAPPED_AND_EXTRA, decoded!!.active!!.intercept.mode)
        assertEquals(listOf(4, 82), decoded.active!!.intercept.extraKeys)
        assertFalse(decoded.active!!.intercept.interceptHome)
        assertFalse(decoded.active!!.intercept.passThrough)
        assertFalse(decoded.active!!.intercept.interceptGamepadBack)
    }

    @Test
    fun `intercept mode serializes as stable lowercase names`() {
        val json = Json { encodeDefaults = true }
        val text = json.encodeToString(
            InterceptPolicy.serializer(),
            InterceptPolicy(mode = InterceptMode.MAPPED_AND_EXTRA),
        )
        assertTrue("mode 应序列化为 \"mapped_extra\" 以便跨端稳定: $text", text.contains("\"mapped_extra\""))
        assertFalse(text.contains("\"MAPPED_AND_EXTRA\""))
    }

    @Test
    fun `version stays 1 because new field has default`() {
        // bump 版本会让旧 reader / PC 端无谓拒绝，故必须保持 1
        assertEquals(1, ProfileBundle.CURRENT_VERSION)
    }

    @Test
    fun `mappedKeys deduplicates and ignores empty bindings`() {
        val profile = MappingProfile(
            id = "p",
            name = "n",
            bindings = listOf(
                KeyBinding(keyCode = 96, x = 0f, y = 0f),
                KeyBinding(keyCode = 96, x = 1f, y = 1f), // upsert 语义外的人工重复
            ),
        )
        assertEquals(setOf(96), profile.mappedKeys())
        assertTrue(MappingProfile(id = "e", name = "e").mappedKeys().isEmpty())
    }
}
