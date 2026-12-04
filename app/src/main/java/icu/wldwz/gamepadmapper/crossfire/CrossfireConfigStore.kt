package icu.wldwz.gamepadmapper.crossfire

import android.content.Context
import android.util.Log
import icu.wldwz.gamepadmapper.protocol.transport.CrossfireConfig
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

/**
 * 互射配置持久化（需求书 P2-6 一致精神：配置不能只活在内存里）。
 *
 * 单独一个小文件，不塞进 `profiles.json` —— 映射方案与网络配置的生命周期不同，
 * 混在一起会让"改方案把地址改没了"这种事变得可能。
 *
 * 读取失败一律回落到默认配置：配置损坏不该让 App 起不来。
 */
class CrossfireConfigStore(
    context: Context,
    private val fileName: String = "crossfire.json",
) {

    private val tag = "CrossfireConfigStore"

    private val appContext = context.applicationContext

    private val file: File get() = File(appContext.filesDir, fileName)

    fun load(): CrossfireConfig {
        if (!file.exists()) return CrossfireConfig()
        return try {
            json.decodeFromString<CrossfireConfig>(file.readText())
        } catch (t: Throwable) {
            Log.w(tag, "互射配置解析失败，回落到默认配置", t)
            CrossfireConfig()
        }
    }

    /** 覆盖保存。先写临时文件再重命名，避免写一半掉电留下坏文件。 */
    fun save(config: CrossfireConfig): Boolean = try {
        val tmp = File(appContext.filesDir, "$fileName.tmp")
        tmp.writeText(json.encodeToString(config))
        if (!tmp.renameTo(file)) {
            file.writeText(json.encodeToString(config))
            tmp.delete()
        }
        true
    } catch (t: Throwable) {
        Log.w(tag, "互射配置保存失败", t)
        false
    }

    private companion object {
        /** 新字段必须能被旧文件容忍（反之亦然），所以开 `ignoreUnknownKeys`。 */
        val json: Json = Json {
            prettyPrint = true
            ignoreUnknownKeys = true
            encodeDefaults = true
        }
    }
}
