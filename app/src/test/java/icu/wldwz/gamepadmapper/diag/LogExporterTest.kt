package icu.wldwz.gamepadmapper.diag

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.Date

/**
 * 诊断日志导出测试（T7：真机测试用的一键导出）。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LogExporterTest {

    private val context = ApplicationProvider.getApplicationContext<Context>()

    @Test
    fun `buildReport includes header device info logcat and input devices`() {
        val text = LogExporter.buildReport(
            header = "tier         : SHIZUKU\nsession      : running=true",
            logcat = listOf("12-19 00:00:00.000  1234  1234 I GpmApp: hello log"),
            inputDevices = "I: Bus=0003 Vendor=0000 Product=0000",
            deviceInfo = "TestModel, Android 12 (SDK 32)",
            appVersion = "1.0 (1, debug)",
            time = "2026-12-19 00:00:00",
        )
        assertTrue(text.contains("GAMEPAD MAPPER 诊断日志"))
        assertTrue(text.contains("tier         : SHIZUKU"))
        assertTrue(text.contains("session      : running=true"))
        assertTrue(text.contains("TestModel, Android 12 (SDK 32)"))
        assertTrue(text.contains("1.0 (1, debug)"))
        assertTrue(text.contains("hello log"))
        assertTrue(text.contains("I: Bus=0003"))
        assertTrue(text.contains("END"))
    }

    @Test
    fun `buildReport handles empty logcat and missing devices gracefully`() {
        val text = LogExporter.buildReport(
            header = "",
            logcat = emptyList(),
            inputDevices = null,
            deviceInfo = "d",
            appVersion = "v",
            time = "t",
        )
        assertTrue(text.contains("未读到日志"))
        assertTrue(text.contains("读取失败或被系统限制"))
        assertTrue(text.contains("未提供状态摘要"))
    }

    @Test
    fun `export writes a file containing the header`() {
        val header = "tier         : ROOT\nsession      : running=false"
        val res = LogExporter.export(context, header, Date(0))
        assertTrue(res.ok)
        val f = File(res.path)
        assertTrue("文件应存在: ${res.path}", f.exists())
        assertTrue(f.name.startsWith("gpm-log-") && f.name.endsWith(".txt"))
        val content = f.readText()
        assertTrue(content.contains("tier         : ROOT"))
        assertTrue(content.contains("GAMEPAD MAPPER 诊断日志"))
    }

    @Test
    fun `export twice produces distinct timestamped files or overwrites same second`() {
        val a = LogExporter.export(context, "h1", Date(1_000_000))
        val b = LogExporter.export(context, "h2", Date(1_000_000 + 61_000))
        assertTrue(a.ok && b.ok)
        assertTrue(File(a.path).exists())
        assertTrue(File(b.path).exists())
        assertFalse(a.path == b.path)
    }

    @Test
    fun `filterLogcat drops InputEventSender finished-signal noise and blank lines`() {
        val lines = listOf(
            "12-19 11:29:38.068 17864 17864 D MIUIInput: [KeyEvent] KeyEvent { keyCode=KEYCODE_BACK }",
            "12-19 11:30:17.206 17864 17865 I gpm-diag: scan: `dumpsys input` 返回 22844 字符，解析出 3 个设备，采用",
            "12-19 11:30:17.100 17864 17864 W InputEventSender: Received 'finished' signal for unknown seq number = 810",
            "",
            "   ",
            "12-19 11:30:17.300 17864 17865 I GrabController: 已解除独占",
        )
        val kept = LogExporter.filterLogcat(lines)
        assertEquals("噪音行与空行都应被丢掉", 3, kept.size)
        assertTrue("噪音行必须消失", kept.none { it.contains("InputEventSender") })
        assertTrue("gpm-diag 诊断行必须保留", kept.any { it.contains("gpm-diag") })
        assertTrue("业务日志必须保留", kept.any { it.contains("已解除独占") })
        assertTrue("MIUIInput 行必须保留", kept.any { it.contains("MIUIInput") })
    }

    @Test
    fun `filterLogcat keeps other InputEventSender lines`() {
        // 只丢已知的 finished-signal 刷屏行，别的 InputEventSender 日志不能误删
        val other = "12-19 11:30:17.100 17864 17864 W InputEventSender: something else"
        assertEquals(listOf(other), LogExporter.filterLogcat(listOf(other)))
    }

    @Test
    fun `filterLogcat handles empty input`() {
        assertEquals(emptyList<String>(), LogExporter.filterLogcat(emptyList()))
    }
}
