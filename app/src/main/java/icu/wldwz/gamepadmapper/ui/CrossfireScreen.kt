package icu.wldwz.gamepadmapper.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/** 入口③：多端互射设置（端点选择、协议与状态）。T4 阶段填充。 */
@Composable
fun CrossfireScreen(modifier: Modifier = Modifier) {
    Column(
        modifier = modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("多端互射", style = MaterialTheme.typography.titleLarge)
        Text("手机 ↔ PC/Pad 的按键信号网络转发，支持 TCP/UDP 与断线重连。", style = MaterialTheme.typography.bodyMedium)
        Text("（T4 实现）", style = MaterialTheme.typography.bodySmall)
    }
}
