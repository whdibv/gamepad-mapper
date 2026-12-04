package icu.wldwz.gamepadmapper.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import icu.wldwz.gamepadmapper.crossfire.CrossfireSession
import icu.wldwz.gamepadmapper.crossfire.CrossfireText
import icu.wldwz.gamepadmapper.protocol.transport.ConnectionState
import icu.wldwz.gamepadmapper.protocol.transport.Role
import icu.wldwz.gamepadmapper.protocol.transport.TransportKind

/**
 * 入口③：多端互射（需求书 P0-3 / P2-6）。
 *
 * 这个界面必须能**真的操作**：选角色、选传输、填对端地址与端口、连接/断开，
 * 并且把状态机当前态、收发条数、重连次数、最近错误原样显示出来。
 *
 * 文案全部来自 [CrossfireText]（纯函数、有单测），保证 `FAILED` 一定带着原因、
 * 且绝不会出现"连接失败却显示已连接"这种谎报。
 */
@Composable
fun CrossfireScreen(
    session: CrossfireSession,
    modifier: Modifier = Modifier,
) {
    val config by session.config.collectAsState()
    val state by session.state.collectAsState()
    val stats by session.stats.collectAsState()

    // 输入框用本地草稿：每次按键都回写 config 会带着光标乱跳，草稿只在合法时同步进配置
    var hostDraft by remember { mutableStateOf(config.peerHost) }
    var portDraft by remember { mutableStateOf(config.effectivePeerPort.toString()) }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("多端互射", style = MaterialTheme.typography.titleLarge)
        Text(
            "把本机手柄按键通过网络转发到另一台设备，或用本机注入对端发来的按键。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        // ------------------------------------------------------------ 角色
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("角色", style = MaterialTheme.typography.titleMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Role.entries.forEach { role ->
                        FilterChip(
                            selected = config.role == role,
                            onClick = { session.updateConfig(config.copy(role = role)) },
                            label = { Text(role.label) },
                        )
                    }
                }
                Text(
                    CrossfireText.roleHint(config.role),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        // ------------------------------------------------------------ 传输
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("传输", style = MaterialTheme.typography.titleMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TransportKind.entries.forEach { kind ->
                        FilterChip(
                            selected = config.transport == kind,
                            onClick = {
                                val next = config.withTransport(kind)
                                // 端口跟着传输方式走（TCP 19527 / UDP 19528），草稿也要同步
                                portDraft = next.effectivePeerPort.toString()
                                session.updateConfig(next)
                            },
                            label = { Text(kind.label) },
                        )
                    }
                }
                Text(
                    CrossfireText.transportHint(config.transport),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }

        // ------------------------------------------------------------ 对端
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("对端", style = MaterialTheme.typography.titleMedium)

                OutlinedTextField(
                    value = hostDraft,
                    // 不限制地址形态：局域网 IP、10.0.2.2（模拟器宿主别名）、域名都要能填
                    onValueChange = { text ->
                        hostDraft = text
                        session.updateConfig(config.copy(peerHost = text.trim()))
                    },
                    label = { Text("地址（IP 或主机名）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )

                OutlinedTextField(
                    value = portDraft,
                    onValueChange = { text ->
                        portDraft = text.filter { it.isDigit() }
                        portDraft.toIntOrNull()?.let { port ->
                            session.updateConfig(config.copy(peerPort = port))
                        }
                    },
                    label = { Text("端口") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    "默认端口：TCP ${TransportKind.TCP.defaultPort} / UDP ${TransportKind.UDP.defaultPort}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                if (config.transport == TransportKind.TCP) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Switch(
                            checked = config.listen,
                            onCheckedChange = { session.updateConfig(config.copy(listen = it)) },
                        )
                        Text("本机监听（等待对端连入）", style = MaterialTheme.typography.bodyMedium)
                    }
                    Text(
                        if (config.listen) {
                            "监听模式下本机在 ${config.effectiveLocalPort} 端口等待，对端应填本机地址连过来。"
                        } else {
                            "默认由本机主动连接对端；对端需先监听。"
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                Text(
                    CrossfireText.endpointLine(config),
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }

        // ------------------------------------------------------------ 操作
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = { if (state.isActive) session.disconnect() else session.connect() },
            ) {
                Text(if (state.isActive) "断开" else "连接")
            }
            OutlinedButton(onClick = { session.updateConfig(config) }) { Text("保存配置") }
        }

        // 配置不合法时提前说清楚，别等点了连接才失败
        config.validate()?.let { reason ->
            Text(
                "配置不可用：$reason",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
            )
        }

        // ------------------------------------------------------------ 状态
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("连接状态", style = MaterialTheme.typography.titleMedium)

                Text(
                    CrossfireText.statusLine(state, stats),
                    style = MaterialTheme.typography.bodyLarge,
                    color = when (state) {
                        is ConnectionState.CONNECTED -> MaterialTheme.colorScheme.primary
                        is ConnectionState.FAILED -> MaterialTheme.colorScheme.error
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )

                Text(CrossfireText.countersLine(stats), style = MaterialTheme.typography.bodySmall)

                stats.peerName?.let { name ->
                    Text(
                        "对端设备：$name（${stats.peerRole?.label ?: "角色未知"}）",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }

                Text(
                    "最近错误：${stats.lastError ?: "无"}",
                    style = MaterialTheme.typography.bodySmall,
                    color = if (stats.lastError != null) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )

                if (stats.droppedFrames > 0) {
                    Text(
                        "已丢弃坏包 / 重复包 ${stats.droppedFrames} 个",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                CrossfireText.failureHint(state, stats)?.let { hint ->
                    Text(
                        hint,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        }

        // ------------------------------------------------------------ 说明
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("说明", style = MaterialTheme.typography.titleMedium)
                Text(
                    "· 发送端只转发「被映射」的按键；未拦截的键在本机已经原样回注给系统，不再重复转发。",
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    "· 接收端注入走与回注同一条通道（deviceId=-1 / SOURCE_GAMEPAD），需要 Shizuku 或 Root。",
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    "· 断开后自动重连：300ms 起指数退避，间隔上限 3 秒；连续 3 个心跳周期收不到对端消息判超时。",
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    "· 当前协议没有鉴权：同网段任何人都能连进来并注入按键，只在可信网络里使用。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
}
