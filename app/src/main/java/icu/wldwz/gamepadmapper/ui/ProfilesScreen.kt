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

/** 入口②：映射方案列表（坐标配置，可增删改）。T6 阶段填充。 */
@Composable
fun ProfilesScreen(modifier: Modifier = Modifier) {
    Column(
        modifier = modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("映射方案", style = MaterialTheme.typography.titleLarge)
        Text("按键 → 屏幕坐标的映射配置，支持增删改与持久化。", style = MaterialTheme.typography.bodyMedium)
        Text("（T6 实现）", style = MaterialTheme.typography.bodySmall)
    }
}
