package icu.wldwz.gamepadmapper.mapping

import icu.wldwz.gamepadmapper.protocol.ActionType
import icu.wldwz.gamepadmapper.protocol.KeyBinding
import icu.wldwz.gamepadmapper.protocol.MappingProfile
import icu.wldwz.gamepadmapper.protocol.ProfileBundle

/**
 * 方案编辑的纯逻辑（T6：改名 / 绑定编辑 / 新建 id）。
 *
 * 与 Compose 界面解耦，便于在纯 JVM 单测里逐条钉住校验规则：
 * - 方案名：去首尾空白后必须非空；
 * - 绑定草稿：起点坐标 0..1、SWIPE 终点坐标 0..1、holdMs ≥ 0、durationMs > 0；
 * - 编辑旧绑定：先移除旧键位再 upsert（同键只留一条，改键时覆盖被占用键的旧绑定）。
 */

/** 新建方案的默认名称；用户可随后用「重命名」修改。 */
const val DEFAULT_PROFILE_NAME = "新方案"

/** 时长输入上限（毫秒）：防止误填超大值把注入调度线程卡住。 */
const val MAX_TIMING_MS = 60_000L

/**
 * 方案名规范化：去掉首尾空白（含全角空格）后必须非空。
 *
 * @return 规范化后的名称；空白名返回 null（调用方给出错误提示且不得保存）。
 */
fun normalizeProfileName(raw: String): String? = raw.trim().takeIf { it.isNotEmpty() }

/**
 * 生成不与现有方案冲突的 id。
 *
 * 形如 `profile-<毫秒时间戳>`；同一毫秒内连续新建（连点「新建」）时
 * 依次追加 `-2`、`-3`…，避免撞 id 导致新方案被 [ProfileBundle.upsert] 覆盖。
 */
fun newProfileId(existingIds: Collection<String>, nowMs: Long = System.currentTimeMillis()): String {
    val base = "profile-$nowMs"
    if (base !in existingIds) return base
    var n = 2
    while ("$base-$n" in existingIds) n++
    return "$base-$n"
}

/**
 * 绑定编辑表单的纯数据草稿：坐标与时长都保留输入框里的原始文本，
 * 校验统一走 [validate]，避免 UI 里散落 `toFloatOrNull` 的重复判断。
 */
data class BindingDraft(
    val keyCode: Int,
    val action: ActionType = ActionType.TAP,
    val x: String = DEFAULT_X,
    val y: String = DEFAULT_Y,
    /** SWIPE 终点；TAP/HOLD 不显示也不校验。 */
    val x2: String = DEFAULT_X2,
    val y2: String = DEFAULT_Y2,
    /** TAP 的按下保持时长（毫秒）。 */
    val holdMs: String = KeyBinding.DEFAULT_TAP_HOLD_MS.toString(),
    /** SWIPE 的总耗时（毫秒）。 */
    val durationMs: String = KeyBinding.DEFAULT_SWIPE_DURATION_MS.toString(),
) {
    companion object {
        const val DEFAULT_X = "0.50"
        const val DEFAULT_Y = "0.50"

        /**
         * SWIPE 终点默认值：故意与起点 (0.50, 0.50) 不同，
         * 避免「选了滑动但终点=起点」导致滑动退化成原地。
         */
        const val DEFAULT_X2 = "0.80"
        const val DEFAULT_Y2 = "0.50"

        /** 由已有绑定生成草稿：点已有绑定进入编辑时带出当前 keyCode / 动作 / 坐标 / 时长。 */
        fun from(binding: KeyBinding): BindingDraft = BindingDraft(
            keyCode = binding.keyCode,
            action = binding.action,
            x = formatCoord(binding.x),
            y = formatCoord(binding.y),
            x2 = formatCoord(binding.x2),
            y2 = formatCoord(binding.y2),
            holdMs = binding.holdMs.toString(),
            durationMs = binding.durationMs.toString(),
        )

        /**
         * 用 `Float.toString()` 而非 `%.2f`：编辑已有绑定时精确保留原值，
         * 用户不改直接保存不会悄悄丢精度（新方案的默认值才是两位小数的 "0.50"）。
         */
        private fun formatCoord(value: Float): String = value.toString()
    }
}

/** 绑定草稿校验结果。 */
sealed interface BindingDraftResult {
    /** 校验通过，可直接写入方案。 */
    data class Valid(val binding: KeyBinding) : BindingDraftResult

    /** 校验失败，[message] 直接展示给用户。 */
    data class Invalid(val message: String) : BindingDraftResult
}

/**
 * 预填终点的候选顺序（与起点重合时顺延到下一个）。
 *
 * 第一个是历史默认终点 0.80/0.50 —— 只要起点不是 (0.80, 0.50)，行为与之前完全一致；
 * 起点恰好是 (0.80, 0.50) 时顺延到 0.80/0.20（y 不同），保证预填结果与起点不重合。
 * 四个候选点互不相同，任意起点最多与其中一个重合，因此总能选到非退化终点。
 */
private val PREFERRED_ENDPOINTS: List<Pair<String, String>> = listOf(
    "0.80" to "0.50",
    "0.80" to "0.20",
    "0.20" to "0.50",
    "0.50" to "0.20",
)

/**
 * 切换动作类型。
 *
 * 切到 SWIPE 时若终点与起点重合（例如由 TAP 绑定改动作而来，x2/y2 回填的是起点），
 * 把终点预填为**与起点不重合**的候选位置，避免用户只改动作不改坐标时「滑动 = 原地」。
 */
fun BindingDraft.withAction(action: ActionType): BindingDraft {
    val next = copy(action = action)
    if (action != ActionType.SWIPE) return next
    val px = next.x.trim().toFloatOrNull()
    val py = next.y.trim().toFloatOrNull()
    val px2 = next.x2.trim().toFloatOrNull()
    val py2 = next.y2.trim().toFloatOrNull()
    val samePoint = px != null && py != null && px == px2 && py == py2
    if (!samePoint) return next

    // 起点可解析（samePoint 成立保证 px/py 非空）：取第一个与起点不重合的候选终点
    val candidate = PREFERRED_ENDPOINTS.firstOrNull { (cx, cy) ->
        cx.toFloat() != px || cy.toFloat() != py
    } ?: PREFERRED_ENDPOINTS.first()
    return next.copy(x2 = candidate.first, y2 = candidate.second)
}

/**
 * 校验草稿并构造 [KeyBinding]。
 *
 * 规则：
 * - 起点 x/y 必填且落在 0..1；
 * - SWIPE 时终点 x2/y2 必填且落在 0..1（非 SWIPE 时忽略输入，终点回填为起点）；
 * - holdMs 为 0..[MAX_TIMING_MS] 的整数；durationMs 为 1..[MAX_TIMING_MS] 的整数。
 */
fun BindingDraft.validate(): BindingDraftResult {
    val px = x.trim().toFloatOrNull()
    val py = y.trim().toFloatOrNull()
    if (px == null || py == null || px !in 0f..1f || py !in 0f..1f) {
        return BindingDraftResult.Invalid("起点坐标必须是 0 到 1 之间的小数")
    }

    val px2: Float
    val py2: Float
    if (action == ActionType.SWIPE) {
        val vx = x2.trim().toFloatOrNull()
        val vy = y2.trim().toFloatOrNull()
        if (vx == null || vy == null || vx !in 0f..1f || vy !in 0f..1f) {
            return BindingDraftResult.Invalid("滑动终点坐标必须是 0 到 1 之间的小数")
        }
        px2 = vx
        py2 = vy
    } else {
        // TAP / HOLD 不用终点：与起点保持一致（KeyBinding 的默认语义）
        px2 = px
        py2 = py
    }

    val hold = holdMs.trim().toLongOrNull()
    if (hold == null || hold < 0 || hold > MAX_TIMING_MS) {
        return BindingDraftResult.Invalid("按住时长 holdMs 必须是 0 到 $MAX_TIMING_MS 之间的整数")
    }
    val duration = durationMs.trim().toLongOrNull()
    if (duration == null || duration <= 0 || duration > MAX_TIMING_MS) {
        return BindingDraftResult.Invalid("滑动时长 durationMs 必须是 1 到 $MAX_TIMING_MS 之间的整数")
    }

    return BindingDraftResult.Valid(
        KeyBinding(
            keyCode = keyCode,
            action = action,
            x = px,
            y = py,
            x2 = px2,
            y2 = py2,
            holdMs = hold,
            durationMs = duration,
        ),
    )
}

/**
 * 把校验通过的绑定写入方案（新增与编辑共用）。
 *
 * @param originalKeyCode 正在编辑的旧绑定键位；新增时为 null。
 *   编辑时先移除旧键位，再走 [MappingProfile.upsert] 写入新键位 ——
 *   若改成的键位已被别的绑定占用，[MappingProfile.upsert] 的「同键只留一条」语义
 *   会覆盖旧的那条，不会出现同一 keyCode 两条绑定。
 */
fun MappingProfile.putBinding(binding: KeyBinding, originalKeyCode: Int?): MappingProfile {
    val base = if (originalKeyCode != null) remove(originalKeyCode) else this
    return base.upsert(binding)
}
