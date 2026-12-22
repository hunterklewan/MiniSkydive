package ai.miniskydive.app.service

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.SystemClock
import ai.miniskydive.app.brain.AppLog
import kotlin.math.max

/**
 * Small streaming PCM16 mono player for Gemini Live native-audio replies.
 * All [AudioTrack] calls are guarded by [lock]; [finish] drains the queued audio before release.
 */
class LiveAudioPlayer {
    private val lock = Any()
    private var track: AudioTrack? = null
    private var sampleRate: Int = 0
    private var totalFramesWritten: Long = 0
    @Volatile
    private var stopped: Boolean = false

    fun start(rate: Int) {
        synchronized(lock) {
            if (stopped) return
            if (track != null && sampleRate == rate) return
            releaseLocked()
            sampleRate = rate.coerceIn(8_000, 96_000)
            totalFramesWritten = 0
            val minBuf = AudioTrack.getMinBufferSize(
                sampleRate,
                AudioFormat.CHANNEL_OUT_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
            )
            if (minBuf <= 0) throw IllegalStateException("AudioTrack unavailable (minBuf=$minBuf)")
            // Keep ~200 ms queued so writes pace playback without a large interrupt delay.
            val targetBuf = max(minBuf, sampleRate / 5 * 2)
            val t = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(targetBuf)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            try {
                t.play()
            } catch (e: Exception) {
                runCatching { t.release() }
                throw e
            }
            track = t
        }
    }

    /** Writes one PCM16 mono chunk; blocks at most about one buffer (~200 ms). */
    fun write(pcm16le: ByteArray): Boolean {
        if (pcm16le.isEmpty()) return true
        synchronized(lock) {
            if (stopped) return false
            val t = track ?: return false
            var offset = 0
            while (offset < pcm16le.size) {
                if (stopped || track !== t) return false
                val written = t.write(pcm16le, offset, pcm16le.size - offset, AudioTrack.WRITE_BLOCKING)
                if (written <= 0) return false
                offset += written
                totalFramesWritten += written / 2
            }
            return true
        }
    }

    /** Waits for the AudioTrack buffer to finish playing, then releases it. */
    fun finish() {
        val t: AudioTrack
        val frames: Long
        val rate: Int
        synchronized(lock) {
            if (stopped) {
                releaseLocked()
                return
            }
            t = track ?: run {
                stopped = true
                return
            }
            frames = totalFramesWritten
            rate = sampleRate.coerceAtLeast(1)
        }
        val durationMs = frames * 1000L / rate
        val deadline = SystemClock.uptimeMillis() + durationMs + 3_000L
        while (!stopped && SystemClock.uptimeMillis() < deadline) {
            val head = synchronized(lock) {
                if (stopped || track !== t) return@synchronized -1L
                t.playbackHeadPosition.toLong() and 0xFFFF_FFFFL
            }
            if (head < 0 || head >= frames) break
            try {
                Thread.sleep(20)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
        }
        synchronized(lock) {
            stopped = true
            if (track === t) releaseLocked()
        }
        AppLog.log("VoiceLive", "audio drained frames=$frames at ${rate}Hz")
    }

    /** Immediately stops playback and discards queued audio. Safe to call repeatedly. */
    fun stop() {
        synchronized(lock) {
            stopped = true
            releaseLocked()
        }
    }

    private fun releaseLocked() {
        val t = track
        track = null
        sampleRate = 0
        totalFramesWritten = 0
        if (t != null) {
            runCatching {
                if (t.playState == AudioTrack.PLAYSTATE_PLAYING) t.stop()
            }
            runCatching { t.flush() }
            runCatching { t.release() }
        }
    }
}
