package ai.miniskydive.app

import ai.miniskydive.app.brain.ActionCommand
import ai.miniskydive.app.brain.ActionParser
import ai.miniskydive.app.brain.AgentSettings
import ai.miniskydive.app.brain.AppPreferences
import ai.miniskydive.app.brain.BrainState
import ai.miniskydive.app.brain.ConversationMemory
import ai.miniskydive.app.brain.CoordinateMapper
import ai.miniskydive.app.brain.ExecutorBridge
import ai.miniskydive.app.brain.GeminiApiClient
import ai.miniskydive.app.brain.GeminiLiveClient
import ai.miniskydive.app.brain.GeminiLiveVoiceClient
import ai.miniskydive.app.brain.GeminiModelCatalog
import ai.miniskydive.app.brain.LineActionParser
import ai.miniskydive.app.brain.LlmTransport
import ai.miniskydive.app.brain.OpenAICompatibleClient
import ai.miniskydive.app.brain.ReflectionDecision
import ai.miniskydive.app.brain.RoutineParser
import ai.miniskydive.app.brain.RoutineScheduler
import ai.miniskydive.app.brain.RoutineSpec
import ai.miniskydive.app.brain.ScreenSnapshot
import ai.miniskydive.app.brain.SkydiveMobileBrain
import ai.miniskydive.app.brain.TapNode
import ai.miniskydive.app.brain.TapTargetResolver
import ai.miniskydive.app.brain.ThaiTranscriptNormalizer
import ai.miniskydive.app.brain.WakeWordMatcher
import ai.miniskydive.app.service.VoiceInputController
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.OutputStreamWriter
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class SkydiveMobileBrainTest {

    @Test
    fun testStreamingLineActionParserAndInstantIntents() {
        assertTrue(ActionParser.matchInstantStop("停一下！"))
        assertTrue(ActionParser.matchInstantStop("Cancel"))
        assertFalse(ActionParser.matchInstantStop("帮我暂停音乐播放器的歌"))

        val clearCmd = ActionParser.matchInstantClear("帮我把画擦掉")
        assertNotNull(clearCmd)
        assertEquals("clear", clearCmd!!.verb)
        assertTrue(clearCmd.isOverlay)

        val stream = LineActionParser()
        val c1 = stream.feed("open_app \"微")
        assertTrue(c1.isEmpty())
        val c2 = stream.feed("信\"\nclick 288 640\ntype \"你好 MiniSkydive\"\n")
        assertEquals(3, c2.size)
        assertEquals("open_app", c2[0].verb)
        assertEquals("微信", c2[0].text)
        assertEquals("click", c2[1].verb)
        assertEquals(288f, c2[1].x, 0.01f)
        assertEquals(640f, c2[1].y, 0.01f)
        assertEquals("type", c2[2].verb)
        assertEquals("你好 MiniSkydive", c2[2].text)

        val c3 = stream.feed("ellipse 300 500 90 60 0 color=coral width=5 ttl=8000")
        assertTrue(c3.isEmpty())
        val c4 = stream.flush()
        assertEquals(1, c4.size)
        assertEquals("pen", c4[0].verb)
        assertTrue(c4[0].isOverlay)
        assertEquals("coral", c4[0].color)
        assertTrue(c4[0].points.size >= 30)
    }

    @Test
    fun testCoordinateMapperPortraitLandscapeAndSafeScroll() {
        val (px, py) = CoordinateMapper.toPhysical(
            x = 288f,
            y = 640f,
            frameW = 576,
            frameH = 1280,
            physW = 1080,
            physH = 2400,
        )
        assertEquals(539.5f, px, 1.0f)
        assertEquals(1199.5f, py, 1.0f)

        // Landscape screenshot while cached physical size was still portrait -> auto-aligns to 2400x1080
        val (lx, ly) = CoordinateMapper.toPhysical(
            x = 640f,
            y = 288f,
            frameW = 1280,
            frameH = 576,
            physW = 1080,
            physH = 2400,
        )
        assertEquals(1199.5f, lx, 1.0f)
        assertEquals(539.5f, ly, 1.0f)

        // Scroll down content (`dy = -5`) => finger swipes UP (`endY < startY`), clamped away from edges
        val swipe = CoordinateMapper.computeNaturalScrollSwipe(
            anchorPhysX = 10f,
            anchorPhysY = 1200f,
            dx = 0,
            dy = -5,
            physW = 1080,
            physH = 2400,
        )
        assertTrue(swipe.startX >= 1080f * 0.12f)
        assertTrue(swipe.endY < swipe.startY)
        assertTrue(swipe.endY >= 2400f * 0.10f)
    }

    @Test
    fun testConversationMemoryCompactionAndImageRetention() {
        val mem = ConversationMemory(maxTurnsBeforeCompaction = 8, keepRecentImages = 2)
        for (i in 1..10) {
            val snap = ScreenSnapshot(
                jpegBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), i.toByte(), 0xFF.toByte(), 0xD9.toByte()),
                width = 576,
                height = 1280,
                physWidth = 1080,
                physHeight = 2400,
                seq = i,
            )
            mem.appendUser("Step $i", snap)
            mem.appendAssistant("click 100 ${i * 20}")
        }
        assertTrue(mem.archivedCount() > 0)
        mem.recordUserCancellation("voice_stop")

        val msgs = mem.buildOpenAIMessages()
        var imageCount = 0
        var sawArchived = false
        var sawStopGuard = false
        for (idx in 0 until msgs.length()) {
            val m = msgs.getJSONObject(idx)
            val content = m.get("content")
            if (content is String) {
                if (content.contains("[ARCHIVED PHONE MEMORY SUMMARY]")) sawArchived = true
                if (content.contains("[USER STOPPED TASK")) sawStopGuard = true
            } else if (content is JSONArray) {
                for (j in 0 until content.length()) {
                    if (content.getJSONObject(j).optString("type") == "image_url") {
                        imageCount++
                    }
                }
            }
        }
        assertEquals(2, imageCount)
        assertTrue(sawArchived)
        assertTrue(sawStopGuard)
    }

    @Test
    fun testWavEncodingUrlResolutionAndLiveSseCancel() {
        assertEquals("my-vision-model", AppPreferences.sanitizeAsciiField("my–vision—model\u200B"))
        assertEquals(
            "Model not found",
            OpenAICompatibleClient.formatHttpError(400, "{\"error\":{\"message\":\"Model not found\"}}")
        )
        assertEquals(
            "https://api.example.com/v1/chat/completions",
            OpenAICompatibleClient.resolveChatCompletionsUrl("https://api.example.com")
        )
        assertEquals(
            "https://api.openai.com/v1/chat/completions",
            OpenAICompatibleClient.resolveChatCompletionsUrl("https://api.openai.com/v1/")
        )

        val pcm = VoiceInputController.floatsToPcm16Le(floatArrayOf(0f, 0.5f, -0.5f, 1.0f))
        assertEquals(8, pcm.size)
        val wav = OpenAICompatibleClient.buildWavBytes(pcm, sampleRate = 16000, channels = 1)
        assertEquals(44 + 8, wav.size)
        assertEquals("RIFF", String(wav, 0, 4, Charsets.US_ASCII))
        assertEquals("WAVE", String(wav, 8, 4, Charsets.US_ASCII))
        val sr = ByteBuffer.wrap(wav, 24, 4).order(ByteOrder.LITTLE_ENDIAN).int
        assertEquals(16000, sr)

        val ref = OpenAICompatibleClient.parseReflectionJson(
            "```json\n{\"task_completed\": true, \"should_continue\": true, \"next_action_plan\": \"done\"}\n```"
        )
        assertTrue(ref.taskCompleted)
        assertFalse(ref.shouldContinue)

        // Real TCP SSE stream + mid-stream cancelActiveCall() abort verification
        val firstChunkLatch = CountDownLatch(1)
        val holdStreamLatch = CountDownLatch(1)
        ServerSocket(0).use { server ->
            val port = server.localPort
            val serverThread = Thread {
                try {
                    server.accept().use { sock ->
                        val reader = sock.getInputStream().bufferedReader()
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                        }
                        val out = OutputStreamWriter(sock.getOutputStream(), Charsets.UTF_8)
                        out.write("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\n\r\n")
                        out.write("data: {\"choices\":[{\"delta\":{\"content\":\"open_app \\\"微信\\\"\\n\"}}]}\n\n")
                        out.flush()
                        holdStreamLatch.await(3, TimeUnit.SECONDS)
                    }
                } catch (_: Exception) {
                }
            }
            serverThread.start()

            val client = OpenAICompatibleClient()
            val chunks = mutableListOf<String>()
            val canceller = Thread {
                if (firstChunkLatch.await(2, TimeUnit.SECONDS)) {
                    client.cancelActiveCall()
                    holdStreamLatch.countDown()
                }
            }
            canceller.start()

            var aborted = false
            try {
                client.streamFastAction(
                    AgentSettings(llmBaseUrl = "http://127.0.0.1:$port/v1", llmModel = "test-vlm", llmApiKey = "test"),
                    JSONArray()
                ) { piece ->
                    chunks.add(piece)
                    firstChunkLatch.countDown()
                }
            } catch (_: Exception) {
                aborted = true
            }
            assertTrue(chunks.joinToString("").contains("open_app \"微信\""))
            assertTrue(aborted)
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testClosedLoopExecutionPrematureDoneGuardAndVoiceStop() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = TestScope(dispatcher)
        val executed = mutableListOf<String>()
        val overlays = mutableListOf<String>()
        val spoken = mutableListOf<String>()
        val states = mutableListOf<BrainState>()

        val fakeBridge = object : ExecutorBridge {
            var seq = 0
            override suspend fun captureScreen(): ScreenSnapshot = ScreenSnapshot(
                jpegBytes = byteArrayOf(1, 2, 3, 4),
                width = 576,
                height = 1280,
                physWidth = 1080,
                physHeight = 2400,
                seq = ++seq,
            )

            override suspend fun executeAction(cmd: ActionCommand, snapshot: ScreenSnapshot?): Boolean {
                executed.add(cmd.raw)
                return true
            }

            override fun onOverlayCommand(cmd: ActionCommand, snapshot: ScreenSnapshot?) {
                overlays.add(cmd.verb)
            }

            override fun onAssistantSay(text: String) {
                spoken.add(text)
            }

            override fun onStateChanged(state: BrainState, detail: String) {
                states.add(state)
            }
        }

        var fastTurn = 0
        var reflectTurn = 0
        val fakeTransport = object : LlmTransport {
            override fun streamFastAction(
                settings: AgentSettings,
                messages: JSONArray,
                onTokenChunk: (String) -> Unit,
            ): String {
                fastTurn++
                val out = when (fastTurn) {
                    // Turn 1: premature `done` emitted alongside `open_app` -> Brain MUST NOT trust blind done, must reflect!
                    1 -> "say \"正在打开微信\"\nopen_app \"微信\"\ndone \"已发完消息\"\n"
                    // Turn 2: after reflection says not completed yet, tap search & type
                    2 -> "click 320 140\ntype \"畅\"\npress enter\n"
                    // Turn 3: visually verified on fresh screenshot -> pure `done`
                    else -> "done \"已在微信搜索畅\"\n"
                }
                for (part in out.chunked(7)) {
                    onTokenChunk(part)
                }
                return out
            }

            override fun reflectLowThinking(settings: AgentSettings, messages: JSONArray): ReflectionDecision {
                reflectTurn++
                return ReflectionDecision(
                    taskCompleted = false,
                    shouldContinue = true,
                    nextActionPlan = "微信刚打开，还需点击顶部搜索框输入畅"
                )
            }

            override fun transcribeWav(settings: AgentSettings, pcm16le: ByteArray, sampleRate: Int): String = ""
            override fun cancelActiveCall() {}
        }

        val brain = SkydiveMobileBrain(
            bridge = fakeBridge,
            settingsProvider = { AgentSettings(llmBaseUrl = "http://127.0.0.1:8000/v1", llmModel = "vlm") },
            transport = fakeTransport,
            scope = scope,
            ioDispatcher = dispatcher,
        )
        brain.setLiveListening(true)

        val job = brain.onUserUtterance("打开微信搜索畅")
        assertNotNull(job)
        advanceUntilIdle()

        assertEquals(listOf("open_app \"微信\"", "click 320 140", "type \"畅\"", "press enter"), executed)
        assertEquals(1, reflectTurn)
        assertTrue(spoken.contains("正在打开微信"))
        assertTrue(spoken.contains("已在微信搜索畅"))
        assertEquals(BrainState.LISTENING, states.last())

        // Instant local clear & stop
        brain.onUserUtterance("清除墨迹")
        assertTrue(overlays.contains("clear"))
        brain.onUserUtterance("停下")
        assertTrue(spoken.last().contains("หยุด"))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testSayReplyNotOverwrittenByDoneSummary() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = TestScope(dispatcher)
        val spoken = mutableListOf<String>()

        val fakeBridge = object : ExecutorBridge {
            override suspend fun captureScreen(): ScreenSnapshot = ScreenSnapshot(
                jpegBytes = byteArrayOf(1, 2, 3, 4),
                width = 576,
                height = 1280,
                physWidth = 1080,
                physHeight = 2400,
                seq = 1,
            )

            override suspend fun executeAction(cmd: ActionCommand, snapshot: ScreenSnapshot?): Boolean = true
            override fun onOverlayCommand(cmd: ActionCommand, snapshot: ScreenSnapshot?) {}
            override fun onAssistantSay(text: String) {
                spoken.add(text)
            }

            override fun onStateChanged(state: BrainState, detail: String) {}
        }

        val fakeTransport = object : LlmTransport {
            override fun streamFastAction(
                settings: AgentSettings,
                messages: JSONArray,
                onTokenChunk: (String) -> Unit,
            ): String {
                val out = "say \"我看到你正在查看微信主页，顶部有搜索栏。\"\ndone \"已描述内容\"\n"
                onTokenChunk(out)
                return out
            }

            override fun reflectLowThinking(settings: AgentSettings, messages: JSONArray): ReflectionDecision =
                ReflectionDecision(true, false, "")

            override fun transcribeWav(settings: AgentSettings, pcm16le: ByteArray, sampleRate: Int): String = ""
            override fun cancelActiveCall() {}
        }

        val brain = SkydiveMobileBrain(
            bridge = fakeBridge,
            settingsProvider = { AgentSettings(llmBaseUrl = "http://127.0.0.1:8000/v1", llmModel = "vlm") },
            transport = fakeTransport,
            scope = scope,
            ioDispatcher = dispatcher,
        )
        brain.onUserUtterance("你看到什么了")
        advanceUntilIdle()

        assertEquals(listOf("我看到你正在查看微信主页，顶部有搜索栏。"), spoken)
    }

    @Test
    fun testVoiceFillerEnergyAndStopExitPhrases() {
        assertTrue(VoiceInputController.isVoiceFiller("嗯"))
        assertTrue(VoiceInputController.isVoiceFiller("啊。"))
        assertTrue(VoiceInputController.isVoiceFiller("ok"))
        assertTrue(VoiceInputController.isVoiceFiller("..."))
        assertTrue(VoiceInputController.isVoiceFiller("♪♪♪"))
        assertFalse(VoiceInputController.isVoiceFiller("打开微信"))
        assertFalse(VoiceInputController.isVoiceFiller("你看到什么了"))
        assertFalse(VoiceInputController.isVoiceFiller("停下"))

        val quietSamples = FloatArray(512) { 0.0005f } // ~ -66 dBFS
        val loudSamples = FloatArray(512) { 0.12f }    // ~ -18.4 dBFS
        assertTrue(VoiceInputController.segmentRmsDbfs(quietSamples) < -44.0)
        assertTrue(VoiceInputController.segmentRmsDbfs(loudSamples) > -44.0)

        assertTrue(ActionParser.matchInstantStop("停止"))
        assertTrue(ActionParser.matchInstantStop("停止操作！"))
        assertTrue(ActionParser.matchInstantStop("别乱动"))
        assertTrue(ActionParser.matchInstantStop("结束"))
        assertFalse(ActionParser.matchInstantStop("停止音乐播放"))

        assertTrue(ActionParser.matchInstantExit("退出"))
        assertTrue(ActionParser.matchInstantExit("关闭悬浮窗！"))
        assertTrue(ActionParser.matchInstantExit("exit"))
        assertFalse(ActionParser.matchInstantExit("退出微信"))
        assertFalse(ActionParser.matchInstantExit("关闭广告弹窗"))
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testDuplicateOpenAppCircuitBreakerAndVoiceExit() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val scope = TestScope(dispatcher)
        val executed = mutableListOf<String>()
        var reflectCount = 0
        var exitRequestedCount = 0

        val fakeBridge = object : ExecutorBridge {
            var seq = 0
            override suspend fun captureScreen(): ScreenSnapshot = ScreenSnapshot(
                jpegBytes = byteArrayOf(1, 2, 3, 4),
                width = 576,
                height = 1280,
                physWidth = 1080,
                physHeight = 2400,
                seq = ++seq,
            )

            override suspend fun executeAction(cmd: ActionCommand, snapshot: ScreenSnapshot?): Boolean {
                executed.add(cmd.raw)
                return true
            }

            override fun onOverlayCommand(cmd: ActionCommand, snapshot: ScreenSnapshot?) {}
            override fun onAssistantSay(text: String) {}
            override fun onStateChanged(state: BrainState, detail: String) {}
            override fun onExitRequested() {
                exitRequestedCount++
            }
        }

        val fakeTransport = object : LlmTransport {
            override fun streamFastAction(
                settings: AgentSettings,
                messages: JSONArray,
                onTokenChunk: (String) -> Unit,
            ): String {
                val out = "open_app \"微信\"\n"
                onTokenChunk(out)
                return out
            }

            override fun reflectLowThinking(settings: AgentSettings, messages: JSONArray): ReflectionDecision {
                reflectCount++
                return ReflectionDecision(taskCompleted = true, shouldContinue = false, nextActionPlan = "")
            }

            override fun transcribeWav(settings: AgentSettings, pcm16le: ByteArray, sampleRate: Int): String = ""
            override fun cancelActiveCall() {}
        }

        val brain = SkydiveMobileBrain(
            bridge = fakeBridge,
            settingsProvider = { AgentSettings(llmBaseUrl = "http://127.0.0.1:8000/v1", llmModel = "vlm") },
            transport = fakeTransport,
            scope = scope,
            ioDispatcher = dispatcher,
        )

        brain.onUserUtterance("打开微信")
        advanceUntilIdle()

        // Must execute `open_app "微信"` ONLY ONCE, then catch the duplicate loop via circuit breaker -> reflect & finish!
        assertEquals(listOf("open_app \"微信\""), executed)
        assertEquals(1, reflectCount)

        // Saying "退出" triggers instant local exit without calling LLM
        val exitJob = brain.onUserUtterance("退出")
        assertEquals(null, exitJob)
        assertEquals(1, exitRequestedCount)

        // After shutdown, no new utterance can launch tasks
        brain.shutdown()
        assertEquals(null, brain.onUserUtterance("打开淘宝"))
    }

    @Test
    fun testConversationMemoryDefaultsAndTokenBudgetCompaction() {
        assertEquals(50_000, ConversationMemory.DEFAULT_MAX_CONTEXT_TOKENS)
        val defaultMem = ConversationMemory()
        assertEquals(50_000, defaultMem.maxContextTokens())
        assertTrue(defaultMem.estimatedTokens() > 0)

        val mem = ConversationMemory(
            maxTurnsBeforeCompaction = 1000,
            keepRecentImages = 2,
            maxContextTokens = 4000,
            reserveOutputTokens = 200,
        )
        for (i in 1..6) {
            val snap = ScreenSnapshot(
                jpegBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), i.toByte(), 0xFF.toByte(), 0xD9.toByte()),
                width = 576,
                height = 1280,
                physWidth = 1080,
                physHeight = 2400,
                seq = i,
            )
            mem.appendUser("A".repeat(2500) + " step $i", snap)
            mem.appendAssistant("B".repeat(1500))
        }
        assertTrue("Token budget must trigger compaction even below the turn-count limit", mem.archivedCount() > 0)
        assertTrue("Estimated prompt tokens should stay inside the configured budget", mem.estimatedTokens() <= 4000)
        val msgs = mem.buildOpenAIMessages()
        assertTrue(msgs.toString().contains("[ARCHIVED PHONE MEMORY SUMMARY]"))
    }

    @Test
    fun testGeminiLiveSetupAndContentConversion() {
        val client = GeminiLiveClient()
        val messages = JSONArray()
            .put(JSONObject().put("role", "system").put("content", "sys prompt"))
            .put(
                JSONObject().put("role", "user").put(
                    "content",
                    JSONArray()
                        .put(JSONObject().put("type", "text").put("text", "hello"))
                        .put(
                            JSONObject().put("type", "image_url").put(
                                "image_url",
                                JSONObject().put("url", "data:image/jpeg;base64,QUJD")
                            )
                        )
                )
            )
            .put(JSONObject().put("role", "assistant").put("content", "click 1 2"))
            .put(JSONObject().put("role", "user").put("content", "again"))
            .put(JSONObject().put("role", "user").put("content", "merged"))

        val setup = client.buildSetup("gemini-2.0-flash-live-001", messages).getJSONObject("setup")
        assertEquals("models/gemini-2.0-flash-live-001", setup.getString("model"))
        assertTrue(setup.has("contextWindowCompression"))
        assertTrue(setup.has("sessionResumption"))
        assertEquals(
            "sys prompt",
            setup.getJSONObject("systemInstruction").getJSONArray("parts").getJSONObject(0).getString("text")
        )
        assertEquals(
            "TEXT",
            setup.getJSONObject("generationConfig").getJSONArray("responseModalities").getString(0)
        )

        val turns = client.buildClientContent(messages).getJSONObject("clientContent").getJSONArray("turns")
        // user, model, and merged user+user -> 3 alternating turns
        assertEquals(3, turns.length())
        assertEquals("user", turns.getJSONObject(0).getString("role"))
        val parts = turns.getJSONObject(0).getJSONArray("parts")
        assertEquals("hello", parts.getJSONObject(0).getString("text"))
        val inline = parts.getJSONObject(1).getJSONObject("inlineData")
        assertEquals("image/jpeg", inline.getString("mimeType"))
        assertEquals("QUJD", inline.getString("data"))
        assertEquals("model", turns.getJSONObject(1).getString("role"))
        assertEquals("user", turns.getJSONObject(2).getString("role"))
        assertEquals(2, turns.getJSONObject(2).getJSONArray("parts").length())
    }

    @Test
    fun testThaiLocalizationAndEarlyIntent() {
        assertTrue(ActionParser.matchInstantStop("หยุด"))
        assertTrue(ActionParser.matchInstantStop("หยุดทำงาน!"))
        assertTrue(ActionParser.matchInstantExit("ออกจากหน้าต่างลอย"))
        assertFalse(ActionParser.matchInstantStop("หยุดเพลง"))
        assertEquals("clear", ActionParser.matchInstantClear("ล้างภาพวาด")?.verb)

        assertTrue(VoiceInputController.isVoiceFiller("อืม"))
        assertFalse(VoiceInputController.isVoiceFiller("เปิดไลน์"))
        assertFalse(VoiceInputController.isVoiceFiller("สวัสดี"))

        assertTrue(SkydiveMobileBrain.qualifiesForEarlyPartialLaunch("เปิดไลน์"))
        val early = SkydiveMobileBrain.normalizeIntent("เปิดไลน์")
        val finalIntent = SkydiveMobileBrain.normalizeIntent("เปิดไลน์ครับ")
        assertTrue(SkydiveMobileBrain.isSameEarlyIntent(early, finalIntent))
    }

    @Test
    fun testGeminiLiveAudioOutputSetupForGemini4() {
        val client = GeminiLiveClient()
        val messages = JSONArray()
            .put(JSONObject().put("role", "system").put("content", "sys"))
            .put(JSONObject().put("role", "user").put("content", "hello"))

        val setup = client.buildSetup("gemini-4-live", messages).getJSONObject("setup")
        assertEquals("AUDIO", setup.getJSONObject("generationConfig").getJSONArray("responseModalities").getString(0))
        assertTrue(setup.has("outputAudioTranscription"))
        assertTrue(GeminiLiveClient.modelNeedsAudioOutput("gemini-4-live"))
        assertTrue(GeminiLiveClient.modelNeedsAudioOutput("models/gemini-live-1"))
        assertTrue(GeminiLiveClient.modelNeedsAudioOutput("gemini-2.5-flash-native-audio-preview"))
        assertFalse(GeminiLiveClient.modelNeedsAudioOutput("gemini-2.0-flash-live-001"))
        assertTrue(
            GeminiLiveClient.isResponseModalityError(
                "The requested combination of response modalities (TEXT) is not supported by the model."
            )
        )
        assertFalse(GeminiLiveClient.isResponseModalityError("connection failed"))
    }

    @Test
    fun testGeminiAsrResponseParsing() {
        val raw = JSONObject()
            .put(
                "candidates",
                JSONArray().put(
                    JSONObject().put(
                        "content",
                        JSONObject().put(
                            "parts",
                            JSONArray()
                                .put(JSONObject().put("text", "hidden thought").put("thought", true))
                                .put(JSONObject().put("text", "\"สวัสดีครับ\""))
                        )
                    )
                )
            ).toString()
        assertEquals("สวัสดีครับ", GeminiLiveClient.parseGeminiTranscriptionResponse(raw))
        assertEquals("", GeminiLiveClient.parseGeminiTranscriptionResponse("not json"))
        assertEquals("", GeminiLiveClient.parseGeminiTranscriptionResponse("{}"))
        assertEquals(GeminiModelCatalog.DEFAULT_ASR_MODEL, GeminiLiveClient.DEFAULT_ASR_MODEL)
        assertEquals("gemini-3.5-flash-lite", GeminiLiveClient.DEFAULT_ASR_MODEL)
    }

    @Test
    fun testGeminiWorkerModelCatalogAndThinkingConfig() {
        assertTrue(GeminiModelCatalog.WORKER_PRESETS.size >= 5)
        assertEquals(GeminiModelCatalog.DEFAULT_WORKER_MODEL, GeminiModelCatalog.WORKER_PRESETS.first().id)
        assertEquals("minimal", GeminiModelCatalog.presetFor("gemini-3.5-flash-lite")?.thinkingLevel)
        assertEquals("gemini-3.6-flash", GeminiModelCatalog.presetFor("models/gemini-3.6-flash")?.id)
        assertEquals("gemini-3.8-flash", GeminiModelCatalog.presetFor("gemini-3.8-flash")?.id)
        assertEquals("gemini-helium", GeminiModelCatalog.presetFor("gemini-helium")?.id)
        assertTrue(GeminiModelCatalog.resolveWorkerModel("") == "gemini-3.5-flash-lite")
        assertTrue(GeminiModelCatalog.resolveWorkerModel("gpt-4o") == "gemini-3.5-flash-lite")
        assertTrue(GeminiModelCatalog.resolveWorkerModel("gemini-4-live") == "gemini-3.5-flash-lite")
        assertEquals("gemini-helium", GeminiModelCatalog.resolveWorkerModel("models/gemini-helium"))

        // Models without a minimal mode are promoted to low automatically.
        assertEquals("low", GeminiModelCatalog.resolveThinkingLevel("gemini-3.8-flash", "minimal"))
        assertEquals("low", GeminiModelCatalog.resolveThinkingLevel("gemini-4-hydrogen", "minimal"))
        assertEquals("minimal", GeminiModelCatalog.resolveThinkingLevel("gemini-3.5-flash-lite", "minimal"))
        assertEquals("minimal", GeminiModelCatalog.resolveThinkingLevel("gemini-helium", null))

        val lite = GeminiModelCatalog.thinkingConfig("gemini-3.5-flash-lite", "minimal")!!
        assertEquals("minimal", lite.getString("thinkingLevel"))
        assertFalse(lite.has("thinkingBudget"))
        val flash = GeminiModelCatalog.thinkingConfig("gemini-3.8-flash", "minimal")!!
        assertEquals("low", flash.getString("thinkingLevel"))
        val legacy = GeminiModelCatalog.thinkingConfig("gemini-2.5-flash", "minimal")!!
        assertEquals(0, legacy.getInt("thinkingBudget"))
        assertFalse(legacy.has("thinkingLevel"))
        assertTrue(GeminiModelCatalog.thinkingConfig("gemini-2.0-flash", "minimal") == null)
    }

    @Test
    fun testGeminiWorkerPayloadAndResponseParsing() {
        val messages = JSONArray()
            .put(JSONObject().put("role", "system").put("content", "worker sys"))
            .put(
                JSONObject().put("role", "user").put(
                    "content",
                    JSONArray()
                        .put(JSONObject().put("type", "text").put("text", "click the button"))
                        .put(
                            JSONObject().put("type", "image_url").put(
                                "image_url",
                                JSONObject().put("url", "data:image/jpeg;base64,QUJD")
                            )
                        )
                )
            )
            .put(JSONObject().put("role", "assistant").put("content", "say ok"))
            .put(JSONObject().put("role", "user").put("content", "next"))
            .put(JSONObject().put("role", "user").put("content", "merged"))

        val payload = GeminiApiClient.buildGeneratePayload(
            messages = messages,
            model = "gemini-3.8-flash",
            thinkingLevel = "minimal",
            maxOutputTokens = 512,
            temperature = 0.1,
            jsonResponse = false,
        )
        assertEquals(
            "worker sys",
            payload.getJSONObject("systemInstruction").getJSONArray("parts").getJSONObject(0).getString("text")
        )
        val contents = payload.getJSONArray("contents")
        assertEquals(3, contents.length())
        assertEquals("user", contents.getJSONObject(0).getString("role"))
        val parts = contents.getJSONObject(0).getJSONArray("parts")
        assertEquals("click the button", parts.getJSONObject(0).getString("text"))
        val inline = parts.getJSONObject(1).getJSONObject("inlineData")
        assertEquals("image/jpeg", inline.getString("mimeType"))
        assertEquals("QUJD", inline.getString("data"))
        assertEquals("model", contents.getJSONObject(1).getString("role"))
        assertEquals("user", contents.getJSONObject(2).getString("role"))
        assertEquals(2, contents.getJSONObject(2).getJSONArray("parts").length())
        val gen = payload.getJSONObject("generationConfig")
        assertEquals("low", gen.getJSONObject("thinkingConfig").getString("thinkingLevel"))
        assertFalse(gen.has("responseMimeType"))

        val reflectPayload = GeminiApiClient.buildGeneratePayload(
            messages = messages,
            model = "gemini-3.5-flash-lite",
            thinkingLevel = "minimal",
            maxOutputTokens = 256,
            temperature = 0.0,
            jsonResponse = true,
        )
        assertEquals("application/json", reflectPayload.getJSONObject("generationConfig").getString("responseMimeType"))

        val event = JSONObject().put(
            "candidates",
            JSONArray().put(
                JSONObject().put(
                    "content",
                    JSONObject().put(
                        "parts",
                        JSONArray()
                            .put(JSONObject().put("text", "think").put("thought", true))
                            .put(JSONObject().put("text", "click 10 20"))
                    )
                )
            )
        )
        assertEquals("click 10 20", GeminiApiClient.extractCandidateText(event))
        assertEquals("", GeminiApiClient.extractCandidateText(JSONObject()))
    }

    @Test
    fun testThaiTranscriptNormalizationAndAsrModeDefaults() {
        // Typhoon ASR writes sara am as นิคหิต + า; normalize to U+0E33 and tidy whitespace.
        assertEquals("ทำไมจำนำ", ThaiTranscriptNormalizer.normalize("ทําไมจํานํา"))
        assertEquals("ทำ ไม จำ นำ", ThaiTranscriptNormalizer.normalize("ทํา ไม จํา นํา"))
        assertEquals("เปิด facebook แล้วเลื่อนจอทุก 1 วินาที", ThaiTranscriptNormalizer.normalize("  เปิด  facebook\nแล้วเลื่อนจอทุก 1 วินาที  "))
        assertEquals("", ThaiTranscriptNormalizer.normalize("  \n "))

        // Offline Thai Typhoon is the default ear; legacy "local" migrates to it, SenseVoice stays selectable.
        assertEquals("local_th", AgentSettings().asrMode)
        assertEquals("local_th", AppPreferences.normalizeAsrMode(null))
        assertEquals("local_th", AppPreferences.normalizeAsrMode("local"))
        assertEquals("local_th", AppPreferences.normalizeAsrMode("local_th"))
        assertEquals("sensevoice", AppPreferences.normalizeAsrMode("sensevoice"))
        assertEquals("gemini", AppPreferences.normalizeAsrMode("gemini"))
        assertEquals("remote", AppPreferences.normalizeAsrMode("remote"))
        assertEquals("local_th", AppPreferences.normalizeAsrMode("bogus"))
    }

    @Test
    fun testLlmModeNormalization() {
        assertEquals("gemini_live", AppPreferences.normalizeLlmMode("gemini_live"))
        assertEquals("gemini_live", AppPreferences.normalizeLlmMode(" Gemini_Live "))
        assertEquals("openai", AppPreferences.normalizeLlmMode("openai"))
        assertEquals("openai", AppPreferences.normalizeLlmMode(null))
    }

    @Test
    fun testRoutineParserThaiAndEnglish() {
        val fb = RoutineParser.parse("เปิด facebook แล้วเลื่อนจอทุก 1 วินาที")
        assertNotNull(fb)
        assertEquals("facebook", fb!!.appName)
        assertEquals(1000L, fb.intervalMs)
        assertEquals("scroll_down", fb.action)
        assertEquals(-5, fb.scrollCommand().dy)
        assertEquals("scroll", fb.scrollCommand().verb)
        assertEquals(0, fb.scrollCommand().dx)

        val minute = RoutineParser.parse("เปิด facebook เลื่อนจอทุก 1 นาที")
        assertNotNull(minute)
        assertEquals("facebook", minute!!.appName)
        assertEquals(60_000L, minute.intervalMs)

        val up = RoutineParser.parse("เลื่อนจอขึ้นทุก 30 วินาที")
        assertNotNull(up)
        assertEquals("scroll_up", up!!.action)
        assertEquals(5, up.scrollCommand().dy)
        assertNull(up.appName)

        val english = RoutineParser.parse("scroll every 2 seconds")
        assertNotNull(english)
        assertEquals(2000L, english!!.intervalMs)
        assertEquals("scroll_down", english.action)

        val left = RoutineParser.parse("เลื่อนจอซ้ายทุก 2 วิ")
        assertNotNull(left)
        assertEquals("scroll_left", left!!.action)
        assertEquals(5, left.scrollCommand().dx)

        val thaiDigits = RoutineParser.parse("เลื่อนจอลงทุก ๕ วินาที")
        assertNotNull(thaiDigits)
        assertEquals(5000L, thaiDigits!!.intervalMs)

        assertNull(RoutineParser.parse("เลื่อนจอลง"))
        assertNull(RoutineParser.parse("เปิด facebook"))
        assertTrue(RoutineParser.looksLikeRoutine("เปิด facebook แล้วเลื่อนจอทุก 1 วินาที"))
        assertTrue(RoutineParser.looksLikeRoutine("เปิด facebook เลื่อนจอ"))
        assertFalse(RoutineParser.looksLikeRoutine("เปิด facebook"))
        assertTrue(RoutineParser.isStopCommand("หยุดเลื่อนจอ"))
        assertTrue(RoutineParser.isStopCommand("stop scrolling"))
        assertFalse(RoutineParser.isStopCommand("เปิด facebook"))

        val roundTrip = RoutineSpec.fromJson(fb.toJson().toString())
        assertNotNull(roundTrip)
        assertEquals(fb.appName, roundTrip!!.appName)
        assertEquals(fb.intervalMs, roundTrip.intervalMs)
        assertEquals(fb.displayLabel, roundTrip.displayLabel)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun testRoutineSchedulerRunsLocallyAndSkipsScreenOff() = runTest {
        val actions = mutableListOf<ActionCommand>()
        val events = mutableListOf<String>()
        var screenOn = true
        val scheduler = RoutineScheduler(
            scope = this,
            executeAction = { cmd ->
                actions.add(cmd)
                true
            },
            isScreenOn = { screenOn },
            onEvent = { events.add(it) },
            onError = { events.add("error:$it") },
        )
        scheduler.start(RoutineSpec(appName = null, action = "scroll_down", intervalMs = 1000L, displayLabel = "test"))
        advanceTimeBy(3500L)
        runCurrent()
        assertEquals(3, actions.size)
        assertTrue(actions.all { it.verb == "scroll" && it.dy == -5 })

        screenOn = false
        advanceTimeBy(3000L)
        runCurrent()
        assertEquals(3, actions.size)

        screenOn = true
        advanceTimeBy(1000L)
        runCurrent()
        assertEquals(4, actions.size)

        scheduler.stop()
        advanceTimeBy(5000L)
        runCurrent()
        assertEquals(4, actions.size)
        assertTrue(events.any { it.contains("stopped") })

        actions.clear()
        scheduler.start(RoutineSpec(appName = "facebook", action = "scroll_up", intervalMs = 1000L, displayLabel = "fb"))
        runCurrent()
        assertTrue(actions.isNotEmpty())
        assertEquals("open_app", actions.first().verb)
        assertEquals("facebook", actions.first().text)
        advanceTimeBy(1400L)
        runCurrent()
        assertTrue(actions.any { it.verb == "scroll" && it.dy == 5 })
        scheduler.stop()
    }

    @Test
    fun testTapTextParserSnappingAndLabelResolution() {
        val thai = ActionParser.parseLine("click_text \"ถูกใจ\"")
        assertNotNull(thai)
        assertEquals("tap_text", thai!!.verb)
        assertEquals("ถูกใจ", thai.text)
        assertEquals(0f, thai.x, 0.01f)

        val withHint = ActionParser.parseLine("tap_text \"Like\" 400 1200")
        assertNotNull(withHint)
        assertEquals("tap_text", withHint!!.verb)
        assertEquals("Like", withHint.text)
        assertEquals(400f, withHint.x, 0.01f)
        assertEquals(1200f, withHint.y, 0.01f)

        val clickFallback = ActionParser.parseLine("click \"แชร์\"")
        assertNotNull(clickFallback)
        assertEquals("tap_text", clickFallback!!.verb)
        assertEquals("แชร์", clickFallback.text)

        val numeric = ActionParser.parseLine("click 100 200")
        assertNotNull(numeric)
        assertEquals("click", numeric!!.verb)
        assertEquals(100f, numeric.x, 0.01f)
        assertEquals(200f, numeric.y, 0.01f)

        assertNull(ActionParser.parseLine("click 100"))

        val snapNodes = listOf(
            TapNode(0, 0, 1080, 2400, "", true),            // full-screen container excluded
            TapNode(0, 1800, 1080, 2100, "โพสต์", true),     // feed row
            TapNode(820, 1900, 1000, 2000, "Like", true),   // small like button
            TapNode(500, 500, 700, 600, "ถูกใจ", false),     // labeled non-clickable child
        )
        val snapped = TapTargetResolver.snapPoint(850f, 1950f, snapNodes, 1080, 2400)
        assertNotNull(snapped)
        assertEquals(910f, snapped!!.first, 0.5f)
        assertEquals(1950f, snapped.second, 0.5f)

        val labeledSnap = TapTargetResolver.snapPoint(550f, 540f, snapNodes, 1080, 2400)
        assertNotNull(labeledSnap)
        assertEquals(600f, labeledSnap!!.first, 0.5f)
        assertEquals(550f, labeledSnap.second, 0.5f)

        // Like synonym matches the Like node, not a huge container or unrelated label.
        val likeHit = TapTargetResolver.findLabel("กดไลค์", null, null, snapNodes, 1080, 2400)
        assertNotNull(likeHit)
        assertEquals(910f, likeHit!!.first, 0.5f)
        assertEquals(1950f, likeHit.second, 0.5f)

        // Multiple identical labels: hint picks the closer one.
        val twoLikes = listOf(
            TapNode(0, 0, 200, 80, "Like", true),
            TapNode(0, 1000, 200, 1080, "Like", true),
        )
        val topHit = TapTargetResolver.findLabel("ถูกใจ", 50f, 30f, twoLikes, 1080, 2400)
        assertNotNull(topHit)
        assertEquals(40f, topHit!!.second, 0.5f)
        val bottomHit = TapTargetResolver.findLabel("Like", 50f, 1050f, twoLikes, 1080, 2400)
        assertNotNull(bottomHit)
        assertEquals(1040f, bottomHit!!.second, 0.5f)

        // "Unlike" must not satisfy a "Like" lookup.
        val unlikeOnly = listOf(TapNode(0, 0, 200, 80, "Unlike", true))
        assertNull(TapTargetResolver.findLabel("Like", null, null, unlikeOnly, 1080, 2400))

        // Nearest clickable within snap radius works; far point stays untouched (null).
        val isolated = listOf(TapNode(800, 1900, 900, 1960, "Like", true))
        val nearest = TapTargetResolver.snapPoint(920f, 1960f, isolated, 1080, 2400)
        assertNotNull(nearest)
        assertEquals(850f, nearest!!.first, 0.5f)
        assertEquals(1930f, nearest.second, 0.5f)
        assertNull(TapTargetResolver.snapPoint(1000f, 2100f, isolated, 1080, 2400))

        // Large clickable container (>45% screen) is ignored.
        val huge = listOf(TapNode(0, 0, 1000, 1500, "Card", true))
        assertNull(TapTargetResolver.snapPoint(500f, 500f, huge, 1000, 2000))

        // toPhysical <-> toFrame round-trip for portrait and swapped orientation.
        val (px, py) = CoordinateMapper.toPhysical(288f, 640f, 576, 1280, 1080, 2400)
        val (fx, fy) = CoordinateMapper.toFrame(px, py, 576, 1280, 1080, 2400)
        assertEquals(288f, fx, 0.5f)
        assertEquals(640f, fy, 0.5f)

        val (lpx, lpy) = CoordinateMapper.toPhysical(640f, 288f, 1280, 576, 1080, 2400)
        val (lfx, lfy) = CoordinateMapper.toFrame(lpx, lpy, 1280, 576, 1080, 2400)
        assertEquals(640f, lfx, 0.5f)
        assertEquals(288f, lfy, 0.5f)
    }

    @Test
    fun testGeminiLiveVoiceSetupContentAndAudioParsing() {
        assertEquals("gemini-4-live", GeminiLiveVoiceClient.DEFAULT_MODEL)
        assertTrue(AgentSettings().liveVoiceReply)

        val setup = GeminiLiveVoiceClient.buildVoiceSetup("models/gemini-4-live")
        val payload = setup.getJSONObject("setup")
        assertEquals("models/gemini-4-live", payload.getString("model"))
        val modalities = payload.getJSONObject("generationConfig").getJSONArray("responseModalities")
        assertEquals(1, modalities.length())
        assertEquals("AUDIO", modalities.getString(0))
        assertTrue(payload.has("outputAudioTranscription"))
        assertTrue(payload.has("contextWindowCompression"))
        assertTrue(payload.getJSONObject("systemInstruction").getJSONArray("parts")
            .getJSONObject(0).getString("text").contains("MiniSkydive"))

        val content = GeminiLiveVoiceClient.buildVoiceClientContent("สวัสดีครับ")
        val turn = content.getJSONObject("clientContent").getJSONArray("turns").getJSONObject(0)
        assertEquals("user", turn.getString("role"))
        assertEquals("สวัสดีครับ", turn.getJSONArray("parts").getJSONObject(0).getString("text"))
        assertTrue(content.getJSONObject("clientContent").getBoolean("turnComplete"))

        assertEquals(24_000, GeminiLiveVoiceClient.parseAudioSampleRate("audio/pcm;rate=24000"))
        assertEquals(24_000, GeminiLiveVoiceClient.parseAudioSampleRate("audio/pcm"))
        assertEquals(16_000, GeminiLiveVoiceClient.parseAudioSampleRate("audio/L16;codec=pcm;rate=16000"))
        assertEquals(24_000, GeminiLiveVoiceClient.parseAudioSampleRate("audio/pcm;rate=abc"))

        val pcm = byteArrayOf(1, 2, 3, 4, 5, 6)
        val b64 = Base64.getEncoder().encodeToString(pcm)
        val serverMsg = JSONObject().put(
            "serverContent",
            JSONObject()
                .put(
                    "modelTurn",
                    JSONObject().put(
                        "parts",
                        JSONArray()
                            .put(JSONObject().put("inlineData", JSONObject()
                                .put("mimeType", "audio/pcm;rate=24000")
                                .put("data", b64)))
                            .put(JSONObject().put("inlineData", JSONObject()
                                .put("mimeType", "image/jpeg")
                                .put("data", b64)))
                            .put(JSONObject().put("thought", true).put("inlineData", JSONObject()
                                .put("mimeType", "audio/pcm;rate=24000")
                                .put("data", b64)))
                            .put(JSONObject().put("inlineData", JSONObject()
                                .put("mimeType", "audio/pcm;rate=24000")
                                .put("data", "not-base64!!!")))
                    )
                )
                .put("outputTranscription", JSONObject().put("text", "สวัสดี"))
        )
        val chunks = GeminiLiveVoiceClient.extractAudioChunks(serverMsg)
        assertEquals(1, chunks.size)
        assertEquals(24_000, chunks[0].sampleRate)
        assertTrue(pcm.contentEquals(chunks[0].pcm16le))
        assertEquals("สวัสดี", GeminiLiveVoiceClient.extractTranscriptPiece(serverMsg))
        assertEquals("", GeminiLiveVoiceClient.extractModelText(serverMsg))

        val textOnly = JSONObject().put(
            "serverContent",
            JSONObject().put(
                "modelTurn",
                JSONObject().put(
                    "parts",
                    JSONArray()
                        .put(JSONObject().put("text", "hello "))
                        .put(JSONObject().put("text", "world"))
                )
            )
        )
        assertTrue(GeminiLiveVoiceClient.extractAudioChunks(textOnly).isEmpty())
        assertEquals("hello world", GeminiLiveVoiceClient.extractModelText(textOnly))
    }

    @Test
    fun testInstantResetPhrasesAndMemoryClear() {
        assertTrue(ActionParser.matchInstantReset("รีเซ็ต"))
        assertTrue(ActionParser.matchInstantReset("รีเซ็ตความจำ"))
        assertTrue(ActionParser.matchInstantReset("ล้างความจำ"))
        assertTrue(ActionParser.matchInstantReset("Reset memory"))
        assertTrue(ActionParser.matchInstantReset("clear chat!"))
        assertFalse(ActionParser.matchInstantReset("รีเซ็ตระบบเสียง"))
        assertTrue(ActionParser.looksLikeReset("รีเซ็ต"))
        assertTrue(ActionParser.looksLikeReset("reset"))
        assertFalse(ActionParser.looksLikeReset("เปิด facebook"))

        val spoken = mutableListOf<String>()
        val fakeBridge = object : ExecutorBridge {
            override suspend fun captureScreen(): ScreenSnapshot? = null
            override suspend fun executeAction(cmd: ActionCommand, snapshot: ScreenSnapshot?): Boolean = true
            override fun onOverlayCommand(cmd: ActionCommand, snapshot: ScreenSnapshot?) {}
            override fun onAssistantSay(text: String) { spoken.add(text) }
            override fun onStateChanged(state: BrainState, detail: String) {}
        }
        val fakeTransport = object : LlmTransport {
            override fun streamFastAction(settings: AgentSettings, messages: JSONArray, onTokenChunk: (String) -> Unit) = ""
            override fun reflectLowThinking(settings: AgentSettings, messages: JSONArray) =
                ReflectionDecision(false, false, "")
            override fun transcribeWav(settings: AgentSettings, pcm16le: ByteArray, sampleRate: Int) = ""
            override fun cancelActiveCall() {}
        }
        val brain = SkydiveMobileBrain(
            bridge = fakeBridge,
            settingsProvider = { AgentSettings() },
            transport = fakeTransport,
        )
        brain.memory.appendUser("hello")
        brain.memory.appendAssistant("hi")
        assertEquals(2, brain.memory.size())
        assertNull(brain.onUserUtterance("รีเซ็ต"))
        assertEquals(0, brain.memory.size())
        assertTrue(spoken.any { it.contains("รีเซ็ต") })
        // Partial reset phrases must be consumed without calling the LLM.
        assertNull(brain.onUserUtterance("รีเซ็", isPartial = true))
        assertEquals(0, brain.memory.size())
        brain.shutdown()
    }

    @Test
    fun testWakeWordMatchingDefaultsAndCustomWords() {
        assertEquals("ไอโบ", WakeWordMatcher.DEFAULT_WAKE_WORD)
        assertEquals(listOf("ไอโบ"), WakeWordMatcher.parseWords(null))
        assertEquals(listOf("ไอโบ"), WakeWordMatcher.parseWords("  ,  "))
        assertEquals("ไอโบ, จาร์วิส", WakeWordMatcher.serializeWords("ไอโบ, จาร์วิส, ไอโบ"))
        assertEquals("ไอโบ", WakeWordMatcher.primaryWord(""))
        assertEquals(listOf("ไอโบ", "จาร์วิส", "โบ โบ", "ไอ้โม"), WakeWordMatcher.parseWords("ไอโบ,จาร์วิส\nโบ โบ;ไอ้โม"))
        assertTrue(WakeWordMatcher.PRESET_WAKE_WORDS.contains("ไอโบ"))
        assertTrue(WakeWordMatcher.PRESET_WAKE_WORDS.contains("จาร์วิส"))

        val wakeOnly = WakeWordMatcher.match("ไอโบ", "ไอโบ")
        assertNotNull(wakeOnly)
        assertEquals("ไอโบ", wakeOnly!!.word)
        assertEquals("", wakeOnly.command)

        val wakeAndCommand = WakeWordMatcher.match("ไอ โบ เปิด facebook", "ไอโบ")
        assertNotNull(wakeAndCommand)
        assertEquals("เปิด facebook", wakeAndCommand!!.command)

        // ASR occasionally spells "ไอโบ" as "ไอบอ"; built-in alias still wakes.
        val alias = WakeWordMatcher.match("ไอบอ เปิดยูทูบ", "ไอโบ")
        assertNotNull(alias)
        assertEquals("เปิดยูทูบ", alias!!.command)

        // Polite particles right after the wake word are stripped from the command.
        assertEquals("เปิด facebook", WakeWordMatcher.match("ไอโบ ครับ เปิด facebook", "ไอโบ")!!.command)
        assertEquals("เปิด facebook", WakeWordMatcher.match("ไอโบ นะครับ เปิด facebook", "ไอโบ")!!.command)
        assertEquals("", WakeWordMatcher.match("ครับ ไอโบ", "ไอโบ")!!.command)

        // Custom words and multi-word selection.
        assertNull(WakeWordMatcher.match("จาร์วิส เปิดแอป", "ไอโบ"))
        val jarvis = WakeWordMatcher.match("จาร์วิส เปิดแอป", "ไอโบ, จาร์วิส")
        assertNotNull(jarvis)
        assertEquals("จาร์วิส", jarvis!!.word)
        assertEquals("เปิดแอป", jarvis.command)
        val custom = WakeWordMatcher.match("ไอ้โม เลื่อนจอทุก 5 วินาที", "ไอ้โม")
        assertNotNull(custom)
        assertEquals("เลื่อนจอทุก 5 วินาที", custom!!.command)

        assertNull(WakeWordMatcher.match("เปิด facebook เล่นเพลง", "ไอโบ"))

        // While already awake only a leading wake word is stripped.
        assertNull(WakeWordMatcher.matchLeading("เปิด facebook ไอโบ", "ไอโบ"))
        val leading = WakeWordMatcher.matchLeading("ไอโบ เปิด facebook", "ไอโบ")
        assertNotNull(leading)
        assertEquals("เปิด facebook", leading!!.command)
        assertEquals("", WakeWordMatcher.matchLeading("ไอโบ", "ไอโบ")!!.command)
        // Defaults keep old behavior available through switch.
        val defaults = AgentSettings()
        assertTrue(defaults.wakeWordEnabled)
        assertEquals("ไอโบ", WakeWordMatcher.primaryWord(defaults.wakeWords))
        assertEquals(25, defaults.wakeFollowUpSec)
    }
}
