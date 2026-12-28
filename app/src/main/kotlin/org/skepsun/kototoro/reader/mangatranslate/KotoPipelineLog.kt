package org.skepsun.kototoro.reader.mangatranslate

import android.content.Context
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * r94: the translation trail, on disk, so it survives the process being killed.
 *
 * The trail used to live in memory only, and a crash wiped exactly the lines we needed. Every
 * line [TranslateStore] records is appended here as well, a line is written at the start and the
 * end of each stage, and an uncaught exception is appended with its stack before the process
 * goes. The file is capped and rotated, and it is included in the log the user copies.
 */
internal object KotoPipelineLog {

    private const val FILE_NAME = "koto-pipeline.log"
    private const val OLD_FILE_NAME = "koto-pipeline.old.log"
    private const val MAX_BYTES = 512 * 1024L

    @Volatile
    private var logFile: File? = null

    @Volatile
    private var handlerInstalled = false

    private val stamp = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)
    private val lock = Any()

    /** Called once, as early as the translation service starts. Safe to call again. */
    fun install(context: Context) {
        if (logFile == null) {
            logFile = File(context.applicationContext.filesDir, FILE_NAME)
        }
        if (handlerInstalled) return
        synchronized(lock) {
            if (handlerInstalled) return
            handlerInstalled = true
            val previous = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { thread, error ->
                append("CRASH thread=${thread.name} ${error.javaClass.name}: ${error.message}")
                append(error.stackTraceToString())
                previous?.uncaughtException(thread, error)
            }
            append("---- log installed ----")
        }
    }

    fun append(line: String) {
        val file = logFile ?: return
        synchronized(lock) {
            runCatching {
                if (file.length() > MAX_BYTES) {
                    val old = File(file.parentFile, OLD_FILE_NAME)
                    old.delete()
                    file.renameTo(old)
                }
                file.appendText("${stamp.format(Date())} $line\n")
            }
        }
    }

    /** The whole file, oldest first, for the copy button. */
    fun read(): String {
        val file = logFile ?: return ""
        return runCatching { if (file.isFile) file.readText() else "" }.getOrDefault("")
    }

    fun clear() {
        val file = logFile ?: return
        synchronized(lock) {
            runCatching { file.delete() }
        }
    }
}
