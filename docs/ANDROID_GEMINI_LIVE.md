# Android Gemini Live + 50k Context + Shizuku (fork notes)

This fork builds on the upstream Android preview app (`ai.miniskydive.app`) with three additions:

## 1. Gemini Live transport (`brain/GeminiLiveClient.kt`)

- Select **Gemini Live（WebSocket 实时接口）** under 模型配置 in the app.
- Model name is configurable (default `gemini-2.0-flash-live-001`); enter any Gemini Live model your API key can access.
- Connects to Google `BidiGenerateContent` over OkHttp WebSocket, sends `setup` with:
  - `generationConfig.responseModalities = ["TEXT"]`, `temperature = 0.2`
  - `systemInstruction` from the local system prompt
  - `contextWindowCompression.slidingWindow = {}` (server-side compression)
  - `sessionResumption = {}`
- Each step converts the OpenAI-style message array (`ConversationMemory.buildOpenAIMessages()`) into Gemini `clientContent` turns with text and `inlineData` JPEG screenshots, merges consecutive same-role turns, streams text chunks into the existing action parser, and parses reflection JSON with the existing parser.
- `RoutingLlmTransport` keeps the OpenAI-compatible HTTP client as the default/fallback, and reuses the OpenAI client for remote ASR.

## 2. 50,000-token rolling context with compression (`brain/ConversationMemory.kt`)

- `DEFAULT_MAX_CONTEXT_TOKENS = 50_000`, `reserveOutputTokens = 4096`, `imageTokenEstimate = 900`.
- Estimates prompt tokens (system prompt + archived summary + active turns + images + historical screenshot notes) using ASCII/4 and non-ASCII=1 approximation.
- Compacts when the estimated prompt exceeds the 50k budget **or** the turn-count limit, rolling the oldest user/assistant pairs into the archived summary (`[ARCHIVED PHONE MEMORY SUMMARY]`), keeping summary lines capped at 40 and trimming oldest summary lines first in extreme cases.
- Still attaches raw base64 images only for the most recent `keepRecentImages` (default 6) visual turns.

## 3. Optional Shizuku backend (`service/ShizukuShell.kt`)

- Adds `dev.rikka.shizuku:api:13.1.5` + `provider:13.1.5`, manifest permission/provider, and a permission row/toggle on the main screen.
- When enabled and authorized, screenshots use `screencap -p` and actions use `input tap/swipe/text/keyevent`, `am start` through a shell-UID Shizuku process.
- Every unsupported verb or failure falls back to the existing AccessibilityService (`MiniSkydiveAccessibilityService`), so accessibility remains recommended as a fallback.
- Shizuku service must be started by the user (wireless debugging / ADB / root) once per reboot.

## Build

GitHub Actions workflow `.github/workflows/android-gemini-build.yml` stages the sherpa-onnx AAR plus bundled offline speech models (`assets/models/silero_vad.onnx`, `assets/models/sensevoice/model.int8.onnx`, `assets/models/sensevoice/tokens.txt`), runs `gradle :app:testDebugUnitTest :app:assembleDebug`, verifies those files are inside the APK, and uploads `miniskydive-gemini-live-debug-apk` (debug package suffix `.debug`, installable side-by-side with upstream release).

## 0.2.1 fix

`0.2.0-gemini-live` was built without the ONNX speech models staged into `android/app/src/main/assets/models`, so opening the offline speech engine failed with `VadConfig invalid: failed to create native Vad`. The workflow now downloads and bundles Silero VAD + SenseVoice-Small int8 and asserts their presence in the APK.
