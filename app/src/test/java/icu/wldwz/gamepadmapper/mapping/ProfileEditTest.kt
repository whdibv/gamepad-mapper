package icu.wldwz.gamepadmapper.mapping

import icu.wldwz.gamepadmapper.protocol.ActionType
import icu.wldwz.gamepadmapper.protocol.KeyBinding
import icu.wldwz.gamepadmapper.protocol.MappingProfile
import icu.wldwz.gamepadmapper.protocol.ProfileBundle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 方案编辑纯逻辑测试（T6：改名 / 绑定草稿校验 / 编辑写回 / 新建 id 防撞）。
 *
 * 这些规则直接决定「映射方案能不能存对」：坐标越界、SWIPE 缺终点、
 * 改键位时留下重复绑定都是实测会踩到的坑，逐条钉死。
 */
class ProfileEditTest {

    private fun draft(
        keyCode: Int = 96,
        action: ActionType = ActionType.TAP,
        x: String = "0.50",
        y: String = "0.50",
        x2: String = "0.80",
        y2: String = "0.50",
        holdMs: String = "50",
        durationMs: String = "200",
    ) = BindingDraft(keyCode, action, x, y, x2, y2, holdMs, durationMs)

    // ── 方案改名 ────────────────────────────────────────────────

    @Test
    fun `profile name is trimmed`() {
        assertEquals("方案 A", normalizeProfileName("  方案 A  "))
        assertEquals("方案", normalizeProfileName("\u3000方案\u3000"))
    }

    @Test
    fun `blank profile name is rejected`() {
        assertNull(normalizeProfileName(""))
        assertNull(normalizeProfileName("   "))
        assertNull(normalizeProfileName("\u3000\t\n"))
    }

    @Test
    fun `name with inner spaces is preserved`() {
        assertEquals("新 方案", normalizeProfileName(" 新 方案 "))
    }

    // ── 新建 id 防撞 ────────────────────────────────────────────

    @Test
    fun `new id uses timestamp when free`() {
        assertEquals("profile-1000", newProfileId(emptyList(), 1000L))
    }

    @Test
    fun `same millisecond gets a suffix instead of colliding`() {
        val first = newProfileId(emptyList(), 1000L)
        val second = newProfileId(listOf(first), 1000L)
        val third = newProfileId(listOf(first, second), 1000L)

        assertEquals("profile-1000", first)
        assertEquals("profile-1000-2", second)
        assertEquals("profile-1000-3", third)
        assertNotEquals(first, second)
    }

    @Test
    fun `double click new in the same millisecond keeps both profiles`() {
        // 模拟连点两次「新建」：时间戳相同，但两次都必须留在 bundle 里
        val id1 = newProfileId(emptyList(), 42L)
        val bundle1 = ProfileBundle().upsert(MappingProfile(id = id1, name = DEFAULT_PROFILE_NAME))
        val id2 = newProfileId(bundle1.profiles.map { it.id }, 42L)
        val bundle2 = bundle1.upsert(MappingProfile(id = id2, name = DEFAULT_PROFILE_NAME))

        assertEquals(2, bundle2.profiles.size)
        assertEquals(2, bundle2.profiles.map { it.id }.toSet().size)
    }

    // ── 绑定草稿校验 ────────────────────────────────────────────

    @Test
    fun `default tap draft is valid`() {
        val result = draft().validate()
        assertTrue(result is BindingDraftResult.Valid)
        val b = (result as BindingDraftResult.Valid).binding
        assertEquals(ActionType.TAP, b.action)
        assertEquals(0.5f, b.x, 0f)
        assertEquals(0.5f, b.y, 0f)
        assertEquals(KeyBinding.DEFAULT_TAP_HOLD_MS, b.holdMs)
        assertEquals(KeyBinding.DEFAULT_SWIPE_DURATION_MS, b.durationMs)
    }

    @Test
    fun `start coordinates must be within 0 to 1`() {
        for (bad in listOf("1.01", "-0.01", "abc", "", "NaN", "Infinity")) {
            val result = draft(x = bad).validate()
            assertTrue("x=$bad 应判非法", result is BindingDraftResult.Invalid)
        }
        for (bad in listOf("1.01", "-0.01", "abc", "", "NaN")) {
            val result = draft(y = bad).validate()
            assertTrue("y=$bad 应判非法", result is BindingDraftResult.Invalid)
        }
        // 边界 0 与 1 合法
        assertTrue(draft(x = "0", y = "1").validate() is BindingDraftResult.Valid)
    }

    @Test
    fun `swipe requires an end point within 0 to 1`() {
        for (bad in listOf("1.01", "-0.1", "abc", "", "NaN")) {
            assertTrue(
                "x2=$bad 应判非法",
                draft(action = ActionType.SWIPE, x2 = bad).validate() is BindingDraftResult.Invalid,
            )
            assertTrue(
                "y2=$bad 应判非法",
                draft(action = ActionType.SWIPE, y2 = bad).validate() is BindingDraftResult.Invalid,
            )
        }
    }

    @Test
    fun `swipe carries end point into the binding`() {
        val result = draft(
            action = ActionType.SWIPE, x = "0.20", y = "0.30", x2 = "0.80", y2 = "0.70",
            durationMs = "350",
        ).validate()
        assertTrue(result is BindingDraftResult.Valid)
        val b = (result as BindingDraftResult.Valid).binding
        assertEquals(ActionType.SWIPE, b.action)
        assertEquals(0.20f, b.x, 0f)
        assertEquals(0.30f, b.y, 0f)
        assertEquals(0.80f, b.x2, 0f)
        assertEquals(0.70f, b.y2, 0f)
        assertEquals(350L, b.durationMs)
    }

    @Test
    fun `non swipe ignores end point input and fills it with the start point`() {
        val result = draft(action = ActionType.TAP, x = "0.25", y = "0.75", x2 = "垃圾", y2 = "9").validate()
        assertTrue(result is BindingDraftResult.Valid)
        val b = (result as BindingDraftResult.Valid).binding
        assertEquals("TAP 的终点应回填为起点", 0.25f, b.x2, 0f)
        assertEquals(0.75f, b.y2, 0f)
    }

    @Test
    fun `holdMs must be a non negative integer`() {
        assertTrue(draft(holdMs = "0").validate() is BindingDraftResult.Valid)
        assertTrue(draft(holdMs = "80").validate() is BindingDraftResult.Valid)
        assertTrue(draft(holdMs = "-1").validate() is BindingDraftResult.Invalid)
        assertTrue(draft(holdMs = "abc").validate() is BindingDraftResult.Invalid)
        assertTrue(draft(holdMs = "1.5").validate() is BindingDraftResult.Invalid)
        assertTrue(draft(holdMs = "").validate() is BindingDraftResult.Invalid)
        assertTrue(draft(holdMs = "${MAX_TIMING_MS + 1}").validate() is BindingDraftResult.Invalid)
    }

    @Test
    fun `durationMs must be a positive integer`() {
        assertTrue(draft(durationMs = "1").validate() is BindingDraftResult.Valid)
        assertTrue(draft(durationMs = "0").validate() is BindingDraftResult.Invalid)
        assertTrue(draft(durationMs = "-5").validate() is BindingDraftResult.Invalid)
        assertTrue(draft(durationMs = "abc").validate() is BindingDraftResult.Invalid)
        assertTrue(draft(durationMs = "${MAX_TIMING_MS + 1}").validate() is BindingDraftResult.Invalid)
    }

    @Test
    fun `switching a degenerate tap draft to swipe prefills a non degenerate end point`() {
        val tap = draft(action = ActionType.TAP, x = "0.50", y = "0.50", x2 = "0.50", y2 = "0.50")
        val swipe = tap.withAction(ActionType.SWIPE)

        assertEquals(ActionType.SWIPE, swipe.action)
        assertEquals(BindingDraft.DEFAULT_X2, swipe.x2)
        assertEquals(BindingDraft.DEFAULT_Y2, swipe.y2)
        assertTrue(
            "终点不得与起点重合（否则滑动退化成原地）",
            swipe.x2 != swipe.x || swipe.y2 != swipe.y,
        )
    }

    @Test
    fun `switching to swipe keeps an explicit end point`() {
        val tap = draft(action = ActionType.TAP, x = "0.2", y = "0.3", x2 = "0.9", y2 = "0.9")
        val swipe = tap.withAction(ActionType.SWIPE)

        assertEquals("0.9", swipe.x2)
        assertEquals("0.9", swipe.y2)
    }

    @Test
    fun `switching to swipe at the default end point still prefills a non degenerate end point`() {
        // D1：起点恰好是历史默认终点 (0.80, 0.50) 时，不能原样填回 0.80/0.50
        val tap = draft(action = ActionType.TAP, x = "0.80", y = "0.50", x2 = "0.80", y2 = "0.50")
        val swipe = tap.withAction(ActionType.SWIPE)

        val sx = swipe.x.toFloat()
        val sy = swipe.y.toFloat()
        val ex = swipe.x2.toFloat()
        val ey = swipe.y2.toFloat()
        assertTrue("终点必须与起点不重合（至少一个坐标不同）", ex != sx || ey != sy)
        assertTrue("x2 必须在 0..1", ex in 0f..1f)
        assertTrue("y2 必须在 0..1", ey in 0f..1f)
        assertTrue("预填后的草稿必须能通过校验", swipe.validate() is BindingDraftResult.Valid)
    }

    @Test
    fun `switching to swipe at any start point never prefills a degenerate end point`() {
        val starts = listOf(
            "0.80" to "0.50", "0.80" to "0.20", "0.20" to "0.50", "0.50" to "0.20",
            "0.00" to "0.00", "1.00" to "1.00", "0.50" to "0.50",
        )
        for ((sx, sy) in starts) {
            val tap = draft(action = ActionType.TAP, x = sx, y = sy, x2 = sx, y2 = sy)
            val swipe = tap.withAction(ActionType.SWIPE)
            val ex = swipe.x2.toFloat()
            val ey = swipe.y2.toFloat()
            assertTrue(
                "起点 ($sx, $sy) 预填后仍退化",
                ex != sx.toFloat() || ey != sy.toFloat(),
            )
            assertTrue("起点 ($sx, $sy) 预填越界", ex in 0f..1f && ey in 0f..1f)
            assertTrue(swipe.validate() is BindingDraftResult.Valid)
        }
    }

    @Test
    fun `switching to swipe at another start still prefills the default end point`() {
        val tap = draft(action = ActionType.TAP, x = "0.30", y = "0.60", x2 = "0.30", y2 = "0.60")
        val swipe = tap.withAction(ActionType.SWIPE)

        assertEquals("起点不是 (0.80, 0.50) 时行为不变", "0.80", swipe.x2)
        assertEquals("0.50", swipe.y2)
    }

    @Test
    fun `switching to non swipe leaves the end point untouched`() {
        val swipe = draft(action = ActionType.SWIPE, x = "0.2", y = "0.3", x2 = "0.9", y2 = "0.9")
        val tap = swipe.withAction(ActionType.TAP)

        assertEquals(ActionType.TAP, tap.action)
        assertEquals("0.9", tap.x2)
    }

    // ── 已有绑定 → 草稿 → 校验 往返 ──────────────────────────────

    @Test
    fun `draft from existing swipe binding round trips exactly`() {
        val original = KeyBinding(
            keyCode = 99,
            action = ActionType.SWIPE,
            x = 0.1234f,
            y = 0.5678f,
            x2 = 0.8765f,
            y2 = 0.4321f,
            holdMs = 70,
            durationMs = 420,
        )
        val result = BindingDraft.from(original).validate()
        assertTrue(result is BindingDraftResult.Valid)
        assertEquals(original, (result as BindingDraftResult.Valid).binding)
    }

    @Test
    fun `draft from existing tap binding round trips exactly`() {
        val original = KeyBinding(
            keyCode = 96,
            action = ActionType.TAP,
            x = 0.5f,
            y = 0.5f,
            holdMs = 65,
            durationMs = 200,
        )
        val result = BindingDraft.from(original).validate()
        assertEquals(original, (result as BindingDraftResult.Valid).binding)
    }

    // ── 编辑写回（putBinding） ──────────────────────────────────

    private val a = KeyBinding(keyCode = 96, x = 0.1f, y = 0.1f)
    private val b = KeyBinding(keyCode = 97, x = 0.2f, y = 0.2f)

    @Test
    fun `editing a binding in place replaces its fields`() {
        val p = MappingProfile("p", "方案").upsert(a).upsert(b)
        val edited = KeyBinding(keyCode = 96, action = ActionType.SWIPE, x = 0.3f, y = 0.4f, x2 = 0.9f, y2 = 0.8f, durationMs = 300)

        val next = p.putBinding(edited, originalKeyCode = 96)

        assertEquals(2, next.bindings.size)
        assertEquals(edited, next.find(96))
        assertEquals(b, next.find(97))
    }

    @Test
    fun `changing the key of an edited binding removes the old key`() {
        val p = MappingProfile("p", "方案").upsert(a).upsert(b)
        val edited = KeyBinding(keyCode = 98, x = 0.6f, y = 0.6f)

        val next = p.putBinding(edited, originalKeyCode = 96)

        assertEquals(2, next.bindings.size)
        assertNull("旧键位 96 必须移除", next.find(96))
        assertEquals(edited, next.find(98))
        assertEquals(b, next.find(97))
    }

    @Test
    fun `changing to an occupied key overwrites the old binding and drops the old key`() {
        val p = MappingProfile("p", "方案").upsert(a).upsert(b)
        val edited = KeyBinding(keyCode = 97, action = ActionType.HOLD, x = 0.7f, y = 0.7f)

        val next = p.putBinding(edited, originalKeyCode = 96)

        assertEquals("96 被改走、97 被覆盖：只剩一条", 1, next.bindings.size)
        assertNull(next.find(96))
        assertEquals(edited, next.find(97))
    }

    @Test
    fun `adding a new binding onto an occupied key overwrites it via upsert`() {
        val p = MappingProfile("p", "方案").upsert(a).upsert(b)
        val added = KeyBinding(keyCode = 96, action = ActionType.HOLD, x = 0.9f, y = 0.9f)

        val next = p.putBinding(added, originalKeyCode = null)

        assertEquals(2, next.bindings.size)
        assertEquals(added, next.find(96))
        assertEquals(b, next.find(97))
    }

    @Test
    fun `editing never leaves duplicate key codes`() {
        val p = MappingProfile("p", "方案").upsert(a).upsert(b)
        val next = p.putBinding(KeyBinding(keyCode = 97, x = 0.5f, y = 0.5f), originalKeyCode = 96)

        assertEquals(next.bindings.size, next.bindings.map { it.keyCode }.toSet().size)
    }
}
