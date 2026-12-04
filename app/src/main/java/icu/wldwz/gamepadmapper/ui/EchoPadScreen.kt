package icu.wldwz.gamepadmapper.ui

import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInteropFilter
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import icu.wldwz.gamepadmapper.mapping.LatencyRecorder
import icu.wldwz.gamepadmapper.mapping.MappingSession

/**
 * 坐标回显测试板（需求书 P0-1 测试方法 / 门禁③）。
 *
 * 全屏接收注入进来的 MotionEvent，实时显示：
 * - 注入落点坐标与十字准星（核对坐标是否正确）
 * - 事件日志（动作类型 + 坐标 + 时间戳）
 * - 捕获 → 落地的端到端延迟分位数（门禁③ < 20ms 的判定依据）
 *
 * 注意：这里的延迟是「从 App 捕获按键 到 本页面 onTouchEvent 收到事件」的完整链路，
 * 比只测注入调用更严格，也更接近需求书说的「指令到落地的时间戳差」。
 */
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
fun EchoPadScreen(
    session: MappingSession,
    modifier: Modifier = Modifier,
) {
    var lastX by remember { mutableStateOf(-1f) }
    var lastY by remember { mutableStateOf(-1f) }
    var lastAction by remember { mutableStateOf("") }
    var lastDelivery by remember { mutableStateOf<Long?>(null) }
    var deliveryStats by remember { mutableStateOf(LatencyRecorder.Stats.EMPTY) }
    var injectStats by remember { mutableStateOf(LatencyRecorder.Stats.EMPTY) }
    var total by remember { mutableStateOf(0) }
    val log = remember { mutableStateListOf<String>() }

    // 分层：捕获层在最底（第一个子节点），信息与按钮覆盖层在上。
    // 覆盖层里的按钮会先拿到点击；空白处因为没有 pointer 输入节点，事件自然落到捕获层。
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color(0xFF101418)),
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .pointerInteropFilter { event ->
                    val now = SystemClock.uptimeMillis()
                    // 回填端到端延迟：捕获时间戳在 recorder 里等着配对
                    val delivery = session.metrics.recordDelivery(now)
                    if (delivery != null) {
                        lastDelivery = delivery
                        deliveryStats = session.metrics.deliveryStats()
                    }
                    injectStats = session.metrics.injectStats()
                    total += 1

                    lastX = event.x
                    lastY = event.y
                    lastAction = when (event.actionMasked) {
                        android.view.MotionEvent.ACTION_DOWN -> "DOWN"
                        android.view.MotionEvent.ACTION_UP -> "UP"
                        android.view.MotionEvent.ACTION_MOVE -> "MOVE"
                        else -> "OTHER(${event.actionMasked})"
                    }
                    log.add(
                        0,
                        "%-5s (%6.1f, %6.1f)  e=%d%s".format(
                            lastAction, event.x, event.y, event.eventTime,
                            delivery?.let { "  +${it}ms" } ?: "",
                        ),
                    )
                    if (log.size > 10) log.removeAt(log.lastIndex)
                    true
                },
        )
        // 十字准星：标出最近一次注入落点（用 offset 定位，不能用 padding 拼坐标）
        if (lastX >= 0) {
            val radius = 20.dp
            Box(
                modifier = Modifier
                    .offset {
                        IntOffset(
                            (lastX - radius.toPx()).toInt(),
                            (lastY - radius.toPx()).toInt(),
                        )
                    }
                    .size(radius * 2)
                    .background(Color(0x66FF3B30), CircleShape),
            )
        }

        Column(
            Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                "坐标回显测试板",
                color = Color.White,
                fontSize = 16.sp,
                fontFamily = FontFamily.Monospace,
            )
            Text(
                "落点: ${if (lastX < 0) "—" else "%.1f, %.1f".format(lastX, lastY)}   动作: ${lastAction.ifEmpty { "—" }}",
                color = Color(0xFF7FD1FF),
                fontSize = 13.sp,
                fontFamily = FontFamily.Monospace,
            )
            Text(
                "注入延迟  p50=${injectStats.p50}  p95=${injectStats.p95}  max=${injectStats.max}  (n=${injectStats.count})",
                color = Color(0xFFB7E36B),
                fontSize = 12.sp,
                fontFamily = FontFamily.Monospace,
            )
            Text(
                "落地延迟  p50=${deliveryStats.p50}  p95=${deliveryStats.p95}  max=${deliveryStats.max}  (n=${deliveryStats.count})",
                color = if (deliveryStats.count > 0 && deliveryStats.p95 <= 20) Color(0xFFB7E36B) else Color(0xFFFFB020),
                fontSize = 12.sp,
                fontFamily = FontFamily.Monospace,
            )
            Text(
                "最近一次端到端: ${lastDelivery?.let { "${it}ms" } ?: "—"}   收到事件数: $total",
                color = Color(0xFF9AA6B2),
                fontSize = 12.sp,
                fontFamily = FontFamily.Monospace,
            )
            Text(
                "门禁③阈值: Root 通道 < 20ms · Shizuku < 40ms",
                color = Color(0xFF666F7A),
                fontSize = 11.sp,
                fontFamily = FontFamily.Monospace,
            )
        }

        Column(
            Modifier
                .align(Alignment.BottomStart)
                .fillMaxWidth()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            // 调试触发：无实体手柄时验证「映射 → 注入 → 落地」链路
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(
                    "A" to android.view.KeyEvent.KEYCODE_BUTTON_A,
                    "B" to android.view.KeyEvent.KEYCODE_BUTTON_B,
                    "X" to android.view.KeyEvent.KEYCODE_BUTTON_X,
                ).forEach { (label, code) ->
                    Text(
                        "模拟 $label",
                        color = Color(0xFF2B7CFF),
                        fontSize = 13.sp,
                        fontFamily = FontFamily.Monospace,
                        modifier = Modifier
                            .background(Color(0xFF1B2A3A), androidx.compose.foundation.shape.RoundedCornerShape(6.dp))
                            .clickable {
                                session.debugFeedKey(code, down = true)
                                session.debugFeedKey(code, down = false)
                            }
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                    )
                }
            }
            log.forEach { line ->
                Text(
                    line,
                    color = Color(0xFF8FA0B0),
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                )
            }
        }
    }
}
