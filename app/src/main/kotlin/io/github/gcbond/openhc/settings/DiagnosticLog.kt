package io.github.gcbond.openhc.settings

import android.content.Context
import android.util.Log
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStreamWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 连接诊断日志：把协议层的关键事件同时写进 logcat 和一个本地文件。
 *
 * 为什么需要它：车机上的普通应用读不到 logcat（安卓 4.1 起 `READ_LOGS` 是系统签名权限），
 * 有些车机的 adb shell 也被限制了，`adb logcat` 拿不到东西。要让用户能把日志发出来，只能应用自己落盘。
 *
 * 日志固定写在应用私有目录（`/data/data/io.github.gcbond.openhc/files/openhc-diagnostic.log`），
 * 这个目录别的应用和车机的文件管理器都进不去，所以界面上另有「导出 / 分享」把它复制出来（见 LogExport）。
 * 文件固定一个，超过上限就丢掉前面一半，避免占满车机存储。
 *
 * 只记协议和音频的关键节点（连上、协商结果、建播放器、放不了、断开原因），不记画面内容和密钥。
 */
object DiagnosticLog {
    /** logcat 里用的标签；文件里每行也带上它，方便对照。 */
    const val TAG = "OpenHC-Diag"

    private const val FILE_NAME = "openhc-diagnostic.log"

    /** 超过这么多就裁剪。 */
    private const val MAX_BYTES = 512 * 1024L

    /** 裁剪时只留最后这么多字节：前面的老日志丢掉，最近的现场留着。 */
    private const val KEEP_BYTES = 256 * 1024L

    private val timeFormat = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
    private val nameFormat = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US)
    private var file: File? = null
    private val lock = Any()

    /** 复用的输出流，避免每行开关一次文件（见 [append]）。 */
    private var pending: BufferedWriter? = null

    /** [pending] 对应的文件；换文件时要重开。 */
    private var pendingFile: File? = null

    /**
     * 「记录连接日志」开关的当前值。关掉时 [log]、[append] 直接返回：文件不写，logcat 也不打。
     *
     * 为什么要能关：投屏时协议线程上每秒几十上百条日志，光是格式化 + 写页缓存也是开销；
     * 平时不出问题时关掉，一分钱不花，要排查了再打开。
     */
    @Volatile
    private var enabled = true

    /**
     * 每行日志前面带上的版本号，形如 `v0.3.3-android4(308) `。应用启动时由 [setVersion] 设好。
     *
     * 为什么要每行都带：日志超过上限只留最后一段（[trim]），开头那次启动的记录会被裁掉；
     * 而手上这个包到底是不是刚打的那个，恰恰是最先要确认的事（常常拿旧包装上去试）。
     * 每行都带上，截哪一段都看得出是哪个版本。
     */
    @Volatile
    private var versionPrefix = ""

    /** 设置版本前缀，应用启动时调一次。 */
    fun setVersion(name: String, code: Int) {
        versionPrefix = "v$name($code) "
    }

    /** 当前的版本前缀（崩溃日志和测试用）。 */
    fun versionPrefix(): String = versionPrefix

    /** 应用启动时调一次。拿不到私有目录就只往 logcat 写。 */
    fun init(context: Context) {
        synchronized(lock) {
            file = try {
                File(context.applicationContext.filesDir, FILE_NAME)
            } catch (e: RuntimeException) {
                null
            }
        }
        enabled = try {
            AppSettings(context).diagnosticLogEnabled
        } catch (e: RuntimeException) {
            true
        }
    }

    /** 设置页切换开关时调：立即生效，关掉时把复用的输出流也关掉。 */
    fun setEnabled(value: Boolean) {
        enabled = value
        if (!value) synchronized(lock) { closeWriter() }
    }

    /** 当前是否在记日志。 */
    fun isEnabled(): Boolean = enabled

    /** 当前日志文件；没有初始化或不可写时为 null。 */
    fun file(): File? = synchronized(lock) { file }

    /** 日志文件的绝对路径，界面上显示给用户看；没有可写目录时返回一句说明。 */
    fun location(): String = synchronized(lock) { file?.absolutePath } ?: "没有可写的日志目录"

    /** 导出时用的文件名：带导出时间，多次导出不会互相覆盖。 */
    fun exportName(): String = synchronized(lock) { "openhc-diagnostic-${nameFormat.format(Date())}.log" }

    /**
     * 记一条。`tag` 用 `OpenHC-Audio`、`OpenHC-Wireless` 这类原有标签，文件里能看出是哪一层的。
     * 写文件失败只往 logcat 记一次，不抛异常——诊断日志不能影响投屏。
     */
    fun log(tag: String, message: String) {
        if (!enabled) return
        val text = versionPrefix + message
        Log.i(tag, text)
        writeLine(tag, text)
    }

    /**
     * 只写文件，不再写 logcat。给平台层的 `DiagLog` 用：那边已经写过 logcat，这里再写一遍会重复一行。
     */
    fun append(tag: String, message: String) {
        if (!enabled) return
        writeLine(tag, versionPrefix + message)
    }

    /**
     * 不管「记录连接日志」开关都写一条（崩溃用）。开关关掉时照旧不做每帧日志、也不写 logcat，
     * 但崩溃一辈子只有一次，这条不留下就等于这个包白跑了。
     */
    fun appendAlways(tag: String, message: String) {
        writeLine(tag, versionPrefix + message)
    }

    /** 真正落到文件的那一步。 */
    private fun writeLine(tag: String, message: String) {
        val target = synchronized(lock) { file } ?: return
        try {
            synchronized(lock) {
                // 时间格式化必须在这个锁里：SimpleDateFormat 不是线程安全的，协议、音频、焦点、界面几个线程
                // 共用同一个 timeFormat，在锁外 format 会把秒数挤成三位（实车日志里出现过 18:22:021、19:55:015）。
                val line = "${timeFormat.format(Date())} $tag/$message\n"
                if (target.length() + line.length > MAX_BYTES) trim(target)
                // 复用同一个输出流：以前每行都 appendText（开文件 → 写 → 关），投屏时每秒几十上百行，
                // 全在协议线程上同步做，光是开关文件就把协议线程拖慢，画面跟着卡、声音也跟着断。
                val writer = writerFor(target)
                writer.append(line)
                // 每行都 flush：车机上随时可能被拔线或被杀，缓冲在内存里的日志会丢。
                // 一次 write 到页缓存，代价远小于一次 open/close。
                writer.flush()
            }
        } catch (e: RuntimeException) {
            // 持锁关：否则可能把另一个线程刚在锁内 writerFor() 开好的流关掉，或者两边同时 close 同一个流。
            synchronized(lock) { closeWriter() }
            Log.w(TAG, "写诊断日志失败：${e.javaClass.simpleName}")
        } catch (e: IOException) {
            synchronized(lock) { closeWriter() }
            Log.w(TAG, "写诊断日志失败：${e.javaClass.simpleName}")
        }
    }

    /** 当前日志文件的输出流；文件换了或还没开时新建。调用方必须持有 [lock]。 */
    private fun writerFor(target: File): BufferedWriter {
        val current = pending
        if (current != null && pendingFile == target) return current
        closeWriter()
        val writer = BufferedWriter(OutputStreamWriter(FileOutputStream(target, true), Charsets.UTF_8))
        pending = writer
        pendingFile = target
        return writer
    }

    /** 关掉复用的输出流。调用方必须持有 [lock]。 */
    private fun closeWriter() {
        try {
            pending?.close()
        } catch (e: IOException) {
            // 关不掉也没别的办法，下次会重新开。
        } catch (e: RuntimeException) {
            // 同上。
        }
        pending = null
        pendingFile = null
    }

    /** 清空日志（设置页「清空日志」用）。 */
    fun clear() {
        val target = synchronized(lock) { file } ?: return
        try {
            synchronized(lock) {
                // 先关掉复用的流再删文件，否则删掉的只是目录项，旧流还占着句柄。
                closeWriter()
                target.delete()
            }
        } catch (e: RuntimeException) {
            Log.w(TAG, "清空诊断日志失败：${e.javaClass.simpleName}")
        }
    }

    /** 读出全部内容；没有日志时返回提示文字。 */
    fun read(): String {
        val target = synchronized(lock) { file } ?: return "没有可用的日志文件"
        return try {
            if (!target.exists()) "日志还是空的（这次启动后还没有连接过）" else target.readText(Charsets.UTF_8)
        } catch (e: RuntimeException) {
            "读日志失败：${e.javaClass.simpleName}"
        } catch (e: IOException) {
            "读日志失败：${e.javaClass.simpleName}"
        }
    }

    /** 日志全文；没有日志时是空串。导出、分享都从这里取，复制而不是移动，导完日志继续写。 */
    fun snapshot(): String {
        val target = synchronized(lock) { file } ?: return ""
        return try {
            if (target.exists()) target.readText(Charsets.UTF_8) else ""
        } catch (e: IOException) {
            ""
        } catch (e: RuntimeException) {
            ""
        }
    }

    /**
     * 超过上限时只留最后 [KEEP_BYTES] 字节，从下一行开头算起（避免第一行只剩半截时间戳）。
     * 以前是整个文件删掉重来，一次会丢光历史日志。
     */
    private fun trim(target: File) {
        // 复用的输出流还指着这个文件，直接重写会让它后面的写入落到旧位置。先关掉，写完再按需重开。
        closeWriter()
        val all = target.readBytes()
        if (all.size <= KEEP_BYTES) return
        var start = all.size - KEEP_BYTES.toInt()
        // 往后找到第一个换行，从下一行开头留下。
        while (start < all.size && all[start] != '\n'.code.toByte()) start++
        if (start < all.size) start++
        target.writeBytes(all.copyOfRange(start, all.size))
    }
}
