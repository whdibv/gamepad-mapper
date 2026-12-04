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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import icu.wldwz.gamepadmapper.R
import icu.wldwz.gamepadmapper.intercept.InterceptState
import icu.wldwz.gamepadmapper.mapping.MappingSession
import icu.wldwz.gamepadmapper.permission.PermissionManager
import icu.wldwz.gamepadmapper.permission.PermissionTier

/**
 * 入口①：连接状态与权限检测（需求书 P2-6）。
 *
 * 显示手柄连接信息、当前权限档位徽标、映射服务运行状态、**按键拦截状态**，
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

        InterceptCard(session)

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

/**
 * 「按键拦截」状态卡片（T04）。
 *
 * 措辞必须诚实 —— 这是本需求最容易撒谎的地方：
 * - `ACTIVE` 必须写明「摇杆轴不转发」，否则用户会以为摇杆坏了；
 * - `UNSUPPORTED` / `FAILED` 必须显示原因，并明说「系统键仍会同时响应」；
 * - `IDLE` 且无需独占时说清「本方案无需独占」，避免用户以为功能没生效。
 */
@Composable
private fun InterceptCard(session: MappingSession) {
    val state by session.state.collectAsState()
    val countText = when {
        state.interceptKeyCount < 0 -> stringResource(R.string.intercept_all_keys)
        else -> stringResource(R.string.intercept_key_count_fmt, state.interceptKeyCount)
    }

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(stringResource(R.string.intercept_title), style = MaterialTheme.typography.titleMedium)

            val headline = when (state.interceptState) {
                InterceptState.ACTIVE -> buildString {
                    append(stringResource(R.string.intercept_state_active))
                    state.interceptDevice?.let { append(" · ").append(it) }
                }

                InterceptState.ACQUIRING -> stringResource(R.string.intercept_state_acquiring)
                InterceptState.UNSUPPORTED -> stringResource(R.string.intercept_state_unsupported)
                InterceptState.FAILED -> stringResource(R.string.intercept_state_failed)
                InterceptState.IDLE -> stringResource(R.string.intercept_state_idle)
            }
            Text(
                headline,
                style = MaterialTheme.typography.bodyLarge,
                color = when (state.interceptState) {
                    InterceptState.ACTIVE -> MaterialTheme.colorScheme.primary
                    InterceptState.UNSUPPORTED, InterceptState.FAILED -> MaterialTheme.colorScheme.error
                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                },
            )

            when (state.interceptState) {
                InterceptState.ACTIVE -> {
                    // 取舍必须写在脸上：独占 = 该设备只服务映射
                    Text(
                        stringResource(R.string.intercept_abs_warning),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        stringResource(
                            R.string.intercept_counts_fmt,
                            countText,
                            state.passedThroughCount,
                            state.swallowedCount,
                        ),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }

                InterceptState.UNSUPPORTED, InterceptState.FAILED -> {
                    state.interceptReason?.let {
                        Text(
                            stringResource(R.string.intercept_reason_fmt, it),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    Text(
                        stringResource(R.string.intercept_degraded_hint),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }

                InterceptState.IDLE -> {
                    Text(
                        if (state.interceptKeyCount == 0) {
                            stringResource(R.string.intercept_no_need)
                        } else {
                            stringResource(R.string.intercept_counts_fmt, countText, 0, 0)
                        },
                        style = MaterialTheme.typography.bodySmall,
                    )
                }

                InterceptState.ACQUIRING -> Text(
                    stringResource(R.string.intercept_counts_fmt, countText, 0, 0),
                    style = MaterialTheme.typography.bodySmall,
                )
            }

            // 回注自激抑制 / 限流的痕迹：只在真的发生时出现，零计数不占版面，
            // 但发生了就绝不藏 —— 这是「回注可能被反射回设备」的唯一可见信号。
            if (state.suppressedEchoCount > 0 || state.rateLimitedCount > 0) {
                Text(
                    stringResource(
                        R.string.intercept_guard_fmt,
                        state.suppressedEchoCount,
                        state.rateLimitedCount,
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            // 看门狗补过 UP 说明确实出现过「注入了 DOWN 却没有 UP」，同样只在 >0 时显示
            if (state.stuckKeyRepairedCount > 0) {
                Text(
                    stringResource(R.string.intercept_stuck_fixed_fmt, state.stuckKeyRepairedCount),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            OutlinedButton(onClick = { session.reapplyIntercept() }) {
                Text(stringResource(R.string.intercept_reapply))
            }
        }
    }
}
