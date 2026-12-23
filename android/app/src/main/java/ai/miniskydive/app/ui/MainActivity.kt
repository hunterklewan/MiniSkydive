package ai.miniskydive.app.ui

import ai.miniskydive.app.R
import ai.miniskydive.app.brain.AgentSettings
import ai.miniskydive.app.brain.AppLog
import ai.miniskydive.app.brain.AppPreferences
import ai.miniskydive.app.brain.GeminiModelCatalog
import ai.miniskydive.app.brain.WakeWordMatcher
import ai.miniskydive.app.service.FloatingCompanionService
import ai.miniskydive.app.service.MiniSkydiveAccessibilityService
import ai.miniskydive.app.service.ShizukuShell
import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import rikka.shizuku.Shizuku

class MainActivity : AppCompatActivity() {

    private lateinit var prefs: AppPreferences

    private lateinit var accStatusLabel: TextView
    private lateinit var overlayStatusLabel: TextView
    private lateinit var micStatusLabel: TextView
    private lateinit var shizukuStatusLabel: TextView
    private lateinit var shizukuToggle: CheckBox
    private var restrictedTipView: View? = null
    private var headerStopBtn: TextView? = null

    private lateinit var llmUrlField: EditText
    private lateinit var llmModelField: EditText
    private lateinit var llmKeyField: EditText
    private lateinit var llmModeOpenAiRadio: RadioButton
    private lateinit var llmModeGeminiRadio: RadioButton
    private lateinit var workerSection: LinearLayout
    private lateinit var workerModelField: EditText
    private lateinit var workerThinkingField: EditText
    private lateinit var liveVoiceToggle: CheckBox
    private val workerPresetRows = mutableMapOf<String, TextView>()
    private var logTextView: TextView? = null

    @Volatile
    private var shizukuAutoEnableInFlight = false

    private val shizukuListener = Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
        if (requestCode == SHIZUKU_REQUEST_CODE) {
            val ok = grantResult == PackageManager.PERMISSION_GRANTED
            refreshPermissionBadges()
            Toast.makeText(
                this,
                if (ok) "อนุญาต Shizuku แล้ว กำลังเปิด Accessibility ให้อัตโนมัติ" else "Shizuku ถูกปฏิเสธสิทธิ์",
                Toast.LENGTH_SHORT
            ).show()
            if (ok) tryAutoEnableAccessibilityViaShizuku(showToast = true)
        }
    }

    companion object {
        private const val SHIZUKU_REQUEST_CODE = 2025
    }

    private lateinit var asrThaiRadio: RadioButton
    private lateinit var asrSenseVoiceRadio: RadioButton
    private lateinit var asrRemoteRadio: RadioButton
    private lateinit var asrGeminiRadio: RadioButton
    private lateinit var asrUrlRow: View
    private lateinit var asrKeyRow: View
    private lateinit var remoteAsrBox: LinearLayout
    private lateinit var asrUrlField: EditText
    private lateinit var asrModelField: EditText
    private lateinit var asrKeyField: EditText
    private lateinit var wakeWordToggle: CheckBox
    private val wakePresetChecks = mutableMapOf<String, CheckBox>()
    private lateinit var wakeWordsField: EditText
    private lateinit var wakeFollowUpField: EditText
    private var wakePresetUpdating = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppLog.init(applicationContext)
        prefs = AppPreferences(this)
        window.statusBarColor = Color.parseColor("#0B0F19")
        setContentView(buildRootLayout())
        populateFromPrefs(prefs.load())
        runCatching { Shizuku.addRequestPermissionResultListener(shizukuListener) }
    }

    override fun onResume() {
        super.onResume()
        refreshPermissionBadges()
        refreshLogView()
        tryAutoEnableAccessibilityViaShizuku(showToast = false)
    }

    override fun onDestroy() {
        runCatching { Shizuku.removeRequestPermissionResultListener(shizukuListener) }
        super.onDestroy()
    }

    private fun buildRootLayout(): View {
        val scroll = ScrollView(this).apply {
            setBackgroundColor(Color.parseColor("#0B0F19"))
            isFillViewport = true
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(22), dp(18), dp(140))
        }

        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, dp(16))
        }
        val logoView = ImageView(this).apply {
            setImageResource(R.drawable.brand_mark)
        }
        headerRow.addView(logoView, LinearLayout.LayoutParams(dp(46), dp(46)).apply {
            rightMargin = dp(12)
        })
        val titleCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        titleCol.addView(TextView(this).apply {
            text = "MiniSkydive"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            paint.isFakeBoldText = true
        })
        titleCol.addView(TextView(this).apply {
            text = "You Speak, I Act"
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        })
        headerRow.addView(titleCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        val topStop = TextView(this).apply {
            text = "หยุดทำงาน"
            visibility = if (FloatingCompanionService.isRunningService) View.VISIBLE else View.GONE
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            paint.isFakeBoldText = true
            setPadding(dp(12), dp(7), dp(12), dp(7))
            background = cardDrawable("#E11D48", "#FB7185", 12f)
            setOnClickListener { stopCompanionService() }
        }
        headerStopBtn = topStop
        headerRow.addView(topStop)
        root.addView(headerRow)

        // 1. Permissions Card
        val permCard = sectionCard("ระบบสิทธิ์")
        accStatusLabel = statusTag()
        permCard.addView(
            permissionRow(
                "บริการการเข้าถึง (Accessibility)",
                "จับภาพหน้าจอเมื่อต้องใช้ และสั่งแตะ/ปัด/พิมพ์ (ไม่ใช่แชร์หน้าจอสด)",
                accStatusLabel,
                "เปิดใช้งาน"
            ) {
                if (ShizukuShell.isAuthorized()) {
                    tryAutoEnableAccessibilityViaShizuku(showToast = true)
                } else if (ShizukuShell.isServiceRunning()) {
                    ShizukuShell.requestPermission(SHIZUKU_REQUEST_CODE)
                } else {
                    startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                }
            }
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val tipBtn = actionChip("ถ้าเปิดสวิตช์ไม่ได้: ไปที่ข้อมูลแอป → ⋮ → อนุญาต Restricted settings") {
                val intent = Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:$packageName")
                )
                startActivity(intent)
            }
            restrictedTipView = tipBtn
            permCard.addView(tipBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(10)
            })
        }

        overlayStatusLabel = statusTag()
        permCard.addView(
            permissionRow("หน้าต่างลอย (Overlay)", "แสดงแคปซูลเสียงและคำอธิบายบนหน้าจอเหนือแอปอื่น", overlayStatusLabel, "เปิดใช้งาน") {
                val intent = Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName")
                )
                startActivity(intent)
            }
        )

        micStatusLabel = statusTag()
        permCard.addView(
            permissionRow("ไมโครโฟน", "รับคำสั่งเสียงและหยุดการทำงานได้ทันที", micStatusLabel, "อนุญาต") {
                val perms = mutableListOf(Manifest.permission.RECORD_AUDIO)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    perms.add(Manifest.permission.POST_NOTIFICATIONS)
                }
                ActivityCompat.requestPermissions(this, perms.toTypedArray(), 101)
            }
        )

        shizukuStatusLabel = statusTag()
        permCard.addView(
            permissionRow(
                "สิทธิ์ Shizuku (ไม่บังคับ)",
                "ใช้ Shizuku จับภาพ/สั่งแตะ และเปิด Accessibility ให้อัตโนมัติ",
                shizukuStatusLabel,
                "อนุญาต"
            ) {
                if (!ShizukuShell.isServiceRunning()) {
                    Toast.makeText(this, "Shizuku ยังไม่ทำงาน: กรุณาเริ่ม Shizuku ผ่าน Wireless debugging/ADB ก่อน", Toast.LENGTH_LONG).show()
                } else if (ShizukuShell.isAuthorized()) {
                    Toast.makeText(this, "Shizuku อนุญาตแล้ว", Toast.LENGTH_SHORT).show()
                    tryAutoEnableAccessibilityViaShizuku(showToast = true)
                } else if (!ShizukuShell.requestPermission(SHIZUKU_REQUEST_CODE)) {
                    if (ShizukuShell.isAuthorized()) {
                        Toast.makeText(this, "Shizuku อนุญาตแล้ว", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        )
        shizukuToggle = CheckBox(this).apply {
            text = "ใช้ Shizuku จับภาพและสั่งแตะ (ถ้าไม่ได้จะใช้ Accessibility แทน)"
            setTextColor(Color.parseColor("#CBD5E1"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setOnCheckedChangeListener { _, _ -> refreshPermissionBadges() }
        }
        permCard.addView(shizukuToggle)
        root.addView(permCard, cardParams())

        // 2. Vision LLM Config Card
        val llmCard = sectionCard("ตั้งค่าโมเดล")

        val llmModeGroup = RadioGroup(this).apply { orientation = RadioGroup.VERTICAL }
        llmModeOpenAiRadio = RadioButton(this).apply {
            id = View.generateViewId()
            text = "OpenAI-compatible HTTP Vision"
            setTextColor(Color.parseColor("#E2E8F0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
        }
        llmModeGeminiRadio = RadioButton(this).apply {
            id = View.generateViewId()
            text = "Gemini Live (WebSocket เรียลไทม์)"
            setTextColor(Color.parseColor("#E2E8F0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
        }
        llmModeGroup.addView(llmModeOpenAiRadio)
        llmModeGroup.addView(llmModeGeminiRadio)
        llmCard.addView(llmModeGroup)

        llmUrlField = inputBox("https://api.example.com/v1")
        llmModelField = inputBox("เช่น gemini-4-live หรือชื่อโมเดล")
        llmKeyField = inputBox("AIza... หรือ sk-...", secret = true)
        val llmUrlRow = labeledInputRow("Base URL", llmUrlField)
        llmCard.addView(llmUrlRow)
        llmCard.addView(labeledInputRow("Model", llmModelField))
        llmCard.addView(labeledInputRow("API Key", llmKeyField))
        llmCard.addView(TextView(this).apply {
            text = "ความจำบริบทสูงสุด 50,000 tokens เมื่อเกินจะบีบอัดเป็นสรุปอัตโนมัติและเก็บภาพหน้าจอล่าสุดไว้"
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setPadding(0, dp(2), 0, dp(4))
        })

        workerSection = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(8), 0, 0)
        }
        workerSection.addView(TextView(this).apply {
            text = "Worker Model (สมองทำงานบนหน้าจอ) — โมเดลฟรีให้เลือก"
            setTextColor(Color.parseColor("#A5B4FC"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            paint.isFakeBoldText = true
            setPadding(0, 0, 0, dp(3))
        })
        workerSection.addView(TextView(this).apply {
            text = "ใช้คีย์ Gemini เดียวกัน อ่านหน้าจอและสั่งงานเป็น loop แยกจาก Live model — เลือกตามความเร็ว/ความฉลาด"
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setPadding(0, 0, 0, dp(7))
        })
        for (preset in GeminiModelCatalog.WORKER_PRESETS) {
            val row = TextView(this).apply {
                text = "${preset.label}  ·  ${preset.badge}\n${preset.description}"
                setTextColor(Color.parseColor("#E2E8F0"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                setLineSpacing(0f, 1.08f)
                setPadding(dp(11), dp(8), dp(11), dp(8))
                background = cardDrawable("#0F172A", "#334155", 10f)
                isClickable = true
                setOnClickListener {
                    workerModelField.setText(preset.id)
                    workerThinkingField.setText(preset.thinkingLevel)
                    refreshWorkerPresetStyles()
                }
            }
            workerPresetRows[preset.id] = row
            workerSection.addView(row, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(6) })
        }
        workerModelField = inputBox("gemini-3.5-flash-lite")
        workerThinkingField = inputBox("minimal / low / medium / high")
        workerSection.addView(labeledInputRow("Worker Model (แก้ไขเองได้)", workerModelField))
        workerSection.addView(labeledInputRow("Thinking Level (minimal / low / medium / high)", workerThinkingField))
        workerSection.addView(TextView(this).apply {
            text = "โมเดล 2.5 ใช้ thinking budget; รุ่น 3.8 Flash / 4 Hydrogen ไม่รองรับ minimal ระบบจะปรับเป็น low ให้อัตโนมัติ"
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setPadding(0, dp(1), 0, dp(4))
        })
        llmCard.addView(workerSection)

        liveVoiceToggle = CheckBox(this).apply {
            text = "เสียงตอบจาก Gemini Live (เสียงธรรมชาติผ่าน AudioTrack)\nปิด = ใช้เสียง TTS ของเครื่อง; ถ้า Live ผิดพลาดจะสลับไป TTS ให้อัตโนมัติ"
            setTextColor(Color.parseColor("#E2E8F0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            isChecked = true
            setPadding(0, dp(4), 0, dp(2))
        }
        llmCard.addView(liveVoiceToggle)

        fun applyLlmModeUi(gemini: Boolean) {
            llmUrlRow.visibility = if (gemini) View.GONE else View.VISIBLE
            llmUrlField.hint = if (gemini) "" else "https://api.example.com/v1"
            llmModelField.hint = if (gemini) "gemini-4-live" else "เช่น gemini-4-live หรือชื่อโมเดล"
            workerSection.visibility = if (gemini) View.VISIBLE else View.GONE
            liveVoiceToggle.visibility = if (gemini) View.VISIBLE else View.GONE
        }
        llmModeGroup.setOnCheckedChangeListener { _, checkedId ->
            val gemini = checkedId == llmModeGeminiRadio.id
            val currentModel = AppPreferences.sanitizeAsciiField(llmModelField.text?.toString().orEmpty())
            if (gemini && (currentModel.isEmpty() || currentModel == "gpt-4o" || currentModel == "gemini-2.0-flash-live-001")) {
                llmModelField.setText("gemini-4-live")
            } else if (!gemini && (currentModel.isEmpty() || currentModel == "gemini-4-live" || currentModel == "gemini-2.0-flash-live-001")) {
                llmModelField.setText("gpt-4o")
            }
            applyLlmModeUi(gemini)
        }
        applyLlmModeUi(false)
        root.addView(llmCard, cardParams())

        // 3. Speech Recognition Card
        val asrCard = sectionCard("การรู้จำเสียง")
        val radioGroup = RadioGroup(this).apply {
            orientation = RadioGroup.VERTICAL
        }
        asrThaiRadio = RadioButton(this).apply {
            id = View.generateViewId()
            text = "ออฟไลน์ไทย (Typhoon) — แนะนำ ใช้ฟรี ไม่ใช้ API"
            setTextColor(Color.parseColor("#E2E8F0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
        }
        asrSenseVoiceRadio = RadioButton(this).apply {
            id = View.generateViewId()
            text = "ออฟไลน์หลายภาษา (SenseVoice: จีน/อังกฤษ/ญี่ปุ่น/เกาหลี/กวางตุ้ง)"
            setTextColor(Color.parseColor("#E2E8F0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
        }
        asrRemoteRadio = RadioButton(this).apply {
            id = View.generateViewId()
            text = "API รู้จำเสียงภายนอก"
            setTextColor(Color.parseColor("#E2E8F0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
        }
        asrGeminiRadio = RadioButton(this).apply {
            id = View.generateViewId()
            text = "Gemini API (ใช้คีย์ LLM เดียวกัน รองรับภาษาไทย)"
            setTextColor(Color.parseColor("#E2E8F0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
        }
        radioGroup.addView(asrThaiRadio)
        radioGroup.addView(asrSenseVoiceRadio)
        radioGroup.addView(asrGeminiRadio)
        radioGroup.addView(asrRemoteRadio)
        asrCard.addView(radioGroup)

        remoteAsrBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(0, dp(8), 0, 0)
        }
        asrUrlField = inputBox("https://api.siliconflow.cn/v1/audio/transcriptions")
        asrModelField = inputBox("FunAudioLLM/SenseVoiceSmall")
        asrKeyField = inputBox("ASR Key แยก (เว้นว่างเพื่อใช้ LLM Key)", secret = true)
        asrUrlRow = labeledInputRow("ASR URL", asrUrlField)
        remoteAsrBox.addView(asrUrlRow)
        remoteAsrBox.addView(labeledInputRow("ASR Model", asrModelField))
        asrKeyRow = labeledInputRow("ASR Key", asrKeyField)
        remoteAsrBox.addView(asrKeyRow)
        asrCard.addView(remoteAsrBox)

        radioGroup.setOnCheckedChangeListener { _, checkedId ->
            val mode = when (checkedId) {
                asrRemoteRadio.id -> "remote"
                asrGeminiRadio.id -> "gemini"
                asrSenseVoiceRadio.id -> "sensevoice"
                else -> "local_th"
            }
            applyAsrModeUi(mode)
        }
        asrCard.addView(TextView(this).apply {
            text = "หมายเหตุ: Typhoon ฝังโมเดลไว้ในแอปแล้ว ถอดเสียงไทยออฟไลน์ ใช้โควตา 0 (ไม่ต้องต่อเน็ต/ไม่ใช้ API Key) · SenseVoice รองรับ จีน/อังกฤษ/ญี่ปุ่น/เกาหลี/กวางตุ้ง แต่ไม่รองรับภาษาไทย · Gemini API ใช้คีย์ LLM เดิมและกินโควตา"
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setPadding(0, dp(8), 0, 0)
        })
        asrCard.addView(TextView(this).apply {
            text = "โมเดล Typhoon ASR Real-Time ONNX (juti-ai / SCB 10X) สัญญาอนุญาต CC BY 4.0"
            setTextColor(Color.parseColor("#64748B"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            setPadding(0, dp(4), 0, 0)
        })
        root.addView(asrCard, cardParams())

        // 3b. Wake word + post-wake follow-up session
        val wakeCard = sectionCard("คำปลุกและโหมดสนทนาต่อเนื่อง (Wake Word)")
        wakeWordToggle = CheckBox(this).apply {
            text = "เปิดใช้คำปลุก — สแตนบายรอฟังคำปลุก (ถอดเสียงไทยในเครื่อง 0 โทเค็น)\nปิด = ฟังทุกคำสั่งตลอดเวลาแบบเดิม"
            setTextColor(Color.parseColor("#E2E8F0"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            isChecked = true
            setPadding(0, dp(2), 0, dp(4))
        }
        wakeCard.addView(wakeWordToggle)
        wakeCard.addView(TextView(this).apply {
            text = "เลือกคำปลุก (เลือกได้หลายคำ หรือพิมพ์คำกำหนดเองด้านล่าง)"
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setPadding(0, dp(4), 0, dp(2))
        })
        val wakePresetBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        for (word in WakeWordMatcher.PRESET_WAKE_WORDS) {
            val cb = CheckBox(this).apply {
                text = word + if (word == WakeWordMatcher.DEFAULT_WAKE_WORD) "  (ค่าเริ่มต้น)" else ""
                setTextColor(Color.parseColor("#E2E8F0"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setPadding(0, 0, 0, 0)
                setOnCheckedChangeListener { _, _ ->
                    if (!wakePresetUpdating) updateWakeWordsFromPresets()
                }
            }
            wakePresetChecks[word] = cb
            wakePresetBox.addView(cb)
        }
        wakeCard.addView(wakePresetBox)
        wakeWordsField = inputBox("ไอโบ, จาร์วิส (คั่นด้วย , หรือขึ้นบรรทัดใหม่)")
        wakeWordsField.setOnFocusChangeListener { _, hasFocus ->
            if (!hasFocus && ::wakeWordsField.isInitialized) refreshWakePresetChecks()
        }
        wakeCard.addView(labeledInputRow("คำปลุกทั้งหมด (แก้ไข/เพิ่มเองได้)", wakeWordsField))
        wakeFollowUpField = inputBox("25").apply { inputType = InputType.TYPE_CLASS_NUMBER }
        wakeCard.addView(labeledInputRow("เวลารอคำสั่งต่อเนื่องหลังปลุก (วินาที 10–120)", wakeFollowUpField))
        wakeCard.addView(TextView(this).apply {
            text = "หลังพูดคำปลุก แอปจะเล่นเสียงติ๊งและเปิดหน้าต่างสนทนา: พูดคำสั่งต่อได้ทันทีโดยไม่ต้องพูดคำปลุกซ้ำ (หรือพูดพร้อมกัน เช่น \"ไอโบ เปิด facebook\" ก็ได้) หลังตอบหรือสั่งงานเสร็จจะรอคำสั่งต่อจนครบเวลาแล้วกลับไปสแตนบายอัตโนมัติ — เงียบ/ไม่มีคำสั่งจะไม่เรียกโมเดล ใช้ Typhoon ในเครื่องตอนสแตนบายจึงไม่กินโทเค็นและไม่ต้องต่อเน็ต (โหมดคำสั่งหลังปลุกใช้การรู้จำเสียงด้านบน แนะนำ Typhoon/Gemini สำหรับภาษาไทย)"
            setTextColor(Color.parseColor("#64748B"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            setPadding(0, dp(6), 0, 0)
        })
        root.addView(wakeCard, cardParams())

        // 4. Launch / Stop Buttons
        val launchBtn = primaryButton("บันทึกและเริ่ม", "#4F46E5", "#06B6D4") {
            saveAndLaunchCompanion()
        }
        val stopBtn = primaryButton("หยุดทำงาน", "#1E293B", "#475569") {
            stopCompanionService()
        }
        root.addView(launchBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(6)
        })
        root.addView(stopBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(10)
        })
        val resetBtn = primaryButton("รีเซ็ตความจำ / เริ่มเซสชันใหม่", "#1E293B", "#7C3AED") {
            resetCompanionSession()
        }
        root.addView(resetBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(10)
        })
        val resetHint = TextView(this).apply {
            text = "ล้างความจำสนทนา (50k tokens) หยุดงาน/Routine/เสียงที่กำลังเล่น แล้วเริ่มเซสชันใหม่ทันที โดยไม่ล้างการตั้งค่า — พูดว่า \"รีเซ็ต\" หรือ \"ล้างความจำ\" ก็ได้"
            setTextColor(Color.parseColor("#64748B"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            setPadding(0, dp(4), 0, 0)
        }
        root.addView(resetHint)

        val logCard = sectionCard("บันทึกการทำงานล่าสุด (Log)")
        logTextView = TextView(this).apply {
            setTextColor(Color.parseColor("#CBD5E1"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.MONOSPACE
            setLineSpacing(0f, 1.06f)
            setPadding(dp(9), dp(8), dp(9), dp(8))
            background = cardDrawable("#0B1220", "#1E293B", 10f)
            setTextIsSelectable(true)
            text = "ยังไม่มีบันทึก"
        }
        logCard.addView(logTextView, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(8) })
        val logBtnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        logBtnRow.addView(actionChip("รีเฟรช log") { refreshLogView() })
        logBtnRow.addView(actionChip("ล้าง log") {
            AppLog.clear()
            refreshLogView()
        }, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { leftMargin = dp(8) })
        logCard.addView(logBtnRow)
        root.addView(logCard, cardParams())

        scroll.addView(root)
        return scroll
    }

    private fun populateFromPrefs(s: AgentSettings) {
        llmUrlField.setText(s.llmBaseUrl)
        llmModelField.setText(s.llmModel)
        llmKeyField.setText(s.llmApiKey)
        workerModelField.setText(s.workerModel.ifBlank { GeminiModelCatalog.DEFAULT_WORKER_MODEL })
        workerThinkingField.setText(s.workerThinkingLevel)
        liveVoiceToggle.isChecked = s.liveVoiceReply
        shizukuToggle.isChecked = s.useShizuku
        val geminiMode = AppPreferences.normalizeLlmMode(s.llmMode) == "gemini_live"
        if (geminiMode) {
            llmModeGeminiRadio.isChecked = true
        } else {
            llmModeOpenAiRadio.isChecked = true
        }
        workerSection.visibility = if (geminiMode) View.VISIBLE else View.GONE
        liveVoiceToggle.visibility = if (geminiMode) View.VISIBLE else View.GONE
        refreshWorkerPresetStyles()
        asrUrlField.setText(s.asrEndpoint)
        asrModelField.setText(s.asrModel)
        asrKeyField.setText(s.asrApiKey)
        when (AppPreferences.normalizeAsrMode(s.asrMode)) {
            "gemini" -> {
                asrGeminiRadio.isChecked = true
                applyAsrModeUi("gemini")
            }
            "remote" -> {
                asrRemoteRadio.isChecked = true
                applyAsrModeUi("remote")
            }
            "sensevoice" -> {
                asrSenseVoiceRadio.isChecked = true
                applyAsrModeUi("sensevoice")
            }
            else -> {
                asrThaiRadio.isChecked = true
                applyAsrModeUi("local_th")
            }
        }
        wakeWordToggle.isChecked = s.wakeWordEnabled
        wakeWordsField.setText(s.wakeWords)
        wakeFollowUpField.setText(s.wakeFollowUpSec.toString())
        refreshWakePresetChecks()
    }

    private fun refreshWakePresetChecks() {
        if (!::wakeWordsField.isInitialized) return
        val selected = WakeWordMatcher.parseWords(wakeWordsField.text?.toString()).map { it.replace(" ", "") }.toSet()
        wakePresetUpdating = true
        for ((word, cb) in wakePresetChecks) {
            cb.isChecked = selected.contains(word.replace(" ", ""))
        }
        wakePresetUpdating = false
    }

    private fun updateWakeWordsFromPresets() {
        if (wakePresetUpdating || !::wakeWordsField.isInitialized) return
        val selected = WakeWordMatcher.PRESET_WAKE_WORDS.filter { wakePresetChecks[it]?.isChecked == true }
        val current = WakeWordMatcher.parseWords(wakeWordsField.text?.toString())
        val custom = current.filter { it.replace(" ", "") !in WakeWordMatcher.PRESET_WAKE_WORDS.map { p -> p.replace(" ", "") } }
        val merged = (selected + custom).ifEmpty { listOf(WakeWordMatcher.DEFAULT_WAKE_WORD) }
        wakeWordsField.setText(WakeWordMatcher.serializeWords(merged.joinToString(",")))
        refreshWakePresetChecks()
    }

    private fun refreshWorkerPresetStyles() {
        if (!::workerModelField.isInitialized) return
        val selected = GeminiModelCatalog.cleanModel(workerModelField.text?.toString())
        for ((id, row) in workerPresetRows) {
            val isSelected = id == selected
            row.background = cardDrawable(
                if (isSelected) "#1E1B4B" else "#0F172A",
                if (isSelected) "#818CF8" else "#334155",
                10f
            )
            row.setTextColor(Color.parseColor(if (isSelected) "#E0E7FF" else "#E2E8F0"))
        }
    }

    private fun refreshLogView() {
        val view = logTextView ?: return
        val text = AppLog.recent(80)
        view.text = text.ifBlank { "ยังไม่มีบันทึก — กดเริ่มผู้ช่วยแล้วลองใช้งานอีกครั้ง" }
    }

    private fun applyAsrModeUi(mode: String) {
        val localOffline = mode == "local_th" || mode == "sensevoice" || mode == "local"
        remoteAsrBox.visibility = if (localOffline) View.GONE else View.VISIBLE
        val gemini = mode == "gemini"
        asrUrlRow.visibility = if (gemini) View.GONE else View.VISIBLE
        asrKeyRow.visibility = if (gemini) View.GONE else View.VISIBLE
        val current = AppPreferences.sanitizeAsciiField(asrModelField.text?.toString().orEmpty())
        if (gemini) {
            asrModelField.hint = GeminiModelCatalog.DEFAULT_ASR_MODEL
            if (current.isEmpty() || current.startsWith("FunAudioLLM/") || current.equals("whisper-1", ignoreCase = true) || current == "gemini-2.5-flash") {
                asrModelField.setText(GeminiModelCatalog.DEFAULT_ASR_MODEL)
            }
        } else if (mode == "remote") {
            asrModelField.hint = "FunAudioLLM/SenseVoiceSmall"
            if (current == "gemini-2.5-flash" || current == GeminiModelCatalog.DEFAULT_ASR_MODEL) {
                asrModelField.setText("FunAudioLLM/SenseVoiceSmall")
            }
        }
    }

    private fun collectSettings(): AgentSettings {
        val existing = prefs.load()
        val gemini = llmModeGeminiRadio.isChecked
        return AgentSettings(
            llmBaseUrl = AppPreferences.sanitizeAsciiField(llmUrlField.text?.toString().orEmpty()),
            llmModel = AppPreferences.sanitizeAsciiField(llmModelField.text?.toString().orEmpty()),
            llmApiKey = AppPreferences.sanitizeAsciiField(llmKeyField.text?.toString().orEmpty()),
            asrMode = when {
                asrThaiRadio.isChecked -> "local_th"
                asrSenseVoiceRadio.isChecked -> "sensevoice"
                asrGeminiRadio.isChecked -> "gemini"
                asrRemoteRadio.isChecked -> "remote"
                else -> "local_th"
            },
            asrEndpoint = AppPreferences.sanitizeAsciiField(asrUrlField.text?.toString().orEmpty()),
            asrModel = AppPreferences.sanitizeAsciiField(asrModelField.text?.toString().orEmpty()),
            asrApiKey = AppPreferences.sanitizeAsciiField(asrKeyField.text?.toString().orEmpty()),
            earlyActionOnPartial = existing.earlyActionOnPartial,
            maxSteps = existing.maxSteps,
            llmMode = if (gemini) "gemini_live" else "openai",
            useShizuku = shizukuToggle.isChecked,
            workerModel = GeminiModelCatalog.cleanModel(workerModelField.text?.toString()).ifBlank {
                GeminiModelCatalog.DEFAULT_WORKER_MODEL
            },
            workerThinkingLevel = GeminiModelCatalog.normalizeThinkingLevel(workerThinkingField.text?.toString()),
            liveVoiceReply = liveVoiceToggle.isChecked,
            wakeWordEnabled = wakeWordToggle.isChecked,
            wakeWords = WakeWordMatcher.serializeWords(wakeWordsField.text?.toString()),
            wakeFollowUpSec = wakeFollowUpField.text?.toString()?.trim()?.toIntOrNull()?.coerceIn(10, 120)
                ?: existing.wakeFollowUpSec,
        )
    }

    private fun saveAndLaunchCompanion() {
        val settings = collectSettings()
        prefs.save(settings)
        AppLog.log(
            "UI",
            "start mode=${settings.llmMode} live=${settings.llmModel} worker=${settings.workerModel} " +
                "thinking=${settings.workerThinkingLevel} asr=${settings.asrMode}/${settings.asrModel} " +
                "liveVoice=${settings.liveVoiceReply} wake=${settings.wakeWordEnabled}/${settings.wakeWords} " +
                "follow=${settings.wakeFollowUpSec}s"
        )

        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, "กรุณาเปิดสิทธิ์ \"หน้าต่างลอย\" ก่อน", Toast.LENGTH_LONG).show()
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            return
        }
        val shizukuReady = settings.useShizuku && ShizukuShell.isAuthorized()
        if (!isAccessibilityEnabled() && !shizukuReady) {
            if (settings.useShizuku) {
                Toast.makeText(this, "บันทึกแล้ว! กรุณาเปิดบริการ Accessibility หรืออนุญาต Shizuku ให้แอปนี้ก่อน", Toast.LENGTH_LONG).show()
            } else {
                Toast.makeText(this, "บันทึกแล้ว! กรุณาเปิดบริการ Accessibility ของ MiniSkydive เพื่อควบคุมหน้าจอ", Toast.LENGTH_LONG).show()
            }
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            return
        }

        val svcIntent = Intent(this, FloatingCompanionService::class.java)
        ContextCompat.startForegroundService(this, svcIntent)
        headerStopBtn?.visibility = View.VISIBLE
        if (settings.useShizuku && ShizukuShell.isAuthorized()) {
            tryAutoEnableAccessibilityViaShizuku(showToast = false)
        }
        val modeLabel = if (settings.llmMode == "gemini_live") "Gemini Live" else "OpenAI-compatible"
        val backendLabel = if (shizukuReady) "Shizuku" else "Accessibility"
        val workerSuffix = if (settings.llmMode == "gemini_live") " · Worker: ${settings.workerModel}" else ""
        val wakeSuffix = if (settings.wakeWordEnabled) " · คำปลุก: ${WakeWordMatcher.primaryWord(settings.wakeWords)}" else ""
        Toast.makeText(this, "เริ่มแคปซูลลอย MiniSkydive แล้ว! โมเดล: $modeLabel$workerSuffix$wakeSuffix · ระบบควบคุม: $backendLabel", Toast.LENGTH_LONG).show()
    }

    private fun resetCompanionSession() {
        if (FloatingCompanionService.isRunningService) {
            try {
                startService(Intent(this, FloatingCompanionService::class.java)
                    .setAction(FloatingCompanionService.ACTION_RESET_SESSION))
                AppLog.log("UI", "reset session requested")
                Toast.makeText(this, "รีเซ็ตความจำ หยุดงาน และเริ่มเซสชันใหม่แล้ว", Toast.LENGTH_SHORT).show()
            } catch (e: Exception) {
                AppLog.log("UI", "reset request failed: ${e.message}")
                Toast.makeText(this, "ส่งคำสั่งรีเซ็ตไม่สำเร็จ: ${e.message}", Toast.LENGTH_LONG).show()
            }
        } else {
            AppLog.log("UI", "reset session (service not running)")
            Toast.makeText(this, "ยังไม่ได้เริ่มผู้ช่วย — ความจำว่างอยู่แล้ว", Toast.LENGTH_SHORT).show()
        }
        refreshPermissionBadges()
        refreshLogView()
    }

    private fun stopCompanionService() {
        val stopIntent = Intent(this, FloatingCompanionService::class.java)
            .setAction(FloatingCompanionService.ACTION_STOP_SERVICE)
        try {
            if (FloatingCompanionService.isRunningService) {
                startService(stopIntent)
            }
        } catch (_: Exception) {
        }
        stopService(Intent(this, FloatingCompanionService::class.java))
        headerStopBtn?.visibility = View.GONE
        Toast.makeText(this, "หยุดทำงานและปิดหน้าต่างลอยแล้ว", Toast.LENGTH_SHORT).show()
    }

    private fun refreshPermissionBadges() {
        val accOk = isAccessibilityEnabled()
        setBadgeState(accStatusLabel, accOk)
        restrictedTipView?.visibility = if (accOk) View.GONE else View.VISIBLE
        setBadgeState(overlayStatusLabel, Settings.canDrawOverlays(this))
        val micOk = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        setBadgeState(micStatusLabel, micOk)
        val shizukuRunning = ShizukuShell.isServiceRunning()
        val shizukuOk = ShizukuShell.isAuthorized()
        shizukuStatusLabel.text = when {
            !shizukuRunning -> "ยังไม่ทำงาน"
            shizukuOk -> "อนุญาตแล้ว"
            else -> "ยังไม่อนุญาต"
        }
        val shizukuColor = when {
            shizukuOk -> "#10B981"
            !shizukuRunning -> "#94A3B8"
            else -> "#F59E0B"
        }
        val shizukuFill = when {
            shizukuOk -> "#1A10B981"
            !shizukuRunning -> "#1A94A3B8"
            else -> "#1AF59E0B"
        }
        shizukuStatusLabel.setTextColor(Color.parseColor(shizukuColor))
        shizukuStatusLabel.background = cardDrawable(shizukuFill, shizukuColor, 12f)
        headerStopBtn?.visibility = if (FloatingCompanionService.isRunningService) View.VISIBLE else View.GONE
    }

    private fun tryAutoEnableAccessibilityViaShizuku(showToast: Boolean) {
        if (isAccessibilityEnabled() || !ShizukuShell.isAuthorized()) return
        if (shizukuAutoEnableInFlight) return
        shizukuAutoEnableInFlight = true
        val component = ComponentName(this, MiniSkydiveAccessibilityService::class.java).flattenToString()
        Thread({
            val ok = ShizukuShell.enableAccessibilityService(component)
            runOnUiThread {
                shizukuAutoEnableInFlight = false
                if (isFinishing || isDestroyed) return@runOnUiThread
                refreshPermissionBadges()
                window.decorView.postDelayed({ if (!isFinishing && !isDestroyed) refreshPermissionBadges() }, 700L)
                if (ok) {
                    if (showToast) Toast.makeText(this, "Shizuku เปิด Accessibility ให้อัตโนมัติแล้ว", Toast.LENGTH_SHORT).show()
                } else if (showToast) {
                    Toast.makeText(this, "Shizuku เปิด Accessibility อัตโนมัติไม่สำเร็จ กรุณาเปิดใน Settings", Toast.LENGTH_LONG).show()
                }
            }
        }, "shizuku-enable-a11y").start()
    }

    private fun isAccessibilityEnabled(): Boolean {
        if (MiniSkydiveAccessibilityService.activeInstance != null) return true
        val expected = ComponentName(this, MiniSkydiveAccessibilityService::class.java).flattenToString()
        val expectedShort = ComponentName(this, MiniSkydiveAccessibilityService::class.java).flattenToShortString()
        val enabled = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
        return enabled.split(':').any { it.equals(expected, ignoreCase = true) || it.equals(expectedShort, ignoreCase = true) }
    }

    private fun setBadgeState(tv: TextView, granted: Boolean) {
        tv.text = if (granted) "เปิดแล้ว" else "ยังไม่เปิด"
        tv.setTextColor(Color.parseColor(if (granted) "#10B981" else "#F59E0B"))
        tv.background = cardDrawable(if (granted) "#1A10B981" else "#1AF59E0B", if (granted) "#10B981" else "#F59E0B", 12f)
    }

    private fun sectionCard(header: String): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(15), dp(14), dp(15), dp(14))
            background = cardDrawable("#131B2E", "#26324D", 16f)
            addView(TextView(context).apply {
                text = header
                setTextColor(Color.parseColor("#38BDF8"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                paint.isFakeBoldText = true
                setPadding(0, 0, 0, dp(10))
            })
        }

    private fun permissionRow(
        title: String,
        desc: String,
        badge: TextView,
        btnLabel: String,
        onGrant: () -> Unit,
    ): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(6), 0, dp(10))
        }
        val left = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        left.addView(TextView(this).apply {
            text = title
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            paint.isFakeBoldText = true
        })
        left.addView(TextView(this).apply {
            text = desc
            setTextColor(Color.parseColor("#94A3B8"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
        })
        row.addView(left, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(badge, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            leftMargin = dp(8)
        })
        val btn = TextView(this).apply {
            text = btnLabel
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(dp(10), dp(6), dp(10), dp(6))
            background = cardDrawable("#312E81", "#6366F1", 10f)
            setOnClickListener { onGrant() }
        }
        row.addView(btn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            leftMargin = dp(8)
        })
        return row
    }

    private fun labeledInputRow(label: String, field: EditText): View {
        val wrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(4), 0, dp(8))
        }
        wrap.addView(TextView(this).apply {
            text = label
            setTextColor(Color.parseColor("#CBD5E1"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(0, 0, 0, dp(4))
        })
        wrap.addView(field, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        return wrap
    }

    private fun inputBox(hintText: String, secret: Boolean = false): EditText =
        EditText(this).apply {
            hint = hintText
            setHintTextColor(Color.parseColor("#64748B"))
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            setSingleLine(true)
            setPadding(dp(12), dp(9), dp(12), dp(9))
            background = cardDrawable("#0F172A", "#334155", 10f)
            inputType = if (secret) {
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            } else {
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            }
        }

    private fun statusTag(): TextView =
        TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setPadding(dp(8), dp(4), dp(8), dp(4))
        }

    private fun actionChip(textStr: String, onClick: () -> Unit): TextView =
        TextView(this).apply {
            text = textStr
            setTextColor(Color.parseColor("#FCD34D"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            setPadding(dp(10), dp(7), dp(10), dp(7))
            background = cardDrawable("#1F2937", "#F59E0B", 10f)
            setOnClickListener { onClick() }
        }

    private fun primaryButton(label: String, c1: String, c2: String, onClick: () -> Unit): TextView =
        TextView(this).apply {
            text = label
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            paint.isFakeBoldText = true
            setPadding(dp(16), dp(13), dp(16), dp(13))
            background = GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(Color.parseColor(c1), Color.parseColor(c2))
            ).apply {
                cornerRadius = dp(14).toFloat()
            }
            setOnClickListener { onClick() }
        }

    private fun cardParams(): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
            bottomMargin = dp(14)
        }

    private fun cardDrawable(fillHex: String, strokeHex: String, radiusDp: Float): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusDp * resources.displayMetrics.density
            setColor(Color.parseColor(fillHex))
            setStroke((1.1f * resources.displayMetrics.density).toInt().coerceAtLeast(1), Color.parseColor(strokeHex))
        }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()
}
