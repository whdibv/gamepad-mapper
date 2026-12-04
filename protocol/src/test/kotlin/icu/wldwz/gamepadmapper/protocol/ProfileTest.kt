package icu.wldwz.gamepadmapper.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 映射配置格式测试（跨端共用格式，PC 端读同一份 JSON）。
 */
class ProfileTest {

    private fun binding(key: Int = 96, x: Float = 0.5f, y: Float = 0.5f) =
        KeyBinding(keyCode = key, x = x, y = y)

    // ------------------------------------------------------------ 绑定

    @Test
    fun `binding defaults are sane`() {
        val b = binding()
        assertEquals(ActionType.TAP, b.action)
        assertEquals(KeyBinding.DEFAULT_TAP_HOLD_MS, b.holdMs)
        assertEquals(b.x, b.x2, 0.0f)
        assertEquals(b.y, b.y2, 0.0f)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `binding rejects out of range x`() {
        KeyBinding(keyCode = 96, x = 1.5f, y = 0.5f)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `binding rejects negative y`() {
        KeyBinding(keyCode = 96, x = 0.5f, y = -0.1f)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `binding rejects zero duration`() {
        KeyBinding(keyCode = 96, x = 0.5f, y = 0.5f, action = ActionType.SWIPE, durationMs = 0)
    }

    @Test
    fun `boundary coordinates are accepted`() {
        KeyBinding(keyCode = 96, x = 0f, y = 0f)
        KeyBinding(keyCode = 96, x = 1f, y = 1f)
    }

    // ------------------------------------------------------------ 方案

    @Test
    fun `upsert replaces binding with same keyCode`() {
        val p = MappingProfile("p", "测试")
            .upsert(binding(key = 96, x = 0.1f))
            .upsert(binding(key = 96, x = 0.9f))

        assertEquals(1, p.bindings.size)
        assertEquals(0.9f, p.find(96)!!.x, 0.0f)
    }

    @Test
    fun `remove drops binding`() {
        val p = MappingProfile("p", "测试").upsert(binding(96)).upsert(binding(97))
        assertEquals(1, p.remove(96).bindings.size)
        assertNull(p.remove(96).find(96))
    }

    @Test
    fun `find returns null for missing key`() {
        assertNull(MappingProfile("p", "测试").find(1234))
    }

    // ------------------------------------------------------------ Bundle

    @Test
    fun `first upsert becomes active`() {
        val bundle = ProfileBundle().upsert(MappingProfile("a", "方案A"))
        assertEquals("a", bundle.activeId)
        assertNotNull(bundle.active)
    }

    @Test
    fun `second upsert does not steal active`() {
        val bundle = ProfileBundle()
            .upsert(MappingProfile("a", "方案A"))
            .upsert(MappingProfile("b", "方案B"))

        assertEquals("a", bundle.activeId)
        assertEquals(2, bundle.profiles.size)
    }

    @Test
    fun `upsert replaces profile with same id`() {
        val bundle = ProfileBundle()
            .upsert(MappingProfile("a", "旧名"))
            .upsert(MappingProfile("a", "新名"))

        assertEquals(1, bundle.profiles.size)
        assertEquals("新名", bundle.profiles.first().name)
    }

    @Test
    fun `removing active profile switches to another`() {
        val bundle = ProfileBundle()
            .upsert(MappingProfile("a", "A"))
            .upsert(MappingProfile("b", "B"))
            .remove("a")

        assertEquals("b", bundle.activeId)
    }

    @Test
    fun `removing last profile leaves no active`() {
        val bundle = ProfileBundle().upsert(MappingProfile("a", "A")).remove("a")
        assertNull(bundle.activeId)
        assertNull(bundle.active)
    }

    @Test
    fun `activate ignores unknown id`() {
        val bundle = ProfileBundle().upsert(MappingProfile("a", "A")).activate("不存在")
        assertEquals("a", bundle.activeId)
    }

    @Test
    fun `activate switches to known id`() {
        val bundle = ProfileBundle()
            .upsert(MappingProfile("a", "A"))
            .upsert(MappingProfile("b", "B"))
            .activate("b")

        assertEquals("b", bundle.activeId)
    }

    // ------------------------------------------------------------ 序列化

    @Test
    fun `json round trip preserves everything`() {
        val original = ProfileBundle()
            .upsert(
                MappingProfile(
                    id = "p1",
                    name = "原神",
                    bindings = listOf(
                        KeyBinding(96, ActionType.TAP, 0.25f, 0.75f, holdMs = 60),
                        KeyBinding(97, ActionType.HOLD, 0.1f, 0.2f),
                        KeyBinding(99, ActionType.SWIPE, 0.3f, 0.4f, 0.6f, 0.8f, durationMs = 300),
                    ),
                ),
            )

        val decoded = ProfileBundle.decode(ProfileBundle.encode(original))

        assertNotNull(decoded)
        assertEquals(original, decoded)
    }

    @Test
    fun `action type serializes as stable lowercase names`() {
        val text = ProfileBundle.encode(
            ProfileBundle().upsert(
                MappingProfile("p", "x", listOf(KeyBinding(96, ActionType.SWIPE, 0f, 0f))),
            ),
        )
        assertTrue("SWIPE 应序列化为 \"swipe\" 以便跨端稳定", text.contains("\"swipe\""))
        assertFalse(text.contains("\"SWIPE\""))
    }

    @Test
    fun `decode returns null on garbage`() {
        assertNull(ProfileBundle.decode("not json"))
        assertNull(ProfileBundle.decode(""))
        assertNull(ProfileBundle.decode("[1,2,3]")) // 顶层类型不对
        assertNull(ProfileBundle.decode("""{"profiles": "不是数组"}"""))
    }

    @Test
    fun `decode empty object yields empty bundle`() {
        // 所有字段都有默认值，空对象是合法的「还没有任何方案」，不应视为损坏
        val decoded = ProfileBundle.decode("{}")
        assertNotNull(decoded)
        assertTrue(decoded!!.profiles.isEmpty())
        assertNull(decoded.activeId)
    }

    @Test
    fun `decode tolerates unknown keys from newer versions`() {
        val text = """
            {
              "version": 1,
              "profiles": [
                {"id":"p","name":"n","bindings":[],"futureField":123}
              ],
              "activeId": "p",
              "anotherFuture": {"a": 1}
            }
        """.trimIndent()

        val decoded = ProfileBundle.decode(text)
        assertNotNull(decoded)
        assertEquals("p", decoded!!.activeId)
    }

    @Test
    fun `empty bundle encodes and decodes`() {
        val decoded = ProfileBundle.decode(ProfileBundle.encode(ProfileBundle()))
        assertEquals(ProfileBundle.CURRENT_VERSION, decoded!!.version)
        assertTrue(decoded.profiles.isEmpty())
    }
}
