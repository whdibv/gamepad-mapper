package icu.wldwz.gamepadmapper.intercept

import icu.wldwz.gamepadmapper.protocol.InterceptPolicy

/**
 * 一个按键在本机应当被如何处理。
 *
 * 四态是**互斥且穷尽**的，任何 `when` 都必须覆盖全部四种（Kotlin 编译器会强制）。
 */
enum class Route {
    /** 被拦 + 有绑定 → 执行映射注入。**不回注**，这就是「系统不再同时响应」的全部含义。 */
    MAPPED,

    /** 未被拦 + 独占中 → 把按键回注给系统，保持原行为。 */
    PASS_THROUGH,

    /** 被拦但没绑定（如 Home 开关开着但未映射）→ 丢弃，系统也收不到（静音）。 */
    SWALLOWED,

    /** 未拦且未独占 → App 什么都不做（系统本来就会收到，再回注就是双触发）。 */
    IGNORED,
}

/**
 * 按键路由的**唯一决策点**（设计文档 Shared Knowledge 第 7 条）。
 *
 * 纯函数：只吃 `Int keyCode` + 「是否独占中」这一个布尔，不碰任何 Android API，
 * 因此可以用纯 JUnit 覆盖全部组合 —— 这是 T3 里唯一能完整自动化验证的部分。
 *
 * 禁止在 adapter / UI / executor 里再写一遍 `if (keyCode == KEYCODE_HOME)`：
 * 那会造成「多处判定、各自为政」，是这个需求最容易埋雷的地方。
 */
class InterceptRouter(
    private val policyProvider: () -> InterceptPolicy,
    private val mappedKeysProvider: () -> Set<Int>,
) {

    /** 当前生效的策略（每次现取，保证方案切换后立刻生效）。 */
    fun policy(): InterceptPolicy = policyProvider()

    /** 当前方案的绑定键集合。 */
    fun mappedKeys(): Set<Int> = mappedKeysProvider()

    /** 该键是否应被拦截（系统不应收到）。 */
    fun shouldIntercept(keyCode: Int): Boolean = policy().shouldIntercept(keyCode, mappedKeys())

    /**
     * 是否需要内核独占。
     *
     * 返回 false 时上层**严禁**调用 grab —— 没有拦截需求还去独占，只会让手柄对所有 App 失效。
     */
    fun needsExclusiveGrab(): Boolean = policy().hasAnyInterception(mappedKeys())

    /**
     * 四态分派真值表（设计文档 §3.4，不允许自由发挥）：
     *
     * | shouldIntercept | 有绑定 | exclusiveActive | Route |
     * |---|---|---|---|
     * | true  | true  | 任意 | [Route.MAPPED] |
     * | true  | false | true | [Route.SWALLOWED] |
     * | true  | false | false | [Route.IGNORED] |
     * | false | 任意  | true + passThrough | [Route.PASS_THROUGH] |
     * | false | 任意  | true + !passThrough | [Route.SWALLOWED] |
     * | false | 任意  | false | [Route.IGNORED] |
     *
     * 两个必须记住的边界：
     * - 「被拦 + 有绑定」与是否独占无关：没独占也能映射，但此时是**双触发**，UI 必须标出来；
     * - 「被拦 + 没绑定」在没独占时必须落到 [Route.IGNORED] —— 吃不掉就不要假装拦住了。
     */
    fun route(keyCode: Int, exclusiveActive: Boolean): Route {
        val mapped = keyCode in mappedKeys()
        val intercepted = shouldIntercept(keyCode)

        // 1) 有绑定：映射优先，与独占无关
        if (intercepted && mapped) return Route.MAPPED

        // 2) 以下全部要求独占：没有独占就什么都做不了，如实忽略
        if (!exclusiveActive) return Route.IGNORED

        // 3) 独占中：被拦但未绑定 → 静音
        if (intercepted) return Route.SWALLOWED

        // 4) 独占中：未被拦 → 按 passThrough 决定回注还是静音
        return if (policy().passThrough) Route.PASS_THROUGH else Route.SWALLOWED
    }
}
