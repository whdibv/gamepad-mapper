package icu.wldwz.gamepadmapper.device

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * 手柄自动识别（T7 后：状态页「手柄」卡片改为动态探测）的单测。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GamepadDetectorTest {

    private fun pad(name: String, sources: Int = android.view.InputDevice.SOURCE_GAMEPAD) =
        GamepadInfo(id = 1, name = name, sources = sources, vendorId = 0x20bc, productId = 0x1001)

    @Test
    fun `summary for empty list says not detected`() {
        assertEquals("未检测到手柄", GamepadDetector.summary(emptyList()))
    }

    @Test
    fun `summary for a single device shows its name and connected`() {
        assertEquals("GameSir X5 Lite · 已连接", GamepadDetector.summary(listOf(pad("GameSir X5 Lite"))))
    }

    @Test
    fun `summary for multiple devices shows count`() {
        val list = listOf(pad("A"), pad("B"))
        assertEquals("2 个手柄已连接", GamepadDetector.summary(list))
    }

    @Test
    fun `source label lists gamepad and joystick bits`() {
        val p = pad("abc", android.view.InputDevice.SOURCE_GAMEPAD or android.view.InputDevice.SOURCE_JOYSTICK)
        assertEquals("手柄+摇杆", p.sourceLabel)
    }

    @Test
    fun `list returns empty on a device without gamepads`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        assertTrue(GamepadDetector.list(context).isEmpty())
    }
}
