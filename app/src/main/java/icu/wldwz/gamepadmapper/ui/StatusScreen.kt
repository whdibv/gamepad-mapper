package icu.wldwz.gamepadmapper.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import icu.wldwz.gamepadmapper.permission.PermissionManager
import icu.wldwz.gamepadmapper.permission.PermissionTier

/**
 * 入口①：连接状态与权限检测。
 * 显示 X5 Lite 连接状态与当前权限档位徽标（需求书 P2-6）。
 */
@Composable
fun StatusScreen(manager: PermissionManager, modifier: Modifier = Modifier) {
    val tier by manager.tier.collectAsState()

    Column(
        modifier = modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("连接与权限", style = MaterialTheme.typography.titleLarge)

        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("手柄", style = MaterialTheme.typography.titleMedium)
                Text("GameSir X5 Lite · Type-C 有线 · 原生 HID")
            }
        }

        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("权限档位", style = MaterialTheme.typography.titleMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    AssistChip(
                        onClick = {},
                        label = { Text(tier.label) },
                    )
                }
                Text(tier.description, style = MaterialTheme.typography.bodyMedium)
                if (!tier.canInject) {
                    Text(
                        "当前档位无法注入触摸事件，请激活 Shizuku 或开启无障碍服务。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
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
