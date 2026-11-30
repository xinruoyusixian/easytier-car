package com.easytier.special

import android.content.Context
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * 文件日志 + 崩溃捕获。
 *
 * 车机实测出现问题时，把日志文件发出来即可定位：
 *  - 路径：/sdcard/Android/data/com.easytier.special/files/easytier-car.log
 *  - 网页控制台也有「下载日志」按钮（/api/log）
 *
 * native 层 panic（Rust）会导致进程直接 abort，Java 的 UncaughtExceptionHandler
 * 抓不到，所以连接流程的每一步都主动打点，崩溃前最后一条日志就是线索。
 */
object CrashLog {
    private const val TAG = "EtLog"
    private const val LOG_NAME = "easytier-car.log"
    private const val MAX_BYTES = 512 * 1024
    private val fmt = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.getDefault())

    private var logFile: File? = null
    private var installed = false
    private val lock = Any()

    fun install(ctx: Context) {
        if (logFile == null) {
            val app = ctx.applicationContext
            val dir = app.getExternalFilesDir(null) ?: app.filesDir
            logFile = File(dir, LOG_NAME)
            logPath = logFile!!.absolutePath
        }
        write("==== 会话开始 pid=${android.os.Process.myPid()} ====")
        if (installed) return
        installed = true
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            try {
                val sw = StringWriter()
                e.printStackTrace(PrintWriter(sw))
                write("FATAL 未捕获异常 thread=${t.name}: ${e.message}\n$sw")
            } catch (_: Throwable) {
            }
            try {
                prev?.uncaughtException(t, e)
            } catch (_: Throwable) {
            }
        }
    }

    var logPath: String = ""
        private set

    /** 追加一行日志，同时输出到 logcat（便于 adb logcat 抓取） */
    fun write(msg: String, level: String = "I") {
        val f = logFile ?: return
        val line = "${fmt.format(Date())} [$level] $msg"
        synchronized(lock) {
            try {
                if (f.exists() && f.length() > MAX_BYTES) {
                    // 超长时保留后半段，避免日志无限增长
                    val text = f.readText()
                    f.writeText(text.takeLast(MAX_BYTES / 2))
                }
                FileOutputStream(f, true).use { out ->
                    out.write((line + "\n").toByteArray(Charsets.UTF_8))
                    out.flush()
                }
            } catch (_: Throwable) {
            }
        }
        when (level) {
            "E" -> Log.e(TAG, msg)
            "W" -> Log.w(TAG, msg)
            else -> Log.i(TAG, msg)
        }
    }

    fun i(msg: String) = write(msg, "I")
    fun w(msg: String) = write(msg, "W")
    fun e(msg: String) = write(msg, "E")

    /** 记录流程开始/结束。native 崩溃时没有结束标记，可据此缩小范围 */
    fun flowBegin(name: String) = write("FLOW_BEGIN $name")
    fun flowEnd(name: String) = write("FLOW_END $name")

    fun read(): String {
        val f = logFile ?: return "日志文件未初始化"
        return try {
            if (f.exists()) f.readText() else "（日志为空）"
        } catch (e: Throwable) {
            "读取日志失败: ${e.message}"
        }
    }

    /**
     * 读取 EasyTier 原生库（Rust）打印到 logcat 的日志，tag=EasyTier-JNI，含全部等级 V/D/I/W/E。
     * 用 -v time 输出便于和文件日志对齐；只取本 app 进程可读的日志，失败时返回空串不影响文件日志展示。
     */
    fun readNativeLog(maxLines: Int = 800): String {
        return try {
            val proc = Runtime.getRuntime().exec(
                arrayOf("logcat", "-d", "-t", maxLines.toString(), "-v", "time", "-s", "EasyTier-JNI:V")
            )
            val text = proc.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            proc.waitFor(2, TimeUnit.SECONDS)
            proc.destroy()
            text.trimEnd()
        } catch (t: Throwable) {
            ""
        }
    }

    /** 文件日志 + EasyTier 原生日志，供展示用 */
    fun readAll(): String {
        val app = read()
        val native = readNativeLog()
        return if (native.isBlank()) app else app + "\n\n==== EasyTier 原生日志 (logcat) ====\n" + native
    }

    fun clear() {
        val f = logFile ?: return
        try {
            if (f.exists()) f.writeText("")
            write("日志已清空")
        } catch (_: Throwable) {
        }
    }
}
