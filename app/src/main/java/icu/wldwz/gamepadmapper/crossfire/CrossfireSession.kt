package icu.wldwz.gamepadmapper.crossfire

import android.util.Log
import android.view.KeyEvent
import icu.wldwz.gamepadmapper.permission.PassThroughEvent
import icu.wldwz.gamepadmapper.permission.PermissionAdapter
import icu.wldwz.gamepadmapper.protocol.KeyPayload
import icu.wldwz.gamepadmapper.protocol.Message
import icu.wldwz.gamepadmapper.protocol.MsgType
import icu.wldwz.gamepadmapper.protocol.transport.ConnectionState
import icu.wldwz.gamepadmapper.protocol.transport.CrossfireConfig
import icu.wldwz.gamepadmapper.protocol.transport.CrossfireLink
import icu.wldwz.gamepadmapper.protocol.transport.LinkStats
import icu.wldwz.gamepadmapper.protocol.transport.Role
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.Executor
import java.util.concurrent.Executors

/**
 * 互射会话（T4 的 app 侧粘合层）。
 *
 * 它只做三件事：
 * 1. 把 [CrossfireConfig] 持久化，并在配置变化后重建链路；
 * 2. 把 [CrossfireLink] 的 StateFlow 镜像给界面（界面只认识本类）；
 * 3. 双向搬运按键：
 *    - `SENDER`：本地捕获的按键 → 发到对端（[onCapturedKey]）
 *    - `RECEIVER`：对端发来的 `KEY` → 走既有 [PermissionAdapter.injectKeyEvent] 注入（[onRemoteMessage]）
 *
 * **线程边界**（很容易踩坑，所以写在这里）：
 * - 转发走 [forwardExecutor] 单线程：socket 写可能被对端拖慢，绝不能阻塞按键捕获/注入线程；
 *   单线程同时保证了按键顺序。
 * - 注入走 [injectExecutor] 单线程：Root 档位的注入会 fork `su -c input`（数十到数百毫秒），
 *   若在链路的读线程上直接做，会把心跳和读循环一起卡死。
 */
class CrossfireSession(
    private val store: CrossfireConfigStore,
    private val adapterProvider: () -> PermissionAdapter?,
    private val injectExecutor: Executor = daemonExecutor("gpm-crossfire-inject"),
    private val forwardExecutor: Executor = daemonExecutor("gpm-crossfire-forward"),
    private val persistExecutor: Executor = daemonExecutor("gpm-crossfire-store"),
) {

    private val tag = "CrossfireSession"

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val _config = MutableStateFlow(store.load())

    /** 当前配置（含未连接时的编辑态）。 */
    val config: StateFlow<CrossfireConfig> = _config.asStateFlow()

    private val _state = MutableStateFlow<ConnectionState>(ConnectionState.IDLE)

    /** 链路状态。界面直接 collect。 */
    val state: StateFlow<ConnectionState> = _state.asStateFlow()

    private val _stats = MutableStateFlow(LinkStats())

    /** 计数器。 */
    val stats: StateFlow<LinkStats> = _stats.asStateFlow()

    @Volatile
    private var link: CrossfireLink? = null

    private var stateMirror: Job? = null
    private var statsMirror: Job? = null

    /**
     * 更新配置并落盘。
     *
     * 只改内存不重建链路：正在连接时改地址需要用户显式断开重连，
     * 否则会出现"界面显示的地址和实际连的地址不是一个"的错觉。
     */
    fun updateConfig(next: CrossfireConfig) {
        _config.value = next
        persistExecutor.execute { store.save(next) }
    }

    /** 建立连接。已在连接中则忽略；上一次链路已彻底结束（FAILED/CLOSED）则重建。 */
    fun connect() {
        val existing = link
        if (existing != null) {
            val current = existing.currentState
            val finished = current is ConnectionState.FAILED || current is ConnectionState.CLOSED
            if (!finished) {
                Log.d(tag, "已有链路（$current），忽略重复连接请求")
                return
            }
            // 上一次链路已经不会再活了：先收干净，否则 link != null 会让「连接」按钮彻底失效
            link = null
            existing.stop()
            stateMirror?.cancel()
            statsMirror?.cancel()
            stateMirror = null
            statsMirror = null
        }

        val config = _config.value
        config.validate()?.let { reason ->
            // 自检不通过时不建链路，直接把原因摆到界面上
            _state.value = ConnectionState.FAILED(reason)
            Log.w(tag, "配置不合法，拒绝连接：$reason")
            return
        }

        val created = CrossfireLink(
            config = config,
            onMessage = { message -> onRemoteMessage(message) },
        )
        link = created
        stateMirror?.cancel()
        statsMirror?.cancel()
        // 先启动再挂镜像：StateFlow 会补发最新值，所以这样第一次观察到的至少是 CONNECTING，
        // 不会先闪一下 IDLE 再跳过去。
        created.start()
        // 只镜像「当前这条链路」：断开时 link 先置空，迟到的发射会被丢弃，
        // 否则刚断开就可能被上一个链路残留的 CONNECTING 覆盖掉 CLOSED。
        stateMirror = scope.launch {
            created.state.collect { if (link === created) _state.value = it }
        }
        statsMirror = scope.launch {
            created.stats.collect { if (link === created) _stats.value = it }
        }
        Log.i(tag, "互射链路已启动：${CrossfireText.endpointLine(config)}")
    }

    /** 主动断开。 */
    fun disconnect() {
        val current = link ?: return
        link = null
        current.stop()
        stateMirror?.cancel()
        statsMirror?.cancel()
        stateMirror = null
        statsMirror = null
        // FAILED 的原因要留在界面上，不能被一次"断开"擦掉
        if (_state.value !is ConnectionState.FAILED) _state.value = ConnectionState.CLOSED
        Log.i(tag, "互射链路已停止")
    }

    /**
     * 本地捕获到按键（[icu.wldwz.gamepadmapper.mapping.MappingSession] 调用）。
     *
     * 非阻塞：真正的 socket 写在 [forwardExecutor] 上做。
     */
    fun onCapturedKey(keyCode: Int, isDown: Boolean) {
        if (_config.value.role != Role.SENDER) return
        forwardExecutor.execute {
            val target = link ?: return@execute
            if (target.sendKey(keyCode, isDown)) {
                Log.d(tag, "[local→peer] keyCode=$keyCode down=$isDown")
            } else {
                // 没连上时逐条打 info 会刷屏，降级为 debug；连接问题本身在状态栏已经可见
                Log.d(tag, "[local→peer] 未发出（链路未就绪）keyCode=$keyCode down=$isDown")
            }
        }
    }

    /**
     * 链路收到业务消息（[CrossfireLink] 的读线程调用）。
     *
     * 只处理 `KEY`：`AXIS` / `TOUCH` 的注入路径尚未实现（见 T4 遗留风险）。
     */
    internal fun onRemoteMessage(message: Message) {
        if (message.type != MsgType.KEY) {
            Log.d(tag, "[remote] 忽略暂不支持的消息类型 ${message.type}")
            return
        }
        if (_config.value.role != Role.RECEIVER) {
            Log.d(tag, "[remote] 当前角色是 ${_config.value.role.label}，丢弃对端按键")
            return
        }
        val payload = KeyPayload.fromBytes(message.payload)
        if (payload == null) {
            Log.w(tag, "[remote] KEY 负载无法解析（${message.payload.size} 字节），丢弃")
            return
        }
        injectExecutor.execute { injectRemoteKey(payload) }
    }

    /**
     * 把远端按键注入本机。
     *
     * **复用既有注入路径**：[PassThroughEvent.build] 保证 `deviceId=-1` + `source=SOURCE_GAMEPAD`，
     * 与 T3 的未拦截键回注走的是同一个构造入口，不另开一条注入通道。
     */
    private fun injectRemoteKey(payload: KeyPayload) {
        val adapter = adapterProvider()
        if (adapter == null) {
            Log.w(tag, "[remote→inject] 无可用权限档位，丢弃 keyCode=${payload.keyCode}")
            return
        }
        val action = if (payload.isDown) KeyEvent.ACTION_DOWN else KeyEvent.ACTION_UP
        val event = PassThroughEvent.build(action, payload.keyCode)
        val injected = adapter.injectKeyEvent(event)
        // 打标 [remote→inject]：日志里必须能和本地捕获的 [local→peer] 分开看
        Log.i(
            tag,
            "[remote→inject] keyCode=${payload.keyCode} down=${payload.isDown} " +
                "ok=$injected tier=${adapter.tier}",
        )
    }

    /** 释放资源（Activity 销毁 / 进程退出）。 */
    fun release() {
        disconnect()
        scope.cancel()
    }

    private companion object {
        fun daemonExecutor(name: String): Executor =
            Executors.newSingleThreadExecutor { runnable ->
                Thread(runnable, name).apply { isDaemon = true }
            }
    }
}
