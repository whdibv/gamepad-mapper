package icu.wldwz.gamepadmapper.settings

import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * settings.json 读写与损坏回落测试（T5 规格三.4）。
 *
 * 用 Robolectric 拿真实 `filesDir`，验证与线上完全一致的磁盘路径行为：
 * 默认值、原子覆盖写、坏文件回落默认、未知字段容忍、非法角位归一化。
 * Robolectric 每个测试方法使用独立的临时 filesDir，互不串扰。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SettingsStoreTest {

    private val context = ApplicationProvider.getApplicationContext<android.content.Context>()

    private fun newStore(): SettingsStore =
        SettingsStore(context, "settings-test-${System.nanoTime()}.json")

    @Test
    fun `missing file returns defaults`() {
        val store = newStore()
        val settings = store.load()
        assertTrue("悬浮窗默认开", settings.showOverlay)
        assertEquals("角位默认右上", AppSettings.CORNER_TOP_RIGHT, settings.overlayCorner)
    }

    @Test
    fun `save then load round-trips`() {
        val store = newStore()
        val next = AppSettings(showOverlay = false, overlayCorner = AppSettings.CORNER_BOTTOM_LEFT)

        assertTrue(store.save(next))

        val loaded = store.load()
        assertFalse(loaded.showOverlay)
        assertEquals(AppSettings.CORNER_BOTTOM_LEFT, loaded.overlayCorner)
    }

    @Test
    fun `corrupted file falls back to defaults instead of throwing`() {
        val store = newStore()
        assertTrue(store.save(AppSettings(showOverlay = false)))
        // 模拟写一半掉电 / 手工改坏
        store.fileForTests.writeText("{ this is not json")

        val settings = store.load()
        assertTrue("损坏必须回落默认 showOverlay=true", settings.showOverlay)
        assertEquals(AppSettings.CORNER_TOP_RIGHT, settings.overlayCorner)
    }

    @Test
    fun `unreadable bytes fall back to defaults`() {
        val store = newStore()
        assertTrue(store.save(AppSettings()))
        store.fileForTests.writeBytes(byteArrayOf(0x00, 0x01, 0x02, (0xFF).toByte()))

        val settings = store.load()
        assertTrue(settings.showOverlay)
        assertEquals(AppSettings.CORNER_TOP_RIGHT, settings.overlayCorner)
    }

    @Test
    fun `unknown fields are tolerated`() {
        val store = newStore()
        store.save(AppSettings(showOverlay = false))
        store.fileForTests.writeText(
            """{"showOverlay": true, "overlayCorner": "top_left", "someFutureField": 42}""",
        )

        val loaded = store.load()
        assertTrue(loaded.showOverlay)
        assertEquals(AppSettings.CORNER_TOP_LEFT, loaded.overlayCorner)
    }

    @Test
    fun `invalid corner value normalizes to default`() {
        val store = newStore()
        store.save(AppSettings(showOverlay = true))
        store.fileForTests.writeText("""{"showOverlay": true, "overlayCorner": "middle_center"}""")

        val loaded = store.load()
        assertTrue(loaded.showOverlay)
        assertEquals("未知角位必须归一化到默认右上", AppSettings.CORNER_TOP_RIGHT, loaded.overlayCorner)
    }

    @Test
    fun `all four corners are recognized as valid`() {
        AppSettings.CORNERS.forEach { corner ->
            assertTrue(AppSettings.isValidCorner(corner))
        }
        assertFalse(AppSettings.isValidCorner("middle"))
    }

    @Test
    fun `tmp file does not confuse the loader`() {
        val store = newStore()
        assertTrue(store.save(AppSettings(showOverlay = false)))
        // 残留的 tmp 文件（rename 失败场景）不应被读取
        File(context.filesDir, "${(store.fileForTests.name)}.tmp").writeText("""{"showOverlay": true}""")

        val loaded = store.load()
        assertFalse("tmp 残留不得覆盖正式文件", loaded.showOverlay)
    }

    // ------------------------------------------------------------ 首次启动权限引导完成标记

    @Test
    fun `permission onboarding defaults to not done`() {
        val store = newStore()
        assertFalse("首次启动（无配置文件）应弹权限引导", store.load().permissionOnboardingDone)
    }

    @Test
    fun `permission onboarding done round-trips across instances`() {
        val name = "settings-test-${System.nanoTime()}.json"
        val writer = SettingsStore(context, name)
        assertTrue(writer.save(AppSettings(permissionOnboardingDone = true)))

        val reader = SettingsStore(context, name)
        assertTrue("完成标记必须跨实例读回", reader.load().permissionOnboardingDone)
    }

    @Test
    fun `old json without permission onboarding field falls back to false`() {
        val store = newStore()
        store.save(AppSettings())
        // 旧版本写入的 JSON：没有 permissionOnboardingDone 字段，必须向后兼容
        store.fileForTests.writeText("""{"showOverlay": true, "overlayCorner": "top_right"}""")

        val loaded = store.load()
        assertFalse("旧配置缺字段必须回落 false（升级后首启弹一次）", loaded.permissionOnboardingDone)
        assertTrue(loaded.showOverlay)
    }
}
