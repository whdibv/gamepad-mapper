package icu.wldwz.gamepadmapper.diag

import android.content.Context
import android.os.Build
import android.util.Log
import icu.wldwz.gamepadmapper.BuildConfig
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 一键导出诊断日志（真机测试用）。
 *
 * 真机上出问题时，测试者不用连 adb：点一下就能把「设备/档位/会话状态 + 最近的应用日志」
 * 落成一个文本文件，然后再从 App 里直接分享出去（或 `adb pull`）。
 *
 * 落盘位置：`getExternalFilesDir("logs")`，即
 * `Android/data/icu.wldwz.gamepadmapper/files/logs/gpm-log-<时间>.txt`
 * —— 应用私有外置目录，不需要存储权限。
 *
 * 日志来源：本进程 `logcat -d`。Android 自身按 uid 隔离，第三方 App 读到的天然只有自己进程的日志，
 * 无需 READ_LOGS 权限；读不到时（个别 ROM 限制）会如实写一行说明，不影响其余内容。
 */
object LogExporter {

    private const val TAG = "LogExporter"
    private const val LOGCAT_TAIL_LINES = 3000
    private const val MAX_LOGCAT_CHARS = 400_000

    /**
     * 噪音行特征（MIUI 刷屏）：`InputEventSender: Received 'finished' signal for unknown seq number`。
     *
     * K40 实测 1500 行导出窗口里有 1289 行是它，把 `gpm-diag` 的设备枚举行全挤出去了 ——
     * 导出时必须过滤掉，否则诊断日志永远看不到关键线索。
     */
    private const val NOISE_INPUT_EVENT_SENDER =
        "InputEventSender: Received 'finished' signal for unknown seq number"

    data class Result(
        val ok: Boolean,
        val path: String,
        val message: String,
    )

    /**
     * 导出日志文件。
     * @param header 调用方拼好的状态摘要（档位、Shizuku 状态、会话、配置等），放在文件最前面
     * @param now （测试用）可注入时间
     */
    fun export(context: Context, header: String = "", now: Date = Date()): Result {
        return try {
            val dir = logDir(context)
            if (!dir.exists() && !dir.mkdirs()) {
                return Result(false, "", "无法创建日志目录：${dir.absolutePath}")
            }
            val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(now)
            val file = File(dir, "gpm-log-$stamp.txt")

            val logcat = readLogcat()
            val devices = readInputDevices()
            val content = buildReport(
                header = header,
                logcat = logcat,
                inputDevices = devices,
                deviceInfo = deviceInfo(),
                appVersion = "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}, ${BuildConfig.BUILD_TYPE})",
                time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(now),
            )
            file.writeText(content, Charsets.UTF_8)
            Log.i(TAG, "日志已导出: ${file.absolutePath} (${file.length()} bytes)")
            Result(true, file.absolutePath, "已导出：${file.name}")
        } catch (t: Throwable) {
            Log.w(TAG, "日志导出失败", t)
            Result(false, "", "导出失败：${t.javaClass.simpleName}: ${t.message}")
        }
    }

    fun logDir(context: Context): File =
        File(context.getExternalFilesDir("logs") ?: File(context.filesDir, "logs"), "")

    /** 纯函数，便于单测：拼出最终报告文本。 */
    fun buildReport(
        header: String,
        logcat: List<String>,
        inputDevices: String?,
        deviceInfo: String,
        appVersion: String,
        time: String,
    ): String = buildString {
        appendLine("================ GAMEPAD MAPPER 诊断日志 ================")
        appendLine("时间        : $time")
        appendLine("应用版本    : $appVersion")
        appendLine("设备信息    : $deviceInfo")
        appendLine("------ 运行状态 ------")
        appendLine(header.trimEnd().ifBlank { "（未提供状态摘要）" })
        appendLine("------ 输入设备（/proc/bus/input/devices）------")
        appendLine(inputDevices?.trim()?.ifBlank { "（空）" } ?: "（读取失败或被系统限制）")
        appendLine("------ 应用日志（logcat，最近 ${logcat.size} 行）------")
        if (logcat.isEmpty()) {
            appendLine("（未读到日志：可能被 ROM 限制，或刚启动还没有日志）")
        } else {
            logcat.forEach { appendLine(it) }
        }
        appendLine("================ END ================")
    }

    /**
     * 纯函数：过滤 logcat 的空行与刷屏噪音行（见 [NOISE_INPUT_EVENT_SENDER]）。
     *
     * 只丢这一种已知噪音，其余行（含其它 InputEventSender 日志）原样保留 ——
     * 宁可多留，不能误删诊断线索。
     */
    internal fun filterLogcat(lines: List<String>): List<String> =
        lines.filter { it.isNotBlank() && !it.contains(NOISE_INPUT_EVENT_SENDER) }

    /**
     * 读取本进程可读的 logcat。失败返回空列表（不抛出）。
     * 用 `-t` 限制行数，避免文件过大；读回后先过滤刷屏噪音行。
     */
    private fun readLogcat(): List<String> = try {
        val p = Runtime.getRuntime().exec(arrayOf("logcat", "-d", "-v", "threadtime", "-t", LOGCAT_TAIL_LINES.toString()))
        val text = p.inputStream.bufferedReader().use { it.readText() }
        runCatching { p.waitFor() }
        val lines = filterLogcat(text.lines())
        // 字符上限保护（极长日志时保留后半段——末尾的日志最新）
        var total = 0
        val kept = ArrayDeque<String>()
        for (line in lines.asReversed()) {
            total += line.length + 1
            if (total > MAX_LOGCAT_CHARS) break
            kept.addFirst(line)
        }
        kept
    } catch (t: Throwable) {
        Log.w(TAG, "readLogcat failed", t)
        emptyList()
    }

    private fun readInputDevices(): String? = try {
        val f = File("/proc/bus/input/devices")
        if (f.exists() && f.canRead()) f.readText().take(60_000) else null
    } catch (t: Throwable) {
        null
    }

    private fun deviceInfo(): String =
        "${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})"
}
