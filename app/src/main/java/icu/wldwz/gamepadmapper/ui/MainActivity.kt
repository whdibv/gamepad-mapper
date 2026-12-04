package icu.wldwz.gamepadmapper.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import icu.wldwz.gamepadmapper.GamepadMapperApp
import icu.wldwz.gamepadmapper.R

/**
 * 主界面（需求书 P2-6）：Material 3 三入口。
 * ① 连接状态与权限检测 ② 映射方案列表 ③ 多端互射设置
 */
class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val manager = (application as GamepadMapperApp).permissionManager
        setContent {
            MaterialTheme {
                MainScreen(manager)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // 从 Shizuku / 无障碍设置页返回时刷新档位（异步，不阻塞主线程）
        (application as GamepadMapperApp).permissionManager.detectAsync()
    }
}

private enum class Tab(val titleRes: Int) {
    STATUS(R.string.nav_status),
    PROFILES(R.string.nav_profiles),
    CROSSFIRE(R.string.nav_crossfire),
}

@Composable
private fun MainScreen(manager: icu.wldwz.gamepadmapper.permission.PermissionManager) {
    var tab by remember { mutableStateOf(Tab.STATUS) }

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
            Tab.STATUS -> StatusScreen(manager, Modifier.padding(inner))
            Tab.PROFILES -> ProfilesScreen(Modifier.padding(inner))
            Tab.CROSSFIRE -> CrossfireScreen(Modifier.padding(inner))
        }
    }
}
