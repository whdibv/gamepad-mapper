package icu.wldwz.gamepadmapper.crossfire

import android.view.InputDevice
import android.view.KeyEvent
import androidx.test.core.app.ApplicationProvider
import icu.wldwz.gamepadmapper.permission.KeyListenerHandle
import icu.wldwz.gamepadmapper.permission.PassThroughEvent
import icu.wldwz.gamepadmapper.permission.PermissionAdapter
import icu.wldwz.gamepadmapper.permission.PermissionTier
import icu.wldwz.gamepadmapper.protocol.KeyPayload
import icu.wldwz.gamepadmapper.protocol.Message
import icu.wldwz.gamepadmapper.protocol.MsgType
import icu.wldwz.gamepadmapper.protocol.transport.ConnectionState
import icu.wldwz.gamepadmapper.protocol.transport.CrossfireConfig
import icu.wldwz.gamepadmapper.protocol.transport.PairingCode
import icu.wldwz.gamepadmapper.protocol.transport.Role
import icu.wldwz.gamepadmapper.protocol.transport.TransportKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executor

/**
 * app 侧互射测试：接收事件 → 注入的转换，以及配置持久化。
 *
 * 用 Robolectric 是为了拿到**真实的** `KeyEvent` 实现：纯 JVM 桩下 getter 恒返回 0，
 * 断言 `deviceId == -1` 会假绿（T3 已经踩过一次，见 `PassThroughEventTest` 的注释）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CrossfireSessionTest {

    /** 直接在当前线程执行，让测试可以同步断言。 */
    private val directExecutor = Executor { runnable -> runnable.run() }

    private class RecordingAdapter : PermissionAdapter {
        val events = CopyOnWriteArrayList<KeyEvent>()

        override val tier: PermissionTier = PermissionTier.SHIZUKU

        override fun isAvailable(): Boolean = true

        override fun injectKeyEvent(event: KeyEvent): Boolean {
            events += event
            return true
        }

        override fun injectMotionEvent(action: Int, x: Float, y: Float): Boolean = true

        override fun execShell(cmd: String): String? = null

        override fun registerKeyListener(callback: (KeyEvent) -> Unit): KeyListenerHandle =
            KeyListenerHandle { }

        override fun release() = Unit
    }

    private fun newSession(
        adapter: PermissionAdapter?,
        fileName: String = "crossfire-test-${System.nanoTime()}.json",
    ): CrossfireSession {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        return CrossfireSession(
            store = CrossfireConfigStore(context, fileName),
            adapterProvider = { adapter },
            injectExecutor = directExecutor,
            forwardExecutor = directExecutor,
            persistExecutor = directExecutor,
        )
    }

    private fun keyMessage(keyCode: Int, isDown: Boolean, seq: Int = 1) =
        Message(MsgType.KEY, seq, KeyPayload(keyCode, isDown).toBytes())

    @Test
    fun `RECEIVER 角色把对端 KEY 转成 DOWN 事件并复用回注通道`() {
        val adapter = RecordingAdapter()
        val session = newSession(adapter)
        session.updateConfig(CrossfireConfig(role = Role.RECEIVER))

        session.onRemoteMessage(keyMessage(KeyEvent.KEYCODE_BUTTON_A, isDown = true))

        assertEquals("应恰好注入 1 个事件", 1, adapter.events.size)
        val event = adapter.events.first()
        assertEquals(KeyEvent.ACTION_DOWN, event.action)
        assertEquals(KeyEvent.KEYCODE_BUTTON_A, event.keyCode)
        assertEquals(
            "必须复用 PassThroughEvent 的构造：deviceId=-1 才会被系统接受",
            PassThroughEvent.VIRTUAL_KEYBOARD_DEVICE_ID,
            event.deviceId,
        )
        assertEquals(
            "必须复用 PassThroughEvent 的构造：source=SOURCE_GAMEPAD",
            InputDevice.SOURCE_GAMEPAD,
            event.source,
        )
    }

    @Test
    fun `对端 UP 事件也照常注入`() {
        val adapter = RecordingAdapter()
        val session = newSession(adapter)
        session.updateConfig(CrossfireConfig(role = Role.RECEIVER))

        session.onRemoteMessage(keyMessage(KeyEvent.KEYCODE_BUTTON_B, isDown = false))

        assertEquals(1, adapter.events.size)
        assertEquals(KeyEvent.ACTION_UP, adapter.events.first().action)
        assertEquals(KeyEvent.KEYCODE_BUTTON_B, adapter.events.first().keyCode)
    }

    @Test
    fun `SENDER 角色不会注入对端事件`() {
        val adapter = RecordingAdapter()
        val session = newSession(adapter)
        session.updateConfig(CrossfireConfig(role = Role.SENDER))

        session.onRemoteMessage(keyMessage(KeyEvent.KEYCODE_BUTTON_A, isDown = true))

        assertTrue("发送端只发不收，注入会是配置错误的表现", adapter.events.isEmpty())
    }

    @Test
    fun `非 KEY 消息不触发注入`() {
        val adapter = RecordingAdapter()
        val session = newSession(adapter)
        session.updateConfig(CrossfireConfig(role = Role.RECEIVER))

        session.onRemoteMessage(Message(MsgType.HEARTBEAT, 1))
        session.onRemoteMessage(Message(MsgType.TOUCH, 2, ByteArray(12)))
        session.onRemoteMessage(Message(MsgType.KEY, 3, byteArrayOf(1))) // 负载太短

        assertTrue(adapter.events.isEmpty())
    }

    @Test
    fun `无可用权限档位时丢弃而不是崩溃`() {
        val session = newSession(adapter = null)
        session.updateConfig(CrossfireConfig(role = Role.RECEIVER))

        session.onRemoteMessage(keyMessage(KeyEvent.KEYCODE_BUTTON_A, isDown = true))
        // 不抛异常即通过：没有档位时只能记日志，不能把链路线程带崩
    }

    @Test
    fun `配置落盘后能读回（含 10022 这种宿主别名与 UDP 端口）`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val store = CrossfireConfigStore(context, "crossfire-persist-test.json")

        val saved = CrossfireConfig(
            role = Role.RECEIVER,
            transport = TransportKind.UDP,
            peerHost = "10.0.2.2",
            peerPort = 19528,
            listen = false,
        )
        assertTrue(store.save(saved))

        val reloaded = CrossfireConfigStore(context, "crossfire-persist-test.json").load()
        assertEquals(saved, reloaded)
    }

    @Test
    fun `配置文件损坏时回落到默认配置而不是崩溃`() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val fileName = "crossfire-broken-test.json"
        java.io.File(context.filesDir, fileName).writeText("{ this is not json")

        val loaded = CrossfireConfigStore(context, fileName).load()

        assertEquals(CrossfireConfig(), loaded)
    }

    @Test
    fun `接收端首次设置时自动生成配对码`() {
        val session = newSession(RecordingAdapter())
        session.updateConfig(CrossfireConfig(role = Role.RECEIVER))

        assertTrue(PairingCode.isValid(session.config.value.pairingCode))
    }

    @Test
    fun `换一个按钮会生成不同的配对码`() {
        val session = newSession(RecordingAdapter())
        session.updateConfig(CrossfireConfig(role = Role.RECEIVER, pairingCode = "111111"))

        session.regeneratePairingCode()

        assertTrue(PairingCode.isValid(session.config.value.pairingCode))
        // 随机撞上同一个码的概率是百万分之一，忽略
        assertNotEquals("111111", session.config.value.pairingCode)
    }

    @Test
    fun `未连接时 state 是 IDLE 且没有错误`() {
        val session = newSession(RecordingAdapter())
        assertEquals(ConnectionState.IDLE, session.state.value)
        assertNull(session.stats.value.lastError)
    }

    @Test
    fun `配置不合法时 connect 直接 FAILED 且带原因`() {
        val session = newSession(RecordingAdapter())
        session.updateConfig(CrossfireConfig(peerHost = ""))

        session.connect()

        val state = session.state.value
        assertTrue("空地址不该去建链路", state is ConnectionState.FAILED)
        assertTrue(
            (state as ConnectionState.FAILED)
                .reason.contains("地址"),
        )
    }

    @Test
    fun `断开后可以再次连接（链路必须重建而不是被 link 非空挡住）`() {
        val port = freeTcpPort()
        val session = newSession(RecordingAdapter())
        // 监听模式：bind 本地端口即可进入 CONNECTING，不需要真实对端
        session.updateConfig(
            CrossfireConfig(
                role = Role.RECEIVER,
                transport = TransportKind.TCP,
                listen = true,
                peerPort = port,
                localPort = port,
            ),
        )

        session.connect()
        assertTrue(
            "第一次连接应进入 CONNECTING",
            waitUntil { session.state.value is ConnectionState.CONNECTING },
        )

        session.disconnect()
        assertTrue(
            "主动断开应显示已断开",
            waitUntil { session.state.value is ConnectionState.CLOSED },
        )

        session.connect()
        assertTrue(
            "断开后再次点连接必须重建链路（曾因 link!=null 直接 return，按钮变成死的）",
            waitUntil { session.state.value is ConnectionState.CONNECTING },
        )

        session.disconnect()
    }

    private fun freeTcpPort(): Int =
        java.net.ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress()).use { it.localPort }

    private fun waitUntil(timeoutMs: Long = 3000, condition: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return true
            Thread.sleep(10)
        }
        return condition()
    }
}
