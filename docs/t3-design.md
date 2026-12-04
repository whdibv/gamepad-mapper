# T3 按键冲突拦截与重定向（含 Home 键）—— 增量设计

> 范围：在 T0/T1/T2 既有代码上做增量设计，不新建模块、不更换已有抽象。
> 本文只给设计与分解，生产代码由工程师按 T01–T05 实现。

---

## 0. 结论摘要（先看这张表）

| 问题 | 决策 |
|---|---|
| 真正的"吃掉按键"怎么做 | 只有内核层独占可行：对 `/dev/input/eventN` 做 `ioctl(fd, EVIOCGRAB, 1)`。`getevent` 是旁路只读，不构成拦截 |
| 谁持有独占 fd | **必须由真正读事件的进程持有**。`EVIOCGRAB` 后其他 reader（含 `getevent`）收不到任何事件，因此"独占在 A 进程、读取在 B 进程"方案不成立。Root 档位＝root 常驻进程持有并转发；Shizuku 档位＝shell UserService 进程持有并转发 |
| 独占后未拦截键会失灵怎么办 | App 必须自己把未被拦截的键用 `injectKeyEvent` 回注（PASS_THROUGH）。这是本任务的核心，不是可选优化 |
| 策略放哪一层 | 独立可序列化对象 `InterceptPolicy`，作为字段嵌进 `MappingProfile`（不是塞进 `KeyBinding`，避免"绑定说拦截、策略说不拦截"的双真相） |
| 决策点放在哪 | 单一决策点 `InterceptRouter`（纯函数，只吃 `Int keyCode`），`MappingSession` 照它分派。适配器保持"哑"，不感知策略 |
| 什么时候独占 | **只在有东西要拦时才独占**（`policy.hasAnyInterception(mappedKeys)`）。没有拦截需求就不 grab，零副作用 |
| Shizuku 能否复用 Root 那套 | 能。grab/帧编码/回注三块代码完全共用，差异只在"谁持有 fd"。经 AIDL 扩展实现，不新增 socket |
| 无障碍档位 | `onKeyEvent` 返回 true 消费——只对"分发到窗口的键"生效。Home 由 `PhoneWindowManager` 先处理，基本收不到，必须在 UI 上标注"该档位拦不住 Home" |
| 反射 ioctl 不可用时 | 分三级降级：① `ioctl(fd,int,int[])` ② `ioctlInt(fd,int,int)` ③ 全部失败 → `GrabResult.UNSUPPORTED`，退回 T2 只读捕获并在 UI 明确标红（绝不静默假装拦住了） |
| 能否在 MuMu 上验证 grab 是否真的生效 | **能，而且很干净**：grab 住 MuMu 的虚拟手柄 `/dev/input/event5` 后，再 `sendevent` 写它——MuMu 的输入虚拟化读不到事件，前台 App 就不会再被打回桌面。这条恰好把"6.2 环境干扰"反转成了验证手段 |

---

## 1. 先读代码发现的三处既有缺陷（T3 必须先修）

这三条不修，T3 做出来也是错的。

| # | 位置 | 问题 | 影响 | 处置 |
|---|---|---|---|---|
| B1 | `permission/EvKeyToAndroidKeyCode.kt:41`、`permission/InputInjectorService.kt` 的 `LinuxInputCodes`（`put("KEY_HOMEPAGE", 0x172)`） | Linux `KEY_HOMEPAGE` 实际是 **172 = 0xAC**，代码写成 `0x172`。两处写成同一个错值，所以"getevent 文本路径"自洽能跑（文本→0x172→KEYCODE_HOME），但**任何以数值上报的路径全会漏报** | T3 引入的独占通道读的是**数值** evCode，Home 键会 100% 漏报 —— 而 Home 正是本任务的验收头号键 | 统一改为 `0xAC`；`GetEventParsingTest.homeKey maps correctly` 与 `all required keys are covered` 同步改为 `0xAC`，并**新增**一条 `0xAC → KEYCODE_HOME` 断言 |
| B2 | `GamepadAccessibilityService.onKeyEvent` | 只要挂了 callback 就无条件 `return true`，把所有键全吃掉 | 与需求"未被拦截的键保持系统原行为"直接冲突；启用无障碍后手柄全部失效 | 改为查 `KeyConsumer` 的决策函数；无决策函数时 `return super.onKeyEvent(event)` |
| B3 | `app/build.gradle.kts:21` `abiFilters += listOf("x86_64", "armeabi-v7a", "arm64-v8a")` | 后两个不是合法 ABI 名（疑似误编辑/乱码） | 真机 arm64 构建可能直接失败，会把 T8（K40 真机）堵死 | 改为 `listOf("x86_64", "arm64-v8a")`（T3 顺手修，1 行） |

> B1 的证据：`linux/input-event-codes.h` 中 `#define KEY_HOMEPAGE 172`；0x172=370 不对应任何标准键。

---

## 2. 机制选型

### 2.1 为什么只有独占可行（把约束讲清楚）

evdev 是**广播式**设备：系统 `InputReader` 与 `getevent` 各自 `open` 同一个 `/dev/input/eventN` 各读一份，互不影响。
`EVIOCGRAB` 是唯一的排他机制：grab 之后**只有 grab 的那个 fd** 能读到事件，其他 fd 的 `read()` 永久阻塞。

推论（决定了整个架构）：

1. 不能"`getevent` 读 + 另一个进程 grab" —— grab 会让 `getevent` 直接静默。
2. 因此 **grab 的进程必须同时是读事件的进程**，并把事件转发给 App。
3. 转发后 App 必须对**每一个未被拦截的键**做系统级回注，否则该设备对手柄用户等于"死了"。
4. 回注走 `InputManager.injectInputEvent`，是合成事件，**不经过 evdev**，所以不会被自己的 grab 再读回来（无回环、无重复）。

### 2.2 三档位实现对照

| 维度 | ROOT | SHIZUKU | ACCESSIBILITY |
|---|---|---|---|
| 独占载体 | `RootInjectorMain`（`app_process` 常驻 JVM，uid=0） | `InputInjectorService`（Shizuku UserService，uid=shell） | 无（Android 不提供独占 API） |
| 打开设备 | `android.system.Os.open(path, O_RDONLY)` → `FileInputStream(fd)` | 同左 | — |
| grab | 反射 `libcore.io.Libcore.os.ioctl(fd, EVIOCGRAB, int[]{1})` | 同左（**同一份 `EvdevIoctl` 代码**） | — |
| 事件回 App | 第二条 unix socket（helper 反向连 App），`RawEventFrame` 二进制帧 | 既有 AIDL `IEventCallback.onRawEvent`（oneway） | `onKeyEvent` |
| 回注未拦截键 | 既有命令通道 `OP_KEY` → 进程内 `injectInputEvent` | 既有 `injectKeyEvent` AIDL | 不能注入任意 KeyEvent（仅全局动作），**不做回注**（也不需要，因为没独占） |
| 能否拦 Home | 能（系统根本收不到） | 能（同左，**需真机验证 shell 对 `/dev/input` 的 ioctl 是否被 SELinux 拦**） | **基本不能**（Home 在 `PhoneWindowManager` 消费，到不了 `onKeyEvent`） |
| 延迟成本 | 捕获→App 多一次 socket 帧（<1ms），回注走既有快通道 | AIDL oneway（<1ms） | 无额外 |
| 失败后的行为 | 见 2.3 降级链 | 同左 | 只消费能收到的键，UI 标注能力边界 |

**Shizuku 与 Root 共用一套**，抽象边界划在 `ExclusiveGrabber` 接口上；两者只在"谁持有 fd + 用哪条通道把事件送回 App"上不同。这避免了写两套 grab 逻辑（那是本项目最容易漂移的地方）。

### 2.3 降级链（明确的、不静默的）

```
① 内核独占（EVIOCGRAB） + 未拦截键回注        ← 唯一真正满足 P0-2 的形态
   │ 失败（原因分流见下）
   ▼
② 只读捕获（T2 现状）+ 映射照常注入            ← 功能可用，但被映射的系统键会"双触发"
   │                                        UI 必须显示"未拦截：<原因>"，不许显示成功
   ▼
③ 无捕获（NONE 档位）                        ← 只提示引导
```

`GrabResult` 到原因的映射与 UI 文案：

| GrabResult | 触发条件 | UI 提示（中文，短） |
|---|---|---|
| `SUCCESS` | ioctl 返回 0 | 「已独占 <设备名>，拦截生效」 |
| `UNSUPPORTED` | 反射三种形状全失败（隐藏 API 变了 / 类不存在） | 「本机内核通道不可用（ioctl 不可达），无法拦截系统键」 |
| `DEVICE_NOT_FOUND` | 没扫到手柄型 evdev / `open` 抛 ENOENT | 「未找到手柄输入设备」 |
| `NO_PERMISSION` | `open` 抛 EACCES / ioctl 抛 EPERM | 「无权打开输入设备（SELinux 或组权限）」 |
| `BUSY` | ioctl 抛 EBUSY（别人已 grab） | 「设备已被其他程序独占」 |
| `FAILED` | 其他异常 | 「独占失败：<errno>」 |

### 2.4 被评估后否决的方案（记录理由，避免后人重走）

| 方案 | 否决理由 |
|---|---|
| 继续用 `getevent` 读，另起进程 grab | grab 后 `getevent` 静默，读不到任何事件（见 2.1 推论 1） |
| 只做"注入补偿"（系统回桌面后立刻把前台拉回来） | 会产生可见的桌面闪烁 + 游戏丢焦点，不是拦截，属于欺骗性验收 |
| grab + 自建 `uinput` 虚拟设备做透明代理（轴/键全量转发） | 是"正确"的终极形态，但要 `open("/dev/uinput")` + 注册设备 + 处理 device id 映射，工作量约本任务的 2 倍。**T3 不做**，作为 T3.5 备选记录：`/dev/uinput` 需要 root（shell 通常不行），且要自己维护 `ABS` 校准 |
| 改 `Generic.kl` 需求重启 | 不可行（只读分区 + 重启） |
| 无障碍 `onKeyEvent` 当主拦截手段 | 拦不住 Home；只能作为无 root 时的"尽力而为"，且必须修正为"只吃该吃的" |
| AIDL/命令通道上复用同一条流推事件（状态字节 >1 表示后跟帧） | 会把同步 RPC 与异步事件流混在一条流上：App 侧要么在写命令时顺带 drain（事件延迟不可控），要么双线程读同流（需自锁且易踩重入）。**成本高于收益**，改为第二条 socket |
| NDK 直接 `ioctl`（10 行 JNI） | 作为反射全失败时的**第三选择**：`abiFilters` 已含 x86_64，加 cmake 约半天。T3 不做，写进风险项，等真机验证反射是否真的挂 |

---

## 3. 接口与数据结构

### 3.1 策略对象（`protocol` 模块，纯 JVM，可单测）

放 `protocol` 的理由：它是**数据 + 纯决策**，PC 端（P0-3 共用协议）读同一份 JSON 时也要理解"这个方案的拦截意图"；放 app 模块会让 PC 端无法复用，且 app 模块的单测要拖 Robolectric。

```kotlin
// protocol/src/main/kotlin/icu/wldwz/gamepadmapper/protocol/InterceptPolicy.kt

/**
 * 拦截模式。默认 MAPPED —— 「被映射的键不允许双触发」是需求的默认语义，
 * 用户不配置也应该正确，不能要求用户先去勾一个开关。
 */
@Serializable
enum class InterceptMode {
    @SerialName("none") NONE,                       // 不拦（=T2 行为）
    @SerialName("mapped") MAPPED,                   // 只拦有绑定的键（默认）
    @SerialName("mapped_extra") MAPPED_AND_EXTRA,   // 绑定的键 + extraKeys
    @SerialName("all") ALL,                         // 该设备所有键全拦（只映射 + 丢弃）
}

@Serializable
data class InterceptPolicy(
    val mode: InterceptMode = InterceptMode.MAPPED,
    /** 额外要拦的 Android keyCode（MAPPED_AND_EXTRA 生效；也用于 ALL/NONE 之外的例外补充）。 */
    val extraKeys: List<Int> = emptyList(),
    /** Home 类系统键开关：与 mode 独立，true 时无条件拦截 [SYSTEM_HOME_KEYS]。 */
    val interceptHome: Boolean = true,
    /** 独占后是否把未拦截的键回注给系统。关掉 = 设备只服务映射（游戏专用模式）。 */
    val passThrough: Boolean = true,
) {
    /** 纯函数，无 Android 依赖，可 JVM 单测。 */
    fun shouldIntercept(keyCode: Int, mappedKeys: Set<Int>): Boolean =
        (interceptHome && keyCode in SYSTEM_HOME_KEYS) || when (mode) {
            InterceptMode.NONE -> false
            InterceptMode.MAPPED -> keyCode in mappedKeys
            InterceptMode.MAPPED_AND_EXTRA -> keyCode in mappedKeys || keyCode in extraKeys
            InterceptMode.ALL -> true
        }

    /** 有任意键需要拦 → 才值得独占设备。false 时严禁 grab（零副作用）。 */
    fun hasAnyInterception(mappedKeys: Set<Int>): Boolean = when {
        interceptHome -> true
        mode == InterceptMode.NONE -> false
        mode == InterceptMode.ALL -> true
        mode == InterceptMode.MAPPED -> mappedKeys.isNotEmpty()
        else -> mappedKeys.isNotEmpty() || extraKeys.isNotEmpty()
    }

    companion object {
        /**
         * 手柄上报"Home"的两条现实路径：
         * - KEY_HOMEPAGE(0xAC) → Generic.kl → KEYCODE_HOME(3)：真系统键，必须拦
         * - BTN_MODE(0x13C)    → KEYCODE_BUTTON_MODE(110)：厂商常把"Home 键"做成这个
         * 两者都归入"Home 类系统键"，由同一开关控制。
         */
        val SYSTEM_HOME_KEYS: Set<Int> = setOf(GamepadKeyCodes.HOME, GamepadKeyCodes.BUTTON_MODE)
    }
}

/** Android keyCode 常量镜像：protocol 是纯 JVM 模块，不能引 android.view.KeyEvent。 */
object GamepadKeyCodes {
    const val HOME = 3            // KeyEvent.KEYCODE_HOME
    const val BACK = 4            // KeyEvent.KEYCODE_BACK
    const val MENU = 82           // KeyEvent.KEYCODE_MENU
    const val BUTTON_MODE = 110   // KeyEvent.KEYCODE_BUTTON_MODE
}
```

**为什么嵌进 `MappingProfile` 而不是塞进 `KeyBinding`：**

- `KeyBinding.intercept` 会造成双真相：绑定说 true、策略说 false，谁是准？决策点必须唯一。
- 拦截是**方案级语义**（"这套方案拦哪些键"），随方案切换而变，跟单条绑定无关。开了新方案不该继承上一套的按键级 flag。
- 一个 `InterceptPolicy` 字段能被 PC 端独立解析、能做"以方案为单位"的导入导出。

```kotlin
// protocol/.../Profile.kt（修改）
@Serializable
data class MappingProfile(
    val id: String,
    val name: String,
    val bindings: List<KeyBinding> = emptyList(),
    /** T3 新增。默认值保证旧 JSON 可解析（老配置读出来 = MAPPED + 拦 Home）。 */
    val intercept: InterceptPolicy = InterceptPolicy(),
) {
    fun upsert(binding: KeyBinding): MappingProfile = /* 不变 */
    fun remove(keyCode: Int): MappingProfile = /* 不变 */
    fun find(keyCode: Int): KeyBinding? = /* 不变 */

    /** T3 新增：绑定键集合，供拦截判定复用，避免每帧 map/filter。 */
    fun mappedKeys(): Set<Int> = bindings.mapTo(HashSet(), KeyBinding::keyCode)
}
```

**版本兼容**：`ProfileBundle.CURRENT_VERSION` **保持 1**。理由：这是"新增可选字段 + 有默认值"，老 reader 靠 `ignoreUnknownKeys = true` 忽略它，新 reader 靠默认值补全，双向可读。**不要 bump 到 2**——PC 端若校验 `version <= CURRENT_VERSION` 会被无谓地拒绝。必须补一条单测：旧 JSON（无 `intercept` 字段）能解出 `InterceptPolicy()` 默认值。

### 3.2 独占能力接口（`permission` 包，新增文件）

接口而不是往 `PermissionAdapter` 里加方法：`PermissionAdapter` 的 5 个方法三档位都成立，而"独占"只有两档成立。加进主接口会迫使 `AccessibilityAdapter` 写空实现，是典型接口污染。

```kotlin
// app/.../permission/ExclusiveGrab.kt

/** 独占结果。区分原因是为了让 UI 诚实呈现 + 让降级可决策。 */
enum class GrabResult {
    SUCCESS, UNSUPPORTED, DEVICE_NOT_FOUND, NO_PERMISSION, BUSY, FAILED;
    companion object { fun fromCode(code: Int): GrabResult = /* 0..5 → 枚举，越界 FAILED */ }
}

/** 具备内核层独占（EVIOCGRAB）能力的档位。仅 ROOT / SHIZUKU 实现。 */
interface ExclusiveGrabber {
    /** 独占是否生效。false 时上层**绝不能**回注未拦截键（否则双触发）。 */
    val exclusiveActive: Boolean

    /**
     * 独占 devicePath 并开始把该设备的事件经**已注册的 registerKeyListener 回调**送给上层。
     * 实现内部负责：open → EVIOCGRAB → 读循环 → 翻译成 KeyEvent → callback。
     * 调用方不必（也不能）再单独起 `getevent`。
     */
    fun startExclusive(devicePath: String): GrabResult

    /** 解除独占并关闭 fd。幂等；release() 必须调用它（否则手柄全哑）。 */
    fun stopExclusive()
}

/** 能在事件分发阶段直接消费按键的档位。仅 ACCESSIBILITY 实现。 */
interface KeyConsumer {
    /** decider 返回 true = 吃掉；传 null 恢复系统默认行为。 */
    fun setKeyConsumeDecider(decider: ((KeyEvent) -> Boolean)?)
}
```

签名取舍说明：

- `startExclusive` **不带回调参数**：事件统一从既有 `registerKeyListener` 的回调流出，`MappingSession` 不需要区分"事件来自 getevent 还是来自 grab"。少一条并行通路 = 少一处顺序/重复 bug。
- `exclusiveActive` 是 `val` 而不是 `fun isExclusive()`：它是状态而不是探测，`PermissionAdapter.isAvailable()` 那类"要 fork 一次才能答"的语义在这里不适用。
- 返回 `GrabResult` 而不是 `Boolean`：把"为什么失败"一路送到 UI，是本项目"降级但不静默"原则的落地。

### 3.3 帧编码（新文件，两端共用）

```kotlin
// app/.../permission/RawEventFrame.kt
/**
 * 独占事件通道帧格式（root 常驻进程 → App）。大端，与既有 RootInjectorMain 风格一致。
 *
 *   KEY   : [0x01][evType int32][evCode int32][evValue int32][uptime int64]  = 21B
 *   STATE : [0x02][state byte][code byte]                                    = 3B
 *
 * 用定长帧而非行协议：独占后事件密度可能到每秒数百（手柄抖动），
 * 文本协议在 MuMu 上实测解析成本会吃掉 P0-1 的延迟余量（p95 已经 19ms，很薄）。
 */
object RawEventFrame {
    const val MSG_KEY = 1
    const val MSG_STATE = 2
    const val KEY_FRAME_SIZE = 21
    const val STATE_FRAME_SIZE = 3

    const val STATE_RELEASED = 0
    const val STATE_GRABBED = 1
    const val STATE_FAILED = 2

    fun writeKey(out: DataOutputStream, evType: Int, evCode: Int, evValue: Int, uptimeMs: Long)
    fun writeState(out: DataOutputStream, state: Int, code: Int = 0)

    sealed interface Frame {
        data class Key(val evType: Int, val evCode: Int, val evValue: Int, val uptimeMs: Long) : Frame
        data class State(val state: Int, val code: Int) : Frame
    }
    /** 读一帧；流结束抛 EOFException，未知类型返回 null（跳过并记日志）。 */
    fun read(input: DataInputStream): Frame?
}
```

### 3.4 决策点与设备发现（新文件）

```kotlin
// app/.../intercept/InterceptRouter.kt
enum class Route {
    MAPPED,        // 被拦 + 有绑定 → 执行映射注入
    PASS_THROUGH,  // 未拦 + 独占中 → 回注系统
    SWALLOWED,     // 被拦但没绑定（如 Home 开关打开但未映射）→ 丢弃，系统也收不到
    IGNORED,       // 未拦且未独占 → App 什么都不做（系统本来就会收到）
}

/**
 * 单一决策点。纯函数：只吃 keyCode + 是否独占，不碰 Android API，
 * 因此可用纯 JUnit 覆盖全部组合（这是 T3 唯一能完整自动化的地方）。
 */
class InterceptRouter(
    private val policyProvider: () -> InterceptPolicy,
    private val mappedKeysProvider: () -> Set<Int>,
) {
    fun policy(): InterceptPolicy = policyProvider()
    fun shouldIntercept(keyCode: Int): Boolean
    fun needsExclusiveGrab(): Boolean = policy().hasAnyInterception(mappedKeysProvider())
    fun route(keyCode: Int, exclusiveActive: Boolean): Route
}
```

`route` 的真值表（写进注释与单测，不允许工程师自由发挥）：

| shouldIntercept | 有绑定 | exclusiveActive | Route |
|---|---|---|---|
| true | true | 任意 | `MAPPED` |
| true | false | true | `SWALLOWED` |
| true | false | false | `IGNORED` |
| false | false/true | true + `passThrough=true` | `PASS_THROUGH` |
| false | 任意 | true + `passThrough=false` | `SWALLOWED` |
| false | 任意 | false | `IGNORED` |

> 注意第一行：被拦且**有绑定时不回注**——这就是"不再让系统同时响应"的全部含义。
> 第二行：被拦但未绑定 + **独占中** = 该键被"静音"（例如 Home 开关打开、用户只想防误触回桌面）。
> 第三行：被拦但未绑定 + **没独占** = `IGNORED`。没有独占就根本收不到也吃不掉这个键，
> 报"静音"是虚报——`SWALLOWED` 只在独占时成立，实现按这张表（T3 复审修正）。

```kotlin
// app/.../intercept/EvdevDeviceScanner.kt

data class EvdevDevice(
    val path: String,          // /dev/input/event5
    val name: String,          // "GameSir X5 Lite"
    val hasGamepadButtons: Boolean, // KEY 位图含 BTN_SOUTH(0x130)
) { val looksLikeGamepad: Boolean }

/**
 * 从 /proc/bus/input/devices 枚举设备。shell/root 均可读。
 * 解析逻辑与 IO 分离：parse(text) 是纯函数，可真单测；scan() 才走 execShell。
 */
class EvdevDeviceScanner(private val execShell: (String) -> String?) {
    fun scan(): List<EvdevDevice>
    companion object {
        fun parse(procText: String): List<EvdevDevice>
        /** KEY= 位图是「高位字在前」，第 n 位 = word[size-1-n/64] 的 (n%64) 位。这是经典坑。 */
        internal fun bitSet(words: List<Long>, n: Int): Boolean
    }
}
```

选设备的规则（按序取第一个命中）：

1. 名字匹配（不区分大小写）：`joystick` / `gamepad` / `controller` / `gamesir` / `x5` / `x-box` / `xbox` / `wireless controller`；
2. 或 `hasGamepadButtons == true`（KEY 位图含 `BTN_SOUTH` 0x130）；
3. 排除名单：`gpio-keys` / `touch` / `kbd` / `keyboard` / `Xiaomi Input`（MuMu 的触摸注入设备）/ `Power Button`。

留 `InterceptPolicy.extraKeys` 之外不引入"手选设备"配置（P2 再做）；扫到的设备列表原样显示在状态页，出问题可直接看到名字。

### 3.5 现有类的改动签名

```kotlin
// RootInjectorMain.kt（修改）
object RootInjectorMain {
    const val OP_KEY = 1; const val OP_MOTION = 2; const val OP_PING = 3
    const val OP_GRAB = 4      // 新增：+writeUTF(devicePath) → 回 GrabResult.code
    const val OP_UNGRAB = 5    // 新增：无参 → 回 1
    const val OP_STATE = 6     // 新增：回 1 字节 grabState（调试/幂等校验用）
    const val OP_EXIT = 9

    private const val GRAB_FAILED = 0; private const val GRAB_OK = 1 /* …按 GrabResult 编号 */ 

    // main(args): args[0]=命令 socket 名, args[1]=事件 socket 名（可选，缺省则不支持独占）
    @JvmStatic fun main(args: Array<String>)

    /** 独占读循环：独立线程，持有 fd 生命周期。 */
    private class Grabber(
        private val eventOut: DataOutputStream,
        private val onDied: () -> Unit,
    ) {
        fun grab(path: String): Int          // 返回 GrabResult 编号
        fun ungrab()
    }
}
```

```kotlin
// RootAdapter.kt（修改，实现 ExclusiveGrabber）
class RootAdapter(context: Context?, suPath: String = "su") : PermissionAdapter, ExclusiveGrabber {
    override val exclusiveActive: Boolean
    override fun startExclusive(devicePath: String): GrabResult
    override fun stopExclusive()

    // 新增：事件通道（第二个 LocalServerSocket，helper 反向连入），与命令通道并列
    private fun connectEventChannelBlocking(): Boolean
    private var eventReaderThread: Thread?   // 只读事件帧，逐帧翻译成 KeyEvent 后回调
}
```

```kotlin
// IInputInjector.aidl（修改）
int grabDevice(String devicePath, IEventCallback callback); // 返回 GrabResult 编号
void ungrabDevice();
```

```kotlin
// ShizukuAdapter.kt（修改，实现 ExclusiveGrabber）
class ShizukuAdapter(context: Context) : PermissionAdapter, ExclusiveGrabber {
    override val exclusiveActive: Boolean          // 跟踪 AIDL 调用结果
    override fun startExclusive(devicePath: String): GrabResult
    override fun stopExclusive()
    // 关键：UserServiceArgs 增加 .version(2)，见风险 R7
}
```

```kotlin
// AccessibilityAdapter.kt（修改，实现 KeyConsumer）
class AccessibilityAdapter(service: AccessibilityService) : PermissionAdapter, KeyConsumer {
    override fun setKeyConsumeDecider(decider: ((KeyEvent) -> Boolean)?)
}

// GamepadAccessibilityService（同文件）
override fun onKeyEvent(event: KeyEvent): Boolean {
    val d = consumeDecider ?: return super.onKeyEvent(event)   // 修 B2
    return if (d(event)) true else super.onKeyEvent(event)
}
```

```kotlin
// MappingSession.kt（修改）
class MappingSession(
    profileStore: ProfileStore,
    permissionManager: PermissionManager,
    screenSize: () -> Pair<Int, Int>,
    private val grabController: GrabController,     // 新增依赖
) {
    private val router = InterceptRouter(
        policyProvider = { activeProfile()?.intercept ?: InterceptPolicy() },
        mappedKeysProvider = { activeProfile()?.mappedKeys() ?: emptySet() },
    )

    // onKeyEvent 改为：
    //   when (router.route(event.keyCode, grabController.isGrabbing)) {
    //       MAPPED       -> executor.onKeyDown/onKeyUp(...)
    //       PASS_THROUGH -> adapter.injectKeyEvent(event)   // 在 keyDispatcher 线程
    //       SWALLOWED    -> 计数，不注入
    //       IGNORED      -> 计数，不注入
    //   }

    data class SessionState(
        /* 既有 10 个字段不变 */
        val interceptState: InterceptState = InterceptState.IDLE,
        val interceptDevice: String? = null,
        val interceptReason: String? = null,       // GrabResult 的人类可读原因
        val interceptKeyCount: Int = 0,            // 当前策略下被拦的键数
        val passedThroughCount: Int = 0,
        val swallowedCount: Int = 0,
    )
}
```

```kotlin
// app/.../intercept/GrabController.kt（新文件）
enum class InterceptState { IDLE, ACQUIRING, ACTIVE, UNSUPPORTED, FAILED }

/**
 * 设备独占总闸门。**不在主线程做事**：su / app_process 起进程要 0.6–8s（T2 实测）。
 * 关键职责：只在需要时独占；停止/降级时一定 ungrab；ungrab 前把仍按下的回注键补 UP。
 */
class GrabController(
    private val adapterProvider: () -> PermissionAdapter?,
    private val scanner: EvdevDeviceScanner,
    private val onEvent: (KeyEvent) -> Unit,        // 装到 adapter 的 registerKeyListener 上
) {
    val state: StateFlow<InterceptState>
    val deviceDescription: String?                  // "GameSir X5 Lite (/dev/input/event3)"
    val isGrabbing: Boolean

    /** 幂等。needGrab=false 时若正在独占则解除。内部走单线程 executor。 */
    fun sync(needGrab: Boolean)

    fun release()                                   // = sync(false) + 释放资源
}
```

---

## 4. 文件清单

### 新增

| 相对路径 | 职责（一句话） |
|---|---|
| `protocol/src/main/kotlin/icu/wldwz/gamepadmapper/protocol/InterceptPolicy.kt` | 可序列化拦截策略 + `GamepadKeyCodes` 常量镜像 + 纯决策函数 |
| `app/src/main/java/icu/wldwz/gamepadmapper/permission/ExclusiveGrab.kt` | `ExclusiveGrabber` / `KeyConsumer` 接口 + `GrabResult` 枚举 |
| `app/src/main/java/icu/wldwz/gamepadmapper/permission/RawEventFrame.kt` | 独占事件通道的定长二进制帧编解码（两端共用） |
| `app/src/main/java/icu/wldwz/gamepadmapper/permission/EvdevIoctl.kt` | `Os.open` + `EVIOCGRAB` 反射封装（三种签名探测 + errno 归一化），root 与 shell 进程共用 |
| `app/src/main/java/icu/wldwz/gamepadmapper/intercept/InterceptRouter.kt` | 单一拦截决策点，纯函数四态路由 |
| `app/src/main/java/icu/wldwz/gamepadmapper/intercept/EvdevDeviceScanner.kt` | 解析 `/proc/bus/input/devices` 挑出游戏手柄 evdev |
| `app/src/main/java/icu/wldwz/gamepadmapper/intercept/GrabController.kt` | 设备独占的启停闸门、状态机、失败原因、卡键兜底 |
| `protocol/src/test/kotlin/icu/wldwz/gamepadmapper/protocol/InterceptPolicyTest.kt` | 策略真值表 + 旧 JSON 兼容 |
| `app/src/test/java/icu/wldwz/gamepadmapper/intercept/InterceptRouterTest.kt` | 四态路由真值表全覆盖 |
| `app/src/test/java/icu/wldwz/gamepadmapper/intercept/EvdevDeviceScannerTest.kt` | `/proc` 文本解析 + 位图（高位字在前）+ 选设备启发式 |
| `app/src/test/java/icu/wldwz/gamepadmapper/permission/RawEventFrameTest.kt` | 帧编解码往返、截断输入、未知类型 |
| `test-reports/t3/REPORT.md` | T3 验收记录（含 MuMu grab 生效证据链） |

### 修改

| 相对路径 | 改动 |
|---|---|
| `protocol/.../protocol/Profile.kt` | `MappingProfile` 加 `intercept: InterceptPolicy = InterceptPolicy()` + `mappedKeys()`；`CURRENT_VERSION` **不变** |
| `app/.../permission/EvKeyToAndroidKeyCode.kt` | **修 B1**：Home 加 `0xAC`；补 `0x66(KEY_HOME)`、`0xAC`；新增反向查询供回注日志 |
| `app/.../permission/InputInjectorService.kt` | 同 **B1** 修 `LinuxInputCodes.KEY_HOMEPAGE`；实现 `grabDevice/ungrabDevice`（复用 `EvdevIoctl` + `RawEventFrame`/`IEventCallback`） |
| `app/src/main/aidl/icu/wldwz/gamepadmapper/permission/IInputInjector.aidl` | 加 `grabDevice` / `ungrabDevice` |
| `app/.../permission/RootInjectorMain.kt` | 加 `OP_GRAB/OP_UNGRAB/OP_STATE`；第二条事件 socket 反连；`Grabber` 读循环；EOF/心跳看门狗 → 自动 ungrab 退出；`Injector.key` 补 `source=SOURCE_GAMEPAD` |
| `app/.../permission/RootAdapter.kt` | 实现 `ExclusiveGrabber`；建事件 socket 并起读线程；`release()` 先 `stopExclusive()` |
| `app/.../permission/ShizukuAdapter.kt` | 实现 `ExclusiveGrabber`（AIDL 转发）；`UserServiceArgs.version(2)`；`release()` 先 `stopExclusive()` |
| `app/.../permission/AccessibilityAdapter.kt` | 实现 `KeyConsumer`；**修 B2** `onKeyEvent` 不再无条件 `true` |
| `app/.../mapping/MappingSession.kt` | 注入 `InterceptRouter` + `GrabController`；`onKeyEvent` 按 Route 分派；`start/stop/onProfileChanged` 触发 `sync`；`SessionState` 加 6 个字段 |
| `app/.../GamepadMapperApp.kt` | 组装 `EvdevDeviceScanner` / `GrabController` / `MappingSession` |
| `app/.../ui/StatusScreen.kt` | 新增「按键拦截」卡片：状态、设备、拦截键数、回注/静音计数、失败原因、`重新应用` 按钮 |
| `app/.../ui/ProfilesScreen.kt` | 方案编辑里加拦截策略：模式 chips + Home 开关 + `passThrough` 开关 + `extraKeys` chips |
| `app/src/main/res/values/strings.xml` | 新增上述文案 |
| `app/build.gradle.kts` | **修 B3** `abiFilters` |
| `app/src/test/.../permission/GetEventParsingTest.kt` | Home 断言由 `0x172` 改 `0xAC`，并保留一条"数值 172 能映射"的用例 |
| `README.md` / `CHANGELOG.md` | 拦截机制说明 + T3 进度 |

---

## 5. 调用时序

### 5.1 启动 / 独占建立

```mermaid
sequenceDiagram
    autonumber
    participant MS as MappingSession
    participant IR as InterceptRouter
    participant GC as GrabController
    participant SC as EvdevDeviceScanner
    participant RA as RootAdapter
    participant H as RootInjectorMain
    participant K as kernel evdev
    participant UI as StatusScreen

    MS->>IR: needsExclusiveGrab()
    IR-->>MS: policy.hasAnyInterception(mappedKeys)
    MS->>GC: sync(needGrab)
    Note over GC: 后台线程执行，主线程立即返回
    GC->>SC: scan()
    SC-->>GC: [/dev/input/event5 "Xiaomi Joystick"]
    GC->>RA: registerKeyListener(onEvent)（先装回调）
    GC->>RA: startExclusive("/dev/input/event5")
    RA->>H: OP_GRAB + writeUTF(path)
    H->>K: Os.open(path, O_RDONLY)
    H->>K: ioctl(fd, EVIOCGRAB, 1)
    K-->>H: 0 (成功，此后只有本 fd 能读)
    H-->>RA: status = GRAB_OK
    H-->>RA: 事件通道 MSG_STATE(GRABBED)
    RA-->>GC: GrabResult.SUCCESS
    GC-->>MS: InterceptState.ACTIVE
    MS-->>UI: state.interceptState / interceptDevice 刷新
```

失败分支：`UNSUPPORTED / DEVICE_NOT_FOUND / NO_PERMISSION / BUSY / FAILED` → `InterceptState` 置对应态，
`MappingSession` 保持 T2 的 `getevent` 只读捕获，`route()` 的 `exclusiveActive` 恒 false → 永不回注 → 不会双触发，
UI 显示「未拦截：<原因>」。

### 5.2 一次按键的完整链路

```mermaid
sequenceDiagram
    autonumber
    participant K as kernel evdev
    participant H as RootInjectorMain
    participant RA as RootAdapter
    participant MS as MappingSession
    participant IR as InterceptRouter
    participant EX as InjectionExecutor
    participant IM as InputManager
    participant FG as 前台应用

    K->>H: read() → input_event(EV_KEY, 0xAC, 1)  ← 物理 Home 键
    H->>H: 过滤 EV_KEY，批量写帧后 flush 一次
    H->>RA: MSG_KEY(EV_KEY, 0xAC, 1, uptime)
    RA->>RA: EvKeyToAndroidKeyCode.map(0xAC) → KEYCODE_HOME
    RA->>MS: callback(KeyEvent(DOWN, KEYCODE_HOME))
    MS->>MS: keyDispatcher.execute（离主线程）
    MS->>IR: route(KEYCODE_HOME, exclusiveActive=true)
    IR-->>MS: MAPPED（被拦 + 有绑定）

    MS->>EX: onKeyDown(HOME, captureUptime)
    EX->>IM: injectMotionEvent(DOWN, x, y)
    IM->>FG: MotionEvent DOWN
    Note over MS: 关键：此分支**不**调用 injectKeyEvent —— 系统收不到 HOME，因此不会回桌面

    K->>H: read() → input_event(EV_KEY, 0xAC, 0)  ← 抬起
    H->>RA: MSG_KEY(…, 0)
    RA->>MS: callback(KeyEvent(UP, KEYCODE_HOME))
    MS->>IR: route(…)
    IR-->>MS: MAPPED
    MS->>EX: onKeyUp(HOME) → TAP/HOLD 收尾
```

未拦截键（例：B 键）走同一条链路，只是 `route` 返回 `PASS_THROUGH`：

```
MS->>RA: injectKeyEvent(KeyEvent(UP/DOWN, KEYCODE_BUTTON_B, source=SOURCE_GAMEPAD))
RA->>H: OP_KEY(keyCode, action)
H->>IM: injectInputEvent(KeyEvent, ASYNC)
IM->>FG: 系统原语义（B 键照常生效）
```

### 5.3 停止 / 降级（卡键兜底）

按序（`MappingSession.stop()` 与 `PermissionManager.releaseCurrent()` 都要走）：

1. `GrabController.release()` → 停止接受新事件（清 `capturing`）。
2. 对 `heldPassThrough` 集合里每一个仍按下的键补一条 `injectKeyEvent(UP)` —— 否则系统视角该键永远按下（卡键）。
3. `adapter.stopExclusive()`：Root 走 `OP_UNGRAB`，Shizuku 走 `ungrabDevice()`。
4. helper 侧：`ioctl(fd, EVIOCGRAB, 0)` → `close(fd)` → `MSG_STATE(RELEASED)`。
5. `executor.releaseAll()`（既有）+ `_state.interceptState = IDLE`。

**进程级兜底**（必须实现，否则 App 被杀=手柄全哑）：
- helper 写事件 socket 抛异常（App 死了）→ 立即 `EVIOCGRAB(fd, 0)` + `close` + `exit`；
- 心跳看门狗：5s 未收到 `OP_PING` → 同上（App 进程活着但线程卡死的情况）；
- Shizuku：UserService 进程死亡时 fd 自动关闭 → 内核自动解除 grab，无需额外处理。

`docs/sequence-diagram.mermaid` 保存 5.2 的时序图。

---

## 6. 任务分解（T01–T05，≤5 个）

### Required Packages

**不新增任何第三方依赖。** 全部能力来自既有依赖（`android.system.Os` / `libcore` 反射 / 既有 `kotlinx-serialization` / `junit` / `mockk` / `robolectric`）。
唯一潜在新增是"反射彻底不可用时上 NDK 直接 ioctl"（备选 C，见 R1），成本约半天，**不在 T01–T05 内**。

---

### T01 契约层：拦截策略 + 能力接口 + 帧协议 + Home 键码修复

| 项 | 内容 |
|---|---|
| **Task ID** | T01 |
| **优先级** | P0 |
| **依赖** | 无 |
| **源文件** | `protocol/.../InterceptPolicy.kt`(新)<br>`protocol/.../Profile.kt`(改)<br>`app/.../permission/ExclusiveGrab.kt`(新)<br>`app/.../permission/RawEventFrame.kt`(新)<br>`app/.../permission/EvKeyToAndroidKeyCode.kt`(改)<br>`app/.../permission/InputInjectorService.kt`(改 `LinuxInputCodes`)<br>`protocol/src/test/.../InterceptPolicyTest.kt`(新)<br>`app/src/test/.../RawEventFrameTest.kt`(新)<br>`app/src/test/.../GetEventParsingTest.kt`(改) |
| **产出** | `InterceptPolicy`/`InterceptMode`/`GamepadKeyCodes`；`ExclusiveGrabber`/`KeyConsumer`/`GrabResult`；`RawEventFrame` 三向编解码；`0xAC→KEYCODE_HOME` |
| **验收** | `./gradlew test` 全绿；新增断言：`EvKeyToAndroidKeyCode.map(0xAC) == KEYCODE_HOME`；旧 JSON（无 `intercept` 字段）解码得默认策略；策略真值表 12 个用例 |
| **不做** | 不碰任何 adapter 实现、不碰 UI |

### T02 内核独占实现：Root 常驻进程 + Shizuku UserService

| 项 | 内容 |
|---|---|
| **Task ID** | T02 |
| **优先级** | P0 |
| **依赖** | T01 |
| **源文件** | `app/.../permission/EvdevIoctl.kt`(新)<br>`app/.../permission/RootInjectorMain.kt`(改)<br>`app/.../permission/RootAdapter.kt`(改)<br>`app/.../permission/ShizukuAdapter.kt`(改)<br>`app/.../permission/InputInjectorService.kt`(改 grab)<br>`app/src/main/aidl/.../IInputInjector.aidl`(改) |
| **产出** | `EVIOCGRAB` 三形状反射探测；root 常驻进程双 socket（命令 + 事件）；`OP_GRAB/OP_UNGRAB`；shell 侧 grab 复用同一 `EvdevIoctl`；`injectInputEvent` 回注时 `source=SOURCE_GAMEPAD`；EOF/心跳自动 ungrab |
| **验收** | 单测：`EvdevIoctl` 常量 `EVIOCGRAB==0x40044590`、errno→`GrabResult` 映射<br>设备：MuMu 上 `OP_GRAB` 返回 SUCCESS 且日志出现 `MSG_STATE(GRABBED)`<br>**必须有日志证据**：grab 成功后 `getevent` 读不到事件 |
| **不做** | 不做策略判定（不查 policy），不做 UI，不做回注编排 |

### T03 拦截路由 + 回注编排

| 项 | 内容 |
|---|---|
| **Task ID** | T03 |
| **优先级** | P0 |
| **依赖** | T01（编译期）；联调需 T02 |
| **源文件** | `app/.../intercept/InterceptRouter.kt`(新)<br>`app/.../intercept/EvdevDeviceScanner.kt`(新)<br>`app/.../intercept/GrabController.kt`(新)<br>`app/.../mapping/MappingSession.kt`(改)<br>`app/.../GamepadMapperApp.kt`(改)<br>`app/src/test/.../InterceptRouterTest.kt`(新)<br>`app/src/test/.../EvdevDeviceScannerTest.kt`(新) |
| **产出** | 四态 Route 分派；只在需要时独占；`PASS_THROUGH` 必须在 `keyDispatcher` 线程；`heldPassThrough` 卡键兜底；`SessionState` 六个新字段 |
| **验收** | `InterceptRouterTest` 覆盖真值表 6 行 + `needsExclusiveGrab` 4 种 combo<br>`EvdevDeviceScannerTest` 用真实 `/proc/bus/input/devices` 片段（含 MuMu `Xiaomi Joystick`）验证选中正确、`gpio-keys`/触摸被排除<br>设备：无绑定时 Log 显示「无需独占」，不会出现 grab |
| **不做** | 不做 UI（状态先只看 Log），不改 a11y |

### T04 无障碍消费修正 + 界面接线

| 项 | 内容 |
|---|---|
| **Task ID** | T04 |
| **优先级** | P1 |
| **依赖** | T01、T03 |
| **源文件** | `app/.../permission/AccessibilityAdapter.kt`(改，含 `GamepadAccessibilityService`)<br>`app/.../ui/StatusScreen.kt`(改)<br>`app/.../ui/ProfilesScreen.kt`(改)<br>`app/src/main/res/values/strings.xml`(改) |
| **产出** | 无障碍只吃该吃的（修 B2）；状态页「按键拦截」卡片（状态/设备/计数/失败原因/重新应用）；方案编辑的拦截策略面板（模式/Home/passThrough/extraKeys） |
| **验收** | 无障碍档位开启后，未映射键仍有系统原行为（文本框里按 B 能出字符）<br>状态页在 `UNSUPPORTED` 时显示失败原因而非"成功"<br>策略改动后 `session.onProfileChanged()` 触发 `sync()` 生效 |
| **不做** | 不引入设备手选、不做多设备并发独占 |

### T05 联调与验收（MuMu + 真机清单）

| 项 | 内容 |
|---|---|
| **Task ID** | T05 |
| **优先级** | P0 |
| **依赖** | T02、T03、T04 |
| **源文件** | `test-reports/t3/REPORT.md`(新)<br>`README.md`(改)<br>`CHANGELOG.md`(改)<br>`app/build.gradle.kts`(改，修 B3) |
| **产出** | MuMu grab 生效证据链（5.4 方法）、Home 拦截实测记录、卡键测试记录、README 拦截章节 |
| **验收** | 见 §7 验收判据 G1–G5 全部有结论（通过/不通过/无法验证，三选一，不许空着） |

```mermaid
graph LR
    T01[T01 契约层] --> T02[T02 内核独占]
    T01 --> T03[T03 路由与回注]
    T02 -.联调.-> T03
    T01 --> T04[T04 无障碍+UI]
    T03 --> T04
    T02 --> T05[T05 联调验收]
    T03 --> T05
    T04 --> T05
```

> 依赖说明：T02 与 T03 **可并行编码**（T03 只依赖 T01 的接口，运行期才需要 T02）。这是刻意设计——把接口放 T01 就是为了避免 T02→T03→T04 的线性长链。

---

## 7. 验收判据（写进 T05 报告，不许模糊）

| ID | 判据 | 环境 | 通过标准 |
|---|---|---|---|
| G1 | Home 键不再回桌面且映射生效 | MuMu（root，grab 可用时）/ 真机（Shizuku） | 按 Home 后前台应用保持在前台，且落点与绑定坐标一致 |
| G2 | 未拦截键保持系统原行为 | 同上 | 绑定只含 A 时，按 B 在输入框里出字符；按十字键能移动焦点 |
| G3 | 停止服务后全部键恢复、无卡键 | 同上 | `stop()` 后按任意键系统正常响应；`heldPassThrough` 为空 |
| G4 | 无拦截需求时不独占 | 同上 | Log 出现「无需独占」，`interceptState=IDLE`，`dumpsys input` 无异常 |
| G5 | `EVIOCGRAB` 在本机确实生效（MuMu 版） | MuMu | 见 §5.4 的方法：grab event5 后写 event5，前台不再被打回桌面 |

### 5.4 在 MuMu 上证明 grab 真的生效（关键实验设计）

T2 发现"写 `/dev/input/event5` 即使无绑定也会被打回桌面"，说明 **MuMu 的输入虚拟化在本进程之外也读同一个 evdev**。
`EVIOCGRAB` 是排他的——我们 grab 之后，MuMu 的 reader 就收不到事件了。因此：

```bash
# 1) 先复现干扰（未 grab）
adb shell "su -c 'sendevent /dev/input/event5 1 304 1; sendevent /dev/input/event5 0 0 0'"
#    预期：前台 App 被打回桌面（T2 已实证）

# 2) 让 App 进入独占（策略里配一个 Home 或 A 的绑定，或直接 debug 触发）
#    日志预期：grab=SUCCESS, MSG_STATE(GRABBED)

# 3) grab 状态下重复写入
adb shell "su -c 'sendevent /dev/input/event5 1 304 1; sendevent /dev/input/event5 0 0 0'"
#    预期 A：前台**不再**被打回桌面 → grab 生效（强证据）
#    预期 B：App 日志出现 captured evCode=304 → 读取通道确实拿到了这条事件（更强证据）
#    若仍被打回桌面 → grab 没生效（ioctl 静默失败），必须查 ErrnoException
```

这条实验把"环境干扰"变成了"拦截效果的反证工具"，是 T3 在模拟器阶段唯一能拿到硬证据的地方。**T05 必做。**

---

## 8. 风险与待验证项

### 必须在设备上验证（当前环境无法定论）

| ID | 风险 / 待验证 | 影响面 | 建议处置 |
|---|---|---|---|
| **R1** | `libcore.io.Libcore.os.ioctl(FileDescriptor, int, int[])` 在目标 Android 版本的**真实签名**可能已变（Android 12+ 部分 ioctl 迁到 `ioctlInt`/`IntArrayRef`） | 独占根本不可用 → T3 只剩 a11y 形态 | 已在设计里要求"三形状探测"；若全失败，走备选 C（NDK 10 行 `ioctl`，`abiFilters` 已含 x86_64）。**这是 T3 的头号风险，T02 完成即须验证** |
| **R2** | `EVIOCGRAB` 成功后 `InputReader` 的行为：设备是否被标记异常/自动移除 | 可能触发 `ACTION_CANCEL` 或让部分游戏误判手柄断开 | 观察 `logcat -s InputReader`；必要时 grab 前先记录设备 id，ungrab 后校验 still connected |
| **R3** | Shizuku 的 shell 域是否允许对 `/dev/input/event*` 做 `ioctl`（SELinux） | Shizuku 档位可能只能读不能 grab → 真机（唯一授权路径）拿不到拦截 | 真机 `K40` 上跑 `ls -Z /dev/input/event*` + `dmesg | grep avc`；不允许时把该档位降级为"只读捕获"并如实提示 |
| **R4** | 无障碍 `onKeyEvent` 能否收到 Home | 决定 a11y 档位能否算"部分满足" | 在 `onKeyEvent` 打全量日志，按 Home 看是否触发；预期收不到 |
| **R5** | 回注的 `KeyEvent` 需要正确的 `source` / `deviceId` / `displayId`，否则部分 App 忽略 | "未拦截键保持原行为"在真实 App 里可能失效 | 设计要求 `setSource(SOURCE_GAMEPAD)`；真机需在浏览器输入框、游戏菜单两类目标里验证 |
| **R6** | 独占期间 `EV_ABS`（摇杆）被丢弃 | 手柄摇杆在映射模式下完全不可用 | 这是已知取舍，需在 UI/README 写明：**独占=该设备只服务映射**。若用户需要摇杆直通，属 T3.5（uinput 透明代理） |
| **R7** | Shizuku `UserServiceArgs` 未设 `version`，改 AIDL 后可能复用旧 UserService 进程 → `TransactionException` | T02 一改 AIDL 就可能崩在 bind 阶段，且现象像"Shizuku 坏了" | 必须 `.version(2)`；且在 `onServiceConnected` 里先做一次 `ping`/版本探测再置 READY |
| **R8** | 手柄上报 Home 的实际 evCode（`KEY_HOMEPAGE` 0xAC / `KEY_HOME` 0x66 / `BTN_MODE` 0x13C）随厂商 HID 描述符不同 | 拦错了键 / 拦不住 | 已把三者都纳入 Home 判定；T05 用真机 X5 Lite 逐键确认并回写文档 |
| **R9** | 独占建立窗口期（0.6–8s，MuMu 上 app_process 启动慢）内按 Home 仍会回桌面 | 用户体验上的"偶尔失灵" | 接受；`ACQUIRING` 态在状态页显示"正在独占…"，且按钮可手动重试 |
| **R10** | `abiFilters` 乱码（B3） | 真机 arm64 构建/安装失败，会被误判为签名或权限问题（项目已踩过一次类似坑） | T05 顺手修 |

### 当前环境（MuMu）无法验证、只能交真机的

- 真实 X5 Lite 的 HID 上报：Home/M 键究竟是 0xAC、0x66 还是 0x13C（R8）。
- Shizuku 档位全链路（MuMu 只有 root，无 Shizuku）。
- 插拔重绑（T1/T2 遗留门禁②）。
- 真机延迟是否仍满足 p95 < 20ms（独占链路多一次 socket 帧，理论 +<1ms，但需实测；T2 的 p95=19ms 余量很薄）。

### 明确"不解决"的部分（避免范围蔓延）

- 不解 multi-device 同时独占。
- 不做 uinput 透明代理（轴/键全量转发）。
- 不做 `Power` 键拦截（长按电源是硬件/PMIC 层，evdev 都未必上报）。
- 不做"设备手选"UI（P2）。

---

## 9. Shared Knowledge（给工程师的共同约束）

1. **`exclusiveActive == false` 时永不回注**。这条是安全阀：误回注会造成每个键双触发，比不拦截更糟。
2. **所有注入/独占调用不得在主线程**。`su`、`app_process`、AIDL bind 都可能阻塞数百毫秒到数秒（T2 已踩 ANR）。
3. **grab fd 必须与读循环同进程**。任何"跨进程 grab + 另处读"的设计都是错的。
4. **所有失败路径要留痕**：`GrabResult`、errno、设备路径、被丢弃的 evCode 全部进 Log，`Log.w` 而非静默。
5. **`protocol` 模块保持纯 JVM**：不允许 import `android.*`。需要 Android 常量时用 `GamepadKeyCodes` 镜像 + 一条 app 侧单测校验相等。
6. **`ProfileBundle.CURRENT_VERSION` 保持 1**。新增字段必须带默认值，禁止为了新字段 bump 版本。
7. **策略决策只有一个入口** `InterceptRouter.route()`。禁止在 adapter 或 UI 里再写一遍 `if (keyCode == HOME)`。
8. **Mermaid 图与文档同源**：`docs/sequence-diagram.mermaid`、`docs/class-diagram.mermaid` 与本文必须一致。
9. **卡键是 P0 缺陷**：任何 ungrab 路径前都要把 `heldPassThrough` 补 UP；code review 重点看这条。
10. **不要用"注入补偿"冒充拦截**（例如 Home 后立刻 `am start` 拉回前台）。验收会看前台是否发生切换。

---

## 附：类图

见 `docs/class-diagram.mermaid`（本地渲染用）。核心关系：

```
InterceptPolicy ──contains──> InterceptMode
MappingProfile ──1──> InterceptPolicy        (嵌字段，默认值保证旧 JSON 兼容)
MappingSession ──uses──> InterceptRouter ──reads──> InterceptPolicy / MappingProfile.mappedKeys()
MappingSession ──uses──> GrabController ──uses──> EvdevDeviceScanner
GrabController ──drives──> ExclusiveGrabber  (RootAdapter / ShizukuAdapter 实现)
RootAdapter ──socket frames──> RootInjectorMain ──EVIOCGRAB──> /dev/input/eventN
ShizukuAdapter ──AIDL──> InputInjectorService ──EVIOCGRAB──> /dev/input/eventN
RootInjectorMain / InputInjectorService ──uses──> EvdevIoctl, RawEventFrame
AccessibilityAdapter ──implements──> KeyConsumer ──decides──> GamepadAccessibilityService.onKeyEvent
```
