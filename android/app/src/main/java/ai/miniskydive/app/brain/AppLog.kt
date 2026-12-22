package ai.miniskydive.app.brain

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Lightweight persistent diagnostics log shown on the settings screen.
 * Keeps the last ~48 KB in app-private storage so errors survive after the
 * floating bubble disappears.
 */
object AppLog {
    private const val FILE_NAME = "miniskydive.log"
    private const val MAX_FILE_BYTES = 48_000L
    private const val MAX_LINES = 160
    private val lock = Any()
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    @Volatile
    private var appContext: Context? = null

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    fun log(tag: String, message: String) {
        val clean = message.replace('\n', ' ').replace('\r', ' ').take(600)
        val line = "${timestamp()} [$tag] $clean"
        if (clean.isNotBlank()) {
            runCatching { Log.i("MiniSkydive", line) }
        }
        synchronized(lock) {
            val ctx = appContext ?: return
            runCatching {
                val file = File(ctx.filesDir, FILE_NAME)
                if (file.exists() && file.length() > MAX_FILE_BYTES) {
                    val kept = file.readLines().takeLast(MAX_LINES / 2)
                    file.writeText(kept.joinToString("\n") + "\n")
                }
                file.appendText(line + "\n")
            }
        }
    }

    fun recent(maxLines: Int = 80): String = synchronized(lock) {
        val ctx = appContext
            ?: return "ยังไม่มีบันทึก (ยังไม่ได้เริ่มระบบ)"
        runCatching {
            val file = File(ctx.filesDir, FILE_NAME)
            if (!file.exists()) return "ยังไม่มีบันทึก — กดเริ่มผู้ช่วยแล้วลองใช้งานอีกครั้ง"
            val lines = file.readLines().takeLast(maxLines)
            if (lines.isEmpty()) "ยังไม่มีบันทึก" else lines.joinToString("\n")
        }.getOrElse { "อ่านบันทึกไม่สำเร็จ: ${it.message}" }
    }

    fun clear() {
        synchronized(lock) {
            val ctx = appContext ?: return
            runCatching { File(ctx.filesDir, FILE_NAME).writeText("") }
        }
    }

    private fun timestamp(): String = synchronized(timeFmt) { timeFmt.format(Date()) }
}
