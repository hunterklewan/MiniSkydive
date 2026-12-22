package ai.miniskydive.app.service

import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import ai.miniskydive.app.brain.ActionCommand
import ai.miniskydive.app.brain.CoordinateMapper
import ai.miniskydive.app.brain.ScreenSnapshot
import rikka.shizuku.Shizuku
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Optional ADB-shell backend via Shizuku. When the user authorizes Shizuku we can take screenshots
 * and inject taps/swipes/text without the accessibility service; callers fall back to
 * MiniSkydiveAccessibilityService whenever Shizuku is unavailable or a verb is unsupported.
 */
object ShizukuShell {
    private val frameSeq = AtomicInteger(0)

    data class ShellResult(val code: Int, val stdout: ByteArray, val stderr: String) {
        val outText: String get() = String(stdout, Charsets.UTF_8)
    }

    fun isServiceRunning(): Boolean =
        runCatching { Shizuku.pingBinder() }.getOrDefault(false)

    fun isAuthorized(): Boolean = runCatching {
        Shizuku.pingBinder() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    /** Requests Shizuku permission from the foreground activity. Returns false when unavailable. */
    fun requestPermission(requestCode: Int): Boolean = runCatching {
        if (!Shizuku.pingBinder()) return false
        if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) return false
        Shizuku.requestPermission(requestCode)
        true
    }.getOrDefault(false)

    private val newProcessMethod by lazy {
        Shizuku::class.java.getDeclaredMethod(
            "newProcess",
            emptyArray<String>().javaClass,
            emptyArray<String>().javaClass,
            String::class.java,
        ).apply { isAccessible = true }
    }

    private fun startShellProcess(command: String): Process {
        // Shizuku API 13.1.5 keeps newProcess() private (removed in API 14); reflection calls it
        // without enabling minification/obfuscation in this app.
        return newProcessMethod.invoke(
            null,
            arrayOf("/system/bin/sh", "-c", command),
            null,
            null,
        ) as Process
    }

    fun exec(command: String, timeoutMs: Long = 6_000L): ShellResult? = runCatching {
        if (!isAuthorized()) return null
        val process = startShellProcess(command)
        val stdoutRef = AtomicReference(ByteArray(0))
        val stderrRef = AtomicReference("")
        val outReader = thread(isDaemon = true, name = "shizuku-out") {
            stdoutRef.set(process.inputStream.use { it.readBytes() })
        }
        val errReader = thread(isDaemon = true, name = "shizuku-err") {
            stderrRef.set(process.errorStream.bufferedReader().use { it.readText().take(600) })
        }
        if (!process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
            process.destroy()
            return null
        }
        outReader.join(1_000L)
        errReader.join(1_000L)
        ShellResult(process.exitValue(), stdoutRef.get(), stderrRef.get())
    }.getOrNull()

    /**
     * Enable this app's AccessibilityService through privileged shell settings, matching how the
     * user would toggle it in Settings. Returns true only when the service was already or is now
     * present in enabled_accessibility_services and accessibility_enabled is 1.
     */
    fun enableAccessibilityService(component: String): Boolean {
        if (component.isBlank() || !isAuthorized()) return false
        val current = exec("settings get secure enabled_accessibility_services")?.outText?.trim().orEmpty()
        val existing = if (current.isBlank() || current == "null") {
            emptyList()
        } else {
            current.split(':').map { it.trim() }.filter { it.isNotEmpty() }
        }
        val lower = component.lowercase()
        val merged = if (existing.any { it.lowercase() == lower }) existing else existing + component
        val putServices = exec("settings put secure enabled_accessibility_services ${shQuote(merged.joinToString(":"))}")
        val putEnabled = exec("settings put secure accessibility_enabled 1")
        if (putServices?.code != 0 || putEnabled?.code != 0) return false
        val verify = exec("settings get secure enabled_accessibility_services")?.outText.orEmpty()
        return verify.split(':').any { it.trim().equals(component, ignoreCase = true) }
    }

    private fun shQuote(raw: String): String = "'" + raw.replace("'", "'\\''") + "'"

    private fun physicalSize(snapshot: ScreenSnapshot?): Pair<Int, Int> {
        if (snapshot != null && snapshot.physWidth > 0 && snapshot.physHeight > 0) {
            return snapshot.physWidth to snapshot.physHeight
        }
        val out = exec("wm size")?.outText.orEmpty()
        val override = Regex("Override size:\\s*(\\d+)x(\\d+)").find(out)
        val normal = Regex("Physical size:\\s*(\\d+)x(\\d+)").find(out)
        val m = override ?: normal
        if (m != null) {
            return (m.groupValues[1].toIntOrNull() ?: 1080) to (m.groupValues[2].toIntOrNull() ?: 2400)
        }
        return 1080 to 2400
    }

    fun captureScreenSnapshot(maxEdge: Int = 1280, jpegQuality: Int = 62): ScreenSnapshot? {
        val res = exec("screencap -p", timeoutMs = 8_000L) ?: return null
        if (res.code != 0 || res.stdout.isEmpty()) return null
        val rawBitmap = BitmapFactory.decodeByteArray(res.stdout, 0, res.stdout.size) ?: return null
        return try {
            val physW = rawBitmap.width
            val physH = rawBitmap.height
            val longest = max(physW, physH)
            val scaled = if (longest > maxEdge) {
                val ratio = maxEdge.toFloat() / longest.toFloat()
                val sw = (physW * ratio).roundToInt().coerceAtLeast(2)
                val sh = (physH * ratio).roundToInt().coerceAtLeast(2)
                Bitmap.createScaledBitmap(rawBitmap, sw, sh, true).also {
                    if (it !== rawBitmap) rawBitmap.recycle()
                }
            } else {
                rawBitmap
            }
            val out = ByteArrayOutputStream(96 * 1024)
            scaled.compress(Bitmap.CompressFormat.JPEG, jpegQuality, out)
            val w = scaled.width
            val h = scaled.height
            scaled.recycle()
            ScreenSnapshot(
                jpegBytes = out.toByteArray(),
                width = w,
                height = h,
                physWidth = physW,
                physHeight = physH,
                seq = frameSeq.incrementAndGet(),
            )
        } catch (_: Exception) {
            rawBitmap.recycle()
            null
        }
    }

    suspend fun executeAction(
        cmd: ActionCommand,
        snapshot: ScreenSnapshot?,
        onTouchFeedback: ((Float, Float) -> Unit)? = null,
    ): Boolean {
        val (physW, physH) = physicalSize(snapshot)
        val frameW = snapshot?.width ?: physW
        val frameH = snapshot?.height ?: physH
        val command = when (cmd.verb) {
            "click", "move" -> {
                val (px, py) = CoordinateMapper.toPhysical(cmd.x, cmd.y, frameW, frameH, physW, physH)
                onTouchFeedback?.invoke(px, py)
                "input tap ${px.roundToInt()} ${py.roundToInt()}"
            }
            "double_click" -> {
                val (px, py) = CoordinateMapper.toPhysical(cmd.x, cmd.y, frameW, frameH, physW, physH)
                onTouchFeedback?.invoke(px, py)
                val x = px.roundToInt()
                val y = py.roundToInt()
                "input tap $x $y; sleep 0.09; input tap $x $y"
            }
            "right_click" -> {
                val (px, py) = CoordinateMapper.toPhysical(cmd.x, cmd.y, frameW, frameH, physW, physH)
                onTouchFeedback?.invoke(px, py)
                val x = px.roundToInt()
                val y = py.roundToInt()
                "input swipe $x $y $x $y 650"
            }
            "drag" -> {
                val (x1, y1) = CoordinateMapper.toPhysical(cmd.x, cmd.y, frameW, frameH, physW, physH)
                val (x2, y2) = CoordinateMapper.toPhysical(cmd.x2, cmd.y2, frameW, frameH, physW, physH)
                onTouchFeedback?.invoke(x1, y1)
                "input swipe ${x1.roundToInt()} ${y1.roundToInt()} ${x2.roundToInt()} ${y2.roundToInt()} 280"
            }
            "scroll" -> {
                val (ax, ay) = CoordinateMapper.toPhysical(cmd.x, cmd.y, frameW, frameH, physW, physH)
                val vec = CoordinateMapper.computeNaturalScrollSwipe(ax, ay, cmd.dx, cmd.dy, physW, physH)
                "input swipe ${vec.startX.roundToInt()} ${vec.startY.roundToInt()} ${vec.endX.roundToInt()} ${vec.endY.roundToInt()} ${vec.durationMs}"
            }
            "type" -> {
                val text = cmd.text
                if (text.any { it.code > 0x7F }) return false
                "input text ${shQuote(text.replace(" ", "%s"))}"
            }
            "press" -> {
                val code = cmd.keys.firstOrNull()?.lowercase()?.let { key ->
                    when (key) {
                        "back" -> 4
                        "home" -> 3
                        "recent", "recents" -> 187
                        "enter" -> 66
                        "notifications" -> 83
                        else -> null
                    }
                } ?: return false
                "input keyevent $code"
            }
            "open_url" -> {
                var url = cmd.text.trim().trim('"', '\'')
                if (url.isEmpty()) return false
                if (!url.contains("://")) url = "https://$url"
                "am start -a android.intent.action.VIEW -d ${shQuote(url)}"
            }
            else -> return false
        }
        val res = exec(command) ?: return false
        return res.code == 0
    }
}
