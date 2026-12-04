package icu.wldwz.gamepadmapper.mapping

import android.content.Context
import android.util.Log
import icu.wldwz.gamepadmapper.protocol.MappingProfile
import icu.wldwz.gamepadmapper.protocol.ProfileBundle
import java.io.File
import java.util.concurrent.atomic.AtomicReference

/**
 * 映射方案持久化（需求书 P2-6「映射方案可保存并在下次启动生效」）。
 *
 * 单个 JSON 文件存在应用私有目录，不涉及外部存储权限。
 * 读取失败一律回落到空方案 —— 配置损坏不应让 App 起不来。
 */
class ProfileStore(
    private val context: Context,
    private val fileName: String = "profiles.json",
) {

    private val tag = "ProfileStore"

    private val file: File get() = File(context.filesDir, fileName)

    private val cache = AtomicReference<ProfileBundle?>(null)

    /** 当前配置。首次访问时从磁盘载入。 */
    fun load(): ProfileBundle {
        cache.get()?.let { return it }
        val bundle = readFromDisk()
        cache.compareAndSet(null, bundle)
        return cache.get() ?: bundle
    }

    private fun readFromDisk(): ProfileBundle {
        val f = file
        if (!f.exists()) return ProfileBundle()
        return try {
            val text = f.readText()
            ProfileBundle.decode(text) ?: run {
                Log.w(tag, "配置解析失败，回落到空方案；损坏文件已备份为 ${fileName}.bad")
                runCatching { f.copyTo(File(context.filesDir, "$fileName.bad"), overwrite = true) }
                ProfileBundle()
            }
        } catch (t: Throwable) {
            Log.w(tag, "配置读取失败", t)
            ProfileBundle()
        }
    }

    /** 覆盖保存。先写临时文件再原子重命名，避免写一半掉电留下坏文件。 */
    fun save(bundle: ProfileBundle): Boolean = try {
        val tmp = File(context.filesDir, "$fileName.tmp")
        tmp.writeText(ProfileBundle.encode(bundle))
        if (!tmp.renameTo(file)) {
            // rename 在同分区应成功；失败时退化为直接覆盖
            file.writeText(ProfileBundle.encode(bundle))
            tmp.delete()
        }
        cache.set(bundle)
        true
    } catch (t: Throwable) {
        Log.w(tag, "配置保存失败", t)
        false
    }

    fun saveProfile(profile: MappingProfile): ProfileBundle {
        val next = load().upsert(profile)
        save(next)
        return next
    }

    fun deleteProfile(id: String): ProfileBundle {
        val next = load().remove(id)
        save(next)
        return next
    }

    fun activate(id: String): ProfileBundle {
        val next = load().activate(id)
        save(next)
        return next
    }
}
