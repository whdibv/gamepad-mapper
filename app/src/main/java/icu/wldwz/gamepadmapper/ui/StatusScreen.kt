package icu.wldwz.gamepadmapper.ui

import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import icu.wldwz.gamepadmapper.mapping.MappingSession
import icu.wldwz.gamepadmapper.permission.PermissionManager
import icu.wldwz.gamepadmapper.permission.PermissionTier

/**
 * 入口①：连接状态与权限检测（需求书 P2-6）。
 *
 * 显示手柄连接信息、当前权限档位徽标、映射服务运行状态，
 * 并提供进入坐标回显测试板的入口（门禁③实测工具）。
 */
@Composable
fun StatusScreen(
    manager: PermissionManager,
    session: MappingSession,
    modifier: Modifier = Modifier,
) {
    val tier by manager.tier.collectAsState()
    val state by session.state.collectAsState()
    val context = LocalContext.current

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("连接与权限", style = MaterialTheme.typography.titleLarge)

        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("手柄", style = MaterialTheme.typography.titleMedium)
                Text("GameSir X5 Lite · Type-C 有线 · 原生 HID")
                Text("Type-C 直连手机，无需蓝牙配对", style = MaterialTheme.typography.bodySmall)
            }
        }

        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("权限档位", style = MaterialTheme.typography.titleMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    AssistChip(onClick = {}, label = { Text(tier.label) })
                }
                Text(tier.description, style = MaterialTheme.typography.bodyMedium)
                if (!tier.canInject) {
                    Text(
                        "当前档位无法注入触摸事件，请激活 Shizuku 或开启无障碍服务。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                OutlinedButton(onClick = { manager.detectAsync() }) { Text("重新探测") }
            }
        }

        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("映射服务", style = MaterialTheme.typography.titleMedium)
                Text(
                    if (state.running) "运行中" else "已停止",
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (state.running) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    "当前方案：${state.profileName ?: "未选择"}（${state.bindingCount} 条绑定）",
                    style = MaterialTheme.typography.bodySmall,
                )
                if (state.eventCount > 0) {
                    Text(
                        "最近按键：${state.lastKeyName}　累计 ${state.eventCount} 个事件",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(onClick = { if (state.running) session.stop() else session.start() }) {
                        Text(if (state.running) "停止监听" else "开始监听")
                    }
                    OutlinedButton(onClick = { session.metrics.reset() }) { Text("清零统计") }
                }
            }
        }

        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("坐标回显测试板", style = MaterialTheme.typography.titleMedium)
                Text(
                    "全屏接收注入事件，显示落点坐标与端到端延迟分位数，用于门禁③实测。",
                    style = MaterialTheme.typography.bodySmall,
                )
                OutlinedButton(
                    onClick = { context.startActivity(Intent(context, EchoPadActivity::class.java)) },
                ) { Text("打开测试板") }
            }
        }

        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("探测顺序", style = MaterialTheme.typography.titleMedium)
                PermissionTier.entries.filter { it != PermissionTier.NONE }.forEach {
                    Text(
                        text = if (it == tier) "● ${it.label}（当前）" else "○ ${it.label}",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        }
    }
}
