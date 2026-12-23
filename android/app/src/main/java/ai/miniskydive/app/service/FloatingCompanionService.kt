package ai.miniskydive.app.service

import ai.miniskydive.app.R
import ai.miniskydive.app.brain.ActionCommand
import ai.miniskydive.app.brain.ActionParser
import ai.miniskydive.app.brain.AppLog
import ai.miniskydive.app.brain.AppPreferences
import ai.miniskydive.app.brain.BrainState
import ai.miniskydive.app.brain.CoordinateMapper
import ai.miniskydive.app.brain.ExecutorBridge
import ai.miniskydive.app.brain.GeminiLiveVoiceClient
import ai.miniskydive.app.brain.GeminiModelCatalog
import ai.miniskydive.app.brain.RoutineParser
import ai.miniskydive.app.brain.RoutineScheduler
import ai.miniskydive.app.brain.RoutineSpec
import ai.miniskydive.app.brain.RoutineStore
import ai.miniskydive.app.brain.RoutingLlmTransport
import ai.miniskydive.app.brain.ScreenSnapshot
import ai.miniskydive.app.brain.SkydiveMobileBrain
import ai.miniskydive.app.brain.TapTargetResolver
import ai.miniskydive.app.brain.WakeWordMatcher
import ai.miniskydive.app.ui.InkOverlayView
import ai.miniskydive.app.ui.MainActivity
import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.roundToInt

class FloatingCompanionService : Service(), ExecutorBridge {

    private lateinit var prefs: AppPreferences
    private lateinit var windowManager: WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private val transport = RoutingLlmTransport()
    private lateinit var brain: SkydiveMobileBrain
    private lateinit var voiceController: VoiceInputController

    private var inkView: InkOverlayView? = null
    private var rootContainer: LinearLayout? = null
    private var rootParams: WindowManager.LayoutParams? = null
    private var bubbleCard: TextView? = null
    private var statusBadge: TextView? = null
    private var stopButton: TextView? = null
    private var inputDrawer: LinearLayout? = null
    private var promptInput: EditText? = null
    private var hideBubbleRunnable: Runnable? = null
    private var tts: TextToSpeech? = null
    private var ttsReady: Boolean = false
    private var pendingSpeak: String? = null
    private var liveVoiceClient: GeminiLiveVoiceClient? = null
    private var speechJob: Job? = null
    @Volatile
    private var activeVoicePlayer: LiveAudioPlayer? = null
    private var speechSeq: Int = 0
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var routineStore: RoutineStore
    private lateinit var routineScheduler: RoutineScheduler
    @Volatile
    private var activeRoutineLabel: String? = null
    private var lastBrainState: BrainState = BrainState.IDLE
    @Volatile
    private var wakeSessionActive: Boolean = false
    private var wakeSessionWord: String = ""
    private var wakeTimeoutRunnable: Runnable? = null
    private var wakeTone: ToneGenerator? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        AppLog.init(applicationContext)
        AppLog.log("Service", "onCreate")
        isRunningService = true
        prefs = AppPreferences(this)
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        liveVoiceClient = GeminiLiveVoiceClient()
        initTts()

        routineStore = RoutineStore(this)
        routineScheduler = RoutineScheduler(
            scope = serviceScope,
            executeAction = { cmd -> executeAction(cmd, null) },
            isScreenOn = { isScreenInteractive() },
            onEvent = { msg -> mainHandler.post { handleRoutineEvent(msg) } },
            onError = { err ->
                mainHandler.post {
                    AppLog.log("Routine", "error: $err")
                    showFloatingBubble(err, autoHideMs = 5000L)
                }
            },
        )

        brain = SkydiveMobileBrain(
            bridge = this,
            settingsProvider = { prefs.load() },
            transport = transport,
        )
        voiceController = VoiceInputController(
            context = this,
            settingsProvider = { prefs.load() },
            transport = transport,
            onSpeechStart = {
                mainHandler.post {
                    if (!isRunningService) return@post
                    // While waiting for the wake word, ambient speech must never stop a routine
                    // or interrupt anything. Only act after the session has been woken.
                    val wakeEnabled = prefs.load().wakeWordEnabled
                    if (wakeEnabled && !wakeSessionActive) return@post
                    // Barge-in: new speech in an active session stops a running local routine.
                    if (activeRoutineLabel != null) stopRoutine(announce = false, clearStore = true)
                    if (!brain.isLiveListening()) return@post
                    brain.onVoiceSpeechDetected()
                }
            },
            onTranscript = { text, isPartial ->
                mainHandler.post {
                    if (!isRunningService || !brain.isLiveListening()) return@post
                    handleVoiceTranscript(text, isPartial)
                }
            },
            onStatusError = { err ->
                mainHandler.post {
                    if (!isRunningService) return@post
                    AppLog.log("Error", err)
                    showFloatingBubble(err, autoHideMs = 6000L)
                }
            },
            isWakeStandby = {
                prefs.load().wakeWordEnabled && !wakeSessionActive
            }
        )

        promoteToForeground()

        if (Settings.canDrawOverlays(this)) {
            installOverlayWindows()
        }

        MiniSkydiveAccessibilityService.overlayVisibilityHook = { visible ->
            mainHandler.post {
                val vis = if (visible) View.VISIBLE else View.INVISIBLE
                rootContainer?.visibility = vis
                inkView?.visibility = vis
            }
        }

        voiceController.prewarmAsync()
        setVoiceLive(hasMicPermission())
        val restoredRoutine = routineStore.load()
        if (restoredRoutine != null) {
            mainHandler.post {
                if (isRunningService && routineScheduler.spec == null) {
                    startRoutine(restoredRoutine, announce = true, persist = false)
                }
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP_SERVICE -> {
                shutdownAndExit()
                return START_NOT_STICKY
            }
            ACTION_INTERRUPT_TASK -> {
                closeInputDrawer()
                stopVoiceOutput()
                stopRoutine(announce = true, clearStore = true)
                brain.interrupt("notification_stop")
            }
            ACTION_RESET_SESSION -> {
                closeInputDrawer()
                performFullReset("notification_or_intent", announce = true)
            }
        }
        return START_NOT_STICKY
    }

    private fun shutdownAndExit() {
        isRunningService = false
        AppLog.log("Service", "shutdownAndExit")
        MiniSkydiveAccessibilityService.overlayVisibilityHook = null
        routineStore.clear()
        routineScheduler.cancelSilently()
        wakeSessionActive = false
        wakeTimeoutRunnable = null
        releaseWakeTone()
        mainHandler.removeCallbacksAndMessages(null)
        voiceController.release()
        brain.shutdown()
        stopVoiceOutput()
        liveVoiceClient?.close()
        liveVoiceClient = null
        releaseTts()
        serviceScope.cancel()
        removeOverlayWindows()
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (_: Exception) {
        }
        stopSelf()
    }

    override fun onDestroy() {
        isRunningService = false
        MiniSkydiveAccessibilityService.overlayVisibilityHook = null
        if (::routineStore.isInitialized) routineStore.clear()
        if (::routineScheduler.isInitialized) routineScheduler.cancelSilently()
        wakeSessionActive = false
        wakeTimeoutRunnable = null
        releaseWakeTone()
        mainHandler.removeCallbacksAndMessages(null)
        voiceController.release()
        brain.shutdown()
        stopVoiceOutput()
        liveVoiceClient?.close()
        liveVoiceClient = null
        releaseTts()
        serviceScope.cancel()
        removeOverlayWindows()
        try {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } catch (_: Exception) {
        }
        super.onDestroy()
    }

    private fun hasMicPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun isScreenInteractive(): Boolean =
        (getSystemService(Context.POWER_SERVICE) as? PowerManager)?.isInteractive ?: true

    /**
     * Post-wake session management:
     * - standby (wake enabled, not woken): only a local wake-word match can wake; ambient speech is ignored.
     * - awake: utterances are commands without repeating the wake word; a leading wake word is stripped,
     *   and the follow-up window is refreshed after every command/reply until it times out back to standby.
     * - wake disabled: legacy always-listening behavior.
     */
    private fun handleVoiceTranscript(text: String, isPartial: Boolean) {
        val settings = prefs.load()
        if (settings.wakeWordEnabled) {
            if (isPartial) {
                if (!wakeSessionActive) return
                if (handleLocalUtterance(text, true)) return
                brain.onUserUtterance(text, isPartial = true)
                return
            }
            if (!wakeSessionActive) {
                val match = WakeWordMatcher.match(text, settings.wakeWords)
                if (match == null) {
                    AppLog.log("Wake", "standby ignored: ${text.take(60)}")
                    return
                }
                AppLog.log("Wake", "detected=${match.word} cmd=${match.command.take(60)}")
                stopVoiceOutput()
                enterWakeSession(match.word, announce = match.command.isEmpty())
                if (match.command.isEmpty()) return
                processFinalVoiceUtterance(match.command, source = "wake")
                return
            }
            val leading = WakeWordMatcher.matchLeading(text, settings.wakeWords)
            if (leading != null) {
                touchWakeSession()
                if (leading.command.isEmpty()) {
                    showFloatingBubble("ปลุกอยู่แล้ว: ${leading.word} — พูดคำสั่งได้เลย", autoHideMs = 3000L)
                    return
                }
                processFinalVoiceUtterance(leading.command, source = "wake")
                return
            }
            processFinalVoiceUtterance(text, source = "active")
            return
        }
        if (!isPartial) {
            processFinalVoiceUtterance(text, source = "voice")
            return
        }
        if (handleLocalUtterance(text, true)) return
        brain.onUserUtterance(text, isPartial = true)
    }

    private fun processFinalVoiceUtterance(text: String, source: String) {
        AppLog.log("STT", "heard($source): ${text.take(160)}")
        // A finished command interrupts assistant voice output and keeps the wake session alive.
        stopVoiceOutput()
        touchWakeSession()
        if (handleLocalUtterance(text, false)) return
        showFloatingBubble("เสียง: $text", autoHideMs = 4500L)
        brain.onUserUtterance(text, isPartial = false)
    }

    private fun enterWakeSession(word: String, announce: Boolean) {
        val wasActive = wakeSessionActive
        wakeSessionActive = true
        wakeSessionWord = word
        playWakeTone()
        if (!wasActive) {
            AppLog.log("Wake", "awake word=$word followUp=${prefs.load().wakeFollowUpSec}s")
        }
        if (announce) {
            showFloatingBubble("ปลุกแล้ว: $word — พูดคำสั่งต่อได้เลย (ไม่ต้องพูดคำปลุกซ้ำ)", autoHideMs = 3500L)
        }
        touchWakeSession()
        refreshRoutineUi()
    }

    private fun touchWakeSession() {
        if (!wakeSessionActive) return
        val timeoutMs = prefs.load().wakeFollowUpSec.coerceIn(10, 120) * 1000L
        wakeTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        val r = Runnable { endWakeSession("timeout") }
        wakeTimeoutRunnable = r
        mainHandler.postDelayed(r, timeoutMs)
    }

    private fun endWakeSession(reason: String) {
        wakeTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        wakeTimeoutRunnable = null
        if (!wakeSessionActive) return
        wakeSessionActive = false
        wakeSessionWord = ""
        AppLog.log("Wake", "standby reason=$reason")
        refreshRoutineUi()
    }

    private fun playWakeTone() {
        try {
            val tone = wakeTone ?: ToneGenerator(AudioManager.STREAM_NOTIFICATION, 65).also { wakeTone = it }
            tone.startTone(ToneGenerator.TONE_PROP_ACK, 140)
        } catch (e: Exception) {
            AppLog.log("Wake", "tone failed: ${e.message}")
        }
    }

    private fun releaseWakeTone() {
        runCatching { wakeTone?.release() }
        wakeTone = null
    }

    private fun handleLocalUtterance(text: String, isPartial: Boolean): Boolean {
        if (isPartial) {
            return ActionParser.looksLikeReset(text) || RoutineParser.looksLikeRoutine(text)
        }
        if (ActionParser.matchInstantReset(text)) {
            performFullReset("voice", announce = true)
            return true
        }
        val stopRequested = RoutineParser.isStopCommand(text)
        if (stopRequested) {
            val wasActive = routineScheduler.spec != null || activeRoutineLabel != null
            if (wasActive) {
                stopRoutine(announce = true, clearStore = true)
            } else {
                showFloatingBubble("ไม่มี Routine ที่กำลังทำงานอยู่", autoHideMs = 3000L)
            }
            return true
        }
        if (activeRoutineLabel != null && ActionParser.matchInstantStop(text)) {
            stopRoutine(announce = true, clearStore = true)
            return true
        }
        val spec = RoutineParser.parse(text)
        if (spec != null) {
            if (activeRoutineLabel != null) stopRoutine(announce = false, clearStore = true)
            if (brain.isRunning()) brain.interrupt("routine_start", silent = true)
            startRoutine(spec, announce = true, persist = true)
            return true
        }
        if (activeRoutineLabel != null) {
            stopRoutine(announce = false, clearStore = true)
        }
        return false
    }

    private fun performFullReset(source: String, announce: Boolean) {
        stopVoiceOutput()
        endWakeSession("reset")
        stopRoutine(announce = false, clearStore = true)
        brain.resetConversation(source)
        voiceController.resetVad()
        liveVoiceClient?.cancelActive()
        AppLog.log("Reset", "full reset source=$source")
        if (announce) {
            showFloatingBubble("รีเซ็ตความจำ หยุดงาน และเริ่มเซสชันใหม่แล้ว", autoHideMs = 5000L)
            speakWithTts("รีเซ็ตระบบเรียบร้อยแล้ว")
        }
    }

    private fun startRoutine(spec: RoutineSpec, announce: Boolean, persist: Boolean = true) {
        activeRoutineLabel = spec.displayLabel
        if (persist) routineStore.save(spec)
        routineScheduler.start(spec)
        if (announce) {
            showFloatingBubble("เริ่ม Routine: ${spec.displayLabel} (ไม่ใช้โทเค็น)", autoHideMs = 5000L)
        }
        refreshRoutineUi()
    }

    private fun stopRoutine(announce: Boolean, clearStore: Boolean) {
        val existed = routineScheduler.spec != null || activeRoutineLabel != null
        routineScheduler.stop()
        activeRoutineLabel = null
        if (clearStore) routineStore.clear()
        if (existed && announce) {
            showFloatingBubble("หยุด Routine แล้ว", autoHideMs = 3500L)
        }
        refreshRoutineUi()
    }

    private fun handleRoutineEvent(msg: String) {
        AppLog.log("Routine", msg)
        if (msg == "finished") {
            if (activeRoutineLabel != null) {
                activeRoutineLabel = null
                routineStore.clear()
                refreshRoutineUi()
            }
        }
    }

    private fun refreshRoutineUi() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        if (isRunningService && nm != null) {
            runCatching { nm.notify(NOTIF_ID, buildNotification()) }
        }
        renderBrainStatus()
    }

    private fun promoteToForeground() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            "ผู้ช่วยเสียงเรียลไทม์ MiniSkydive",
            NotificationManager.IMPORTANCE_LOW
        )
        nm.createNotificationChannel(channel)

        val notif = buildNotification()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && hasMicPermission()) {
            try {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
                return
            } catch (_: Exception) {
            }
        }
        startForeground(NOTIF_ID, notif)
    }

    private fun buildNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            1,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val interruptIntent = PendingIntent.getService(
            this,
            3,
            Intent(this, FloatingCompanionService::class.java).setAction(ACTION_INTERRUPT_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, FloatingCompanionService::class.java).setAction(ACTION_STOP_SERVICE),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val resetIntent = PendingIntent.getService(
            this,
            4,
            Intent(this, FloatingCompanionService::class.java).setAction(ACTION_RESET_SESSION),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val routine = activeRoutineLabel
        val settings = prefs.load()
        val wakeText = if (settings.wakeWordEnabled) {
            val primary = WakeWordMatcher.primaryWord(settings.wakeWords)
            if (wakeSessionActive) "ปลุกแล้ว: $primary · รอคำสั่งต่อ" else "พร้อมปลุก \"$primary\" · พูดคำปลุกแล้วสั่งงาน"
        } else null
        val text = when {
            routine != null -> "Routine: $routine · ทำงานอัตโนมัติ (0 โทเค็น)"
            wakeText != null -> "$wakeText · 0 โทเค็น"
            else -> "แคปซูลลอยทำงานอยู่ · แตะเพื่อหยุดหรือออกได้ทุกเมื่อ"
        }
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setContentIntent(openIntent)
            .addAction(Notification.Action.Builder(null, "หยุดทำงาน", interruptIntent).build())
            .addAction(Notification.Action.Builder(null, "รีเซ็ตความจำ", resetIntent).build())
            .addAction(Notification.Action.Builder(null, "ออกจากหน้าต่างลอย", stopIntent).build())
            .setOngoing(true)
            .build()
    }

    private fun setVoiceLive(enable: Boolean) {
        if (enable && !hasMicPermission()) {
            brain.setLiveListening(false)
            showFloatingBubble("กรุณาอนุญาตไมโครโฟนในหน้าหลัก MiniSkydive", autoHideMs = 5000L)
            return
        }
        if (!enable) {
            endWakeSession("voice_off")
        } else {
            wakeTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
            wakeTimeoutRunnable = null
            wakeSessionActive = false
            wakeSessionWord = ""
        }
        brain.setLiveListening(enable)
        if (enable) {
            voiceController.start()
        } else {
            voiceController.stop()
        }
        refreshRoutineUi()
    }

    private fun installOverlayWindows() {
        if (rootContainer != null) return

        val ink = InkOverlayView(this)
        val inkLp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )
        windowManager.addView(ink, inkLp)
        inkView = ink

        val container = object : LinearLayout(this) {
            override fun dispatchKeyEvent(event: KeyEvent?): Boolean {
                if (event?.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP &&
                    inputDrawer?.visibility == View.VISIBLE
                ) {
                    closeInputDrawer()
                    return true
                }
                return super.dispatchKeyEvent(event)
            }
        }.apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setOnTouchListener { _, ev ->
                if (ev.actionMasked == MotionEvent.ACTION_OUTSIDE && inputDrawer?.visibility == View.VISIBLE) {
                    closeInputDrawer()
                }
                false
            }
        }

        val bubble = TextView(this).apply {
            visibility = View.GONE
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            maxLines = 12
            ellipsize = TextUtils.TruncateAt.END
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = roundedBg("#EE111827", "#6366F1", radiusDp = 16f, strokeDp = 1.3f)
            setOnClickListener { visibility = View.GONE }
        }
        val bubbleLp = LinearLayout.LayoutParams(dp(320), LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(8)
        }
        container.addView(bubble, bubbleLp)
        bubbleCard = bubble

        val drawer = buildTextInputDrawer()
        drawer.visibility = View.GONE
        val drawerLp = LinearLayout.LayoutParams(dp(320), LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(8)
        }
        container.addView(drawer, drawerLp)
        inputDrawer = drawer

        val capsule = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(7), dp(10), dp(7))
            background = roundedBg("#F00F172A", "#6366F1", radiusDp = 28f, strokeDp = 1.4f)
        }

        val badge = TextView(this).apply {
            text = "● กำลังฟัง"
            setTextColor(Color.parseColor("#10B981"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            paint.isFakeBoldText = true
            setPadding(dp(10), dp(5), dp(10), dp(5))
            background = roundedBg("#2610B981", "#10B981", radiusDp = 18f, strokeDp = 1f)
            setOnClickListener {
                stopVoiceOutput()
                if (activeRoutineLabel != null) {
                    closeInputDrawer()
                    stopRoutine(announce = true, clearStore = true)
                    return@setOnClickListener
                }
                if (brain.isRunning()) {
                    closeInputDrawer()
                    brain.interrupt("capsule_badge_stop")
                    setVoiceLive(false)
                } else if (brain.isLiveListening()) {
                    brain.interrupt("pause_toggle", silent = true)
                    setVoiceLive(false)
                } else {
                    setVoiceLive(true)
                }
            }
        }
        capsule.addView(badge)
        statusBadge = badge

        val stopBtn = TextView(this).apply {
            text = "■ หยุด"
            visibility = View.GONE
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            paint.isFakeBoldText = true
            setPadding(dp(10), dp(5), dp(10), dp(5))
            background = roundedBg("#E11D48", "#FB7185", radiusDp = 16f, strokeDp = 1f)
            setOnClickListener {
                closeInputDrawer()
                stopVoiceOutput()
                stopRoutine(announce = true, clearStore = true)
                brain.interrupt("floating_stop_btn")
            }
        }
        val stopLp = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { leftMargin = dp(6) }
        capsule.addView(stopBtn, stopLp)
        stopButton = stopBtn

        val kbdBtn = pillIconButton("⌨") {
            toggleInputDrawer()
        }
        val setBtn = pillIconButton("⚙") {
            closeInputDrawer()
            val i = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(i)
        }
        val closeBtn = TextView(this).apply {
            text = "✕"
            setTextColor(Color.parseColor("#FDA4AF"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            paint.isFakeBoldText = true
            setPadding(dp(9), dp(5), dp(9), dp(5))
            background = roundedBg("#2AE11D48", "#FB7185", radiusDp = 15f, strokeDp = 1f)
            setOnClickListener { shutdownAndExit() }
        }
        capsule.addView(kbdBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(6) })
        capsule.addView(setBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(5) })
        capsule.addView(closeBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(5) })

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            x = 0
            y = dp(46)
        }

        enableCapsuleDrag(capsule, container, lp)
        container.addView(capsule)
        windowManager.addView(container, lp)
        rootContainer = container
        rootParams = lp
    }

    private fun buildTextInputDrawer(): LinearLayout {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = roundedBg("#F2111827", "#38BDF8", radiusDp = 16f, strokeDp = 1.2f)
        }
        val input = EditText(this).apply {
            hint = "ใส่คำสั่ง…"
            setHintTextColor(Color.parseColor("#94A3B8"))
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setSingleLine(true)
            background = null
        }
        promptInput = input
        box.addView(input, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        val sendBtn = pillIconButton("ส่ง") {
            val txt = input.text?.toString()?.trim().orEmpty()
            if (txt.isNotEmpty()) {
                input.setText("")
                closeInputDrawer()
                stopVoiceOutput()
                if (!handleLocalUtterance(txt, isPartial = false)) {
                    brain.onUserUtterance(txt, isPartial = false)
                }
            }
        }
        val closeDrawerBtn = pillIconButton("✕") {
            closeInputDrawer()
        }
        box.addView(sendBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(6) })
        box.addView(closeDrawerBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { leftMargin = dp(5) })
        return box
    }

    private fun closeInputDrawer() {
        inputDrawer?.visibility = View.GONE
        setOverlayFocusable(false)
    }

    private fun toggleInputDrawer() {
        val drawer = inputDrawer ?: return
        val opening = drawer.visibility != View.VISIBLE
        if (opening) {
            drawer.visibility = View.VISIBLE
            setOverlayFocusable(true)
            promptInput?.requestFocus()
        } else {
            closeInputDrawer()
        }
    }

    private fun setOverlayFocusable(focusable: Boolean) {
        val container = rootContainer ?: return
        val lp = rootParams ?: return
        lp.flags = if (focusable) {
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
        } else {
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
        }
        try {
            windowManager.updateViewLayout(container, lp)
        } catch (_: Exception) {
        }
    }

    private fun enableCapsuleDrag(handle: View, container: View, lp: WindowManager.LayoutParams) {
        var startX = 0
        var startY = 0
        var touchX = 0f
        var touchY = 0f
        var dragging = false

        handle.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = lp.x
                    startY = lp.y
                    touchX = ev.rawX
                    touchY = ev.rawY
                    dragging = false
                    false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (ev.rawX - touchX).toInt()
                    val dy = (touchY - ev.rawY).toInt()
                    if (!dragging && (abs(dx) > dp(6) || abs(dy) > dp(6))) {
                        dragging = true
                    }
                    if (dragging) {
                        lp.x = startX + dx
                        lp.y = (startY + dy).coerceAtLeast(dp(12))
                        try {
                            windowManager.updateViewLayout(container, lp)
                        } catch (_: Exception) {
                        }
                        true
                    } else {
                        false
                    }
                }
                else -> dragging
            }
        }
    }

    private fun pillIconButton(label: String, onClick: () -> Unit): TextView =
        TextView(this).apply {
            text = label
            setTextColor(Color.parseColor("#E2E8F0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(dp(9), dp(5), dp(9), dp(5))
            background = roundedBg("#1E293B", "#475569", radiusDp = 15f, strokeDp = 1f)
            setOnClickListener { onClick() }
        }

    private fun removeOverlayWindows() {
        rootContainer?.let {
            try {
                windowManager.removeView(it)
            } catch (_: Exception) {
            }
        }
        rootContainer = null
        inkView?.let {
            try {
                windowManager.removeView(it)
            } catch (_: Exception) {
            }
        }
        inkView = null
    }

    private fun showFloatingBubble(message: String, autoHideMs: Long = 8000L) {
        val card = bubbleCard ?: return
        hideBubbleRunnable?.let { mainHandler.removeCallbacks(it) }
        card.text = message
        card.visibility = View.VISIBLE
        val r = Runnable { card.visibility = View.GONE }
        hideBubbleRunnable = r
        mainHandler.postDelayed(r, autoHideMs)
    }

    // MARK: - ExecutorBridge

    override suspend fun captureScreen(): ScreenSnapshot? {
        if (prefs.load().useShizuku && ShizukuShell.isAuthorized()) {
            MiniSkydiveAccessibilityService.overlayVisibilityHook?.invoke(false)
            try {
                delay(28L)
                val snap = withContext(Dispatchers.IO) { ShizukuShell.captureScreenSnapshot() }
                if (snap != null) return snap
            } finally {
                MiniSkydiveAccessibilityService.overlayVisibilityHook?.invoke(true)
            }
        }
        val svc = MiniSkydiveAccessibilityService.activeInstance ?: return null
        return svc.captureScreenSnapshot()
    }

    override suspend fun executeAction(cmd: ActionCommand, snapshot: ScreenSnapshot?): Boolean {
        val svcForTap = MiniSkydiveAccessibilityService.activeInstance
        val effective = if (snapshot != null && svcForTap != null && cmd.verb in TAP_REFINE_VERBS) {
            try {
                refineTapCommand(cmd, snapshot, svcForTap)
            } catch (e: Exception) {
                AppLog.log("Tap", "refine failed: ${e.message}")
                cmd
            }
        } else {
            cmd
        }
        if (effective == null) {
            AppLog.log("Tap", "label not found: ${cmd.text.take(60)}")
            mainHandler.post { showFloatingBubble("ไม่พบปุ่ม \"${cmd.text.take(40)}\" บนหน้าจอ", 4500L) }
            return false
        }
        if (prefs.load().useShizuku && ShizukuShell.isAuthorized()) {
            val ok = withContext(Dispatchers.IO) {
                ShizukuShell.executeAction(effective, snapshot) { px, py ->
                    mainHandler.post { inkView?.showTouchRipple(px, py) }
                }
            }
            if (ok) return true
        }
        val svc = MiniSkydiveAccessibilityService.activeInstance ?: return false
        return svc.performCommand(effective, snapshot) { px, py ->
            inkView?.showTouchRipple(px, py)
        }
    }

    /**
     * Snap model tap coordinates to real accessibility nodes and resolve `tap_text` labels.
     * Returns null when a label command has no match and no coordinate hint.
     */
    private fun refineTapCommand(
        cmd: ActionCommand,
        snap: ScreenSnapshot,
        svc: MiniSkydiveAccessibilityService,
    ): ActionCommand? {
        val frameW = snap.width
        val frameH = snap.height
        val physW = snap.physWidth
        val physH = snap.physHeight
        val nodes = svc.collectTapNodes()
        if (cmd.verb == "tap_text") {
            val hasHint = cmd.x > 0f || cmd.y > 0f
            val hint = if (hasHint) {
                CoordinateMapper.toPhysical(cmd.x, cmd.y, frameW, frameH, physW, physH)
            } else null
            val hit = TapTargetResolver.findLabel(
                label = cmd.text,
                hintX = hint?.first,
                hintY = hint?.second,
                nodes = nodes,
                screenW = physW,
                screenH = physH,
            )
            val target = hit ?: hint
            if (target == null) return null
            if (hit == null) {
                AppLog.log("Tap", "label '${cmd.text.take(60)}' not found, using hint")
            } else {
                AppLog.log("Tap", "text '${cmd.text.take(60)}' -> (${hit.first.roundToInt()},${hit.second.roundToInt()}) [${nodes.size} nodes]")
            }
            val (fx, fy) = CoordinateMapper.toFrame(target.first, target.second, frameW, frameH, physW, physH)
            return cmd.copy(verb = "click", x = fx, y = fy)
        }
        val (px, py) = CoordinateMapper.toPhysical(cmd.x, cmd.y, frameW, frameH, physW, physH)
        val snapped = TapTargetResolver.snapPoint(px, py, nodes, physW, physH) ?: return cmd
        val (fx, fy) = CoordinateMapper.toFrame(snapped.first, snapped.second, frameW, frameH, physW, physH)
        AppLog.log(
            "Tap",
            "snap (${px.roundToInt()},${py.roundToInt()}) -> (${snapped.first.roundToInt()},${snapped.second.roundToInt()}) [${nodes.size} nodes]"
        )
        return cmd.copy(x = fx, y = fy)
    }

    override fun onOverlayCommand(cmd: ActionCommand, snapshot: ScreenSnapshot?) {
        inkView?.applyOverlayCommand(cmd, snapshot)
    }

    override fun onAssistantSay(text: String) {
        mainHandler.post {
            touchWakeSession()
            showFloatingBubble(text, autoHideMs = 10_000L)
            AppLog.log("Say", text.take(200))
            speakAssistant(text)
        }
    }

    private fun initTts() {
        try {
            val listener = TextToSpeech.OnInitListener { status ->
                mainHandler.post { handleTtsInit(status) }
            }
            tts = TextToSpeech(this, listener)
        } catch (e: Exception) {
            ttsReady = false
            AppLog.log("TTS", "init exception: ${e.message}")
        }
    }

    private fun handleTtsInit(status: Int) {
        val engine = tts
        if (status == TextToSpeech.SUCCESS && engine != null) {
            val thai = Locale.forLanguageTag("th-TH")
            val langResult = engine.setLanguage(thai)
            if (langResult == TextToSpeech.LANG_MISSING_DATA || langResult == TextToSpeech.LANG_NOT_SUPPORTED) {
                engine.setLanguage(Locale.getDefault())
            }
            engine.setSpeechRate(1.05f)
            ttsReady = true
            AppLog.log("TTS", "ready lang=${engine.language}")
            val pending = pendingSpeak
            pendingSpeak = null
            if (!pending.isNullOrBlank()) speakNow(pending)
        } else {
            ttsReady = false
            AppLog.log("TTS", "init failed status=$status")
        }
    }

    private fun speakAssistant(text: String) {
        val clean = text.trim().take(600)
        if (clean.isEmpty()) return
        stopVoiceOutput()
        val settings = prefs.load()
        val useLive = AppPreferences.normalizeLlmMode(settings.llmMode) == "gemini_live" &&
            settings.liveVoiceReply &&
            settings.llmApiKey.isNotBlank()
        if (!useLive) {
            speakWithTts(clean)
            return
        }
        val client = liveVoiceClient
        if (client == null) {
            speakWithTts(clean)
            return
        }
        val seq = speechSeq
        val model = settings.llmModel.ifBlank { GeminiModelCatalog.DEFAULT_LIVE_MODEL }
        AppLog.log("VoiceLive", "request model=$model chars=${clean.length}")
        speechJob = serviceScope.launch(Dispatchers.IO) {
            val player = LiveAudioPlayer()
            activeVoicePlayer = player
            val wroteAudio = AtomicBoolean(false)
            var playerStarted = false
            var transcript = ""
            var failure: Throwable? = null
            try {
                transcript = client.speak(
                    settings = settings,
                    text = clean,
                    onAudioChunk = { chunk ->
                        if (!playerStarted) {
                            player.start(chunk.sampleRate)
                            playerStarted = true
                        }
                        if (!player.write(chunk.pcm16le)) throw IOException("AudioTrack write failed")
                        wroteAudio.set(true)
                    },
                    onTranscript = { _ -> },
                )
            } catch (e: Throwable) {
                failure = e
                if (e is CancellationException) throw e
            } finally {
                if (wroteAudio.get()) player.finish() else player.stop()
                if (activeVoicePlayer === player) activeVoicePlayer = null
            }
            val played = wroteAudio.get()
            mainHandler.post {
                if (seq != speechSeq) return@post
                if (played) {
                    AppLog.log("VoiceLive", "played transcript=${transcript.take(160)}")
                    if (transcript.isNotBlank()) showFloatingBubble(transcript, autoHideMs = 8000L)
                } else {
                    val reason = failure?.message ?: "no audio"
                    AppLog.log("VoiceLive", "fallback TTS: ${reason.take(160)}")
                    speakWithTts(clean)
                }
            }
        }
    }

    private fun speakWithTts(text: String) {
        if (!ttsReady) {
            pendingSpeak = text
            return
        }
        speakNow(text)
    }

    private fun stopVoiceOutput() {
        speechSeq++
        speechJob?.cancel()
        speechJob = null
        pendingSpeak = null
        runCatching { liveVoiceClient?.cancelActive() }
        activeVoicePlayer?.stop()
        activeVoicePlayer = null
        runCatching { tts?.stop() }
    }

    private fun speakNow(text: String) {
        val engine = tts ?: return
        runCatching {
            engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, "miniskydive-say-${System.currentTimeMillis()}")
        }.onFailure { AppLog.log("TTS", "speak failed: ${it.message}") }
    }

    private fun releaseTts() {
        pendingSpeak = null
        ttsReady = false
        runCatching {
            tts?.stop()
            tts?.shutdown()
        }
        tts = null
    }

    override fun onStateChanged(state: BrainState, detail: String) {
        mainHandler.post {
            AppLog.log("State", "$state ${detail.take(80)}")
            lastBrainState = state
            renderBrainStatus()
        }
    }

    private fun renderBrainStatus() {
        val badge = statusBadge ?: return
        val routine = activeRoutineLabel
        if (routine != null && lastBrainState != BrainState.WORKING && lastBrainState != BrainState.PLANNING) {
            badge.text = "● $routine"
            badge.setTextColor(Color.parseColor("#38BDF8"))
            badge.background = roundedBg("#2438BDF8", "#38BDF8", radiusDp = 18f, strokeDp = 1f)
            stopButton?.visibility = View.VISIBLE
            return
        }
        val settings = prefs.load()
        if (settings.wakeWordEnabled && brain.isLiveListening() &&
            lastBrainState != BrainState.WORKING && lastBrainState != BrainState.PLANNING
        ) {
            if (wakeSessionActive) {
                badge.text = "● ปลุกแล้ว · ฟังคำสั่ง"
                badge.setTextColor(Color.parseColor("#10B981"))
                badge.background = roundedBg("#2610B981", "#10B981", radiusDp = 18f, strokeDp = 1f)
            } else {
                val primary = WakeWordMatcher.primaryWord(settings.wakeWords)
                badge.text = "● พร้อมปลุก \"$primary\""
                badge.setTextColor(Color.parseColor("#F59E0B"))
                badge.background = roundedBg("#24F59E0B", "#F59E0B", radiusDp = 18f, strokeDp = 1f)
            }
            stopButton?.visibility = View.GONE
            return
        }
        val (title, fg, border) = when (lastBrainState) {
            BrainState.LISTENING -> Triple("● กำลังฟัง", "#10B981", "#10B981")
            BrainState.WORKING -> Triple("● กำลังทำงาน", "#38BDF8", "#38BDF8")
            BrainState.PLANNING -> Triple("● กำลังตรวจสอบ", "#818CF8", "#818CF8")
            BrainState.PAUSED -> Triple("● หยุดชั่วคราว", "#F59E0B", "#F59E0B")
            BrainState.IDLE -> Triple("● พร้อม", "#94A3B8", "#64748B")
        }
        badge.text = title
        badge.setTextColor(Color.parseColor(fg))
        badge.background = roundedBg("#240F172A", border, radiusDp = 18f, strokeDp = 1f)
        stopButton?.visibility = if (lastBrainState == BrainState.WORKING || lastBrainState == BrainState.PLANNING) {
            View.VISIBLE
        } else {
            View.GONE
        }
    }

    override fun annotateCrosshair(snapshot: ScreenSnapshot, frameX: Float, frameY: Float): ScreenSnapshot =
        MiniSkydiveAccessibilityService.annotateCrosshairOnJpeg(snapshot, frameX, frameY)

    override fun onExitRequested() {
        mainHandler.post { shutdownAndExit() }
    }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    private fun roundedBg(fillHex: String, strokeHex: String, radiusDp: Float, strokeDp: Float): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusDp * resources.displayMetrics.density
            setColor(Color.parseColor(fillHex))
            setStroke((strokeDp * resources.displayMetrics.density).toInt().coerceAtLeast(1), Color.parseColor(strokeHex))
        }

    companion object {
        private const val CHANNEL_ID = "miniskydive_companion"
        private const val NOTIF_ID = 8790
        const val ACTION_STOP_SERVICE = "ai.miniskydive.app.STOP_COMPANION"
        const val ACTION_INTERRUPT_TASK = "ai.miniskydive.app.INTERRUPT_TASK"
        const val ACTION_RESET_SESSION = "ai.miniskydive.app.RESET_SESSION"
        private val TAP_REFINE_VERBS = setOf("click", "double_click", "right_click", "tap_text")

        @Volatile
        var isRunningService: Boolean = false
    }
}
