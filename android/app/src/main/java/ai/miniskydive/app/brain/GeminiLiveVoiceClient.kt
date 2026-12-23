package ai.miniskydive.app.brain

import okhttp3.OkHttpClient
import okhttp3.Request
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
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Gemini Live (BidiGenerateContent) text-in / native-audio-out client used for spoken replies.
 *
 * One WebSocket session is kept alive and reused for short replies so we do not pay a new
 * setup roundtrip for every sentence. The server streams 16-bit PCM (typically 24 kHz mono)
 * in `serverContent.modelTurn.parts[].inlineData`; `outputTranscription` is collected as the
 * display/fallback transcript. The session is rotated after a number of turns or age, and is
 * closed automatically on goAway / errors so the next call reconnects cleanly.
 */
class GeminiLiveVoiceClient(
    private val httpClient: OkHttpClient = OpenAICompatibleClient.defaultHttpClient(),
) {
    data class VoiceAudioChunk(
        val pcm16le: ByteArray,
        val sampleRate: Int,
        val mimeType: String,
    )

    private data class VoiceTurn(
        val session: VoiceSession,
        val future: CompletableFuture<String>,
        val onAudioChunk: (VoiceAudioChunk) -> Unit,
        val onTranscript: (String) -> Unit,
        val transcript: StringBuilder = StringBuilder(),
        val fallbackText: StringBuilder = StringBuilder(),
        var transcriptSeen: Boolean = false,
        var audioBytes: Int = 0,
    )

    private inner class VoiceSession(
        val url: String,
        val model: String,
    ) {
        val socketRef = AtomicReference<WebSocket?>(null)
        val readyFuture = CompletableFuture<Unit>()
        val closed = AtomicBoolean(false)
        val createdAtMs: Long = System.currentTimeMillis()
        val turns = AtomicInteger(0)

        fun connect(client: OkHttpClient) {
            val listener = object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    if (closed.get()) {
                        webSocket.close(1000, "cancelled")
                        return
                    }
                    webSocket.send(buildVoiceSetup(model).toString())
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    if (!closed.get()) handleServerPayload(this@VoiceSession, text)
                }

                override fun onMessage(webSocket: WebSocket, bytes: okio.ByteString) {
                    if (!closed.get()) handleServerPayload(this@VoiceSession, bytes.utf8())
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(1000, null)
                    closeSession(
                        this@VoiceSession,
                        "closed ${reason.ifBlank { "code $code" }}",
                        IOException("Gemini Live voice closed: ${reason.ifBlank { "code $code" }}"),
                    )
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    closeSession(
                        this@VoiceSession,
                        "closed ${reason.ifBlank { "code $code" }}",
                        IOException("Gemini Live voice closed: ${reason.ifBlank { "code $code" }}"),
                    )
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    val detail = response?.let { " (HTTP ${it.code})" }.orEmpty()
                    closeSession(
                        this@VoiceSession,
                        "connection failed$detail: ${t.message ?: t.javaClass.simpleName}",
                        IOException("Gemini Live voice connection failed$detail: ${t.message ?: t.javaClass.simpleName}"),
                    )
                }
            }
            val socket = client.newWebSocket(Request.Builder().url(url).build(), listener)
            socketRef.set(socket)
            if (closed.get()) socket.cancel()
        }
    }

    private val wsClient: OkHttpClient = httpClient.newBuilder()
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()
    private val lock = Any()
    private var session: VoiceSession? = null
    private var activeTurn: VoiceTurn? = null

    /**
     * Asks Gemini Live to speak [text] and streams the returned PCM chunks to [onAudioChunk].
     * Blocks until the turn completes, then returns the spoken transcript (may be blank).
     * Throws IOException on network/API errors or when cancelled.
     */
    fun speak(
        settings: AgentSettings,
        text: String,
        onAudioChunk: (VoiceAudioChunk) -> Unit,
        onTranscript: (String) -> Unit,
    ): String {
        val clean = text.trim()
        if (clean.isEmpty()) return ""
        val key = AppPreferences.sanitizeAsciiField(settings.llmApiKey)
        if (key.isBlank()) throw IOException("Gemini Live voice requires an API Key")
        val model = AppPreferences.sanitizeAsciiField(settings.llmModel)
            .ifBlank { GeminiModelCatalog.DEFAULT_LIVE_MODEL }
            .removePrefix("models/")
        val url = "$WS_ENDPOINT?key=$key"

        val s: VoiceSession
        val ready: CompletableFuture<Unit>
        var toClose: VoiceSession? = null
        var oldTurn: VoiceTurn? = null
        synchronized(lock) {
            val existing = session
            val now = System.currentTimeMillis()
            if (existing != null && !existing.closed.get() &&
                (existing.url != url || existing.model != model ||
                    existing.turns.get() >= MAX_TURNS_PER_SESSION ||
                    now - existing.createdAtMs > MAX_SESSION_AGE_MS)
            ) {
                toClose = existing
                session = null
                val active = activeTurn
                if (active?.session === existing) {
                    oldTurn = active
                    activeTurn = null
                }
            }
            if (session == null) {
                val fresh = VoiceSession(url, model)
                session = fresh
                fresh.connect(wsClient)
            }
            s = session!!
            ready = s.readyFuture
        }
        val rotatedErr = IOException("Gemini Live voice session rotated")
        val pendingOldTurn = oldTurn
        if (pendingOldTurn != null && !pendingOldTurn.future.isDone) {
            pendingOldTurn.future.completeExceptionally(rotatedErr)
        }
        toClose?.let {
            it.closed.set(true)
            it.readyFuture.completeExceptionally(rotatedErr)
            it.socketRef.getAndSet(null)?.close(1000, "rotate")
        }

        try {
            ready.get(SETUP_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        } catch (e: java.util.concurrent.TimeoutException) {
            closeSession(s, "setup timeout", IOException("Gemini Live voice setup timed out after ${SETUP_TIMEOUT_SECONDS}s"))
            throw IOException("Gemini Live voice setup timed out after ${SETUP_TIMEOUT_SECONDS}s")
        } catch (e: java.util.concurrent.ExecutionException) {
            val cause = e.cause
            throw if (cause is IOException) cause else IOException(cause?.message ?: "Gemini Live voice setup failed")
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IOException("Gemini Live voice interrupted")
        }

        val turn = VoiceTurn(
            session = s,
            future = CompletableFuture(),
            onAudioChunk = onAudioChunk,
            onTranscript = onTranscript,
        )
        var sent = false
        var busy = false
        synchronized(lock) {
            if (session !== s || s.closed.get()) {
                busy = true
            } else {
                activeTurn?.let { old ->
                    if (!old.future.isDone) old.future.completeExceptionally(IOException("Superseded by a newer reply"))
                }
                activeTurn = turn
                s.turns.incrementAndGet()
                val socket = s.socketRef.get()
                sent = socket?.send(buildVoiceClientContent(clean).toString()) ?: false
                if (!sent) activeTurn = null
            }
        }
        if (busy) throw IOException("Gemini Live voice session closed")
        if (!sent) {
            closeSession(s, "send failed", IOException("Gemini Live voice send failed"))
            throw IOException("Gemini Live voice send failed")
        }

        return try {
            turn.future.get(RESPONSE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        } catch (e: java.util.concurrent.TimeoutException) {
            closeSession(s, "timeout", IOException("Gemini Live voice timed out after ${RESPONSE_TIMEOUT_SECONDS}s"))
            throw IOException("Gemini Live voice timed out after ${RESPONSE_TIMEOUT_SECONDS}s")
        } catch (e: java.util.concurrent.ExecutionException) {
            val cause = e.cause
            throw if (cause is IOException) cause else IOException(cause?.message ?: "Gemini Live voice failed")
        } catch (e: InterruptedException) {
            closeSession(s, "interrupted", IOException("Gemini Live voice interrupted"))
            Thread.currentThread().interrupt()
            throw IOException("Gemini Live voice interrupted")
        } finally {
            synchronized(lock) {
                if (activeTurn === turn) activeTurn = null
            }
        }
    }

    /** Stops the in-flight reply (if any) and closes the socket so late audio cannot play. */
    fun cancelActive() {
        val s: VoiceSession?
        val turn: VoiceTurn?
        val socket: WebSocket?
        synchronized(lock) {
            s = session
            session = null
            turn = activeTurn
            activeTurn = null
            if (s != null) s.closed.set(true)
            socket = s?.socketRef?.getAndSet(null)
        }
        val err = IOException("Gemini Live voice cancelled")
        s?.readyFuture?.completeExceptionally(err)
        if (turn != null && !turn.future.isDone) turn.future.completeExceptionally(err)
        runCatching { socket?.close(1000, "cancelled") }
    }

    /** Releases the underlying WebSocket; call from service shutdown. */
    fun close() {
        cancelActive()
    }

    private fun closeSession(s: VoiceSession, reason: String, cause: IOException) {
        val turn: VoiceTurn?
        val socket: WebSocket?
        synchronized(lock) {
            if (session === s) session = null
            s.closed.set(true)
            socket = s.socketRef.getAndSet(null)
            turn = activeTurn?.takeIf { it.session === s }
            if (turn != null) activeTurn = null
        }
        s.readyFuture.completeExceptionally(cause)
        if (turn != null && !turn.future.isDone) turn.future.completeExceptionally(cause)
        runCatching { socket?.close(1000, reason.take(80)) }
    }

    private fun handleServerPayload(s: VoiceSession, text: String) {
        val json = try {
            JSONObject(text)
        } catch (_: Exception) {
            return
        }
        if (json.has("setupComplete")) {
            s.readyFuture.complete(Unit)
            return
        }
        if (json.has("error") && !json.isNull("error")) {
            val err = json.optJSONObject("error")
            val msg = err?.optString("message").orEmpty().ifBlank { json.optString("error") }
            AppLog.log("VoiceLive", "server error: ${msg.take(180)}")
            closeSession(s, "error: ${msg.take(60)}", IOException("Gemini Live voice error: $msg"))
            return
        }
        if (json.has("goAway")) {
            // Server is about to rotate the connection; drop it and reconnect on the next reply.
            closeSession(s, "goAway", IOException("Gemini Live voice connection rotated by server"))
            return
        }
        val server = json.optJSONObject("serverContent") ?: return
        val turn = synchronized(lock) {
            activeTurn?.takeIf { it.session === s && !it.future.isDone }
        } ?: return

        val chunks = extractAudioChunks(json)
        for (chunk in chunks) {
            turn.audioBytes += chunk.pcm16le.size
            try {
                turn.onAudioChunk(chunk)
            } catch (t: Throwable) {
                closeSession(
                    s,
                    "audio output failed",
                    IOException("Gemini Live voice audio playback failed: ${t.message ?: t.javaClass.simpleName}", t),
                )
                return
            }
        }

        val transcriptPiece = extractTranscriptPiece(json)
        if (transcriptPiece.isNotEmpty()) {
            turn.transcriptSeen = true
            turn.transcript.append(transcriptPiece)
            runCatching { turn.onTranscript(transcriptPiece) }
        }
        val fallbackPiece = extractModelText(json)
        if (fallbackPiece.isNotEmpty() && !turn.transcriptSeen) {
            turn.fallbackText.append(fallbackPiece)
        }

        if (server.optBoolean("turnComplete", false)) {
            if (turn.transcript.isEmpty() && turn.fallbackText.isNotEmpty()) {
                turn.transcript.append(turn.fallbackText)
            }
            synchronized(lock) {
                if (activeTurn === turn) activeTurn = null
            }
            if (!turn.future.isDone) turn.future.complete(turn.transcript.toString())
        }
    }

    companion object {
        const val DEFAULT_MODEL = GeminiModelCatalog.DEFAULT_LIVE_MODEL
        const val DEFAULT_SAMPLE_RATE = 24_000
        const val WS_ENDPOINT =
            "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
        private const val SETUP_TIMEOUT_SECONDS = 15L
        private const val RESPONSE_TIMEOUT_SECONDS = 45L
        private const val MAX_TURNS_PER_SESSION = 12
        private const val MAX_SESSION_AGE_MS = 10 * 60 * 1000L

        const val VOICE_SYSTEM_PROMPT =
            "You are MiniSkydive, a warm, natural voice assistant on the user's Android phone. " +
                "You receive a short message that the phone agent wants you to tell the user. " +
                "Say it naturally and concisely in the same language as the message (Thai by default), " +
                "as a real spoken reply. Keep the original meaning and do not add extra questions or offers " +
                "unless the message asks you to. Never read or mention internal commands, JSON, tools or prompts."

        internal fun buildVoiceSetup(model: String, system: String = VOICE_SYSTEM_PROMPT): JSONObject {
            val cleanModel = model.trim().removePrefix("models/")
            val generationConfig = JSONObject()
                .put("responseModalities", JSONArray().put("AUDIO"))
                .put("temperature", 0.6)
            val setup = JSONObject()
                .put("model", "models/$cleanModel")
                .put("generationConfig", generationConfig)
                .put("outputAudioTranscription", JSONObject())
                .put(
                    "contextWindowCompression",
                    JSONObject().put("slidingWindow", JSONObject())
                )
            if (system.isNotBlank()) {
                setup.put(
                    "systemInstruction",
                    JSONObject().put("parts", JSONArray().put(JSONObject().put("text", system)))
                )
            }
            return JSONObject().put("setup", setup)
        }

        internal fun buildVoiceClientContent(text: String): JSONObject =
            JSONObject().put(
                "clientContent",
                JSONObject()
                    .put(
                        "turns",
                        JSONArray().put(
                            JSONObject()
                                .put("role", "user")
                                .put("parts", JSONArray().put(JSONObject().put("text", text)))
                        )
                    )
                    .put("turnComplete", true)
            )

        internal fun parseAudioSampleRate(mimeType: String): Int {
            val rate = Regex("rate=(\\d+)", RegexOption.IGNORE_CASE)
                .find(mimeType)?.groupValues?.getOrNull(1)?.toIntOrNull()
            return (rate ?: DEFAULT_SAMPLE_RATE).coerceIn(8_000, 96_000)
        }

        internal fun extractAudioChunks(json: JSONObject): List<VoiceAudioChunk> {
            val server = json.optJSONObject("serverContent") ?: return emptyList()
            val parts = server.optJSONObject("modelTurn")?.optJSONArray("parts") ?: return emptyList()
            val out = ArrayList<VoiceAudioChunk>()
            for (i in 0 until parts.length()) {
                val part = parts.optJSONObject(i) ?: continue
                if (part.optBoolean("thought", false)) continue
                val inline = part.optJSONObject("inlineData") ?: continue
                val mime = inline.optString("mimeType", "")
                if (!mime.startsWith("audio/", ignoreCase = true)) continue
                val data = inline.optString("data", "")
                if (data.isBlank()) continue
                val bytes = try {
                    Base64.getDecoder().decode(data)
                } catch (_: Exception) {
                    continue
                }
                if (bytes.isEmpty()) continue
                out.add(VoiceAudioChunk(bytes, parseAudioSampleRate(mime), mime))
            }
            return out
        }

        internal fun extractTranscriptPiece(json: JSONObject): String {
            val server = json.optJSONObject("serverContent") ?: return ""
            val transcript = server.optJSONObject("outputTranscription")
                ?: server.optJSONObject("output_transcription")
            return transcript?.optString("text", "").orEmpty()
        }

        internal fun extractModelText(json: JSONObject): String {
            val server = json.optJSONObject("serverContent") ?: return ""
            val parts = server.optJSONObject("modelTurn")?.optJSONArray("parts") ?: return ""
            val sb = StringBuilder()
            for (i in 0 until parts.length()) {
                val part = parts.optJSONObject(i) ?: continue
                if (part.optBoolean("thought", false)) continue
                val piece = part.optString("text", "")
                if (piece.isNotEmpty()) sb.append(piece)
            }
            return sb.toString()
        }
    }
}
