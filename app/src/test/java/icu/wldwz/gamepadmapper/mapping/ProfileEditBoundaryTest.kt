package icu.wldwz.gamepadmapper.mapping

import icu.wldwz.gamepadmapper.protocol.ActionType
import icu.wldwz.gamepadmapper.protocol.InterceptMode
import icu.wldwz.gamepadmapper.protocol.InterceptPolicy
import icu.wldwz.gamepadmapper.protocol.KeyBinding
import icu.wldwz.gamepadmapper.protocol.MappingProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * T6 QA 独立边界测试（P0-1）—— 不复用工程师的用例，专打 [ProfileEdit.kt] 的边角。
 *
 * 关注点：
 * - `normalizeProfileName` 的各类空白（全角 / NBSP / 零宽）与超长输入；
 * - `newProfileId` 的「基础 id + 连续后缀都被占用」、空档回填、海量占用与同毫秒批量生成；
 * - `BindingDraft.validate` 的 NaN / Infinity / 越界 / 科学计数法 / 整数字段边界；
 * - `withAction` 的数值比较、非 SWIPE 回填语义、以及「起点恰好等于默认终点」时顺延到非退化终点；
 * - `putBinding` 的同键编辑 / 改到被占用键 / 旧键不存在 / 历史重复键；
 * - `MappingProfile.upsert` / `remove` 既有语义不回归。
 */
class ProfileEditBoundaryTest {

    private fun draft(
        keyCode: Int = 96,
        action: ActionType = ActionType.TAP,
        x: String = "0.50",
        y: String = "0.50",
        x2: String = "0.80",
        y2: String = "0.50",
        holdMs: String = "50",
        durationMs: String = "200",
    ) = BindingDraft(
        keyCode = keyCode,
        action = action,
        x = x,
        y = y,
        x2 = x2,
        y2 = y2,
        holdMs = holdMs,
        durationMs = durationMs,
    )

    private fun invalidMessage(result: BindingDraftResult): String {
        assertTrue("期望 Invalid，实际 $result", result is BindingDraftResult.Invalid)
        return (result as BindingDraftResult.Invalid).message
    }

    private fun validBinding(result: BindingDraftResult): KeyBinding {
        assertTrue("期望 Valid，实际 $result", result is BindingDraftResult.Valid)
        return (result as BindingDraftResult.Valid).binding
    }

    // ── normalizeProfileName ─────────────────────────────────────

    @Test
    fun `normalizeProfileName treats every blank-only input as null`() {
        val blanks = listOf(
            "",
            " ",
            "   ",
            "\t\n\r",
            "\u3000", // 全角空格（IDEOGRAPHIC SPACE）
            "\u3000\u3000",
            "\u00A0", // NBSP：Character.isSpaceChar 为 true，Kotlin trim 会去掉
            " \t\u3000\r\n\u00A0 ",
        )
        for (raw in blanks) {
            assertNull("raw=${raw.map { it.code }} 应判空白", normalizeProfileName(raw))
        }
    }

    @Test
    fun `normalizeProfileName trims mixed edges and preserves inner whitespace`() {
        assertEquals("A  B", normalizeProfileName(" \t\u3000A  B\u3000\n\r "))
        assertEquals("新 方案", normalizeProfileName("\u00A0新 方案\u00A0"))
        // 内部全角空格同样保留
        assertEquals("甲　乙", normalizeProfileName(" 甲　乙 "))
    }

    @Test
    fun `normalizeProfileName keeps 1000 char names as is without truncation`() {
        val longName = "名".repeat(1000)
        val result = normalizeProfileName("  $longName  ")
        assertEquals("实现不截断（需求未规定长度上限）", 1000, result?.length)
        assertEquals(longName, result)
    }

    /**
     * 观察项（不阻塞验收）：U+200B 零宽空格不是 Unicode 空白（Cf 类），
     * `trim()` 不会去掉它，所以「看起来全空」的名字能通过非空校验。
     * 记录现状，避免将来误以为是回归。
     */
    @Test
    fun `normalizeProfileName keeps zero width space as content (documented limitation)`() {
        assertEquals("\u200B", normalizeProfileName("\u200B"))
    }

    // ── newProfileId ─────────────────────────────────────────────

    @Test
    fun `newProfileId skips base and consecutive suffixed collisions`() {
        val existing = listOf("profile-123", "profile-123-2")
        assertEquals("profile-123-3", newProfileId(existing, 123L))
    }

    @Test
    fun `newProfileId fills the first free suffix gap`() {
        val existing = listOf("profile-123", "profile-123-3", "profile-123-4")
        assertEquals("profile-123-2", newProfileId(existing, 123L))
    }

    @Test
    fun `newProfileId returns base when only suffixed ids exist`() {
        assertEquals("profile-123", newProfileId(listOf("profile-123-2", "profile-123-3"), 123L))
    }

    @Test
    fun `newProfileId returns base for zero timestamp`() {
        assertEquals("profile-0", newProfileId(emptyList(), 0L))
    }

    @Test
    fun `newProfileId walks past a huge occupied suffix block without looping forever`() {
        // 极端构造：base 与 -2..-10000 全被占用 → 必须走到 -10001，且不能退化成死循环
        val existing = HashSet<String>()
        existing += "profile-7"
        for (n in 2..10_000) existing += "profile-7-$n"

        val start = System.nanoTime()
        val id = newProfileId(existing, 7L)
        val elapsedMs = (System.nanoTime() - start) / 1_000_000

        assertEquals("profile-7-10001", id)
        assertTrue("占用 1 万条也应很快结束，实测 ${elapsedMs}ms", elapsedMs < 1000)
        assertFalse(id in existing)
    }

    @Test
    fun `newProfileId never repeats across 2000 creations within one millisecond`() {
        val seen = HashSet<String>()
        repeat(2000) {
            val id = newProfileId(seen, 1_700_000_000_000L)
            assertTrue("重复 id: $id", seen.add(id))
        }
        assertEquals(2000, seen.size)
        assertTrue(seen.contains("profile-1700000000000"))
        assertTrue(seen.contains("profile-1700000000000-2"))
        assertTrue(seen.contains("profile-1700000000000-2000"))
    }

    // ── BindingDraft.validate：起点坐标 ───────────────────────────

    @Test
    fun `validate rejects NaN and infinities in start coordinates`() {
        val badValues = listOf("NaN", "Infinity", "-Infinity", "+Infinity", "1e39", "-1e39")
        for (bad in badValues) {
            invalidMessage(draft(x = bad).validate())
            invalidMessage(draft(y = bad).validate())
        }
    }

    @Test
    fun `validate rejects out of range start coordinates including 1 point 0001`() {
        for (bad in listOf("1.0001", "-0.0001", "1.01", "-0.01", "2", "-1")) {
            invalidMessage(draft(x = bad).validate())
            invalidMessage(draft(y = bad).validate())
        }
        // 闭区间端点合法
        for (good in listOf("0", "1", "0.0", "1.0", "0.999999", "0.000001")) {
            validBinding(draft(x = good).validate())
            validBinding(draft(y = good).validate())
        }
    }

    @Test
    fun `validate accepts scientific notation for coordinates`() {
        val b1 = validBinding(draft(x = "1e-4", y = "1.0E-4").validate())
        assertEquals(1e-4f, b1.x, 0f)
        assertEquals(1e-4f, b1.y, 0f)

        val b2 = validBinding(draft(x = "5E-1", y = "1e0").validate())
        assertEquals(0.5f, b2.x, 0f)
        assertEquals(1f, b2.y, 0f)

        // 科学计数法越界同样要拦住
        invalidMessage(draft(x = "1.5e0").validate())
        invalidMessage(draft(y = "1.0001e0").validate())
    }

    @Test
    fun `validate rejects empty garbage and comma decimal coordinate text`() {
        for (bad in listOf("", "  ", "abc", "0.5x", "0,5", "--0.5", "0.5.5")) {
            invalidMessage(draft(x = bad).validate())
            invalidMessage(draft(y = bad).validate())
        }
    }

    @Test
    fun `validate trims whitespace around numeric coordinate input`() {
        val b = validBinding(draft(x = " 0.5 ", y = "\t0.25\n").validate())
        assertEquals(0.5f, b.x, 0f)
        assertEquals(0.25f, b.y, 0f)
    }

    // ── BindingDraft.validate：SWIPE 终点 ─────────────────────────

    @Test
    fun `validate requires swipe end point inside 0 to 1 and rejects NaN infinity`() {
        for (bad in listOf("NaN", "Infinity", "-Infinity", "1e39", "1.0001", "-0.0001", "", "abc")) {
            invalidMessage(draft(action = ActionType.SWIPE, x2 = bad).validate())
            invalidMessage(draft(action = ActionType.SWIPE, y2 = bad).validate())
        }
        // 端点合法 + 科学计数法合法
        val b = validBinding(
            draft(action = ActionType.SWIPE, x2 = "1", y2 = "0").validate(),
        )
        assertEquals(1f, b.x2, 0f)
        assertEquals(0f, b.y2, 0f)

        val b2 = validBinding(draft(action = ActionType.SWIPE, x2 = "1e-4", y2 = "5e-1").validate())
        assertEquals(1e-4f, b2.x2, 0f)
        assertEquals(0.5f, b2.y2, 0f)
    }

    @Test
    fun `validate ignores garbage end point text for tap and hold`() {
        val tap = validBinding(draft(action = ActionType.TAP, x = "0.25", y = "0.75", x2 = "abc", y2 = "NaN").validate())
        assertEquals(0.25f, tap.x2, 0f)
        assertEquals(0.75f, tap.y2, 0f)

        val hold = validBinding(draft(action = ActionType.HOLD, x = "0.3", y = "0.4", x2 = "Infinity", y2 = "").validate())
        assertEquals(0.3f, hold.x2, 0f)
        assertEquals(0.4f, hold.y2, 0f)
    }

    // ── BindingDraft.validate：毫秒字段 ──────────────────────────

    @Test
    fun `validate enforces holdMs boundaries 0 and 60000 inclusive`() {
        assertEquals(0L, validBinding(draft(holdMs = "0").validate()).holdMs)
        assertEquals(60_000L, validBinding(draft(holdMs = "60000").validate()).holdMs)
        assertEquals(50L, validBinding(draft(holdMs = " 50 ").validate()).holdMs)

        for (bad in listOf("-1", "60001", "1.5", "1.0", "", "abc", "NaN", "1e3", "99999999999999999999")) {
            invalidMessage(draft(holdMs = bad).validate())
        }
    }

    @Test
    fun `validate enforces durationMs boundaries 1 and 60000 inclusive`() {
        assertEquals(1L, validBinding(draft(durationMs = "1").validate()).durationMs)
        assertEquals(60_000L, validBinding(draft(durationMs = "60000").validate()).durationMs)

        for (bad in listOf("0", "-1", "60001", "2.0", "", "abc", "NaN", "2e2", "99999999999999999999")) {
            invalidMessage(draft(durationMs = bad).validate())
        }
    }

    /**
     * 记录现状（观察项）：durationMs 对 TAP/HOLD 同样强制校验（字段始终显示、默认 200），
     * 清空后保存会报「滑动时长 durationMs ...」——提示文案对非滑动动作略拗口，但行为一致、不丢数据。
     */
    @Test
    fun `validate still requires a valid durationMs for tap and hold (documented strictness)`() {
        invalidMessage(draft(action = ActionType.TAP, durationMs = "").validate())
        invalidMessage(draft(action = ActionType.HOLD, durationMs = "0").validate())
        validBinding(draft(action = ActionType.TAP, durationMs = "200").validate())
    }

    // ── withAction ───────────────────────────────────────────────

    @Test
    fun `withAction tap to swipe prefills non degenerate end point when equal to start`() {
        val tap = draft(action = ActionType.TAP, x = "0.50", y = "0.50", x2 = "0.50", y2 = "0.50")
        val swipe = tap.withAction(ActionType.SWIPE)

        assertEquals(ActionType.SWIPE, swipe.action)
        assertEquals("0.80", swipe.x2)
        assertEquals("0.50", swipe.y2)
        assertNotEquals(swipe.x, swipe.x2)
    }

    @Test
    fun `withAction compares points numerically not textually`() {
        val tap = draft(action = ActionType.TAP, x = "0.5", y = "0.5", x2 = "0.50", y2 = "0.500")
        val swipe = tap.withAction(ActionType.SWIPE)
        assertEquals("数值相等即视为重合，应预填", "0.80", swipe.x2)
        assertEquals("0.50", swipe.y2)
    }

    @Test
    fun `withAction keeps a non degenerate end point when switching to swipe`() {
        val tap = draft(action = ActionType.TAP, x = "0.2", y = "0.3", x2 = "0.9", y2 = "0.9")
        val swipe = tap.withAction(ActionType.SWIPE)
        assertEquals("0.9", swipe.x2)
        assertEquals("0.9", swipe.y2)
    }

    @Test
    fun `withAction to hold leaves draft end point untouched and validate fills it with start`() {
        val swipe = draft(action = ActionType.SWIPE, x = "0.2", y = "0.3", x2 = "0.9", y2 = "0.8")
        val hold = swipe.withAction(ActionType.HOLD)

        assertEquals(ActionType.HOLD, hold.action)
        assertEquals("草稿文本不动", "0.9", hold.x2)
        assertEquals("0.8", hold.y2)

        val b = validBinding(hold.validate())
        assertEquals("校验时终点回填为起点", 0.2f, b.x2, 0f)
        assertEquals(0.3f, b.y2, 0f)
    }

    @Test
    fun `withAction swipe to tap leaves draft text but validate collapses end point to start`() {
        val swipe = draft(action = ActionType.SWIPE, x = "0.2", y = "0.3", x2 = "0.9", y2 = "0.8")
        val tap = swipe.withAction(ActionType.TAP)

        assertEquals(ActionType.TAP, tap.action)
        assertEquals("0.9", tap.x2)
        assertEquals("0.8", tap.y2)

        val b = validBinding(tap.validate())
        assertEquals(0.2f, b.x2, 0f)
        assertEquals(0.3f, b.y2, 0f)
    }

    @Test
    fun `withAction to swipe is idempotent`() {
        val tap = draft(action = ActionType.TAP, x = "0.50", y = "0.50", x2 = "0.50", y2 = "0.50")
        val once = tap.withAction(ActionType.SWIPE)
        val twice = once.withAction(ActionType.SWIPE)
        assertEquals(once, twice)
    }

    @Test
    fun `withAction to swipe does not prefill when start text is not numeric`() {
        val tap = draft(action = ActionType.TAP, x = "abc", y = "0.5", x2 = "0.5", y2 = "0.5")
        val swipe = tap.withAction(ActionType.SWIPE)
        assertEquals("起点不可解析时不做预填", "0.5", swipe.x2)
        invalidMessage(swipe.validate())
    }

    /**
     * 此用例原钉住 D1 缺口（起点恰为默认终点 (0.80, 0.50) 时预填后仍退化）；
     * D1 修复后改为断言非退化：候选终点按 `0.80/0.50 → 0.80/0.20 → …` 顺序取第一个
     * 与起点不重合的，因此此处应预填 `0.80/0.20`。
     */
    @Test
    fun `withAction to swipe prefills non-degenerate end when start equals default end point`() {
        val tap = draft(action = ActionType.TAP, x = "0.80", y = "0.50", x2 = "0.80", y2 = "0.50")
        val swipe = tap.withAction(ActionType.SWIPE)
        assertEquals("0.80", swipe.x2)
        assertEquals("0.20", swipe.y2)
        assertTrue(
            "终点必须与起点不重合（至少一个坐标不同）",
            swipe.x2.toFloat() != swipe.x.toFloat() || swipe.y2.toFloat() != swipe.y.toFloat(),
        )
        assertTrue("x2 必须在 0..1", swipe.x2.toFloat() in 0f..1f)
        assertTrue("y2 必须在 0..1", swipe.y2.toFloat() in 0f..1f)
        // 预填后的草稿仍能正常保存
        validBinding(swipe.validate())
    }

    /**
     * D1 修复复验（独立枚举，不照抄工程师的 7 个起点）：
     * 任何起点（含 4 个候选终点自身、边界 0/1、不同文本精度的同值）从退化 TAP 草稿切 SWIPE，
     * 预填结果都必须与起点不重合、落在 0..1、且能通过校验。
     */
    @Test
    fun `withAction to swipe never prefills an end point equal to the start across candidate starts`() {
        val starts = listOf(
            "0.80" to "0.50", // 候选 1
            "0.80" to "0.20", // 候选 2
            "0.20" to "0.50", // 候选 3
            "0.50" to "0.20", // 候选 4
            "0.50" to "0.50",
            "0" to "0",
            "1" to "1",
            "0" to "1",
            "1" to "0",
            "0.123" to "0.456",
            "0.8" to "0.5", // 文本精度不同、数值等于候选 1
            "0.800" to "0.500",
        )
        for ((sx, sy) in starts) {
            val tap = draft(action = ActionType.TAP, x = sx, y = sy, x2 = sx, y2 = sy)
            val swipe = tap.withAction(ActionType.SWIPE)
            val ex = swipe.x2.trim().toFloat()
            val ey = swipe.y2.trim().toFloat()
            assertTrue(
                "起点 ($sx, $sy) 预填后仍退化：终点 (${swipe.x2}, ${swipe.y2})",
                ex != sx.toFloat() || ey != sy.toFloat(),
            )
            assertTrue("起点 ($sx, $sy) 预填越界", ex in 0f..1f && ey in 0f..1f)
            validBinding(swipe.validate())
        }
    }

    // ── putBinding ───────────────────────────────────────────────

    private val a = KeyBinding(keyCode = 96, x = 0.1f, y = 0.1f)
    private val b = KeyBinding(keyCode = 97, x = 0.2f, y = 0.2f)

    @Test
    fun `putBinding with same original key updates in place without changing count`() {
        val p = MappingProfile("p", "方案").upsert(a).upsert(b)
        val edited = KeyBinding(keyCode = 96, action = ActionType.SWIPE, x = 0.3f, y = 0.4f, x2 = 0.9f, y2 = 0.8f, durationMs = 300)

        val next = p.putBinding(edited, originalKeyCode = 96)

        assertEquals(2, next.bindings.size)
        assertEquals(edited, next.find(96))
        assertEquals(b, next.find(97))
    }

    @Test
    fun `putBinding changing to an occupied key replaces the occupant and drops count by one`() {
        val p = MappingProfile("p", "方案").upsert(a).upsert(b)
        val edited = KeyBinding(keyCode = 97, action = ActionType.HOLD, x = 0.7f, y = 0.7f)

        val next = p.putBinding(edited, originalKeyCode = 96)

        assertEquals(1, next.bindings.size)
        assertNull(next.find(96))
        assertEquals(edited, next.find(97))
        assertEquals(setOf(97), next.mappedKeys())
    }

    @Test
    fun `putBinding with a missing original key simply adds the new binding`() {
        val p = MappingProfile("p", "方案").upsert(b) // 只有 97
        val edited = KeyBinding(keyCode = 98, x = 0.5f, y = 0.5f)

        val next = p.putBinding(edited, originalKeyCode = 96) // 96 并不存在

        assertEquals(2, next.bindings.size)
        assertEquals(edited, next.find(98))
        assertEquals(b, next.find(97))
    }

    @Test
    fun `putBinding deduplicates legacy duplicate key codes on edit`() {
        // 构造一份「历史脏数据」：同一 keyCode 出现两条（正常路径不该产生，但旧文件可能）
        val p = MappingProfile("p", "方案", bindings = listOf(a, a.copy(x = 0.9f)))
        val edited = KeyBinding(keyCode = 96, x = 0.4f, y = 0.4f)

        val next = p.putBinding(edited, originalKeyCode = 96)

        assertEquals(1, next.bindings.size)
        assertEquals(edited, next.find(96))
    }

    @Test
    fun `putBinding preserves profile identity policy and pause flag`() {
        val policy = InterceptPolicy(mode = InterceptMode.ALL, interceptHome = false, passThrough = false)
        val p = MappingProfile(
            id = "p",
            name = "方案",
            bindings = listOf(a),
            intercept = policy,
            pauseOnScreenOff = false,
        )
        val next = p.putBinding(KeyBinding(keyCode = 96, x = 0.9f, y = 0.9f), originalKeyCode = 96)

        assertEquals("p", next.id)
        assertEquals("方案", next.name)
        assertEquals(policy, next.intercept)
        assertFalse(next.pauseOnScreenOff)
    }

    @Test
    fun `putBinding with null original key behaves as plain upsert`() {
        val p = MappingProfile("p", "方案").upsert(a).upsert(b)
        val added = KeyBinding(keyCode = 96, action = ActionType.HOLD, x = 0.9f, y = 0.9f)
        val replaced = p.putBinding(added, originalKeyCode = null)
        assertEquals(2, replaced.bindings.size)
        assertEquals(added, replaced.find(96))

        val appended = p.putBinding(KeyBinding(keyCode = 98, x = 0.5f, y = 0.5f), originalKeyCode = null)
        assertEquals(3, appended.bindings.size)
        assertEquals(98, appended.bindings.last().keyCode)
    }

    @Test
    fun `putBinding never leaves duplicate key codes`() {
        val p = MappingProfile("p", "方案").upsert(a).upsert(b)
        val cases = listOf(
            KeyBinding(keyCode = 96, x = 0.5f, y = 0.5f) to 96,
            KeyBinding(keyCode = 97, x = 0.5f, y = 0.5f) to 96,
            KeyBinding(keyCode = 98, x = 0.5f, y = 0.5f) to 96,
            KeyBinding(keyCode = 96, x = 0.5f, y = 0.5f) to null,
            KeyBinding(keyCode = 98, x = 0.5f, y = 0.5f) to 98,
        )
        for ((binding, original) in cases) {
            val next = p.putBinding(binding, original)
            assertEquals(
                "keyCode 不得重复: $binding original=$original",
                next.bindings.size,
                next.bindings.map { it.keyCode }.toSet().size,
            )
        }
    }

    // ── MappingProfile.upsert / remove 不回归 ─────────────────────

    @Test
    fun `upsert replaces same key and appends the replacement at the end`() {
        val p = MappingProfile("p", "方案").upsert(a).upsert(b)
        val edited = KeyBinding(keyCode = 96, x = 0.6f, y = 0.6f)

        val next = p.upsert(edited)

        assertEquals(listOf(97, 96), next.bindings.map { it.keyCode })
        assertEquals(edited, next.find(96))
    }

    @Test
    fun `upsert appends a brand new key and does not mutate the original`() {
        val p = MappingProfile("p", "方案").upsert(a)
        val next = p.upsert(b)

        assertEquals(listOf(96, 97), next.bindings.map { it.keyCode })
        assertEquals("原对象不可变", listOf(a), p.bindings)
    }

    @Test
    fun `remove deletes all bindings with the key and is a no-op when absent`() {
        val p = MappingProfile("p", "方案").upsert(a).upsert(b)
        val removed = p.remove(96)
        assertEquals(listOf(97), removed.bindings.map { it.keyCode })
        assertNull(removed.find(96))

        assertEquals("删不存在的键应原样返回", p, p.remove(1234))
        assertEquals("删到空", emptyList<KeyBinding>(), p.remove(96).remove(97).bindings)
        assertTrue(p.remove(96).remove(97).mappedKeys().isEmpty())
    }

    @Test
    fun `upsert on empty profile starts a list and mappedKeys mirrors keys`() {
        val p = MappingProfile("p", "方案").upsert(a).upsert(a.copy(x = 0.3f))
        assertEquals(1, p.bindings.size)
        assertEquals(setOf(96), p.mappedKeys())

        val dup = MappingProfile("dup", "脏数据", bindings = listOf(a, a.copy(x = 0.9f), b))
        assertEquals("mappedKeys 应去重", setOf(96, 97), dup.mappedKeys())
        assertEquals("find 返回第一条", a, dup.find(96))
    }
}
