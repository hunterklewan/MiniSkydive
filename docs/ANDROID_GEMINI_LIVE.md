# Android Gemini Live + 50k Context + Shizuku + Thai UI (fork notes)

This fork builds on the upstream Android preview app (`ai.miniskydive.app`) with these additions (current version `0.2.8-gemini-live`):

## 1. Gemini Live transport (`brain/GeminiLiveClient.kt`)

- Select **Gemini Live (WebSocket เรียลไทม์)** under ตั้งค่าโมเดล in the app.
- Model name is configurable (default `gemini-4-live`); enter any Gemini Live model your API key can access. Examples: `gemini-4-live`, `gemini-live-1`, or legacy text-capable `gemini-2.0-flash-live-001`.
- Connects to Google `BidiGenerateContent` over OkHttp WebSocket, sends `setup` with:
  - `generationConfig.responseModalities = ["TEXT"]`, `temperature = 0.2` for legacy text models.
  - For native-audio models (`gemini-4-*`, `gemini-live-*`, `*native-audio*`) it uses `responseModalities = ["AUDIO"]` plus top-level `outputAudioTranscription: {}`, because Gemini 4 Live rejects `TEXT` output. The app reads `serverContent.outputTranscription.text` (with `modelTurn.parts[].text` fallback) and streams it into the existing action parser. If the server reports a response-modality error, the request is retried once with AUDIO output.
  - `systemInstruction` from the local system prompt
  - `contextWindowCompression.slidingWindow = {}` (server-side compression)
  - `sessionResumption = {}`
- Each step converts the OpenAI-style message array (`ConversationMemory.buildOpenAIMessages()`) into Gemini `clientContent` turns with text and `inlineData` JPEG screenshots, merges consecutive same-role turns, streams transcript chunks into the existing action parser, and parses reflection JSON with the existing parser.
- `RoutingLlmTransport` keeps the OpenAI-compatible HTTP client as the default/fallback.
- Gemini API ASR mode (`asrMode = "gemini"`, radio **Gemini API (ใช้คีย์ LLM เดียวกัน รองรับภาษาไทย)**): transcribes each captured speech segment with the same `llmApiKey` via `POST https://generativelanguage.googleapis.com/v1beta/models/<model>:generateContent?key=<key>` (default ASR model `gemini-3.5-flash-lite` since 0.2.4; older saved `gemini-2.5-flash` is migrated automatically), sending the WAV segment as `inlineData` audio/wav with a verbatim transcript prompt. The parser reads `candidates[0].content.parts[].text`, skips `thought=true` parts and strips wrapping quotes. This works with Thai speech. External OpenAI-compatible ASR endpoints remain supported via the **API รู้จำเสียงภายนอก** option.
- Note: this integration still uses per-turn text + screenshots (speech is transcribed locally/remotely first); it does not yet stream raw microphone audio full-duplex to Gemini Live.

## 2. 50,000-token rolling context with compression (`brain/ConversationMemory.kt`)

- `DEFAULT_MAX_CONTEXT_TOKENS = 50_000`, `reserveOutputTokens = 4096`, `imageTokenEstimate = 900`.
- Estimates prompt tokens (system prompt + archived summary + active turns + images + historical screenshot notes) using ASCII/4 and non-ASCII=1 approximation.
- Compacts when the estimated prompt exceeds the 50k budget **or** the turn-count limit, rolling the oldest user/assistant pairs into the archived summary (`[ARCHIVED PHONE MEMORY SUMMARY]`), keeping summary lines capped at 40 and trimming oldest summary lines first in extreme cases.
- Still attaches raw base64 images only for the most recent `keepRecentImages` (default 2 since 0.2.4) visual turns.

## 3. Optional Shizuku backend + auto-enable Accessibility (`service/ShizukuShell.kt`)

- Adds `dev.rikka.shizuku:api:13.1.5` + `provider:13.1.5`, manifest permission/provider, and a permission row/toggle on the main screen.
- When enabled and authorized, screenshots use `screencap -p` and actions use `input tap/swipe/text/keyevent`, `am start` through a shell-UID Shizuku process.
- Once Shizuku permission is granted, the app calls Shizuku to add its own `MiniSkydiveAccessibilityService` to `settings secure enabled_accessibility_services` and sets `accessibility_enabled 1`, so Accessibility can be enabled without manually navigating Settings (onResume, after Shizuku permission grant, or tapping the Accessibility row). If Shizuku is unavailable, it opens the system Accessibility settings instead.
- Every unsupported verb or failure falls back to the existing AccessibilityService (`MiniSkydiveAccessibilityService`), so Accessibility remains recommended as a fallback.
- Shizuku service must be started by the user (wireless debugging / ADB / root) once per reboot.

## 4. Thai UI + Thai speech notes

- Main UI, floating capsule controls, notifications, voice errors, status messages, accessibility service description, and instant stop/exit/clear phrases are localized to Thai. Existing Chinese/English phrases remain supported.
- API Key hint is `AIza... หรือ sk-...` (Google AI Studio keys `AIza...` work in Gemini Live mode).
- Thai early-action handling: Thai prefixes (`เปิด`, `กลับ`, `เลื่อนลง`, `ปัดขึ้น`, ...) and politeness particles (`ครับ`, `ค่ะ`, `นะ`, `หน่อย`, ...) are understood.
- Since 0.2.6 the APK embeds **Typhoon ASR Real-Time ONNX int8** (`juti-ai/typhoon-asr-realtime-onnx`, CC BY 4.0, 115M-parameter FastConformer transducer) for offline Thai speech recognition with zero quota usage. The default ASR mode is `local_th` (**ออฟไลน์ไทย (Typhoon)**); legacy saved `local` migrates to `local_th`.
- The bundled offline SenseVoice-Small model (`asrMode = "sensevoice"`) supports Chinese/English/Japanese/Korean/Cantonese only, **not Thai**. Network alternatives remain **Gemini API (ใช้คีย์ LLM เดียวกัน รองรับภาษาไทย)** (`asrMode = "gemini"`) and **API รู้จำเสียงภายนอก** (`asrMode = "remote"`).

## Build

GitHub Actions workflow `.github/workflows/android-gemini-build.yml` stages the sherpa-onnx AAR plus bundled offline speech models (`assets/models/silero_vad.onnx`, `assets/models/sensevoice/model.int8.onnx`, `assets/models/sensevoice/tokens.txt`, and the embedded Thai model `assets/models/typhoon/{encoder.int8.onnx,decoder.int8.onnx,joiner.int8.onnx,tokens.txt}`), runs `gradle :app:testDebugUnitTest :app:assembleDebug`, verifies those files are inside the APK, and uploads `miniskydive-gemini-live-debug-apk` (debug package suffix `.debug`, installable side-by-side with upstream release).

## 0.2.1 fix

`0.2.0-gemini-live` was built without the ONNX speech models staged into `android/app/src/main/assets/models`, so opening the offline speech engine failed with `VadConfig invalid: failed to create native Vad`. The workflow now downloads and bundles Silero VAD + SenseVoice-Small int8 and asserts their presence in the APK.

## 0.2.8 changes (Phase 3c — wake word "ไอโบ" + post-wake session management)

- **Wake word standby (default on, zero token)**: while standing by, Silero VAD cuts speech and the already-bundled offline **Typhoon Thai ASR** checks only for the selected wake word — local CPU, no network, 0 Gemini/worker tokens. Ambient speech that does not contain the wake word is logged under `Wake` and ignored (it no longer interrupts routines or the assistant). Note: this uses the embedded Thai decoder rather than a separate always-on hotword model, so it supports arbitrary Thai/English wake words (including **ไอโบ**) without extra downloads; speech segments still invoke Typhoon once on-device.
- **Default wake word `ไอโบ`** (`WakeWordMatcher`): presets **ไอโบ**, **จาร์วิส**, **โบโบ**, **ฮัลโหล**, multi-select checkboxes plus an editable custom list (comma/newline separated). Matching tolerates spaces between syllables ("ไอ โบ"), common ASR spellings/aliases (`ไอบอ`, `จาวิส`, `jarvis`), and strips leading polite particles (`ครับ`, `ค่ะ`, `นะ`, ...) from the command.
- **Post-wake session (Jarvis-style)**: saying just "ไอโบ" plays a short notification tone, shows the bubble **ปลุกแล้ว: ไอโบ — พูดคำสั่งต่อได้เลย** and enters an awake session for the configurable follow-up window (default **25 s**, 10–120 s in settings). In the awake session commands work without repeating the wake word; every command, local/routine action or assistant reply resets the idle timer. Saying "ไอโบ เปิด facebook" in one breath wakes and runs the stripped command immediately; saying the wake word while already awake just refreshes the window. When the window expires, the app logs `Wake standby reason=timeout` and returns to standby. Full reset, pausing voice or service stop also ends the session.
- **UI**: capsule badge shows amber **● พร้อมปลุก "<word>"** in standby and green **● ปลุกแล้ว · ฟังคำสั่ง** while awake; the ongoing notification shows the wake state. Settings has a new card **คำปลุกและโหมดสนทนาต่อเนื่อง (Wake Word)** with the on/off toggle (off = old always-listening behavior), preset checkboxes, custom wake-word field and follow-up seconds. Works with any ASR mode for awake commands (Typhoon/Gemini recommended for Thai; standby detection is always local Thai).
- Release `0.2.8-gemini-live` (versionCode 10).

## 0.2.7 changes (Phase 3b — Gemini 4 Live native voice replies via AudioTrack)

- **Direct voice reply from Gemini Live**: new `GeminiLiveVoiceClient` opens a persistent `BidiGenerateContent` WebSocket to the configured Live model (default `gemini-4-live`) with `responseModalities = ["AUDIO"]`, `outputAudioTranscription`, sliding-window context compression, and a voice-only system instruction. Assistant `say` replies are sent as `clientContent` text turns; the returned 16-bit PCM audio (`serverContent.modelTurn.parts[].inlineData`, typically 24 kHz mono) is streamed to a new `LiveAudioPlayer` (`AudioTrack`, usage accessibility/speech, ~200 ms buffer).
- **Session reuse & lifecycle**: the Live voice socket is reused across replies (up to 12 turns or 10 minutes) and rotates/reconnects automatically on `goAway`, close, error, send failure, timeout (15 s setup / 45 s reply) or `cancelActive()`. The service stops playback and closes the voice session on shutdown, notification stop, capsule stop button, badge tap, text send and when a new finished voice command arrives.
- **Transcript & fallback**: `serverContent.outputTranscription.text` is collected as the spoken transcript (bubble updates to it after playback) and `modelTurn.parts[].text` is used as a fallback. If the Live voice reply fails before any audio is played, returns no audio, or the setting is off / API key missing / OpenAI mode, the app automatically falls back to Android `TextToSpeech` (Thai) with the original `say` text. If audio already started playing, a later error is logged without repeating speech.
- **Setting**: Gemini mode now shows a checkbox **เสียงตอบจาก Gemini Live (เสียงธรรมชาติผ่าน AudioTrack)** (default on, saved as `live_voice_reply` in `miniskydive_prefs`); turn it off to always use TTS.
- **Diagnostics**: request/played/fallback/audio-drain/error lines are logged under `VoiceLive` in the log card.
- **Full reset (voice/text/UI/notification)**: say/type `รีเซ็ต`, `รีเซ็ตความจำ`, `ล้างความจำ`, `reset`, or `clear memory` — or tap the new **รีเซ็ตความจำ / เริ่มเซสชันใหม่** button, the notification action **รีเซ็ตความจำ**. It cancels the running task, stops any routine and assistant voice playback, clears the 50k conversation memory + archive, resets the VAD buffer, closes the Live voice session, keeps listening, speaks confirmation via TTS, and does not erase settings. Partial reset phrases are consumed locally (no LLM call).
- Release `0.2.7-gemini-live` (versionCode 9).

## 0.2.6 changes (Phase 3a — embedded offline Thai ASR)

- **Embedded Typhoon Thai ASR**: bundled `Typhoon ASR Real-Time ONNX int8` (`juti-ai/typhoon-asr-realtime-onnx`, derived from `typhoon-ai/typhoon-asr-realtime` by SCB 10X, CC BY 4.0). Four files (~138 MB total: `encoder.int8.onnx`, `decoder.int8.onnx`, `joiner.int8.onnx`, `tokens.txt`) live under `android/app/src/main/assets/models/typhoon/` and are verified in the APK by CI. Works fully offline with the existing bundled Silero VAD — no API key and zero quota usage for speech-to-text.
- **New default ASR mode `local_th`** (`LocalSpeechEngine` + `VoiceInputController`): radio **ออฟไลน์ไทย (Typhoon) — แนะนำ ใช้ฟรี ไม่ใช้ API**. Legacy saved `asrMode = "local"` is migrated to `local_th`; SenseVoice remains selectable as `sensevoice` (**ออฟไลน์หลายภาษา (SenseVoice)**). Gemini API (`gemini`) and external endpoint (`remote`) modes still work. Recognizers are loaded lazily (only the selected offline model is kept in memory).
- **Thai text normalization** (`ThaiTranscriptNormalizer`): repairs Typhoon's decomposed sara am (U+0E4D + U+0E32 → U+0E33) and tidies whitespace before passing the transcript to routine/brain parsers.
- **Diagnostics**: `VoiceInputController` logs ASR mode, audio duration, transcript previews, and errors via `AppLog`; main screen note includes CC BY 4.0 attribution.
- **Tap accuracy**: new `TapTargetResolver` + `MiniSkydiveAccessibilityService.collectTapNodes()` snap imprecise coordinate clicks to the smallest accessibility control under/near the tap, and new `click_text "label" [X Y]` (also accepts `tap_text` / fallback `click "label"`) resolves labeled buttons by text/content description (e.g. `click_text "ถูกใจ"`, LIKE synonyms `Like`/`ถูกใจ`/`กดไลค์`, with optional hint coordinates when several posts are visible). `CoordinateMapper.toFrame` maps snapped physical targets back into screenshot-frame coordinates so both Accessibility and Shizuku executors tap the exact same spot. Every snap/label resolution is logged under `Tap` in the log card.
- Release `0.2.6-gemini-live` (versionCode 8). APK grows by ~138 MB because the Thai model is embedded.

## 0.2.5 changes (Phase 2 — local persistent routines)

- **Persistent zero-token routine** (`Routine.kt`, `RoutineScheduler.kt`): say or type e.g. **“เปิด facebook แล้วเลื่อนจอทุก 1 วินาที”**, “เปิด facebook เลื่อนจอทุก 1 นาที”, “เลื่อนจอขึ้นทุก 30 วินาที”, or “scroll every 2 seconds”. The app launches the named app (if any) and then scrolls on a local coroutine timer; each tick only dispatches an Accessibility/Shizuku gesture, so the worker/Live model is not called per tick.
- **Direction & interval**: down (default), up, left, right; seconds/minutes/hours, clamped 500 ms – 24 h. One-shot commands like “เลื่อนจอลง” are not routines and still go to the normal agent loop.
- **Stop**: say “หยุดเลื่อนจอ” / “หยุด” / “stop scrolling”, tap the capsule badge or ■ หยุด, or use the notification action. Any new speech barge-in stops the routine immediately.
- **Persistence & UI**: the active routine is saved in SharedPreferences (`miniskydive_routine`) and resumes when the companion service restarts (not after explicit service exit). The capsule badge shows the active routine label, the foreground notification shows `Routine: …`, daily actions still work, and ticks are skipped while the screen is off.
- Release `0.2.5-gemini-live` (versionCode 7).

## 0.2.4 changes (Phase 1 — faster worker models, voice reply, logs)

- **Free worker-model playlist** in the Gemini card (`GeminiModelCatalog`): `gemini-3.5-flash-lite` (default, fastest, thinking `minimal`), `gemini-3.6-flash` (`low`), `gemini-3.8-flash` (`low`), `gemini-helium` (`low`), `gemini-4-hydrogen` (`low`), `gemini-3.1-flash-lite` (`minimal`). Tap a card to choose, or type a custom model id; thinking level is editable. Models without a `minimal` level (3.8 Flash, 4 Hydrogen) are upgraded to `low` automatically.
- **Separate Live model and Worker model**: in Gemini mode, Live (`llmModel`, default `gemini-4-live`) handles the conversation, while the screen-control loop calls the normal Gemini REST API (`streamGenerateContent` / `generateContent`, same Gemini API key) through `GeminiApiClient` with the chosen worker model and `thinkingConfig` (`thinking_level` for 3.x/4, `thinking_budget=0` for 2.5).
- **Voice reply (TTS)**: `FloatingCompanionService.onAssistantSay` now speaks assistant `say` replies with Android `TextToSpeech`, preferring Thai (`th-TH`) with a fallback to the default locale.
- **Diagnostics log**: new file log `filesDir/miniskydive.log` (`AppLog`) records service/UI/state/STT/Say/TTS/Worker/Brain errors; a **บันทึกการทำงานล่าสุด (Log)** card on the main screen shows recent lines with refresh/clear buttons.
- **Faster/smaller context**: recent screenshot attachments reduced from 6 to 2; default Gemini API ASR model moved from deprecated `gemini-2.5-flash` to `gemini-3.5-flash-lite`.
- Release `0.2.4-gemini-live` (versionCode 6).

## 0.2.3 changes

- Added **Gemini API ASR** mode (`asrMode = "gemini"`): reuses the Gemini API key, default ASR model `gemini-2.5-flash`, `generateContent` with inline WAV audio, Thai speech supported, thought parts skipped.
- ASR settings UI now has three choices: local SenseVoice, Gemini API (same key), or external OpenAI-compatible endpoint; model field switches default hint/values per mode.
- Release `0.2.3-gemini-live` (versionCode 5).

## 0.2.2 changes

- Gemini 4 Live compatibility: AUDIO response modality + `outputAudioTranscription` transcript extraction + automatic modality-error retry; default model changed to `gemini-4-live`.
- Thai localization across the Android app (UI, capsule, notifications, prompts, instant intents, accessibility labels) and Thai transcript/filler handling.
- Shizuku can automatically enable the app's Accessibility service.
- API Key placeholder updated for Google `AIza...` keys and Gemini 4 Live mode hints.
