package icu.wldwz.gamepadmapper.crossfire

import android.util.Log
import android.view.KeyEvent
import icu.wldwz.gamepadmapper.permission.PassThroughEvent
import icu.wldwz.gamepadmapper.permission.PermissionAdapter
import icu.wldwz.gamepadmapper.protocol.KeyPayload
import icu.wldwz.gamepadmapper.protocol.Message
import icu.wldwz.gamepadmapper.protocol.MsgType
import icu.wldwz.gamepadmapper.protocol.Protocol
import icu.wldwz.gamepadmapper.protocol.transport.AnnouncePayload
import icu.wldwz.gamepadmapper.protocol.transport.ConnectionState
import icu.wldwz.gamepadmapper.protocol.transport.CrossfireConfig
import icu.wldwz.gamepadmapper.protocol.transport.CrossfireLink
import icu.wldwz.gamepadmapper.protocol.transport.DiscoveredPeer
import icu.wldwz.gamepadmapper.protocol.transport.DiscoveryResponder
import icu.wldwz.gamepadmapper.protocol.transport.DiscoveryScanner
import icu.wldwz.gamepadmapper.protocol.transport.LinkStats
import icu.wldwz.gamepadmapper.protocol.transport.PairingCode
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 互射会话（T4 的 app 侧粘合层）。
 *
 * 它做四件事：
 * 1. 把 [CrossfireConfig] 持久化，并在**每次连接前重读**磁盘（外部注入配置不用重启 App）；
 * 2. 把 [CrossfireLink] 的 StateFlow 镜像给界面；
 * 3. 双向搬运按键：`SENDER` 发本地按键、`RECEIVER` 经既有回注通道注入对端按键；
 * 4. 局域网发现（UDP 广播应答 + 3 秒扫描）与测试包自检。
 *
 * **线程边界**（很容易踩坑，所以写在这里）：
 * - 转发走 [forwardExecutor] 单线程：socket 写可能被对端拖慢，绝不能阻塞按键捕获/注入线程；
 * - 注入走 [injectExecutor] 单线程：Root 档位的注入会 fork `su -c input`，不能卡住链路读线程；
 * - 扫描走 [scanExecutor]：3 秒阻塞调用绝不能发生在 UI 线程。
 */
class CrossfireSession(
    private val store: CrossfireConfigStore,
    private val adapterProvider: () -> PermissionAdapter?,
    private val injectExecutor: Executor = daemonExecutor("gpm-crossfire-inject"),
    private val forwardExecutor: Executor = daemonExecutor("gpm-crossfire-forward"),
    private val persistExecutor: Executor = daemonExecutor("gpm-crossfire-store"),
    private val scanExecutor: Executor = daemonExecutor("gpm-crossfire-scan"),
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

    /** 计数器：按键与测试包分列。 */
    val stats: StateFlow<LinkStats> = _stats.asStateFlow()

    private val _discovered = MutableStateFlow<List<DiscoveredPeer>>(emptyList())

    /** 最近一次局域网扫描发现的设备。 */
    val discovered: StateFlow<List<DiscoveredPeer>> = _discovered.asStateFlow()

    private val _scanning = MutableStateFlow(false)

    /** 是否正在扫描（约 3 秒）。 */
    val scanning: StateFlow<Boolean> = _scanning.asStateFlow()

    @Volatile
    private var link: CrossfireLink? = null

    private var stateMirror: Job? = null
    private var statsMirror: Job? = null

    /**
     * 发现应答器：**常驻**，不只在互射页运行。
     *
     * 否则对端扫描时本机停在别的页面就"发现不到"，用户会以为功能坏了。
     */
    private val responder = DiscoveryResponder(
        onError = { reason -> Log.w(tag, "局域网发现应答器：${reason}") },
        announceProvider = {
            val current = _config.value
            AnnouncePayload(
                version = Protocol.VERSION,
                role = current.role,
                port = current.effectiveLocalPort,
                requiresPairing = current.pairingCode.isNotBlank(),
                deviceName = current.deviceName,
            )
        },
    )

    init {
        responder.start()
        // 接收端第一次进入时必须已经有配对码，否则对端没东西可抄。
        // 关键：**必须立刻落盘**。connect() 会重读磁盘，如果这里只改内存，
        // 用户看到的是 A 码、连接时重读旧文件又生成 B 码 —— 对端照着 A 码填必然被拒。
        if (_config.value.role == Role.RECEIVER && _config.value.pairingCode.isBlank()) {
            val generated = _config.value.copy(pairingCode = PairingCode.generate())
            _config.value = generated
            store.save(generated)
        }
    }

    /**
     * 更新配置并落盘。
     *
     * 只改内存不重建链路：正在连接时改地址需要用户显式断开重连，
     * 否则会出现"界面显示的地址和实际连的地址不是一个"的错觉。
     */
    fun updateConfig(next: CrossfireConfig) {
        // 接收端角色必须自带配对码；这是唯一鉴权手段，不能让用户裸奔
        val normalized = if (next.role == Role.RECEIVER && next.pairingCode.isBlank()) {
            next.copy(pairingCode = PairingCode.generate())
        } else {
            next
        }
        _config.value = normalized
        persistExecutor.execute { store.save(normalized) }
    }

    /** 接收端换一个配对码。旧连接不会自动断开（下一次连接才生效）。 */
    fun regeneratePairingCode() {
        updateConfig(_config.value.copy(pairingCode = PairingCode.generate()))
    }

    /**
     * 建立连接。已在连接中则忽略；上一次链路已彻底结束（FAILED/CLOSED）则重建。
     *
     * **连接前重读一次磁盘配置**：验收时用 `run-as` / root 改 `files/crossfire.json`
     * 之后直接点连接就生效，不必重启 App（需求书 T4 追加要求）。
     */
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

        // 先把 UI 编辑的待写队列冲干净，再读磁盘 —— 否则"刚改完就点连接"会被旧文件覆盖
        flushPersist()
        val fromDisk = store.load()
        if (fromDisk != _config.value) {
            Log.i(tag, "连接前重读配置：${CrossfireText.endpointLine(fromDisk)}（磁盘覆盖了内存编辑态）")
            _config.value = fromDisk
        }
        // 外部注入的旧格式 JSON 可能没有 pairingCode：接收端补生成一个，别让自检挡住连接
        if (_config.value.role == Role.RECEIVER && _config.value.pairingCode.isBlank()) {
            updateConfig(_config.value.copy(pairingCode = PairingCode.generate()))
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
        // 只镜像「当前这条链路」：断开时 link 先置空，迟到的发射会被丢弃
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
                Log.d(tag, "[local→peer] 未发出（链路未就绪）keyCode=$keyCode down=$isDown")
            }
        }
    }

    /**
     * 发 N 条连通性测试包（默认 5 条）。
     *
     * 对端只计数、**绝不注入**：这是无 root 档位也能自检链路的手段。
     */
    fun sendTestPackets(count: Int = 5) {
        forwardExecutor.execute {
            val target = link
            if (target == null) {
                Log.w(tag, "[test] 未连接，测试包未发出")
                return@execute
            }
            repeat(count) { index ->
                val ok = target.sendTestPacket()
                Log.d(tag, "[test] 第 ${index + 1}/$count 条 sent=$ok")
            }
        }
    }

    /**
     * 链路收到业务消息（[CrossfireLink] 的读线程调用）。
     *
     * 只处理 `KEY`：`TEST` 在 [CrossfireLink] 里就只计数、不到这里，天然不会触发注入。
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

    /** 把远端按键注入本机：复用既有回注通道，不新开注入路径。 */
    private fun injectRemoteKey(payload: KeyPayload) {
        val adapter = adapterProvider()
        if (adapter == null) {
            Log.w(tag, "[remote→inject] 无可用权限档位，丢弃 keyCode=${payload.keyCode}")
            return
        }
        val action = if (payload.isDown) KeyEvent.ACTION_DOWN else KeyEvent.ACTION_UP
        val event = PassThroughEvent.build(action, payload.keyCode)
        val injected = adapter.injectKeyEvent(event)
        Log.i(
            tag,
            "[remote→inject] keyCode=${payload.keyCode} down=${payload.isDown} " +
                "ok=$injected tier=${adapter.tier}",
        )
    }

    /** 扫描局域网（约 3 秒），结果通过 [discovered] 暴露。 */
    fun scanLan() {
        if (_scanning.value) return
        _scanning.value = true
        scanExecutor.execute {
            val found = runCatching { DiscoveryScanner().scan() }
                .onFailure { Log.w(tag, "局域网扫描失败", it) }
                .getOrDefault(emptyList())
            _discovered.value = found
            _scanning.value = false
            Log.i(tag, "局域网扫描完成，发现 ${found.size} 台设备")
        }
    }

    /** 点扫描结果：把地址与端口填进配置（手动输入始终可用）。 */
    fun useDiscoveredPeer(peer: DiscoveredPeer) {
        updateConfig(_config.value.copy(peerHost = peer.address, peerPort = peer.port))
        Log.i(tag, "采用发现结果：${peer.display}")
    }

    /** 释放资源（Activity 销毁 / 进程退出）。 */
    fun release() {
        disconnect()
        responder.close()
        scope.cancel()
    }

    /**
     * 把 UI 编辑的待写任务冲干净。
     *
     * [persistExecutor] 是单线程，排在它队尾的 barrier 执行时，之前的写一定已完成。
     * 主线程最多等 200ms；测试里传的是直接执行器，barrier 会同步完成。
     */
    private fun flushPersist() {
        val barrier = CountDownLatch(1)
        persistExecutor.execute { barrier.countDown() }
        runCatching { barrier.await(200, TimeUnit.MILLISECONDS) }
    }

    private companion object {
        fun daemonExecutor(name: String): Executor =
            Executors.newSingleThreadExecutor { runnable ->
                Thread(runnable, name).apply { isDaemon = true }
            }
    }
}
