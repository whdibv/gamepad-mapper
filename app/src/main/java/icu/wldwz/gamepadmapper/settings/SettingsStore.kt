package icu.wldwz.gamepadmapper.settings

import android.content.Context
import android.util.Log
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File

/**
 * 应用设置持久化（T5，规格三.4）。
 *
 * 照 [icu.wldwz.gamepadmapper.crossfire.CrossfireConfigStore] 的模式：
 * 独立小 JSON、tmp+rename 原子写、解析失败回落默认 —— 配置损坏不该让 App 起不来。
 */
class SettingsStore(
    context: Context,
    private val fileName: String = "settings.json",
) {

    private val tag = "SettingsStore"

    private val appContext = context.applicationContext

    private val file: File get() = File(appContext.filesDir, fileName)

    /** 测试可见：当前配置文件路径，便于单测直接篡改文件内容验证损坏回落。 */
    internal val fileForTests: File get() = file

    /**
     * 读取设置。文件不存在 / 解析失败 → 默认值；
     * `overlayCorner` 为未知枚举时归一化为默认角（其余字段按解析结果保留）。
     */
    fun load(): AppSettings {
        if (!file.exists()) return AppSettings()
        val loaded = try {
            json.decodeFromString<AppSettings>(file.readText())
        } catch (t: Throwable) {
            Log.w(tag, "设置解析失败，回落到默认设置", t)
            return AppSettings()
        }
        return if (AppSettings.isValidCorner(loaded.overlayCorner)) {
            loaded
        } else {
            Log.w(tag, "未知角位「${loaded.overlayCorner}」，回落到 ${AppSettings.CORNER_TOP_RIGHT}")
            loaded.copy(overlayCorner = AppSettings.CORNER_TOP_RIGHT)
        }
    }

    /** 覆盖保存。先写临时文件再重命名，避免写一半掉电留下坏文件。 */
    fun save(settings: AppSettings): Boolean = try {
        val tmp = File(appContext.filesDir, "$fileName.tmp")
        tmp.writeText(json.encodeToString(settings))
        if (!tmp.renameTo(file)) {
            file.writeText(json.encodeToString(settings))
            tmp.delete()
        }
        true
    } catch (t: Throwable) {
        Log.w(tag, "设置保存失败", t)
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
