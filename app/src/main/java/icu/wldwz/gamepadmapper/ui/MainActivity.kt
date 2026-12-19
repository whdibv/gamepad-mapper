package icu.wldwz.gamepadmapper.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import icu.wldwz.gamepadmapper.GamepadMapperApp
import icu.wldwz.gamepadmapper.R
import icu.wldwz.gamepadmapper.crossfire.CrossfireSession
import icu.wldwz.gamepadmapper.mapping.MappingSession
import icu.wldwz.gamepadmapper.mapping.ProfileStore
import icu.wldwz.gamepadmapper.permission.PermissionManager
import icu.wldwz.gamepadmapper.settings.AppSettings
import kotlinx.coroutines.flow.StateFlow

/**
 * 主界面（需求书 P2-6）：Material 3 三入口。
 * ① 连接状态与权限检测 ② 映射方案列表 ③ 多端互射设置
 */
class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val app = application as GamepadMapperApp
        setContent {
            MaterialTheme {
                MainScreen(
                    manager = app.permissionManager,
                    session = app.mappingSession,
                    store = app.profileStore,
                    crossfire = app.crossfireSession,
                    settings = app.settings,
                    onUpdateSettings = app::updateSettings,
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // 从 Shizuku / 无障碍设置页返回时刷新档位（异步，不阻塞主线程）。
        // 用 refreshAsync 而非 detectAsync：档位仍可用时不能重建适配器，
        // 否则会把已建立的 EVIOCGRAB 一起拆掉（T3 实测踩到）。
        (application as GamepadMapperApp).permissionManager.refreshAsync()
    }

    override fun onDestroy() {
        // 界面销毁时停止监听，避免监听句柄泄漏；服务常驻场景走前台服务
        val app = application as GamepadMapperApp
        app.mappingSession.stop()
        // 互射链路持有 socket 与线程，同样要收掉（T4）
        app.crossfireSession.disconnect()
        super.onDestroy()
    }
}

private enum class Tab(val titleRes: Int) {
    STATUS(R.string.nav_status),
    PROFILES(R.string.nav_profiles),
    CROSSFIRE(R.string.nav_crossfire),
}

@Composable
private fun MainScreen(
    manager: PermissionManager,
    session: MappingSession,
    store: ProfileStore,
    crossfire: CrossfireSession,
    settings: StateFlow<AppSettings>,
    onUpdateSettings: (AppSettings) -> Unit,
) {
    var tab by remember { mutableStateOf(Tab.STATUS) }
    // 首次启动权限引导：完成标记持久化在 settings.json，只弹一次（不阻塞主界面）
    val currentSettings by settings.collectAsState()

    Box(Modifier.fillMaxSize()) {
        Scaffold(
            bottomBar = {
                NavigationBar {
                    Tab.entries.forEach { item ->
                        NavigationBarItem(
                            selected = tab == item,
                            onClick = { tab = item },
                            icon = { Text(item.name.first().toString()) },
                            label = { Text(stringResource(item.titleRes)) },
                        )
                    }
                }
            },
        ) { inner ->
            when (tab) {
                Tab.STATUS -> StatusScreen(
                    manager = manager,
                    session = session,
                    settings = settings,
                    onUpdateSettings = onUpdateSettings,
                    modifier = Modifier.padding(inner),
                )
                Tab.PROFILES -> ProfilesScreen(store, session, Modifier.padding(inner))
                Tab.CROSSFIRE -> CrossfireScreen(crossfire, Modifier.padding(inner))
            }
        }

        if (shouldShowPermissionOnboarding(currentSettings)) {
            PermissionOnboardingDialog(
                onDone = {
                    onUpdateSettings(currentSettings.copy(permissionOnboardingDone = true))
                },
            )
        }
    }
}
