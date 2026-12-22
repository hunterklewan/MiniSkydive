package ai.miniskydive.app.brain

import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Google Gemini Live (BidiGenerateContent) transport over a single WebSocket turn.
 *
 * The conversation is fed as standard Chat Completions style messages built by ConversationMemory,
 * converted into Gemini `contents` (text + inlineData images). Server-side context window
 * compression and session resumption are enabled in the setup frame; the client-side 50k token
 * rolling memory lives in ConversationMemory.
 */
class GeminiLiveClient(
    private val httpClient: OkHttpClient = OpenAICompatibleClient.defaultHttpClient(),
) : LlmTransport {

    private val activeSocket = AtomicReference<WebSocket?>(null)
    private val activeResult = AtomicReference<CompletableFuture<String>?>(null)
    private val activeHttpCall = AtomicReference<Call?>(null)

    override fun cancelActiveCall() {
        activeResult.getAndSet(null)?.completeExceptionally(IOException("Cancelled"))
        activeHttpCall.getAndSet(null)?.cancel()
        activeSocket.getAndSet(null)?.close(1000, "cancelled")
    }

    override fun streamFastAction(
        settings: AgentSettings,
        messages: JSONArray,
        onTokenChunk: (String) -> Unit,
    ): String = runTurnWithFallback(settings, messages, onTokenChunk)

    override fun reflectLowThinking(
        settings: AgentSettings,
        messages: JSONArray,
    ): ReflectionDecision {
        val raw = runTurnWithFallback(settings, messages) {}
        return OpenAICompatibleClient.parseReflectionJson(raw)
    }

    /**
     * Native-audio Live models (gemini-4-live, gemini-live-1, *-native-audio-*) reject TEXT
     * responseModalities. If a model still reports a modality mismatch, retry once with AUDIO
     * output plus output transcription and read the transcript as text.
     */
    private fun runTurnWithFallback(
        settings: AgentSettings,
        messages: JSONArray,
        onTokenChunk: (String) -> Unit,
    ): String {
        return try {
            runTurn(settings, messages, onTokenChunk, forceAudioOutput = false)
        } catch (e: IOException) {
            if (!isResponseModalityError(e.message)) throw e
            runTurn(settings, messages, onTokenChunk, forceAudioOutput = true)
        }
    }

    override fun transcribeWav(
        settings: AgentSettings,
        pcm16le: ByteArray,
        sampleRate: Int,
    ): String {
        val endpoint = AppPreferences.sanitizeAsciiField(settings.asrEndpoint)
        return if (settings.asrMode == "gemini" || endpoint.isBlank()) {
            transcribeWithGeminiApi(settings, pcm16le, sampleRate)
        } else {
            OpenAICompatibleClient(httpClient).transcribeWav(settings, pcm16le, sampleRate)
        }
    }

    /**
     * Thai-capable ASR using the same Google AI Studio / Gemini API key as Gemini Live.
     * Sends a short 16 kHz WAV segment to generateContent with an audio inlineData part and
     * asks for a verbatim transcript. Works with any Gemini model that accepts audio input.
     */
    internal fun transcribeWithGeminiApi(
        settings: AgentSettings,
        pcm16le: ByteArray,
        sampleRate: Int,
    ): String {
        val key = AppPreferences.sanitizeAsciiField(settings.llmApiKey)
        if (key.isBlank()) throw IOException("Gemini ASR requires an API Key (fill the Gemini API Key in MiniSkydive)")
        var model = AppPreferences.sanitizeAsciiField(settings.asrModel).removePrefix("models/")
        if (model.isBlank() || model.startsWith("FunAudioLLM/") || model.equals("SenseVoiceSmall", true) || model.equals("whisper-1", true)) {
            model = DEFAULT_ASR_MODEL
        }
        val wav = OpenAICompatibleClient.buildWavBytes(pcm16le, sampleRate, 1)
        val audioB64 = Base64.getEncoder().encodeToString(wav)
        val generationConfig = JSONObject()
            .put("temperature", 0.0)
            .put("maxOutputTokens", 256)
        GeminiModelCatalog.thinkingConfig(model, "minimal")?.let {
            generationConfig.put("thinkingConfig", it)
        }
        val payload = JSONObject()
            .put("contents", JSONArray().put(JSONObject()
                .put("role", "user")
                .put("parts", JSONArray()
                    .put(JSONObject().put("text", "Transcribe the spoken audio verbatim in its original language (Thai or English). Return only the transcript text, with no quotes, markdown or explanations."))
                    .put(JSONObject().put("inlineData", JSONObject()
                        .put("mimeType", "audio/wav")
                        .put("data", audioB64))))))
            .put("generationConfig", generationConfig)
        val url = "$GEMINI_API_BASE/$model:generateContent?key=$key"
        val request = Request.Builder()
            .url(url)
            .header("Content-Type", "application/json")
            .post(payload.toString().toRequestBody(JSON_MEDIA))
            .build()
        val call = httpClient.newCall(request)
        activeHttpCall.set(call)
        try {
            call.execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    val msg = OpenAICompatibleClient.formatHttpError(resp.code, raw)
                    throw IOException("Gemini ASR $msg")
                }
                val text = parseGeminiTranscriptionResponse(raw)
                if (text.isBlank()) throw IOException("Gemini ASR returned empty transcript")
                return text
            }
        } finally {
            activeHttpCall.compareAndSet(call, null)
        }
    }

    private fun runTurn(
        settings: AgentSettings,
        messages: JSONArray,
        onTokenChunk: (String) -> Unit,
        forceAudioOutput: Boolean,
    ): String {
        val key = AppPreferences.sanitizeAsciiField(settings.llmApiKey)
        if (key.isBlank()) throw IOException("Gemini Live requires an API Key")
        val model = AppPreferences.sanitizeAsciiField(settings.llmModel)
            .ifBlank { DEFAULT_MODEL }
            .removePrefix("models/")
        val audioOutput = forceAudioOutput || modelNeedsAudioOutput(model)
        val setup = buildSetup(model, messages, audioOutput)
        val content = buildClientContent(messages)
        val future = CompletableFuture<String>()
        activeResult.set(future)
        val buffer = StringBuilder()
        val fallbackText = StringBuilder()
        val transcriptSeen = AtomicBoolean(false)
        val sentContent = AtomicBoolean(false)

        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send(setup.toString())
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                handleServerText(webSocket, text)
            }

            override fun onMessage(webSocket: WebSocket, bytes: okio.ByteString) {
                handleServerText(webSocket, bytes.utf8())
            }

            fun handleServerText(webSocket: WebSocket, text: String) {
                val json = try {
                    JSONObject(text)
                } catch (_: Exception) {
                    return
                }
                if (json.has("setupComplete")) {
                    if (sentContent.compareAndSet(false, true)) {
                        webSocket.send(content.toString())
                    }
                    return
                }
                if (json.has("error") && !json.isNull("error")) {
                    val err = json.optJSONObject("error")
                    val msg = err?.optString("message").orEmpty().ifBlank { json.optString("error") }
                    completeError(future, IOException("Gemini Live error: $msg"))
                    return
                }
                val server = json.optJSONObject("serverContent") ?: return
                val parts = server.optJSONObject("modelTurn")?.optJSONArray("parts")

                if (audioOutput) {
                    // Native-audio models emit AUDIO only. Their words arrive via
                    // outputTranscription (same text as the synthesized audio).
                    val transcript = server.optJSONObject("outputTranscription")
                        ?: server.optJSONObject("output_transcription")
                    val transcriptPiece = transcript?.optString("text", "").orEmpty()
                    if (transcriptPiece.isNotEmpty()) {
                        transcriptSeen.set(true)
                        buffer.append(transcriptPiece)
                        onTokenChunk(transcriptPiece)
                    }
                    if (parts != null && !transcriptSeen.get()) {
                        // Defensive fallback for servers/models that place text directly in modelTurn.
                        for (i in 0 until parts.length()) {
                            val part = parts.optJSONObject(i) ?: continue
                            if (part.optBoolean("thought", false)) continue
                            val piece = part.optString("text", "")
                            if (piece.isNotEmpty()) fallbackText.append(piece)
                        }
                    }
                    if (server.optBoolean("turnComplete", false)) {
                        if (buffer.isEmpty() && fallbackText.isNotEmpty()) {
                            val fallback = fallbackText.toString()
                            buffer.append(fallback)
                            onTokenChunk(fallback)
                        }
                        future.complete(buffer.toString())
                    }
                    return
                }

                if (parts != null) {
                    for (i in 0 until parts.length()) {
                        val part = parts.optJSONObject(i) ?: continue
                        if (part.optBoolean("thought", false)) continue
                        val piece = part.optString("text", "")
                        if (piece.isNotEmpty()) {
                            buffer.append(piece)
                            onTokenChunk(piece)
                        }
                    }
                }
                if (server.optBoolean("turnComplete", false)) {
                    future.complete(buffer.toString())
                }
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
                if (!future.isDone) {
                    if (buffer.isNotEmpty()) future.complete(buffer.toString())
                    else completeError(future, IOException("Gemini Live closed: ${reason.ifBlank { "code $code" }}"))
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (!future.isDone) {
                    if (buffer.isNotEmpty()) future.complete(buffer.toString())
                    else completeError(future, IOException("Gemini Live closed: ${reason.ifBlank { "code $code" }}"))
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val detail = response?.let { " (HTTP ${it.code})" }.orEmpty()
                completeError(future, IOException("Gemini Live connection failed$detail: ${t.message ?: t.javaClass.simpleName}"))
            }
        }

        val client = httpClient.newBuilder()
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .build()
        val url = "$WS_ENDPOINT?key=$key"
        val socket = client.newWebSocket(Request.Builder().url(url).build(), listener)
        activeSocket.set(socket)
        if (future.isDone) socket.cancel()

        return try {
            future.get(RESPONSE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        } catch (e: java.util.concurrent.TimeoutException) {
            socket.cancel()
            throw IOException("Gemini Live timed out after ${RESPONSE_TIMEOUT_SECONDS}s")
        } catch (e: java.util.concurrent.ExecutionException) {
            val cause = e.cause
            throw if (cause is IOException) cause else IOException(cause?.message ?: "Gemini Live failed")
        } catch (e: InterruptedException) {
            socket.cancel()
            Thread.currentThread().interrupt()
            throw IOException("Gemini Live interrupted")
        } finally {
            activeSocket.compareAndSet(socket, null)
            activeResult.compareAndSet(future, null)
            socket.close(1000, "done")
        }
    }

    private fun completeError(future: CompletableFuture<String>, e: IOException) {
        if (!future.isDone) future.completeExceptionally(e)
    }

    internal fun buildSetup(
        model: String,
        messages: JSONArray,
        audioOutput: Boolean = modelNeedsAudioOutput(model),
    ): JSONObject {
        val generationConfig = JSONObject()
            .put("responseModalities", JSONArray().put(if (audioOutput) "AUDIO" else "TEXT"))
            .put("temperature", 0.2)
        val setup = JSONObject()
            .put("model", "models/$model")
            .put("generationConfig", generationConfig)
            .put("contextWindowCompression", JSONObject()
                .put("slidingWindow", JSONObject()))
            .put("sessionResumption", JSONObject())
        if (audioOutput) {
            // Native-audio models return audio only; ask for the text transcript we need as agent output.
            setup.put("outputAudioTranscription", JSONObject())
        }

        val system = systemInstruction(messages)
        if (system.isNotBlank()) {
            setup.put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", system))))
        }
        return JSONObject().put("setup", setup)
    }

    internal fun buildClientContent(messages: JSONArray): JSONObject {
        val turns = contents(messages)
        return JSONObject().put("clientContent", JSONObject()
            .put("turns", turns)
            .put("turnComplete", true))
    }

    private fun systemInstruction(messages: JSONArray): String {
        val out = StringBuilder()
        for (i in 0 until messages.length()) {
            val m = messages.optJSONObject(i) ?: continue
            if (m.optString("role") != "system") continue
            when (val content = m.opt("content")) {
                is String -> out.append(content)
                is JSONArray -> {
                    for (j in 0 until content.length()) {
                        val t = content.optJSONObject(j)?.optString("text", "").orEmpty()
                        if (t.isNotEmpty()) out.append(t)
                    }
                }
            }
        }
        return out.toString()
    }

    internal fun contents(messages: JSONArray): JSONArray {
        val out = JSONArray()
        var lastRole = ""
        var lastParts: JSONArray? = null
        for (i in 0 until messages.length()) {
            val m = messages.optJSONObject(i) ?: continue
            val role = m.optString("role")
            if (role == "system") continue
            val parts = JSONArray()
            when (val content = m.opt("content")) {
                is String -> parts.put(JSONObject().put("text", content))
                is JSONArray -> {
                    for (j in 0 until content.length()) {
                        val p = content.optJSONObject(j) ?: continue
                        when (p.optString("type")) {
                            "text" -> parts.put(JSONObject().put("text", p.optString("text", "")))
                            "image_url" -> {
                                val url = p.optJSONObject("image_url")?.optString("url", "").orEmpty()
                                val inline = dataUrlToInlineData(url) ?: continue
                                parts.put(JSONObject().put("inlineData", inline))
                            }
                        }
                    }
                }
            }
            if (parts.length() == 0) continue
            val geminiRole = if (role == "assistant") "model" else "user"
            // Gemini Live requires alternating roles strictly enough that merging adjacent
            // same-role messages is safer than sending consecutive user/model contents.
            if (geminiRole == lastRole && lastParts != null) {
                for (k in 0 until parts.length()) lastParts.put(parts.get(k))
            } else {
                lastParts = parts
                lastRole = geminiRole
                out.put(JSONObject().put("role", geminiRole).put("parts", parts))
            }
        }
        return out
    }

    private fun dataUrlToInlineData(url: String): JSONObject? {
        val marker = "base64,"
        val idx = url.indexOf(marker)
        if (!url.startsWith("data:") || idx < 0) return null
        val mime = url.substringAfter("data:").substringBefore(";").ifBlank { "image/jpeg" }
        val data = url.substring(idx + marker.length)
        if (data.isEmpty()) return null
        return JSONObject().put("mimeType", mime).put("data", data)
    }

    companion object {
        const val DEFAULT_MODEL = "gemini-4-live"
        const val DEFAULT_ASR_MODEL = GeminiModelCatalog.DEFAULT_ASR_MODEL
        const val GEMINI_API_BASE = "https://generativelanguage.googleapis.com/v1beta/models"
        const val WS_ENDPOINT =
            "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
        private const val RESPONSE_TIMEOUT_SECONDS = 65L
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

        internal fun parseGeminiTranscriptionResponse(raw: String): String {
            return try {
                val root = JSONObject(raw)
                val candidates = root.optJSONArray("candidates") ?: return ""
                val parts = candidates.optJSONObject(0)
                    ?.optJSONObject("content")
                    ?.optJSONArray("parts") ?: return ""
                val sb = StringBuilder()
                for (i in 0 until parts.length()) {
                    val p = parts.optJSONObject(i) ?: continue
                    if (p.optBoolean("thought", false)) continue
                    val t = p.optString("text", "")
                    if (t.isNotEmpty()) sb.append(t)
                }
                sb.toString().trim().trim('"').trim()
            } catch (_: Exception) {
                ""
            }
        }

        internal fun modelNeedsAudioOutput(model: String): Boolean {
            val m = model.lowercase().removePrefix("models/")
            return m.startsWith("gemini-4") || m.startsWith("gemini-live") || m.contains("native-audio")
        }

        internal fun isResponseModalityError(message: String?): Boolean {
            val m = message?.lowercase() ?: return false
            return m.contains("response modalit") ||
                m.contains("response_modalities") ||
                (m.contains("modalit") && m.contains("not supported"))
        }
    }
}

/** Routes each turn to the Gemini Worker API, Gemini Live or the OpenAI-compatible HTTP client. */
class RoutingLlmTransport(
    private val openAi: OpenAICompatibleClient = OpenAICompatibleClient(),
    private val gemini: GeminiLiveClient = GeminiLiveClient(),
    private val geminiWorker: GeminiApiClient = GeminiApiClient(),
) : LlmTransport {
    private fun isGeminiMode(settings: AgentSettings): Boolean =
        AppPreferences.normalizeLlmMode(settings.llmMode) == "gemini_live"

    override fun streamFastAction(
        settings: AgentSettings,
        messages: JSONArray,
        onTokenChunk: (String) -> Unit,
    ): String =
        if (isGeminiMode(settings)) {
            geminiWorker.streamFastAction(settings, messages, onTokenChunk)
        } else {
            openAi.streamFastAction(settings, messages, onTokenChunk)
        }

    override fun reflectLowThinking(
        settings: AgentSettings,
        messages: JSONArray,
    ): ReflectionDecision =
        if (isGeminiMode(settings)) {
            geminiWorker.reflectLowThinking(settings, messages)
        } else {
            openAi.reflectLowThinking(settings, messages)
        }

    override fun transcribeWav(
        settings: AgentSettings,
        pcm16le: ByteArray,
        sampleRate: Int,
    ): String {
        if (settings.asrMode == "gemini") {
            return gemini.transcribeWav(settings, pcm16le, sampleRate)
        }
        return openAi.transcribeWav(settings, pcm16le, sampleRate)
    }

    override fun cancelActiveCall() {
        openAi.cancelActiveCall()
        gemini.cancelActiveCall()
        geminiWorker.cancelActiveCall()
    }
}
