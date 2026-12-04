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
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import icu.wldwz.gamepadmapper.mapping.MappingSession
import icu.wldwz.gamepadmapper.mapping.ProfileStore
import icu.wldwz.gamepadmapper.protocol.ActionType
import icu.wldwz.gamepadmapper.protocol.KeyBinding
import icu.wldwz.gamepadmapper.protocol.MappingProfile

/**
 * 入口②：映射方案（需求书 P2-6 / T6）。
 *
 * 坐标以归一化比例输入（0.0–1.0），换分辨率不用重配。
 * 方案与绑定均落盘到私有目录，下次启动自动生效。
 */
@Composable
fun ProfilesScreen(
    store: ProfileStore,
    session: MappingSession,
    modifier: Modifier = Modifier,
) {
    var bundle by remember { mutableStateOf(store.load()) }
    var editing by remember { mutableStateOf<MappingProfile?>(null) }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text("映射方案", style = MaterialTheme.typography.titleLarge)
            Button(onClick = {
                val p = MappingProfile(
                    id = "profile-${System.currentTimeMillis()}",
                    name = "新方案",
                )
                bundle = store.saveProfile(p)
                session.onProfileChanged()
            }) { Text("新建") }
        }

        if (bundle.profiles.isEmpty()) {
            Text(
                "还没有方案。新建一个后添加「按键 → 坐标」绑定。",
                style = MaterialTheme.typography.bodyMedium,
            )
        }

        bundle.profiles.forEach { profile ->
            ProfileCard(
                profile = profile,
                active = profile.id == bundle.activeId,
                onActivate = {
                    bundle = store.activate(profile.id)
                    session.onProfileChanged()
                },
                onEdit = { editing = profile },
                onDelete = {
                    bundle = store.deleteProfile(profile.id)
                    session.onProfileChanged()
                },
            )
        }
    }

    editing?.let { profile ->
        BindingEditorDialog(
            profile = profile,
            onDismiss = { editing = null },
            onSave = { updated ->
                bundle = store.saveProfile(updated)
                session.onProfileChanged()
                editing = null
            },
        )
    }
}

@Composable
private fun ProfileCard(
    profile: MappingProfile,
    active: Boolean,
    onActivate: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    profile.name + if (active) "　（当前生效）" else "",
                    style = MaterialTheme.typography.titleMedium,
                    color = if (active) MaterialTheme.colorScheme.primary
                    else MaterialTheme.colorScheme.onSurface,
                )
                Text("${profile.bindings.size} 条", style = MaterialTheme.typography.bodySmall)
            }

            if (profile.bindings.isEmpty()) {
                Text("无绑定", style = MaterialTheme.typography.bodySmall)
            } else {
                profile.bindings.forEach { b ->
                    Text(
                        "%s → (%.2f, %.2f) %s".format(
                            keyName(b.keyCode), b.x, b.y, actionName(b.action),
                        ),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!active) OutlinedButton(onClick = onActivate) { Text("设为生效") }
                OutlinedButton(onClick = onEdit) { Text("编辑绑定") }
                TextButton(onClick = onDelete) { Text("删除方案") }
            }
        }
    }
}

@Composable
private fun BindingEditorDialog(
    profile: MappingProfile,
    onDismiss: () -> Unit,
    onSave: (MappingProfile) -> Unit,
) {
    // 常见手柄键位，避免用户手输 keyCode（门禁①的键位清单）
    val keyChoices = listOf(
        "A" to android.view.KeyEvent.KEYCODE_BUTTON_A,
        "B" to android.view.KeyEvent.KEYCODE_BUTTON_B,
        "X" to android.view.KeyEvent.KEYCODE_BUTTON_X,
        "Y" to android.view.KeyEvent.KEYCODE_BUTTON_Y,
        "LB" to android.view.KeyEvent.KEYCODE_BUTTON_L1,
        "RB" to android.view.KeyEvent.KEYCODE_BUTTON_R1,
        "LT" to android.view.KeyEvent.KEYCODE_BUTTON_L2,
        "RT" to android.view.KeyEvent.KEYCODE_BUTTON_R2,
        "L3" to android.view.KeyEvent.KEYCODE_BUTTON_THUMBL,
        "R3" to android.view.KeyEvent.KEYCODE_BUTTON_THUMBR,
        "M" to android.view.KeyEvent.KEYCODE_BUTTON_MODE,
        "START" to android.view.KeyEvent.KEYCODE_BUTTON_START,
    )

    var selectedKey by remember { mutableStateOf(keyChoices.first().second) }
    var action by remember { mutableStateOf(ActionType.TAP) }
    var xText by remember { mutableStateOf("0.50") }
    var yText by remember { mutableStateOf("0.50") }
    var error by remember { mutableStateOf<String?>(null) }
    var working by remember { mutableStateOf(profile) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("编辑绑定：${profile.name}") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("当前绑定", style = MaterialTheme.typography.labelLarge)
                if (working.bindings.isEmpty()) {
                    Text("无", style = MaterialTheme.typography.bodySmall)
                } else {
                    working.bindings.forEach { b ->
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                "%s → (%.2f, %.2f)".format(keyName(b.keyCode), b.x, b.y),
                                style = MaterialTheme.typography.bodySmall,
                            )
                            TextButton(onClick = { working = working.remove(b.keyCode) }) {
                                Text("移除")
                            }
                        }
                    }
                }

                Text("新增绑定", style = MaterialTheme.typography.labelLarge)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    keyChoices.take(6).forEach { (label, code) ->
                        FilterChip(
                            selected = selectedKey == code,
                            onClick = { selectedKey = code },
                            label = { Text(label) },
                        )
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    keyChoices.drop(6).forEach { (label, code) ->
                        FilterChip(
                            selected = selectedKey == code,
                            onClick = { selectedKey = code },
                            label = { Text(label) },
                        )
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    ActionType.entries.forEach { t ->
                        FilterChip(
                            selected = action == t,
                            onClick = { action = t },
                            label = { Text(actionName(t)) },
                        )
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = xText,
                        onValueChange = { xText = it },
                        label = { Text("x (0-1)") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        modifier = Modifier.fillMaxWidth(0.5f),
                    )
                    OutlinedTextField(
                        value = yText,
                        onValueChange = { yText = it },
                        label = { Text("y (0-1)") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                error?.let {
                    Text(
                        it,
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val x = xText.toFloatOrNull()
                val y = yText.toFloatOrNull()
                if (x == null || y == null || x !in 0f..1f || y !in 0f..1f) {
                    error = "坐标必须是 0 到 1 之间的小数"
                } else {
                    working = working.upsert(
                        KeyBinding(keyCode = selectedKey, action = action, x = x, y = y),
                    )
                    xText = "0.50"
                    yText = "0.50"
                    error = null
                }
            }) { Text("加入") }
        },
        dismissButton = {
            Row {
                TextButton(onClick = onDismiss) { Text("取消") }
                TextButton(onClick = { onSave(working) }) { Text("保存") }
            }
        },
    )
}

private fun keyName(keyCode: Int): String =
    android.view.KeyEvent.keyCodeToString(keyCode).removePrefix("KEYCODE_").removePrefix("BUTTON_")

private fun actionName(action: ActionType): String = when (action) {
    ActionType.TAP -> "点击"
    ActionType.HOLD -> "长按"
    ActionType.SWIPE -> "滑动"
}
