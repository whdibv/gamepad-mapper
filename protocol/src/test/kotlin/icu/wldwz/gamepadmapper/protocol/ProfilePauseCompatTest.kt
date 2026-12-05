package icu.wldwz.gamepadmapper.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * `pauseOnScreenOff` 字段的 JSON 兼容性（T5 规格二.1）。
 *
 * 新字段必须带默认值：旧 JSON（无该字段）解析出 `true`；
 * 新 JSON 里的该字段能被旧 reader（`ignoreUnknownKeys`）忽略；
 * `ProfileBundle.CURRENT_VERSION` 保持 1，不为新字段 bump 版本。
 */
class ProfilePauseCompatTest {

    @Test
    fun `default is true for fresh profiles`() {
        val profile = MappingProfile(id = "p", name = "新方案")
        assertTrue("息屏暂停默认必须开启", profile.pauseOnScreenOff)
    }

    @Test
    fun `old json without the field parses to true`() {
        // T3 时代落盘的典型方案：有 intercept、没有 pauseOnScreenOff
        val old = """
            {
              "id": "p-old",
              "name": "旧方案",
              "bindings": [
                {"keyCode": 96, "action": "tap", "x": 0.5, "y": 0.5}
              ],
              "intercept": {"mode": "mapped", "extraKeys": [], "interceptHome": true, "passThrough": true}
            }
        """.trimIndent()

        val profile = ProfileBundle.json.decodeFromString<MappingProfile>(old)

        assertEquals("旧方案", profile.name)
        assertTrue("无字段必须解析出默认 true", profile.pauseOnScreenOff)
    }

    @Test
    fun `new field round-trips through encode and decode`() {
        val profile = MappingProfile(id = "p", name = "测试", pauseOnScreenOff = false)
        val text = ProfileBundle.json.encodeToString(MappingProfile.serializer(), profile)
        assertTrue("编码产物应包含 pauseOnScreenOff", text.contains("pauseOnScreenOff"))

        val back = ProfileBundle.json.decodeFromString<MappingProfile>(text)
        assertEquals(false, back.pauseOnScreenOff)
    }

    @Test
    fun `bundle version stays 1 and old bundles still decode`() {
        val oldBundle = """
            {
              "version": 1,
              "profiles": [{"id": "p", "name": "旧方案"}],
              "activeId": "p"
            }
        """.trimIndent()

        val bundle = ProfileBundle.decode(oldBundle)

        assertEquals(1, bundle?.version)
        assertEquals(1, ProfileBundle.CURRENT_VERSION)
        assertTrue(bundle?.active?.pauseOnScreenOff == true)
    }
}
