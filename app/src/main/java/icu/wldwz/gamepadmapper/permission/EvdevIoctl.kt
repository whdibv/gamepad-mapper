package icu.wldwz.gamepadmapper.permission

import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import android.util.Log
import java.io.FileDescriptor
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method

/**
 * `EVIOCGRAB` 的反射封装 —— root 常驻进程（uid=0）与 Shizuku UserService（uid=shell）共用同一份代码。
 *
 * ## 为什么必须独占
 *
 * evdev 是**广播式**设备：系统 `InputReader` 与 `getevent` 各自 `open` 同一个
 * `/dev/input/eventN` 各读一份，互不影响。`EVIOCGRAB` 是唯一的排他机制：grab 之后
 * 只有 grab 的那个 fd 能读到事件。因此**持有 fd 的进程必须同时是读事件的进程**。
 *
 * ## 三种 ioctl 形状（风险 R1 的实地结论）
 *
 * `EVIOCGRAB` 需要把 `1` 作为参数传给内核，而「能传参数」的 ioctl 入口在 Android 各版本
 * 之间被反复删改。本机（MuMu / Android 12 / API 32）实测：
 *
 * | 形状 | 可用性 |
 * |---|---|
 * | `libcore.io.Os.ioctl(FileDescriptor,int,int[])` | **Android 12 起已移除**（API ≤ 30 可用） |
 * | `libcore.io.Os.ioctl(FileDescriptor,int,int/long)` | 从未存在 |
 * | `android.system.Os` 的任何 ioctl | 公开 API 里一个都没有 |
 * | `libcore.io.Os.ioctlInt(FileDescriptor,int)` | 存在，但**只有 2 个参数**，无法传 1 |
 * | `libcore.io.Os.ioctlInetAddress(FileDescriptor,int,String)` | 存在，会把 `&ifreq` 作为第三参传给内核 |
 *
 * 因此形状 ③ 是 API 31+ 上唯一的可行路径：`EVIOCGRAB` 的内核实现只判断参数指针是否非 NULL
 * （`if (p) grab else ungrab`），所以传 `&ifreq` 与传 `1` 等价；解除独占则用
 * `ioctlInt(fd, EVIOCGRAB)`（第三参为 NULL → ungrab）。
 *
 * ## 为什么必须自验证
 *
 * 形状 ③ 依赖「内核只看指针非空」这一实现细节。万一某个内核版本改成校验指针内容，
 * 它会**静默地什么都不做**——而「静默失败」正是本设计最不能接受的（上层会以为拦住了，
 * 实际系统与回注双触发）。所以 grab 之后立刻用**第二个 fd 再抢一次**：
 * evdev 的 grab 是设备级排他的，只有第一次成功，第二次必然 `EBUSY`。
 * 拿到 `EBUSY` 才算真正抓住；抢到了就说明第一次是空操作 → 判定失败。
 *
 * 本类只依赖 `android.system.*`（公开 API）+ `java.lang.reflect`，
 * 因此可以被 `app_process` 拉起的裸 JVM 加载。
 */
object EvdevIoctl {

    private const val TAG = "EvdevIoctl"

    /**
     * `_IOW('E', 0x90, int)` = `(1 shl 30) or (4 shl 16) or (0x45 shl 8) or 0x90`。
     *
     * 各架构下 `_IOC` 位布局一致，所以 32/64 位同为 0x40044590。
     */
    const val EVIOCGRAB = 0x40044590

    /** 形状 ③ 里 `ifr_name` 的占位值：内核不读它，只要缓冲区非空即可。 */
    private const val IFNAME_PLACEHOLDER = "gpm"

    /** `struct input_event` 的 type/code/value 三个字段共 8 字节，永远位于结构体末尾。 */
    private const val TAIL_SIZE = 8

    // Linux errno 字面值（见 errnoToResult 的说明：OsConstants 的字段不是编译期常量）
    private const val ERRNO_EPERM = 1
    private const val ERRNO_ENOENT = 2
    private const val ERRNO_ENXIO = 6
    private const val ERRNO_EACCES = 13
    private const val ERRNO_EBUSY = 16
    private const val ERRNO_ENODEV = 19

    /** 64 位：`timeval` 2×8 + type u16 + code u16 + value i32 = 24。 */
    private const val EVENT_SIZE_64 = 24

    /** 32 位：`timeval` 2×4 + 8 = 16。 */
    private const val EVENT_SIZE_32 = 16

    /** 最近一次成功命中的 ioctl 形状，供日志与验收报告取证。 */
    @Volatile
    var probedShape: String? = null
        private set

    /** 最近一次探测失败的汇总原因。 */
    @Volatile
    var probeFailure: String? = null
        private set

    // ---------------------------------------------------------------- 打开 + 独占

    /**
     * 打开 [path] 并 grab（含自验证）。
     *
     * 返回的 [GrabOutcome.device] 非 null 才代表独占**确实**生效；
     * 失败时已确保 fd 被关闭，不会泄漏。
     */
    fun openAndGrab(path: String): GrabOutcome {
        val os = resolveOsInstance()
        if (os == null) {
            probeFailure = "libcore.io.Libcore 不可达（getOs()/os 均失败）"
            Log.w(TAG, probeFailure!!)
            return GrabOutcome(GrabResult.UNSUPPORTED, probeFailure!!)
        }
        val strategies = resolveStrategies(os)
        if (strategies.isEmpty()) {
            probeFailure = "在 ${os.javaClass.name} 上未找到任何能传参的 ioctl 形状"
            Log.w(TAG, probeFailure!!)
            return GrabOutcome(GrabResult.UNSUPPORTED, probeFailure!!)
        }
        Log.i(TAG, "候选 ioctl 形状 ${strategies.size} 个: ${strategies.joinToString { it.shape }}")

        val fd = try {
            // O_NONBLOCK 是刻意的：读循环用 Os.poll 等数据，这样 stop 时不会被阻塞的 read 卡住
            Os.open(path, OsConstants.O_RDONLY or OsConstants.O_NONBLOCK, 0)
        } catch (e: ErrnoException) {
            return GrabOutcome(errnoToResult(e.errno), "open errno=${e.errno}(${errnoName(e.errno)})")
        } catch (t: Throwable) {
            Log.w(TAG, "open $path 失败", t)
            return GrabOutcome(GrabResult.FAILED, "open 异常: ${t.message}")
        }

        // 形状探测：形状层面失败就换下一个；errno 是真实内核答复，直接收工
        val mismatches = ArrayList<String>()
        for (strategy in strategies) {
            when (val attempt = strategy.grab(fd)) {
                is IoctlAttempt.Ok -> {
                    // 自验证：第二个 fd 必须抢不到（EBUSY），否则说明刚才那次是空操作
                    if (verifyGrab(path, strategy)) {
                        probedShape = strategy.shape
                        probeFailure = null
                        Log.i(TAG, "EVIOCGRAB 成功并自验证通过 path=$path shape=${strategy.shape}")
                        return GrabOutcome(
                            result = GrabResult.SUCCESS,
                            detail = "shape=${strategy.shape} verified",
                            device = GrabbedDevice(fd, path, strategy),
                        )
                    }
                    // 抢到了 → 空操作。清理后换下一个形状
                    strategy.ungrab(fd)
                    mismatches += "${strategy.shape}: 自验证失败（第二次 grab 未被 EBUSY 拒绝，说明空操作）"
                    Log.w(TAG, "形状 ${strategy.shape} 自验证失败，尝试下一个")
                }

                is IoctlAttempt.Errno -> {
                    // 形状是对的（ioctl 真的到了内核），errno 是真实错误 —— 不再尝试其他形状
                    runCatching { Os.close(fd) }
                    probedShape = strategy.shape
                    probeFailure = null
                    Log.w(
                        TAG,
                        "EVIOCGRAB 被内核拒绝 path=$path shape=${strategy.shape} " +
                            "errno=${attempt.errno}(${errnoName(attempt.errno)})",
                    )
                    return GrabOutcome(
                        errnoToResult(attempt.errno),
                        "ioctl errno=${attempt.errno}(${errnoName(attempt.errno)})",
                    )
                }

                is IoctlAttempt.ShapeMismatch -> {
                    mismatches += "${strategy.shape}: ${attempt.cause}"
                    Log.w(TAG, "ioctl 形状不兼容（${strategy.shape}），尝试下一个: ${attempt.cause}")
                }
            }
        }

        runCatching { Os.close(fd) }
        probedShape = null
        probeFailure = "全部 ${strategies.size} 种 ioctl 形状均不可用 → ${mismatches.joinToString("; ")}"
        Log.w(TAG, probeFailure!!)
        return GrabOutcome(GrabResult.UNSUPPORTED, probeFailure!!)
    }

    /**
     * 自验证：对同一个设备用**第二个 fd** 再 grab 一次。
     *
     * evdev 的 grab 是设备级排他的（`evdev->grab` 只允许一个 client），
     * 所以「第二次返回 EBUSY」是「第一次真的抓住了」的充分证据。
     *
     * @return true = 第一次 grab 确实生效
     */
    private fun verifyGrab(path: String, strategy: GrabStrategy): Boolean {
        val probeFd = try {
            Os.open(path, OsConstants.O_RDONLY or OsConstants.O_NONBLOCK, 0)
        } catch (e: ErrnoException) {
            // 打不开就无法验证；宁可判失败也不许把「可能没抓住」报成 SUCCESS
            Log.w(TAG, "自验证无法打开 $path errno=${e.errno}")
            return false
        }
        return try {
            when (val attempt = strategy.grab(probeFd)) {
                is IoctlAttempt.Errno -> attempt.errno == ERRNO_EBUSY
                is IoctlAttempt.Ok -> {
                    // 抢到了：说明第一次 grab 是空操作。立刻放开，把设备还回去
                    strategy.ungrab(probeFd)
                    false
                }

                is IoctlAttempt.ShapeMismatch -> false
            }
        } finally {
            runCatching { Os.close(probeFd) }
        }
    }

    // ---------------------------------------------------------------- errno 归一化

    /**
     * 把 errno 归一化成 [GrabResult]。
     *
     * 映射规则来自设计文档 2.3 的降级链表格，是 UI 文案的唯一依据。
     *
     * 这里刻意用字面值而不是 `android.system.OsConstants`：后者的字段声明为
     * `public static final int EACCES;`（**无初始值**，由 static 块/原生填充），
     * 因此不是编译期常量，在 JVM 单测里一律取到 0 —— 用它会让这张映射表完全不可测，
     * 而这张表正是「失败原因能不能正确显示」的全部依据。
     * 这些数字属于 Linux 系统调用 ABI，在所有受支持架构上一致。
     */
    internal fun errnoToResult(errno: Int): GrabResult = when (errno) {
        ERRNO_EPERM, ERRNO_EACCES -> GrabResult.NO_PERMISSION
        ERRNO_ENOENT, ERRNO_ENODEV, ERRNO_ENXIO -> GrabResult.DEVICE_NOT_FOUND
        ERRNO_EBUSY -> GrabResult.BUSY
        else -> GrabResult.FAILED
    }

    private fun errnoName(errno: Int): String = runCatching { OsConstants.errnoName(errno) }
        .getOrDefault("errno$errno")

    // ---------------------------------------------------------------- 事件结构体尺寸

    /**
     * `struct input_event` 的字节数。
     *
     * 32 位进程是 16 字节，64 位进程是 24 字节（`timeval` 是 2 个指针宽整数）。
     * 搞错这个值会让事件解析整体错位 —— 表现为「grab 成功但按键全是乱的」。
     */
    internal fun eventSizeBytes(): Int = if (is64Bit()) EVENT_SIZE_64 else EVENT_SIZE_32

    /** 一个完整事件里 type 字段的起始偏移。 */
    internal fun typeOffset(): Int = eventSizeBytes() - TAIL_SIZE

    private fun is64Bit(): Boolean {
        // android.os.Process.is64Bit() 是公开 API(23+)，最可靠；失败时退到架构字符串
        val byApi = runCatching { android.os.Process.is64Bit() }.getOrNull()
        if (byApi != null) return byApi
        val arch = System.getProperty("os.arch").orEmpty()
        return arch.contains("64")
    }

    // ---------------------------------------------------------------- 形状探测

    /**
     * 从 `libcore.io.Libcore` 取 `Os` 实例。
     *
     * 两条路都试：`getOs()`（方法，多数版本）与静态字段 `os`（部分版本）。
     */
    private fun resolveOsInstance(): Any? {
        val libcore = runCatching { Class.forName("libcore.io.Libcore") }.getOrNull()
            ?: return null
        runCatching {
            libcore.getMethod("getOs").invoke(null)
        }.getOrNull()?.let { return it }
        runCatching {
            libcore.getField("os").get(null)
        }.getOrNull()?.let { return it }
        return null
    }

    /**
     * 收集可用策略，顺序即优先级：
     * ① `ioctl(fd,int,int[])` ② `ioctl(fd,int,int/long)` ③ `ioctlInetAddress` + `ioctlInt`。
     *
     * 优先从公开接口 `libcore.io.Os` 上取方法：接口是 public，`invoke` 不会撞
     * `IllegalAccessException`；实现类（`BlockGuardOs` 等）通常是包级可见的。
     */
    private fun resolveStrategies(receiver: Any): List<GrabStrategy> {
        val owners = LinkedHashSet<Class<*>>()
        runCatching { Class.forName("libcore.io.Os") }.getOrNull()?.let { owners += it }
        runCatching { receiver.javaClass.interfaces.forEach { i -> owners += i } }
        owners += receiver.javaClass
        runCatching { receiver.javaClass.superclass?.let { owners += it } }

        val found = LinkedHashMap<String, GrabStrategy>()
        for (owner in owners) {
            val methods = runCatching { owner.methods }.getOrNull() ?: continue
            for (m in methods) {
                val argKind = classifyThreeArg(m) ?: continue
                val shape = "${m.name}(${m.parameterTypes.joinToString { it.simpleName }})"
                if (found.containsKey(shape)) continue
                runCatching { m.isAccessible = true }
                found[shape] = ArgIoctlStrategy(IoctlCall(m, receiver, shape, argKind))
            }
        }

        // 形状 ③：API 31+ 的唯一可行路径（见类注释）
        InetAddressIoctlStrategy.create(receiver)?.let { found[it.shape] = it }

        return found.values.sortedBy { it.rank }
    }

    /** 判定一个方法是否是「3 参 ioctl(FileDescriptor, int, X)」，并返回 X 的形状。 */
    private fun classifyThreeArg(m: Method): ArgKind? {
        if (!m.name.startsWith("ioctl")) return null
        val p = m.parameterTypes
        if (p.size != 3) return null
        if (p[0] != FileDescriptor::class.java) return null
        if (p[1] != Int::class.javaPrimitiveType) return null
        return when (p[2]) {
            IntArray::class.java -> ArgKind.INT_ARRAY
            Int::class.javaPrimitiveType -> ArgKind.INT
            java.lang.Long.TYPE -> ArgKind.LONG
            else -> null
        }
    }

    /** ioctl 第三个参数的形状。 */
    internal enum class ArgKind { INT_ARRAY, INT, LONG }

    /** 一次 ioctl 调用的尝试结果。 */
    internal sealed interface IoctlAttempt {
        data class Ok(val shape: String) : IoctlAttempt
        data class Errno(val shape: String, val errno: Int) : IoctlAttempt
        data class ShapeMismatch(val shape: String, val cause: Throwable) : IoctlAttempt
    }

    /** 一种「能传参」的 grab/ungrab 方式。 */
    internal interface GrabStrategy {
        val shape: String

        /** 探测优先级，越小越先试。 */
        val rank: Int

        fun grab(fd: FileDescriptor): IoctlAttempt
        fun ungrab(fd: FileDescriptor): IoctlAttempt
    }

    /** 形状 ①②：经典三参 ioctl，grab 传 1、ungrab 传 0。 */
    internal class ArgIoctlStrategy(
        private val call: IoctlCall,
    ) : GrabStrategy {
        override val shape: String get() = call.shape
        override val rank: Int get() = call.argKind.ordinal

        override fun grab(fd: FileDescriptor): IoctlAttempt = call.invoke(fd, EVIOCGRAB, 1)

        override fun ungrab(fd: FileDescriptor): IoctlAttempt = call.invoke(fd, EVIOCGRAB, 0)
    }

    /**
     * 形状 ③：`ioctlInetAddress` 抢 + `ioctlInt` 放（API 31+）。
     *
     * - grab：`ioctl(fd, EVIOCGRAB, &ifreq)` —— 内核只判断指针非空，等价于传 1；
     * - ungrab：`ioctl(fd, EVIOCGRAB, 0)` —— 指针为 NULL，等价于传 0。
     *
     * 语义上很别扭，但这是「没有 NDK 时唯一能传参的 ioctl 入口」。
     * 正确性由 [verifyGrab] 兜底：空操作会被当场识破。
     */
    internal class InetAddressIoctlStrategy private constructor(
        private val os: Any,
        private val ioctlInetAddress: Method,
        private val ioctlInt: Method,
    ) : GrabStrategy {

        override val shape: String =
            "ioctlInetAddress(FileDescriptor,int,String)+ioctlInt(FileDescriptor,int)"

        override val rank: Int get() = RANK_INET_ADDRESS

        override fun grab(fd: FileDescriptor): IoctlAttempt = try {
            ioctlInetAddress.invoke(os, fd, EVIOCGRAB, IFNAME_PLACEHOLDER)
            IoctlAttempt.Ok(shape)
        } catch (e: InvocationTargetException) {
            when (val cause = e.targetException) {
                is ErrnoException -> IoctlAttempt.Errno(shape, cause.errno)
                // 关键：ioctlInetAddress 在 ioctl 成功之后会把 &ifr 当 sockaddr 解析，
                // EVIOCGRAB 不写缓冲区 → ss_family=0 → 抛 IllegalArgumentException。
                // 这个异常**恰恰证明 ioctl 返回了 0**（失败会先抛 ErrnoException），
                // 所以必须当成功处理，否则会把已经抓住的设备误判为 UNSUPPORTED。
                is IllegalArgumentException -> if (cause.isSockaddrPostProcessing()) {
                    IoctlAttempt.Ok(shape)
                } else {
                    IoctlAttempt.ShapeMismatch(shape, cause)
                }

                else -> IoctlAttempt.ShapeMismatch(shape, cause)
            }
        } catch (t: Throwable) {
            IoctlAttempt.ShapeMismatch(shape, t)
        }

        override fun ungrab(fd: FileDescriptor): IoctlAttempt = try {
            val rc = (ioctlInt.invoke(os, fd, EVIOCGRAB) as? Int) ?: 0
            if (rc != 0) IoctlAttempt.Errno(shape, rc) else IoctlAttempt.Ok(shape)
        } catch (e: InvocationTargetException) {
            val cause = e.targetException
            if (cause is ErrnoException) {
                IoctlAttempt.Errno(shape, cause.errno)
            } else {
                IoctlAttempt.ShapeMismatch(shape, cause)
            }
        } catch (t: Throwable) {
            IoctlAttempt.ShapeMismatch(shape, t)
        }

        companion object {
            private const val RANK_INET_ADDRESS = 10

            /**
             * 判定一个 `IllegalArgumentException` 是否来自 `ioctl` **成功之后**的 sockaddr 解析。
             *
             * 这类异常只可能在 `ioctl` 返回 0 之后抛出，因此是「抓成功」的证据而不是失败。
             */
            private fun IllegalArgumentException.isSockaddrPostProcessing(): Boolean {
                val text = message.orEmpty()
                return text.contains("sockaddr", ignoreCase = true) ||
                    text.contains("ss_family", ignoreCase = true)
            }

            /** 两个方法都在才创建；任一缺失返回 null（由调用方降级）。 */
            fun create(os: Any): InetAddressIoctlStrategy? {
                val inet = runCatching {
                    os.javaClass.getMethod(
                        "ioctlInetAddress",
                        FileDescriptor::class.java,
                        Int::class.javaPrimitiveType,
                        String::class.java,
                    )
                }.getOrNull() ?: return null
                val intCmd = runCatching {
                    os.javaClass.getMethod(
                        "ioctlInt",
                        FileDescriptor::class.java,
                        Int::class.javaPrimitiveType,
                    )
                }.getOrNull() ?: return null
                runCatching { inet.isAccessible = true }
                runCatching { intCmd.isAccessible = true }
                return InetAddressIoctlStrategy(os, inet, intCmd)
            }
        }
    }

    /** 绑定到具体形状的 ioctl 调用器。 */
    internal class IoctlCall(
        private val method: Method,
        private val receiver: Any,
        val shape: String,
        val argKind: ArgKind,
    ) {

        fun invoke(fd: FileDescriptor, request: Int, arg: Int): IoctlAttempt = try {
            val raw = when (argKind) {
                ArgKind.INT_ARRAY -> method.invoke(receiver, fd, request, intArrayOf(arg))
                ArgKind.INT -> method.invoke(receiver, fd, request, arg)
                ArgKind.LONG -> method.invoke(receiver, fd, request, arg.toLong())
            }
            // 返回 int 且非 0 = 该形状直接以返回值报 errno
            if (method.returnType == Int::class.javaPrimitiveType) {
                val code = (raw as? Int) ?: 0
                if (code != 0) IoctlAttempt.Errno(shape, code) else IoctlAttempt.Ok(shape)
            } else {
                IoctlAttempt.Ok(shape)
            }
        } catch (e: InvocationTargetException) {
            val cause = e.targetException
            if (cause is ErrnoException) {
                IoctlAttempt.Errno(shape, cause.errno)
            } else {
                IoctlAttempt.ShapeMismatch(shape, cause)
            }
        } catch (t: Throwable) {
            IoctlAttempt.ShapeMismatch(shape, t)
        }
    }

    /** [openAndGrab] 的返回值：成功时带句柄，失败时只带原因。 */
    data class GrabOutcome(
        val result: GrabResult,
        val detail: String,
        val device: GrabbedDevice? = null,
    )
}

/**
 * 一个已 grab 的 evdev 设备。
 *
 * 生命周期由创建它的进程（root 常驻进程 / Shizuku UserService）持有；
 * [release] 会先 ungrab 再 `close`，两者都必须做 ——
 * 只 close 不 ungrab 在部分内核上会让设备停留在半独占状态。
 */
class GrabbedDevice internal constructor(
    private val fd: FileDescriptor,
    val path: String,
    /** grab 时命中的策略；ungrab 必须用同一个，避免二次探测漂移。 */
    private val strategy: EvdevIoctl.GrabStrategy,
) {

    private val released = java.util.concurrent.atomic.AtomicBoolean(false)

    /** 原始 fd，供 [EvdevEventPump] 做 poll。 */
    internal val fileDescriptor: FileDescriptor get() = fd

    val isReleased: Boolean get() = released.get()

    /** 非阻塞读；无数据时返回 0（调用方靠 poll 判断可读性，不应依赖本方法阻塞）。 */
    internal fun read(buffer: ByteArray, offset: Int, length: Int): Int =
        Os.read(fd, buffer, offset, length)

    /** 幂等释放：ungrab → close。 */
    fun release() {
        if (!released.compareAndSet(false, true)) return
        when (val attempt = strategy.ungrab(fd)) {
            is EvdevIoctl.IoctlAttempt.Ok -> Unit
            is EvdevIoctl.IoctlAttempt.Errno ->
                Log.w(TAG, "ungrab 失败 path=$path errno=${attempt.errno}")

            is EvdevIoctl.IoctlAttempt.ShapeMismatch ->
                Log.w(TAG, "ungrab 形状不兼容 path=$path", attempt.cause)
        }
        // ungrab 失败也要 close，否则 fd 泄漏
        runCatching { Os.close(fd) }.onFailure { Log.w(TAG, "close 失败 path=$path", it) }
        Log.i(TAG, "已释放独占 path=$path")
    }

    private companion object {
        private const val TAG = "GrabbedDevice"
    }
}

/**
 * evdev 读循环 —— root 常驻进程与 Shizuku UserService 共用。
 *
 * 用 `Os.poll` 而不是阻塞 `read`：这样 [stopRequested] 能在 200ms 内生效，
 * 不需要靠「关 fd 打断阻塞读」（那在不同内核上行为不一致）。
 */
class EvdevEventPump(
    private val device: GrabbedDevice,
    private val pollTimeoutMs: Int = POLL_TIMEOUT_MS,
    private val onEvent: (evType: Int, evCode: Int, evValue: Int, uptimeMs: Long) -> Unit,
) {

    /**
     * 阻塞读循环，直到 [stopRequested] 为真、设备 EOF 或读失败。
     *
     * 事件时间戳用 `SystemClock.uptimeMillis()`（读取时刻），而不是内核 `timeval`：
     * 内核时间基准与 `uptimeMillis` 的零点不保证一致（含深度睡眠），换算容易出错，
     * 而这里的时间戳只用于端到端延迟统计，读取时刻的误差 < 1ms，可以接受。
     */
    fun run(stopRequested: () -> Boolean) {
        val eventSize = EvdevIoctl.eventSizeBytes()
        val typeOffset = EvdevIoctl.typeOffset()
        // 一次最多读 64 个事件，减少 syscall 次数
        val buffer = ByteArray(eventSize * READ_BATCH)
        val pollFd = StructPollfd().apply {
            fd = device.fileDescriptor
            events = OsConstants.POLLIN.toShort()
        }
        var carry = 0

        while (!stopRequested()) {
            val ready = try {
                Os.poll(arrayOf(pollFd), pollTimeoutMs)
            } catch (e: ErrnoException) {
                if (e.errno == OsConstants.EINTR) continue
                Log.w(TAG, "poll 失败 path=${device.path} errno=${e.errno}", e)
                return
            }
            if (ready <= 0) continue
            if (device.isReleased) return

            val read = try {
                device.read(buffer, carry, buffer.size - carry)
            } catch (e: ErrnoException) {
                when (e.errno) {
                    OsConstants.EAGAIN, OsConstants.EINTR -> continue
                    else -> {
                        Log.w(TAG, "read 失败 path=${device.path} errno=${e.errno}", e)
                        return
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "read 异常 path=${device.path}", t)
                return
            }
            if (read <= 0) {
                Log.i(TAG, "设备已断开或 EOF path=${device.path}")
                return
            }

            val total = carry + read
            val now = android.os.SystemClock.uptimeMillis()
            val offset = decodeEvents(buffer, total, eventSize, typeOffset) { type, code, value ->
                onEvent(type, code, value, now)
            }
            // 把半截事件搬到缓冲区头部，等下一次 read 补齐
            carry = total - offset
            if (carry > 0) {
                System.arraycopy(buffer, offset, buffer, 0, carry)
            }
        }
    }

    companion object {
        private const val TAG = "EvdevEventPump"
        private const val POLL_TIMEOUT_MS = 200
        private const val READ_BATCH = 64

        /**
         * 把缓冲区里前 [total] 字节中的完整事件逐条解出并回调，返回已消费的字节数。
         *
         * 字段布局（小端）：`type u16 | code u16 | value i32`，位于每个事件末尾的
         * `typeOffset` 处；不足一个事件的尾巴不消费，由调用方搬到缓冲区头部等下次 read 补齐。
         * 抽成纯函数只为让 JVM 单测直接覆盖解码/进位逻辑，行为与原内联循环等价。
         */
        internal fun decodeEvents(
            buffer: ByteArray,
            total: Int,
            eventSize: Int,
            typeOffset: Int,
            onEvent: (evType: Int, evCode: Int, evValue: Int) -> Unit,
        ): Int {
            var offset = 0
            while (offset + eventSize <= total) {
                val base = offset + typeOffset
                // 小端：evdev 上报的是本机字节序，Android 目标平台均为小端
                val type = (buffer[base].toInt() and 0xFF) or ((buffer[base + 1].toInt() and 0xFF) shl 8)
                val code = (buffer[base + 2].toInt() and 0xFF) or ((buffer[base + 3].toInt() and 0xFF) shl 8)
                val value = (buffer[base + 4].toInt() and 0xFF) or
                    ((buffer[base + 5].toInt() and 0xFF) shl 8) or
                    ((buffer[base + 6].toInt() and 0xFF) shl 16) or
                    ((buffer[base + 7].toInt() and 0xFF) shl 24)
                onEvent(type, code, value)
                offset += eventSize
            }
            return offset
        }
    }
}
