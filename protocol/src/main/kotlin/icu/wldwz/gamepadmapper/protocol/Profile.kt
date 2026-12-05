package icu.wldwz.gamepadmapper.protocol

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * 映射方案数据模型 —— 手机端与 PC 端共用同一份 JSON 格式（需求书 P0-3「共用协议层」）。
 *
 * 设计要点：
 * - 坐标用归一化比例（0.0–1.0）存储，不存像素。不同分辨率下同一方案可直接复用，
 *   避免「换设备就得重配」；注入时再乘以当前屏幕尺寸。
 * - 进度与格式版本号写进文件，PC 端读到高版本可拒绝而非误解。
 */
@Serializable
enum class ActionType {
    /** 点按：按下后保持 [KeyBinding.holdMs] 再抬起。 */
    @SerialName("tap")
    TAP,

    /** 长按：按下即保持，抬键才释放（适合开火、加速等持续动作）。 */
    @SerialName("hold")
    HOLD,

    /** 滑动：从起点插值到终点，耗时 [KeyBinding.durationMs]（适合摇杆、视角拖动）。 */
    @SerialName("swipe")
    SWIPE,
}

/**
 * 一条按键绑定。
 *
 * 坐标为归一化比例：`x`、`y` 取值 0.0–1.0，原点在屏幕左上角。
 */
@Serializable
data class KeyBinding(
    /** Android KeyEvent keyCode。 */
    val keyCode: Int,
    val action: ActionType = ActionType.TAP,
    val x: Float,
    val y: Float,
    /** SWIPE 的终点；TAP/HOLD 忽略。 */
    val x2: Float = x,
    val y2: Float = y,
    /** TAP 的按下保持时长（毫秒）。游戏对瞬时点击不敏感，通常 40–80ms 才稳。 */
    val holdMs: Long = DEFAULT_TAP_HOLD_MS,
    /** SWIPE 的总耗时（毫秒）。 */
    val durationMs: Long = DEFAULT_SWIPE_DURATION_MS,
) {
    init {
        require(x in 0f..1f && y in 0f..1f) { "坐标必须归一化到 0..1，实际 ($x, $y)" }
        require(x2 in 0f..1f && y2 in 0f..1f) { "终点坐标必须归一化到 0..1，实际 ($x2, $y2)" }
        require(holdMs >= 0) { "holdMs 不能为负" }
        require(durationMs > 0) { "durationMs 必须为正" }
    }

    companion object {
        const val DEFAULT_TAP_HOLD_MS = 50L
        const val DEFAULT_SWIPE_DURATION_MS = 200L
    }
}

/** 一套映射方案。 */
@Serializable
data class MappingProfile(
    val id: String,
    val name: String,
    val bindings: List<KeyBinding> = emptyList(),
    /**
     * 本方案的按键拦截策略（T3 新增）。
     *
     * 带默认值，因此**旧 JSON（无该字段）可解析**为 `InterceptPolicy()`；
     * 旧 reader 靠 `ignoreUnknownKeys = true` 忽略它 —— 双向兼容，
     * 所以 [ProfileBundle.CURRENT_VERSION] 保持 1，不要为新字段 bump 版本。
     */
    val intercept: InterceptPolicy = InterceptPolicy(),
    /**
     * 息屏暂停（T5 新增）。true（默认）：屏幕熄灭时自动暂停注入。
     *
     * 暂停语义 = 只停注入、不停捕获（亮屏立即恢复，暂停期间的按键统计照常）。
     * 与 `intercept` 同理带默认值：旧 JSON（无该字段）解析出 `true`，
     * 旧 reader 靠 `ignoreUnknownKeys` 忽略它 —— 双向兼容，版本号不 bump。
     */
    val pauseOnScreenOff: Boolean = true,
) {
    /** 同一 keyCode 只允许一条绑定，后加入的覆盖先前的。 */
    fun upsert(binding: KeyBinding): MappingProfile =
        copy(bindings = bindings.filterNot { it.keyCode == binding.keyCode } + binding)

    fun remove(keyCode: Int): MappingProfile =
        copy(bindings = bindings.filterNot { it.keyCode == keyCode })

    fun find(keyCode: Int): KeyBinding? = bindings.firstOrNull { it.keyCode == keyCode }

    /**
     * 绑定键集合，供拦截判定复用。
     *
     * 每帧按键都会问一次「这个键被映射了吗」，所以这里一次构造成 `Set`，
     * 而不是每次 `bindings.map { }.toSet()`。
     */
    fun mappedKeys(): Set<Int> = bindings.mapTo(HashSet(bindings.size), KeyBinding::keyCode)
}

/**
 * 方案集合与当前激活项 —— 落盘为单个 JSON 文件。
 */
@Serializable
data class ProfileBundle(
    val version: Int = CURRENT_VERSION,
    val profiles: List<MappingProfile> = emptyList(),
    val activeId: String? = null,
) {
    val active: MappingProfile?
        get() = profiles.firstOrNull { it.id == activeId }

    fun upsert(profile: MappingProfile): ProfileBundle = copy(
        profiles = profiles.filterNot { it.id == profile.id } + profile,
        activeId = activeId ?: profile.id,
    )

    fun remove(id: String): ProfileBundle = copy(
        profiles = profiles.filterNot { it.id == id },
        activeId = if (activeId == id) profiles.firstOrNull { it.id != id }?.id else activeId,
    )

    fun activate(id: String): ProfileBundle =
        if (profiles.any { it.id == id }) copy(activeId = id) else this

    companion object {
        /** 格式版本。改结构时递增，旧版本读取方应拒绝而非猜测。 */
        const val CURRENT_VERSION = 1

        val json: Json = Json {
            prettyPrint = true
            ignoreUnknownKeys = true
            encodeDefaults = true
        }

        fun encode(bundle: ProfileBundle): String = json.encodeToString(bundle)

        /**
         * 解析 JSON。失败返回 null，不抛异常 —— 配置损坏时 UI 应回落到空方案
         * 而不是崩溃（需求书 5.2「降级但不崩溃」的一致精神）。
         */
        fun decode(text: String): ProfileBundle? = runCatching {
            json.decodeFromString<ProfileBundle>(text)
        }.getOrNull()
    }
}
