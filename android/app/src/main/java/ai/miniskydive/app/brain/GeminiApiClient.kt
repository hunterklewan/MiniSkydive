package ai.miniskydive.app.brain

import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.net.URLEncoder
import java.util.concurrent.atomic.AtomicReference

/**
 * Standard Gemini REST client used by the screen Worker Agent.
 *
 * Unlike GeminiLiveClient (BidiGenerateContent, reserved for the live voice model),
 * this calls streamGenerateContent/generateContent on a normal Gemini model such as
 * gemini-3.5-flash-lite, and maps the selected thinking level into thinkingConfig.
 */
class GeminiApiClient(
    private val httpClient: OkHttpClient = OpenAICompatibleClient.defaultHttpClient(),
) {
    private val activeCall = AtomicReference<Call?>(null)

    fun cancelActiveCall() {
        activeCall.getAndSet(null)?.cancel()
    }

    fun streamFastAction(
        settings: AgentSettings,
        messages: JSONArray,
        onTokenChunk: (String) -> Unit,
    ): String {
        val key = requireKey(settings)
        val model = GeminiModelCatalog.resolveWorkerModel(settings.workerModel)
        val thinking = settings.workerThinkingLevel
        val payload = buildGeneratePayload(
            messages = messages,
            model = model,
            thinkingLevel = thinking,
            maxOutputTokens = 512,
            temperature = 0.1,
            jsonResponse = false,
        )
        val url = endpoint(model, "streamGenerateContent", key, sse = true)
        val request = Request.Builder()
            .url(url)
            .header("Content-Type", "application/json")
            .header("Accept", "text/event-stream")
            .post(payload.toString().toRequestBody(JSON_MEDIA))
            .build()

        AppLog.log(
            "Worker",
            "request model=$model thinking=${GeminiModelCatalog.resolveThinkingLevel(model, thinking)}",
        )
        val call = httpClient.newCall(request)
        activeCall.set(call)
        val fullText = StringBuilder()
        try {
            call.execute().use { resp ->
                if (!resp.isSuccessful) {
                    val err = OpenAICompatibleClient.formatHttpError(resp.code, resp.body?.string())
                    throw IOException("Gemini Worker HTTP ${resp.code}: $err")
                }
                val body = resp.body ?: throw IOException("Gemini Worker empty response body")
                val contentType = resp.header("Content-Type")?.lowercase() ?: ""
                if (contentType.contains("event-stream")) {
                    BufferedReader(InputStreamReader(body.byteStream(), Charsets.UTF_8)).use { reader ->
                        parseEventStream(reader, fullText, onTokenChunk)
                    }
                } else {
                    val raw = body.string().trim()
                    val text = parseNonStreamText(raw)
                    if (text.isNotEmpty()) {
                        fullText.append(text)
                        onTokenChunk(text)
                    }
                }
            }
            AppLog.log("Worker", "response chars=${fullText.length}")
            return fullText.toString()
        } catch (e: Exception) {
            AppLog.log("Worker", "error: ${e.message ?: e.javaClass.simpleName}")
            throw e
        } finally {
            activeCall.compareAndSet(call, null)
        }
    }

    fun reflectLowThinking(
        settings: AgentSettings,
        messages: JSONArray,
    ): ReflectionDecision {
        val key = requireKey(settings)
        val model = GeminiModelCatalog.resolveWorkerModel(settings.workerModel)
        val thinking = settings.workerThinkingLevel
        val payload = buildGeneratePayload(
            messages = messages,
            model = model,
            thinkingLevel = thinking,
            maxOutputTokens = 256,
            temperature = 0.0,
            jsonResponse = true,
        )
        val request = Request.Builder()
            .url(endpoint(model, "generateContent", key, sse = false))
            .header("Content-Type", "application/json")
            .post(payload.toString().toRequestBody(JSON_MEDIA))
            .build()

        AppLog.log("Worker", "reflect model=$model")
        val call = httpClient.newCall(request)
        activeCall.set(call)
        try {
            call.execute().use { resp ->
                if (!resp.isSuccessful) {
                    val err = OpenAICompatibleClient.formatHttpError(resp.code, resp.body?.string())
                    throw IOException("Gemini Worker HTTP ${resp.code}: $err")
                }
                val raw = resp.body?.string().orEmpty()
                val text = parseNonStreamText(raw)
                return OpenAICompatibleClient.parseReflectionJson(text)
            }
        } catch (e: Exception) {
            AppLog.log("Worker", "reflect error: ${e.message ?: e.javaClass.simpleName}")
            throw e
        } finally {
            activeCall.compareAndSet(call, null)
        }
    }

    private fun requireKey(settings: AgentSettings): String {
        val key = AppPreferences.sanitizeAsciiField(settings.llmApiKey)
        if (key.isBlank()) throw IOException("Gemini Worker requires an API Key (fill the Gemini API Key in MiniSkydive)")
        return key
    }

    private fun parseEventStream(
        reader: BufferedReader,
        fullText: StringBuilder,
        onTokenChunk: (String) -> Unit,
    ) {
        while (true) {
            val rawLine = reader.readLine() ?: break
            val line = rawLine.trim()
            if (line.isEmpty() || !line.startsWith("data:")) continue
            val data = line.removePrefix("data:").trim()
            if (data.isEmpty() || data == "[DONE]") continue
            val json = JSONObject(data)
            throwIfError(json)
            val piece = extractCandidateText(json)
            if (piece.isNotEmpty()) {
                fullText.append(piece)
                onTokenChunk(piece)
            }
        }
    }

    private fun parseNonStreamText(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        if (trimmed.startsWith("[")) {
            val arr = JSONArray(trimmed)
            val sb = StringBuilder()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                throwIfError(obj)
                sb.append(extractCandidateText(obj))
            }
            return sb.toString()
        }
        val obj = JSONObject(trimmed)
        throwIfError(obj)
        return extractCandidateText(obj)
    }

    private fun throwIfError(json: JSONObject) {
        if (json.has("error") && !json.isNull("error")) {
            val errObj = json.optJSONObject("error")
            val msg = errObj?.optString("message").orEmpty().ifBlank { json.optString("error") }
            throw IOException("Gemini Worker error: $msg")
        }
    }

    private fun endpoint(model: String, action: String, key: String, sse: Boolean): String {
        val encodedKey = URLEncoder.encode(key, "UTF-8")
        val suffix = if (sse) "&alt=sse" else ""
        return "$GEMINI_API_BASE/$model:$action?key=$encodedKey$suffix"
    }

    companion object {
        private const val GEMINI_API_BASE = "https://generativelanguage.googleapis.com/v1beta/models"
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

        internal fun buildGeneratePayload(
            messages: JSONArray,
            model: String,
            thinkingLevel: String?,
            maxOutputTokens: Int,
            temperature: Double,
            jsonResponse: Boolean,
        ): JSONObject {
            val generationConfig = JSONObject()
                .put("temperature", temperature)
                .put("maxOutputTokens", maxOutputTokens)
            if (jsonResponse) generationConfig.put("responseMimeType", "application/json")
            GeminiModelCatalog.thinkingConfig(model, thinkingLevel)?.let {
                generationConfig.put("thinkingConfig", it)
            }

            val payload = JSONObject()
                .put("contents", contents(messages))
                .put("generationConfig", generationConfig)
            val system = systemInstruction(messages)
            if (system.isNotBlank()) {
                payload.put(
                    "systemInstruction",
                    JSONObject().put("parts", JSONArray().put(JSONObject().put("text", system))),
                )
            }
            return payload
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

        internal fun extractCandidateText(json: JSONObject): String {
            val candidates = json.optJSONArray("candidates") ?: return ""
            val first = candidates.optJSONObject(0) ?: return ""
            val parts = first.optJSONObject("content")?.optJSONArray("parts") ?: return ""
            val sb = StringBuilder()
            for (i in 0 until parts.length()) {
                val p = parts.optJSONObject(i) ?: continue
                if (p.optBoolean("thought", false)) continue
                val t = p.optString("text", "")
                if (t.isNotEmpty()) sb.append(t)
            }
            return sb.toString()
        }
    }
}
