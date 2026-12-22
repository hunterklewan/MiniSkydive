package ai.miniskydive.app.brain

import android.content.res.AssetManager
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineSenseVoiceModelConfig
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig

/**
 * Bundled zero-download offline speech detector & recognizers backed by pre-packaged APK assets:
 * - `models/silero_vad.onnx` (VAD for all modes)
 * - `models/typhoon/{encoder,decoder,joiner}.int8.onnx` + `tokens.txt` (Thai FastConformer transducer,
 *   Typhoon ASR Real-Time, CC BY 4.0)
 * - `models/sensevoice/model.int8.onnx` + `tokens.txt` (legacy multilingual SenseVoice-Small:
 *   Chinese / English / Japanese / Korean / Cantonese, no Thai)
 *
 * Recognizers are initialized lazily so only the selected offline model is loaded into memory.
 */
class LocalSpeechEngine(private val assets: AssetManager) {

    @Volatile
    private var vadInstance: Vad? = null

    @Volatile
    private var senseVoiceRecognizer: OfflineRecognizer? = null

    @Volatile
    private var thaiRecognizer: OfflineRecognizer? = null

    private val initLock = Any()
    private val vadLock = Any()
    private val asrLock = Any()

    /** Load only Silero VAD (used by network ASR modes that only need local voice activity detection). */
    fun ensureVadInitialized() {
        if (vadInstance != null) return
        synchronized(initLock) {
            if (vadInstance == null) initVadLocked()
        }
    }

    /**
     * Load Silero VAD plus the requested offline recognizer.
     * @param useThai true → embedded Typhoon Thai model; false → embedded SenseVoice multilingual model.
     */
    fun ensureInitialized(useThai: Boolean = true) {
        if (vadInstance != null) {
            val recognizerReady = if (useThai) thaiRecognizer != null else senseVoiceRecognizer != null
            if (recognizerReady) return
        }
        synchronized(initLock) {
            if (vadInstance == null) initVadLocked()
            if (useThai) {
                if (thaiRecognizer == null) {
                    val recognizer = buildThaiRecognizer()
                    synchronized(asrLock) {
                        if (thaiRecognizer == null) thaiRecognizer = recognizer else recognizer.release()
                    }
                }
            } else {
                if (senseVoiceRecognizer == null) {
                    val recognizer = buildSenseVoiceRecognizer()
                    synchronized(asrLock) {
                        if (senseVoiceRecognizer == null) senseVoiceRecognizer = recognizer else recognizer.release()
                    }
                }
            }
        }
    }

    private fun initVadLocked() {
        val silero = SileroVadModelConfig().apply {
            model = "models/silero_vad.onnx"
            threshold = 0.58f
            minSilenceDuration = 0.40f
            minSpeechDuration = 0.18f
            maxSpeechDuration = 8.0f
            windowSize = 512
        }
        val vadCfg = VadModelConfig().apply {
            sileroVadModelConfig = silero
            sampleRate = 16000
            numThreads = 1
            provider = "cpu"
            debug = false
        }
        synchronized(vadLock) {
            vadInstance = Vad(assets, vadCfg)
        }
    }

    private fun buildThaiRecognizer(): OfflineRecognizer {
        val transducer = OfflineTransducerModelConfig().apply {
            encoder = "models/typhoon/encoder.int8.onnx"
            decoder = "models/typhoon/decoder.int8.onnx"
            joiner = "models/typhoon/joiner.int8.onnx"
        }
        val modelCfg = OfflineModelConfig().apply {
            this.transducer = transducer
            tokens = "models/typhoon/tokens.txt"
            modelType = "nemo_transducer"
            numThreads = 4
            provider = "cpu"
            debug = false
        }
        val recCfg = OfflineRecognizerConfig().apply {
            modelConfig = modelCfg
        }
        return OfflineRecognizer(assets, recCfg)
    }

    private fun buildSenseVoiceRecognizer(): OfflineRecognizer {
        val sv = OfflineSenseVoiceModelConfig().apply {
            model = "models/sensevoice/model.int8.onnx"
            language = ""
            useInverseTextNormalization = true
        }
        val modelCfg = OfflineModelConfig().apply {
            senseVoice = sv
            tokens = "models/sensevoice/tokens.txt"
            numThreads = 3
            provider = "cpu"
            debug = false
        }
        val recCfg = OfflineRecognizerConfig().apply {
            modelConfig = modelCfg
        }
        return OfflineRecognizer(assets, recCfg)
    }

    fun resetVad() {
        synchronized(vadLock) {
            vadInstance?.reset()
            vadInstance?.clear()
        }
    }

    /**
     * Feed a 512-sample 16 kHz mono float window (`-1f..1f`) into local Silero VAD.
     * Returns `(inSpeech, completedSegments)`.
     */
    fun feedWindow(samples512: FloatArray): Pair<Boolean, List<FloatArray>> {
        ensureVadInitialized()
        synchronized(vadLock) {
            val vad = vadInstance ?: return (false to emptyList())
            vad.acceptWaveform(samples512)
            val speaking = vad.isSpeechDetected()
            if (vad.empty()) return (speaking to emptyList())
            val done = mutableListOf<FloatArray>()
            while (!vad.empty()) {
                val seg = vad.front()
                vad.pop()
                if (seg.samples.size >= 1600) {
                    done.add(seg.samples)
                }
            }
            return (speaking to done)
        }
    }

    /**
     * Decode a completed 16 kHz mono segment.
     * @param useThai true → embedded Typhoon Thai model; false → embedded SenseVoice multilingual model.
     */
    fun decodeFloatSamples(samples: FloatArray, sampleRate: Int = 16000, useThai: Boolean = true): String {
        if (samples.size < 1600) return ""
        ensureInitialized(useThai)
        synchronized(asrLock) {
            val rec = (if (useThai) thaiRecognizer else senseVoiceRecognizer) ?: return ""
            val stream = rec.createStream()
            val rawText = try {
                stream.acceptWaveform(samples, sampleRate)
                rec.decode(stream)
                rec.getResult(stream).text
            } finally {
                stream.release()
            }
            val cleaned = ThaiTranscriptNormalizer.normalize(rawText)
            return if (useThai) cleaned else rawText.trim()
        }
    }

    /** Whether the requested embedded model has been loaded. */
    fun isModelLoaded(useThai: Boolean): Boolean = if (useThai) thaiRecognizer != null else senseVoiceRecognizer != null

    fun close() {
        synchronized(vadLock) {
            try {
                vadInstance?.release()
            } catch (_: Exception) {
            }
            vadInstance = null
        }
        synchronized(asrLock) {
            try {
                senseVoiceRecognizer?.release()
            } catch (_: Exception) {
            }
            senseVoiceRecognizer = null
            try {
                thaiRecognizer?.release()
            } catch (_: Exception) {
            }
            thaiRecognizer = null
        }
    }
}
