package icu.wldwz.gamepadmapper.ui

import androidx.compose.foundation.clickable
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
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import icu.wldwz.gamepadmapper.R
import icu.wldwz.gamepadmapper.mapping.BindingDraft
import icu.wldwz.gamepadmapper.mapping.BindingDraftResult
import icu.wldwz.gamepadmapper.mapping.DEFAULT_PROFILE_NAME
import icu.wldwz.gamepadmapper.mapping.MappingSession
import icu.wldwz.gamepadmapper.mapping.ProfileStore
import icu.wldwz.gamepadmapper.mapping.newProfileId
import icu.wldwz.gamepadmapper.mapping.normalizeProfileName
import icu.wldwz.gamepadmapper.mapping.putBinding
import icu.wldwz.gamepadmapper.mapping.validate
import icu.wldwz.gamepadmapper.mapping.withAction
import icu.wldwz.gamepadmapper.protocol.ActionType
import icu.wldwz.gamepadmapper.protocol.InterceptMode
import icu.wldwz.gamepadmapper.protocol.KeyBinding
import icu.wldwz.gamepadmapper.protocol.MappingProfile
import java.util.Locale

/**
 * 入口②：映射方案（需求书 P2-6 / T6）。
 *
 * 坐标以归一化比例输入（0.0–1.0），换分辨率不用重配。
 * 方案与绑定均落盘到私有目录，下次启动自动生效。
 *
 * T6 收尾补齐：
 * - 方案可重命名（空名拒绝、重名允许但提示）；
 * - 点已有绑定直接带出当前值编辑（keyCode / 动作 / 起点 / SWIPE 终点 / 时长）；
 * - SWIPE 显示并校验终点 (x2, y2)，holdMs / durationMs 可看可改；
 * - 删除方案二次确认；
 * - 新建方案 id 同毫秒不撞车（见 [newProfileId]）。
 *
 * 持久化闭环：UI 与 [MappingSession] 共用 [ProfileStore] 单例（`GamepadMapperApp.profileStore`），
 * 每次保存后立刻 [MappingSession.onProfileChanged]，下次启动由同一文件重新载入。
 */
@Composable
fun ProfilesScreen(
    store: ProfileStore,
    session: MappingSession,
    modifier: Modifier = Modifier,
) {
    var bundle by remember { mutableStateOf(store.load()) }
    var editing by remember { mutableStateOf<MappingProfile?>(null) }
    var editingPolicy by remember { mutableStateOf<MappingProfile?>(null) }
    var renaming by remember { mutableStateOf<MappingProfile?>(null) }
    var deleting by remember { mutableStateOf<MappingProfile?>(null) }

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
                    // 防撞：同毫秒连点两次新建也拿到不同 id
                    id = newProfileId(bundle.profiles.map { it.id }),
                    name = DEFAULT_PROFILE_NAME,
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
                onRename = { renaming = profile },
                onEditPolicy = { editingPolicy = profile },
                onPauseToggle = { enabled ->
                    // T5（规格二.5）：切换后立即落盘并让会话按新方案生效
                    // （正在因息屏暂停时，onProfileChanged 会按新配置决定是否解除）
                    bundle = store.saveProfile(profile.copy(pauseOnScreenOff = enabled))
                    session.onProfileChanged()
                },
                // 删除是高风险操作：先弹确认框，确认后才真正落盘删除
                onDelete = { deleting = profile },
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

    editingPolicy?.let { profile ->
        InterceptPolicyDialog(
            profile = profile,
            onDismiss = { editingPolicy = null },
            onSave = { updated ->
                bundle = store.saveProfile(updated)
                session.onProfileChanged()
                editingPolicy = null
            },
        )
    }

    renaming?.let { profile ->
        RenameProfileDialog(
            profile = profile,
            otherNames = bundle.profiles.filter { it.id != profile.id }.map { it.name },
            onDismiss = { renaming = null },
            onSave = { newName ->
                bundle = store.saveProfile(profile.copy(name = newName))
                session.onProfileChanged()
                renaming = null
            },
        )
    }

    deleting?.let { profile ->
        DeleteProfileDialog(
            profile = profile,
            onDismiss = { deleting = null },
            onConfirm = {
                bundle = store.deleteProfile(profile.id)
                session.onProfileChanged()
                deleting = null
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
    onRename: () -> Unit,
    onEditPolicy: () -> Unit,
    onPauseToggle: (Boolean) -> Unit,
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
                        bindingSummary(b),
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }

            val modeName = interceptModeName(profile.intercept.mode)
            Text(
                "拦截：$modeName" +
                    (if (profile.intercept.interceptHome) " · 含 Home" else "") +
                    (if (profile.intercept.interceptGamepadBack) " · 含 B/Y" else ""),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            // T5：息屏暂停（只停注入、不停捕获，亮屏立即恢复）
            ToggleRow(
                label = "息屏时暂停注入",
                checked = profile.pauseOnScreenOff,
                onCheckedChange = onPauseToggle,
            )

            // 按钮分两行，避免 5 个按钮在窄屏挤成一行被截断
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!active) OutlinedButton(onClick = onActivate) { Text("设为生效") }
                OutlinedButton(onClick = onEdit) { Text("编辑绑定") }
                OutlinedButton(onClick = onRename) { Text("重命名") }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onEditPolicy) {
                    Text(stringResource(R.string.intercept_policy_button))
                }
                TextButton(onClick = onDelete) { Text("删除方案") }
            }
        }
    }
}

/**
 * 方案重命名对话框。
 *
 * 校验：去首尾空格后非空；空名给错误提示且不关闭对话框（不许保存）。
 * 重名：允许保存（方案按 id 区分），但给出「已有同名方案」提示，避免用户困惑。
 */
@Composable
private fun RenameProfileDialog(
    profile: MappingProfile,
    otherNames: List<String>,
    onDismiss: () -> Unit,
    onSave: (String) -> Unit,
) {
    var text by remember { mutableStateOf(profile.name) }
    var error by remember { mutableStateOf<String?>(null) }
    val normalized = normalizeProfileName(text)
    val duplicate = normalized != null && normalized != profile.name && normalized in otherNames

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("重命名方案") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = text,
                    onValueChange = {
                        text = it
                        error = null
                    },
                    label = { Text("方案名称") },
                    singleLine = true,
                    isError = error != null,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (duplicate) {
                    Text(
                        "已有同名方案，仍可保存（按方案 id 区分）",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.tertiary,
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
                val name = normalizeProfileName(text)
                if (name == null) {
                    error = "方案名不能为空"
                } else {
                    onSave(name)
                }
            }) { Text("保存") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}

/** 删除方案二次确认（方案是用户手配的坐标，误删代价高）。 */
@Composable
private fun DeleteProfileDialog(
    profile: MappingProfile,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("删除方案？") },
        text = {
            Text(
                "将删除「${profile.name}」及其 ${profile.bindings.size} 条绑定，删除后不可恢复。",
            )
        },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text("删除", color = MaterialTheme.colorScheme.error)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}

@Composable
private fun BindingEditorDialog(
    profile: MappingProfile,
    onDismiss: () -> Unit,
    onSave: (MappingProfile) -> Unit,
) {
    // 常见手柄键位，避免用户手输 keyCode（门禁①的键位清单）
    val keyChoices = remember {
        listOf(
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
            "十字↑" to android.view.KeyEvent.KEYCODE_DPAD_UP,
            "十字↓" to android.view.KeyEvent.KEYCODE_DPAD_DOWN,
            "十字←" to android.view.KeyEvent.KEYCODE_DPAD_LEFT,
            "十字→" to android.view.KeyEvent.KEYCODE_DPAD_RIGHT,
        )
    }
    val defaultKeyCode = keyChoices.first().second

    var working by remember { mutableStateOf(profile) }
    // 正在编辑的旧绑定键位；null = 新增
    var editingKey by remember { mutableStateOf<Int?>(null) }
    var draft by remember { mutableStateOf(BindingDraft(keyCode = defaultKeyCode)) }
    var error by remember { mutableStateOf<String?>(null) }

    val resetForm: () -> Unit = {
        editingKey = null
        draft = BindingDraft(keyCode = defaultKeyCode)
        error = null
    }

    val editingLabel = editingKey
    // 目标键位已被「别的」绑定占用：保存将按 upsert 语义覆盖旧的那条（仅提示，不阻止）
    val occupiedByOther = working.bindings.any {
        it.keyCode == draft.keyCode && it.keyCode != editingKey
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("编辑绑定：${profile.name}") },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("当前绑定（点一条即可编辑）", style = MaterialTheme.typography.labelLarge)
                if (working.bindings.isEmpty()) {
                    Text("无", style = MaterialTheme.typography.bodySmall)
                } else {
                    working.bindings.forEach { b ->
                        val isEditing = editingKey == b.keyCode
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clickable {
                                    // 点已有绑定：带出当前 keyCode / 动作 / 坐标 / 时长
                                    editingKey = b.keyCode
                                    draft = BindingDraft.from(b)
                                    error = null
                                },
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                bindingSummary(b),
                                style = MaterialTheme.typography.bodySmall,
                                color = if (isEditing) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(onClick = {
                                working = working.remove(b.keyCode)
                                if (isEditing) resetForm()
                            }) { Text("移除") }
                        }
                    }
                }

                Text(
                    if (editingLabel == null) "新增绑定" else "编辑绑定：${keyName(editingLabel)}",
                    style = MaterialTheme.typography.labelLarge,
                )
                keyChoices.chunked(6).forEach { row ->
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        row.forEach { (label, code) ->
                            FilterChip(
                                selected = draft.keyCode == code,
                                onClick = {
                                    draft = draft.copy(keyCode = code)
                                    error = null
                                },
                                label = { Text(label) },
                            )
                        }
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    ActionType.entries.forEach { t ->
                        FilterChip(
                            selected = draft.action == t,
                            onClick = {
                                draft = draft.withAction(t)
                                error = null
                            },
                            label = { Text(actionName(t)) },
                        )
                    }
                }

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = draft.x,
                        onValueChange = {
                            draft = draft.copy(x = it)
                            error = null
                        },
                        label = { Text("起点 x (0-1)") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedTextField(
                        value = draft.y,
                        onValueChange = {
                            draft = draft.copy(y = it)
                            error = null
                        },
                        label = { Text("起点 y (0-1)") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        modifier = Modifier.weight(1f),
                    )
                }

                // SWIPE 才显示终点：没有终点输入时滑动会退化成原地
                if (draft.action == ActionType.SWIPE) {
                    Text("滑动终点（0-1）", style = MaterialTheme.typography.labelMedium)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = draft.x2,
                            onValueChange = {
                                draft = draft.copy(x2 = it)
                                error = null
                            },
                            label = { Text("终点 x2 (0-1)") },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                            modifier = Modifier.weight(1f),
                        )
                        OutlinedTextField(
                            value = draft.y2,
                            onValueChange = {
                                draft = draft.copy(y2 = it)
                                error = null
                            },
                            label = { Text("终点 y2 (0-1)") },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                            modifier = Modifier.weight(1f),
                        )
                    }
                }

                Text("时长（毫秒）", style = MaterialTheme.typography.labelMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = draft.holdMs,
                        onValueChange = {
                            draft = draft.copy(holdMs = it)
                            error = null
                        },
                        label = { Text("按住 holdMs（点击）") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedTextField(
                        value = draft.durationMs,
                        onValueChange = {
                            draft = draft.copy(durationMs = it)
                            error = null
                        },
                        label = { Text("滑动 durationMs（滑动）") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f),
                    )
                }

                if (occupiedByOther) {
                    Text(
                        "${keyName(draft.keyCode)} 已有绑定，保存将覆盖原绑定",
                        color = MaterialTheme.colorScheme.tertiary,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }

                error?.let {
                    Text(
                        it,
                        color = MaterialTheme.colorScheme.error,
                        style = MaterialTheme.typography.bodySmall,
                    )
                }

                if (editingKey != null) {
                    TextButton(onClick = { resetForm() }) { Text("取消编辑") }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                when (val result = draft.validate()) {
                    is BindingDraftResult.Invalid -> error = result.message
                    is BindingDraftResult.Valid -> {
                        // 编辑旧绑定时先移除旧键位再 upsert：同 keyCode 只留一条，
                        // 改成被占用的键位会覆盖旧的那条
                        working = working.putBinding(result.binding, editingKey)
                        resetForm()
                    }
                }
            }) { Text(if (editingKey == null) "加入" else "保存修改") }
        },
        dismissButton = {
            Row {
                TextButton(onClick = onDismiss) { Text("取消") }
                TextButton(onClick = { onSave(working) }) { Text("保存") }
            }
        },
    )
}

/** 单条绑定的一行摘要（列表与编辑对话框共用）。 */
private fun bindingSummary(b: KeyBinding): String {
    val head = "%s → %s (%.2f, %.2f)".format(
        Locale.ROOT, keyName(b.keyCode), actionName(b.action), b.x, b.y,
    )
    return when (b.action) {
        ActionType.TAP -> "$head · ${b.holdMs}ms"
        ActionType.HOLD -> head
        ActionType.SWIPE -> "%s → (%.2f, %.2f) · %dms".format(
            Locale.ROOT, head, b.x2, b.y2, b.durationMs,
        )
    }
}

private fun keyName(keyCode: Int): String = when (keyCode) {
    android.view.KeyEvent.KEYCODE_DPAD_UP -> "十字↑"
    android.view.KeyEvent.KEYCODE_DPAD_DOWN -> "十字↓"
    android.view.KeyEvent.KEYCODE_DPAD_LEFT -> "十字←"
    android.view.KeyEvent.KEYCODE_DPAD_RIGHT -> "十字→"
    else -> android.view.KeyEvent.keyCodeToString(keyCode).removePrefix("KEYCODE_").removePrefix("BUTTON_")
}

private fun actionName(action: ActionType): String = when (action) {
    ActionType.TAP -> "点击"
    ActionType.HOLD -> "长按"
    ActionType.SWIPE -> "滑动"
}

@Composable
private fun interceptModeName(mode: InterceptMode): String = stringResource(
    when (mode) {
        InterceptMode.NONE -> R.string.intercept_mode_none
        InterceptMode.MAPPED -> R.string.intercept_mode_mapped
        InterceptMode.MAPPED_AND_EXTRA -> R.string.intercept_mode_mapped_extra
        InterceptMode.ALL -> R.string.intercept_mode_all
    },
)

/**
 * 拦截策略编辑（T04）。
 *
 * 只编辑 `mode` / `interceptHome` / `interceptGamepadBack` / `passThrough`；`extraKeys` 暂只读展示
 * （P2 再做「手动挑键」），避免这一版引入键位选择器的复杂度。
 *
 * 保存后由调用方走 `ProfileStore` 落盘并 `session.onProfileChanged()` 触发 `sync()`，
 * 所以**下一次按键**就按新策略路由，不需要重启服务。
 */
@Composable
private fun InterceptPolicyDialog(
    profile: MappingProfile,
    onDismiss: () -> Unit,
    onSave: (MappingProfile) -> Unit,
) {
    var policy by remember { mutableStateOf(profile.intercept) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text("${stringResource(R.string.intercept_policy_button)}：${profile.name}")
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    stringResource(R.string.intercept_mode_title),
                    style = MaterialTheme.typography.labelLarge,
                )
                InterceptMode.entries.chunked(2).forEach { row ->
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        row.forEach { mode ->
                            FilterChip(
                                selected = policy.mode == mode,
                                onClick = { policy = policy.copy(mode = mode) },
                                label = { Text(interceptModeName(mode)) },
                            )
                        }
                    }
                }

                ToggleRow(
                    label = stringResource(R.string.intercept_home),
                    checked = policy.interceptHome,
                    onCheckedChange = { policy = policy.copy(interceptHome = it) },
                )
                ToggleRow(
                    label = stringResource(R.string.intercept_gamepad_back),
                    checked = policy.interceptGamepadBack,
                    onCheckedChange = { policy = policy.copy(interceptGamepadBack = it) },
                )
                ToggleRow(
                    label = stringResource(R.string.intercept_pass_through),
                    checked = policy.passThrough,
                    onCheckedChange = { policy = policy.copy(passThrough = it) },
                )

                Text(
                    stringResource(R.string.intercept_extra_keys),
                    style = MaterialTheme.typography.labelLarge,
                )
                Text(
                    if (policy.extraKeys.isEmpty()) {
                        stringResource(R.string.intercept_extra_keys_empty)
                    } else {
                        policy.extraKeys.joinToString { keyName(it) }
                    },
                    style = MaterialTheme.typography.bodySmall,
                )

                Text(
                    stringResource(R.string.intercept_policy_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(profile.copy(intercept = policy)) }) { Text("保存") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}

@Composable
private fun ToggleRow(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}
