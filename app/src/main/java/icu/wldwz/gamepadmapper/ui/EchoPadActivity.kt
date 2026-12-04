package icu.wldwz.gamepadmapper.ui

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import icu.wldwz.gamepadmapper.GamepadMapperApp
import icu.wldwz.gamepadmapper.mapping.MappingSession

/**
 * 坐标回显测试板（独立全屏 Activity）。
 *
 * 做成独立 Activity 而不是第四个 Tab：需求书 P2-6 明确主界面只保留三个入口，
 * 测试板属于开发验证工具，从状态页按钮进入。
 */
class EchoPadActivity : ComponentActivity() {

    private val handler = Handler(Looper.getMainLooper())
    private var attempts = 0

    private val startRetry = object : Runnable {
        override fun run() {
            val session = (application as GamepadMapperApp).mappingSession
            // 档位探测是异步的（fork su 可能等授权弹窗），进程刚起来时 current 还是 null。
            // 直接放弃会让「刚启动就打开测试板」静默不工作，所以有限次重试。
            if (session.start()) return
            if (++attempts < MAX_START_ATTEMPTS) {
                handler.postDelayed(this, START_RETRY_INTERVAL_MS)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val session = (application as GamepadMapperApp).mappingSession
        setContent {
            MaterialTheme {
                EchoPadScreen(session)
            }
        }
        // 打开测试板即开始监听：这是验证工具，省掉「先回主页点开始」的多余步骤
        startRetry.run()
    }

    override fun onDestroy() {
        handler.removeCallbacks(startRetry)
        super.onDestroy()
    }

    private companion object {
        private const val MAX_START_ATTEMPTS = 8
        private const val START_RETRY_INTERVAL_MS = 1_500L
    }
}
