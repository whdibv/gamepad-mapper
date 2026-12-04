package icu.wldwz.gamepadmapper.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import icu.wldwz.gamepadmapper.GamepadMapperApp

/**
 * 坐标回显测试板（独立全屏 Activity）。
 *
 * 做成独立 Activity 而不是第四个 Tab：需求书 P2-6 明确主界面只保留三个入口，
 * 测试板属于开发验证工具，从状态页按钮进入。
 */
class EchoPadActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val session = (application as GamepadMapperApp).mappingSession
        // 打开测试板即开始监听：这是验证工具，省掉「先回主页点开始」的多余步骤
        session.start()
        setContent {
            MaterialTheme {
                EchoPadScreen(session)
            }
        }
    }
}
