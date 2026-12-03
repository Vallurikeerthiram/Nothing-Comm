package tech.nothing.messages

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.app.admin.DeviceAdminReceiver
import android.app.admin.DevicePolicyManager
import android.app.role.RoleManager
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.ContactsContract
import android.provider.Settings
import android.provider.Telephony
import android.telephony.SmsManager
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

// ============================================================================
// NOTHING OS VOIDCALLER COLOR SYSTEM (Exact match with Nothing OEM Phone App)
// ============================================================================
object NothingColors {
    const val BG_BLACK = 0xFF000000.toInt()
    const val CARD_DARK = 0xFF18181A.toInt()
    const val CARD_ELEVATED = 0xFF242426.toInt()
    const val CARD_STROKE = 0xFF28282C.toInt()
    const val TEXT_PRIMARY = 0xFFF2F2F4.toInt()
    const val TEXT_SECONDARY = 0xFF9E9EA4.toInt()
    const val NOTHING_RED = 0xFFE53935.toInt()
    const val CALL_GREEN = 0xFF1DB954.toInt()
    const val ACCENT_YELLOW = 0xFFF5C518.toInt()
}

// ============================================================================
// 5x7 DOT MATRIX RENDERER & AVATAR VIEW (Exact match with Nothing OEM Phone App)
// ============================================================================
object DotMatrixRenderer {
    private val GLYPHS: Map<Char, Array<String>> = mapOf(
        'A' to arrayOf("01110", "10001", "10001", "11111", "10001", "10001", "10001"),
        'B' to arrayOf("11110", "10001", "10001", "11110", "10001", "10001", "11110"),
        'C' to arrayOf("01110", "10001", "10000", "10000", "10000", "10001", "01110"),
        'D' to arrayOf("11100", "10010", "10001", "10001", "10001", "10010", "11100"),
        'E' to arrayOf("11111", "10000", "10000", "11110", "10000", "10000", "11111"),
        'F' to arrayOf("11111", "10000", "10000", "11110", "10000", "10000", "10000"),
        'G' to arrayOf("01110", "10001", "10000", "10111", "10001", "10001", "01110"),
        'H' to arrayOf("10001", "10001", "10001", "11111", "10001", "10001", "10001"),
        'I' to arrayOf("01110", "00100", "00100", "00100", "00100", "00100", "01110"),
        'J' to arrayOf("00111", "00010", "00010", "00010", "10010", "10010", "01100"),
        'K' to arrayOf("10001", "10010", "10100", "11000", "10100", "10010", "10001"),
        'L' to arrayOf("10000", "10000", "10000", "10000", "10000", "10000", "11111"),
        'M' to arrayOf("10001", "11011", "10101", "10101", "10001", "10001", "10001"),
        'N' to arrayOf("10001", "11001", "10101", "10011", "10001", "10001", "10001"),
        'O' to arrayOf("01110", "10001", "10001", "10001", "10001", "10001", "01110"),
        'P' to arrayOf("11110", "10001", "10001", "11110", "10000", "10000", "10000"),
        'Q' to arrayOf("01110", "10001", "10001", "10001", "10101", "10010", "01101"),
        'R' to arrayOf("11110", "10001", "10001", "11110", "10100", "10010", "10001"),
        'S' to arrayOf("01111", "10000", "10000", "01110", "00001", "00001", "11110"),
        'T' to arrayOf("11111", "00100", "00100", "00100", "00100", "00100", "00100"),
        'U' to arrayOf("10001", "10001", "10001", "10001", "10001", "10001", "01110"),
        'V' to arrayOf("10001", "10001", "10001", "10001", "10001", "01010", "00100"),
        'W' to arrayOf("10001", "10001", "10001", "10101", "10101", "11011", "10001"),
        'X' to arrayOf("10001", "10001", "01010", "00100", "01010", "10001", "10001"),
        'Y' to arrayOf("10001", "10001", "01010", "00100", "00100", "00100", "00100"),
        'Z' to arrayOf("11111", "00001", "00010", "00100", "01000", "10000", "11111"),
        '#' to arrayOf("01010", "11111", "01010", "01010", "11111", "01010", "00000")
    )

    fun getPattern(ch: Char): Array<String> = GLYPHS[ch.uppercaseChar()] ?: GLYPHS['#']!!
}

class DotMatrixAvatarView(
    context: Context,
    private val label: String,
    private val isUnread: Boolean = false
) : View(context) {
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = NothingColors.BG_BLACK
        style = Paint.Style.FILL
    }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = if (isUnread) 0x66E53935 else NothingColors.CARD_STROKE
        style = Paint.Style.STROKE
        strokeWidth = 1.2f * resources.displayMetrics.density
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = if (isUnread) NothingColors.NOTHING_RED else NothingColors.TEXT_PRIMARY
        style = Paint.Style.FILL
    }
    private val iconStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = if (isUnread) NothingColors.NOTHING_RED else NothingColors.TEXT_SECONDARY
        style = Paint.Style.STROKE
        strokeWidth = 1.7f * resources.displayMetrics.density
        strokeCap = Paint.Cap.ROUND
    }
    private val arcRect = RectF()

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val r = (minOf(width, height) / 2f) - strokePaint.strokeWidth
        canvas.drawCircle(cx, cy, r, bgPaint)
        canvas.drawCircle(cx, cy, r, strokePaint)

        val firstAlpha = label.trim().firstOrNull()
        if (firstAlpha != null && firstAlpha.isLetter()) {
            val pattern = DotMatrixRenderer.getPattern(firstAlpha)
            val cols = 5
            val rows = 7
            val gridHeight = height * 0.42f
            val step = gridHeight / (rows - 1)
            val gridWidth = step * (cols - 1)
            val startX = cx - gridWidth / 2f
            val startY = cy - gridHeight / 2f
            val dotRadius = step * 0.34f
            for (row in 0 until rows) {
                val rowStr = pattern[row]
                for (col in 0 until cols) {
                    if (rowStr[col] == '1') {
                        canvas.drawCircle(
                            startX + col * step,
                            startY + row * step,
                            dotRadius,
                            dotPaint
                        )
                    }
                }
            }
        } else {
            val headR = width * 0.11f
            canvas.drawCircle(cx, cy - height * 0.09f, headR, iconStrokePaint)
            val bodyW = width * 0.22f
            val bodyTop = cy + height * 0.05f
            val bodyBottom = cy + height * 0.25f
            arcRect.set(cx - bodyW, bodyTop, cx + bodyW, bodyBottom + height * 0.14f)
            canvas.drawArc(arcRect, 180f, 180f, false, iconStrokePaint)
        }
    }
}

// ============================================================================
// CUSTOM BOTTOM BAR ICON VIEW (Envelope / Compose / Search glyphs)
// ============================================================================
class BottomBarIconView(
    context: Context,
    private val iconType: Int
) : View(context) {
    companion object {
        const val ICON_COMPOSE_PLUS = 0
        const val ICON_MESSAGES_BUBBLE = 1
        const val ICON_SEARCH = 2
    }

    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = NothingColors.TEXT_PRIMARY
        style = Paint.Style.STROKE
        strokeWidth = 2.0f * resources.displayMetrics.density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val path = Path()
    private val rect = RectF()

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val dp = resources.displayMetrics.density

        when (iconType) {
            ICON_COMPOSE_PLUS -> {
                // Clean pencil / compose + icon
                val len = 7.5f * dp
                canvas.drawLine(cx - len, cy, cx + len, cy, strokePaint)
                canvas.drawLine(cx, cy - len, cx, cy + len, strokePaint)
            }
            ICON_MESSAGES_BUBBLE -> {
                // Clean Nothing Messages rounded chat bubble with tail
                val w = 9.5f * dp
                val h = 7.5f * dp
                path.reset()
                rect.set(cx - w, cy - h, cx + w, cy + h - 2f * dp)
                path.addRoundRect(rect, 4f * dp, 4f * dp, Path.Direction.CW)
                canvas.drawPath(path, strokePaint)
                // Two subtle text lines inside bubble
                canvas.drawLine(cx - 4.5f * dp, cy - 2.5f * dp, cx + 4.5f * dp, cy - 2.5f * dp, strokePaint)
                canvas.drawLine(cx - 4.5f * dp, cy + 1.5f * dp, cx + 1.5f * dp, cy + 1.5f * dp, strokePaint)
            }
            ICON_SEARCH -> {
                val r = 6.5f * dp
                canvas.drawCircle(cx - 1.5f * dp, cy - 1.5f * dp, r, strokePaint)
                canvas.drawLine(
                    cx + 3.2f * dp,
                    cy + 3.2f * dp,
                    cx + 8.0f * dp,
                    cy + 8.0f * dp,
                    strokePaint
                )
            }
        }
    }
}

// ============================================================================
// DATA MODELS, OTP DETECTOR & 6-LANGUAGE ON-DEVICE TRANSLATOR
// ============================================================================
data class SmsMessageItem(
    val id: Long,
    val threadId: Long,
    val address: String,
    val body: String,
    val date: Long,
    val type: Int, // 1 = Inbox/Received, 2 = Sent
    val isRead: Boolean,
    val otpCode: String?
)

data class SmsThreadItem(
    val key: String,
    val threadId: Long,
    val address: String,
    val displayName: String,
    val latestBody: String,
    val date: Long,
    val latestType: Int,
    val unreadCount: Int,
    val messageCount: Int,
    val otpCode: String?
)

data class SimpleContact(
    val name: String,
    val number: String
)

object OtpDetector {
    private val otpKeywordRegex = Regex(
        "(?i)\\b(otp|code|verification|verify|passcode|password|pin|login|auth|authentication|one[- ]time|security|secret|aadhaar|bank|upi|txn)\\b"
    )
    private val digitCodeRegex = Regex("\\b(\\d{4,8})\\b")

    fun extractOtp(body: String): String? {
        if (body.length > 600) return null
        if (!otpKeywordRegex.containsMatchIn(body)) return null
        val matches = digitCodeRegex.findAll(body).map { it.groupValues[1] }.toList()
        if (matches.isEmpty()) return null
        // Prefer 6-digit or 4-digit codes that aren't years like 2025/2026 unless only match
        return matches.firstOrNull { it.length == 6 }
            ?: matches.firstOrNull { it.length == 4 && !it.startsWith("202") }
            ?: matches.first()
    }
}

object SixLanguageTranslator {
    val LANGUAGES = listOf("OFF", "HI", "TE", "TA", "KN", "ML", "EN")
    val LANGUAGE_NAMES = mapOf(
        "OFF" to "Original",
        "HI" to "हिन्दी (Hindi)",
        "TE" to "తెలుగు (Telugu)",
        "TA" to "தமிழ் (Tamil)",
        "KN" to "ಕನ್ನಡ (Kannada)",
        "ML" to "മലയാളം (Malayalam)",
        "EN" to "English"
    )

    private val PHRASE_DICT: Map<String, Map<String, String>> = mapOf(
        "HI" to mapOf(
            "otp" to "ओटीपी (एक बार का पासवर्ड)",
            "verification code" to "सत्यापन कोड",
            "do not share" to "किसी के साथ साझा न करें",
            "credited" to "जमा किया गया",
            "debited" to "निकाला गया",
            "account" to "खाता",
            "balance" to "शेष राशि",
            "delivered" to "वितरित किया गया",
            "out for delivery" to "डिलीवरी के लिए निकल चुका है",
            "order" to "ऑर्डर",
            "call me" to "मुझे कॉल करें",
            "where are you" to "आप कहाँ हैं?",
            "on my way" to "मैं रास्ते में हूँ",
            "thank you" to "धन्यवाद",
            "thanks" to "शुक्रिया",
            "meeting" to "मीटिंग",
            "hello" to "नमस्ते",
            "hi" to "नमस्ते",
            "good morning" to "सुप्रभात",
            "good night" to "शुभ रात्रि",
            "please" to "कृपया",
            "payment" to "भुगतान",
            "successful" to "सफल",
            "bank" to "बैंक"
        ),
        "TE" to mapOf(
            "otp" to "ఓటీపీ (ఒకసారి వాడే పాస్‌వర్డ్)",
            "verification code" to "ధృవీకరణ కోడ్",
            "do not share" to "ఎవరితోనూ పంచుకోవద్దు",
            "credited" to "జమ చేయబడింది",
            "debited" to "డెబిట్ చేయబడింది",
            "account" to "ఖాతా",
            "balance" to "నిల్వ",
            "delivered" to "డెలివరీ చేయబడింది",
            "out for delivery" to "డెలివరీకి బయలుదేరింది",
            "order" to "ఆర్డర్",
            "call me" to "నాకు కాల్ చేయండి",
            "where are you" to "మీరు ఎక్కడ ఉన్నారు?",
            "on my way" to "నేను దారిలో ఉన్నాను",
            "thank you" to "ధన్యవాదాలు",
            "thanks" to "ధన్యవాదాలు",
            "meeting" to "సమావేశం",
            "hello" to "నమస్కారం",
            "hi" to "హాయ్",
            "good morning" to "శుభోదయం",
            "good night" to "శుభ రాత్రి",
            "please" to "దయచేసి",
            "payment" to "చెల్లింపు",
            "successful" to "విజయవంతమైంది",
            "bank" to "బ్యాంక్"
        ),
        "TA" to mapOf(
            "otp" to "ஓடிபி (ஒருமுறை கடவுச்சொல்)",
            "verification code" to "சரிபார்ப்பு குறியீடு",
            "do not share" to "யாருடனும் பகிர வேண்டாம்",
            "credited" to "வரவு வைக்கப்பட்டது",
            "debited" to "பற்று வைக்கப்பட்டது",
            "account" to "கணக்கு",
            "balance" to "இருப்பு",
            "delivered" to "டெலிவரி செய்யப்பட்டது",
            "out for delivery" to "டெலிவரிக்கு புறப்பட்டது",
            "order" to "ஆர்டர்",
            "call me" to "என்னை அழைக்கவும்",
            "where are you" to "நீங்கள் எங்கே இருக்கிறீர்கள்?",
            "on my way" to "நான் வழியில் இருக்கிறேன்",
            "thank you" to "நன்றி",
            "thanks" to "நன்றி",
            "meeting" to "கூட்டம்",
            "hello" to "வணக்கம்",
            "hi" to "வணக்கம்",
            "good morning" to "காலை வணக்கம்",
            "good night" to "இனிய இரவு",
            "please" to "தயவுசெய்து",
            "payment" to "கட்டணம்",
            "successful" to "வெற்றிகரமானது",
            "bank" to "வங்கி"
        ),
        "KN" to mapOf(
            "otp" to "ಒಟಿಪಿ (ಏಕಕಾಲಿಕ ಪಾಸ್‌ವರ್ಡ್)",
            "verification code" to "ಪರಿಶೀಲನಾ ಕೋಡ್",
            "do not share" to "யாரೊಂದಿಗೂ ಹಂಚಿಕೊಳ್ಳಬೇಡಿ",
            "credited" to "ಜಮಾ ಮಾಡಲಾಗಿದೆ",
            "debited" to "ಡೆಬಿಟ್ ಮಾಡಲಾಗಿದೆ",
            "account" to "ಖಾತೆ",
            "balance" to "ಬಾಕಿ ಮೊತ್ತ",
            "delivered" to "ತಲುಪಿಸಲಾಗಿದೆ",
            "out for delivery" to "ವಿತರಣೆಗೆ ಹೊರಟಿದೆ",
            "order" to "ಆರ್ಡರ್",
            "call me" to "ನನಗೆ ಕರೆ ಮಾಡಿ",
            "where are you" to "ನೀವು ಎಲ್ಲಿದ್ದೀರಿ?",
            "on my way" to "ನಾನು ದಾರಿಯಲ್ಲಿದ್ದೇನೆ",
            "thank you" to "ಧನ್ಯವಾದಗಳು",
            "thanks" to "ಧನ್ಯವಾದ",
            "meeting" to "ಸಭೆ",
            "hello" to "ನಮಸ್ಕಾರ",
            "hi" to "ನಮಸ್ಕಾರ",
            "good morning" to "ಶುಭೋದಯ",
            "good night" to "ಶುಭ ರಾತ್ರಿ",
            "please" to "ದಯವಿಟ್ಟು",
            "payment" to "ಪಾವತಿ",
            "successful" to "ಯಶಸ್ವಿಯಾಗಿದೆ",
            "bank" to "ಬ್ಯಾಂಕ್"
        ),
        "ML" to mapOf(
            "otp" to "ഒടിപി (വൺ ടൈം പാസ്‌വേഡ്)",
            "verification code" to "പരിശോധനാ കോഡ്",
            "do not share" to "ആരുമായും പങ്കിടരുത്",
            "credited" to "ക്രെഡിറ്റ് ചെയ്തു",
            "debited" to "ഡെബിറ്റ് ചെയ്തു",
            "account" to "അക്കൗണ്ട്",
            "balance" to "ബാലൻസ്",
            "delivered" to "ഡെലിവറി ചെയ്തു",
            "out for delivery" to "ഡെലിവറിക്കായി പുറപ്പെട്ടു",
            "order" to "ഓർഡർ",
            "call me" to "എന്നെ വിളിക്കൂ",
            "where are you" to "നിങ്ങൾ എവിടെയാണ്?",
            "on my way" to "ഞാൻ വഴിയിലാണ്",
            "thank you" to "നന്ദി",
            "thanks" to "നന്ദി",
            "meeting" to "മീറ്റിംഗ്",
            "hello" to "നമസ്കാരം",
            "hi" to "ഹായ്",
            "good morning" to "സുപ്രഭാതം",
            "good night" to "ശുഭരാത്രി",
            "please" to "ദയവായി",
            "payment" to "പേയ്‌മെന്റ്",
            "successful" to "വിജയകരം",
            "bank" to "ബാങ്ക്"
        )
    )

    fun translate(text: String, lang: String): String? {
        if (lang == "OFF") return null
        if (lang == "EN") {
            return "[EN Summary] " + summarizeEnglish(text)
        }
        val dict = PHRASE_DICT[lang] ?: return null
        val lower = text.lowercase(Locale.ROOT)
        val matchedParts = mutableListOf<String>()
        val otp = OtpDetector.extractOtp(text)
        if (otp != null) {
            matchedParts.add("${dict["otp"] ?: "OTP"}: $otp")
        }
        for ((eng, translated) in dict) {
            if (eng != "otp" && lower.contains(eng)) {
                matchedParts.add(translated)
            }
        }
        return if (matchedParts.isNotEmpty()) {
            "[$lang] " + matchedParts.distinct().joinToString(" · ")
        } else {
            "[$lang] $text"
        }
    }

    private fun summarizeEnglish(text: String): String {
        val otp = OtpDetector.extractOtp(text)
        if (otp != null) return "Verification OTP Code: $otp"
        return if (text.length > 90) text.take(87) + "..." else text
    }
}

// ============================================================================
// ULTRA-FAST RAM + SHAREDPREFS SMS CACHE (0ms Frame-1 Startup)
// ============================================================================
object RamSmsCache {
    private const val PREFS_NAME = "nothing_messages_fast_cache"
    private const val KEY_THREADS_JSON = "cached_threads_v1"

    @Volatile
    var cachedThreads: List<SmsThreadItem> = emptyList()

    @Volatile
    var cachedContacts: List<SimpleContact> = emptyList()

    @Volatile
    var contactNameMap: Map<String, String> = emptyMap()

    @Volatile
    var isLoaded: Boolean = false

    private val bgExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val listeners = mutableListOf<() -> Unit>()

    fun addListener(listener: () -> Unit) {
        synchronized(listeners) {
            if (!listeners.contains(listener)) listeners.add(listener)
        }
    }

    fun removeListener(listener: () -> Unit) {
        synchronized(listeners) {
            listeners.remove(listener)
        }
    }

    private fun notifyListeners() {
        mainHandler.post {
            val copy = synchronized(listeners) { listeners.toList() }
            copy.forEach { it.invoke() }
        }
    }

    fun normalizePhoneKey(address: String): String {
        val trimmed = address.trim()
        val digits = trimmed.filter { it.isDigit() }
        // If it contains letters (e.g., JD-HDFCBK, VM-AIRTEL), keep uppercase alphanumeric key
        val hasLetters = trimmed.any { it.isLetter() }
        if (hasLetters) {
            return trimmed.uppercase(Locale.ROOT)
        }
        if (digits.length >= 10) {
            return digits.takeLast(10)
        }
        return if (digits.isNotEmpty()) digits else trimmed.uppercase(Locale.ROOT)
    }

    fun resolveContactName(address: String): String {
        val key = normalizePhoneKey(address)
        return contactNameMap[key] ?: address
    }

    fun loadFromDiskSnapshot(context: Context) {
        if (cachedThreads.isNotEmpty()) return
        try {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val raw = prefs.getString(KEY_THREADS_JSON, null) ?: return
            val arr = JSONArray(raw)
            val list = ArrayList<SmsThreadItem>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val otp = o.optString("otp", "").takeIf { it.isNotEmpty() }
                list.add(
                    SmsThreadItem(
                        key = o.optString("key"),
                        threadId = o.optLong("threadId"),
                        address = o.optString("address"),
                        displayName = o.optString("displayName"),
                        latestBody = o.optString("latestBody"),
                        date = o.optLong("date"),
                        latestType = o.optInt("latestType", 1),
                        unreadCount = o.optInt("unreadCount", 0),
                        messageCount = o.optInt("messageCount", 1),
                        otpCode = otp
                    )
                )
            }
            if (list.isNotEmpty()) {
                cachedThreads = list
                isLoaded = true
            }
        } catch (_: Exception) {
        }
    }

    private fun saveToDiskSnapshot(context: Context, threads: List<SmsThreadItem>) {
        try {
            val arr = JSONArray()
            threads.take(60).forEach { item ->
                val o = JSONObject()
                o.put("key", item.key)
                o.put("threadId", item.threadId)
                o.put("address", item.address)
                o.put("displayName", item.displayName)
                o.put("latestBody", item.latestBody)
                o.put("date", item.date)
                o.put("latestType", item.latestType)
                o.put("unreadCount", item.unreadCount)
                o.put("messageCount", item.messageCount)
                o.put("otp", item.otpCode ?: "")
                arr.put(o)
            }
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_THREADS_JSON, arr.toString())
                .apply()
        } catch (_: Exception) {
        }
    }

    fun refreshAsync(context: Context, onComplete: (() -> Unit)? = null) {
        val appCtx = context.applicationContext
        bgExecutor.execute {
            try {
                // 1. Load contacts if permitted
                if (ContextCompat.checkSelfPermission(
                        appCtx,
                        Manifest.permission.READ_CONTACTS
                    ) == PackageManager.PERMISSION_GRANTED
                ) {
                    val map = HashMap<String, String>()
                    val contactList = ArrayList<SimpleContact>()
                    val seenKeys = HashSet<String>()
                    appCtx.contentResolver.query(
                        ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                        arrayOf(
                            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                            ContactsContract.CommonDataKinds.Phone.NUMBER
                        ),
                        null,
                        null,
                        ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME + " ASC"
                    )?.use { cursor ->
                        val nameIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
                        val numIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER)
                        while (cursor.moveToNext()) {
                            val name = if (nameIdx >= 0) cursor.getString(nameIdx) ?: "" else ""
                            val number = if (numIdx >= 0) cursor.getString(numIdx) ?: "" else ""
                            if (name.isNotBlank() && number.isNotBlank()) {
                                val norm = normalizePhoneKey(number)
                                if (norm.isNotBlank()) {
                                    map.putIfAbsent(norm, name)
                                    val dedupKey = "$name|$norm"
                                    if (seenKeys.add(dedupKey)) {
                                        contactList.add(SimpleContact(name, number.trim()))
                                    }
                                }
                            }
                        }
                    }
                    contactNameMap = map
                    cachedContacts = contactList
                }

                // 2. Load SMS threads if permitted
                if (ContextCompat.checkSelfPermission(
                        appCtx,
                        Manifest.permission.READ_SMS
                    ) == PackageManager.PERMISSION_GRANTED
                ) {
                    val threadBuilders = LinkedHashMap<String, MutableThreadAcc>()
                    appCtx.contentResolver.query(
                        Telephony.Sms.CONTENT_URI,
                        arrayOf(
                            Telephony.Sms._ID,
                            Telephony.Sms.THREAD_ID,
                            Telephony.Sms.ADDRESS,
                            Telephony.Sms.BODY,
                            Telephony.Sms.DATE,
                            Telephony.Sms.TYPE,
                            Telephony.Sms.READ
                        ),
                        null,
                        null,
                        Telephony.Sms.DATE + " DESC LIMIT 1200"
                    )?.use { c ->
                        val idIdx = c.getColumnIndex(Telephony.Sms._ID)
                        val threadIdx = c.getColumnIndex(Telephony.Sms.THREAD_ID)
                        val addrIdx = c.getColumnIndex(Telephony.Sms.ADDRESS)
                        val bodyIdx = c.getColumnIndex(Telephony.Sms.BODY)
                        val dateIdx = c.getColumnIndex(Telephony.Sms.DATE)
                        val typeIdx = c.getColumnIndex(Telephony.Sms.TYPE)
                        val readIdx = c.getColumnIndex(Telephony.Sms.READ)

                        while (c.moveToNext()) {
                            val address = (if (addrIdx >= 0) c.getString(addrIdx) else null)?.trim().orEmpty()
                            if (address.isEmpty()) continue
                            val threadId = if (threadIdx >= 0) c.getLong(threadIdx) else 0L
                            val body = (if (bodyIdx >= 0) c.getString(bodyIdx) else null) ?: ""
                            val date = if (dateIdx >= 0) c.getLong(dateIdx) else 0L
                            val type = if (typeIdx >= 0) c.getInt(typeIdx) else 1
                            val isRead = (if (readIdx >= 0) c.getInt(readIdx) else 1) == 1
                            val key = normalizePhoneKey(address)

                            val existing = threadBuilders[key]
                            if (existing == null) {
                                val resolvedName = contactNameMap[key] ?: address
                                val otp = OtpDetector.extractOtp(body)
                                threadBuilders[key] = MutableThreadAcc(
                                    key = key,
                                    threadId = threadId,
                                    address = address,
                                    displayName = resolvedName,
                                    latestBody = body,
                                    date = date,
                                    latestType = type,
                                    unreadCount = if (!isRead && type == 1) 1 else 0,
                                    messageCount = 1,
                                    otpCode = otp
                                )
                            } else {
                                existing.messageCount++
                                if (!isRead && type == 1) {
                                    existing.unreadCount++
                                }
                            }
                        }
                    }

                    val built = threadBuilders.values.map { acc ->
                        SmsThreadItem(
                            key = acc.key,
                            threadId = acc.threadId,
                            address = acc.address,
                            displayName = contactNameMap[acc.key] ?: acc.displayName,
                            latestBody = acc.latestBody,
                            date = acc.date,
                            latestType = acc.latestType,
                            unreadCount = acc.unreadCount,
                            messageCount = acc.messageCount,
                            otpCode = acc.otpCode
                        )
                    }
                    cachedThreads = built
                    isLoaded = true
                    saveToDiskSnapshot(appCtx, built)
                }
            } catch (_: Exception) {
            } finally {
                notifyListeners()
                if (onComplete != null) {
                    mainHandler.post { onComplete() }
                }
            }
        }
    }

    private class MutableThreadAcc(
        val key: String,
        val threadId: Long,
        val address: String,
        val displayName: String,
        val latestBody: String,
        val date: Long,
        val latestType: Int,
        var unreadCount: Int,
        var messageCount: Int,
        val otpCode: String?
    )
}

// ============================================================================
// APPLICATION, KEEP-ALIVE SERVICE, BOOT RECEIVER & DEVICE ADMIN
// ============================================================================
class NothingMessagesApp : Application() {
    override fun onCreate() {
        super.onCreate()
        try {
            val dpm = getSystemService(Context.DEVICE_POLICY_SERVICE) as? android.app.admin.DevicePolicyManager
            dpm?.removeActiveAdmin(ComponentName(this, NothingMessagesAdminReceiver::class.java))
        } catch (_: Exception) {}
    }
}

class KeepAliveMessagesService : Service() {
    private var smsObserver: ContentObserver? = null

    override fun onCreate() {
        super.onCreate()
        RamSmsCache.loadFromDiskSnapshot(this)
        RamSmsCache.refreshAsync(this)
        try {
            val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
                override fun onChange(selfChange: Boolean) {
                    super.onChange(selfChange)
                    RamSmsCache.refreshAsync(this@KeepAliveMessagesService)
                }
            }
            contentResolver.registerContentObserver(Telephony.Sms.CONTENT_URI, true, observer)
            smsObserver = observer
        } catch (_: Exception) {
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        return START_STICKY
    }

    override fun onDestroy() {
        smsObserver?.let {
            try {
                contentResolver.unregisterContentObserver(it)
            } catch (_: Exception) {
            }
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}

class KeepAliveBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        RamSmsCache.loadFromDiskSnapshot(context)
        RamSmsCache.refreshAsync(context)
        try {
            context.startService(Intent(context, KeepAliveMessagesService::class.java))
        } catch (_: Exception) {
        }
    }
}

class NothingMessagesAdminReceiver : DeviceAdminReceiver() {
    override fun onDisableRequested(context: Context, intent: Intent): CharSequence {
        return "Nothing OEM Messages is a core system application and cannot be disabled or uninstalled."
    }
}

// ============================================================================
// MANDATORY DEFAULT SMS ROLE RECEIVERS & QUICK-REPLY SERVICE
// ============================================================================
class SmsDeliverReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent == null) return
        val action = intent.action ?: return
        if (action != Telephony.Sms.Intents.SMS_DELIVER_ACTION &&
            action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION
        ) {
            return
        }

        // Avoid duplicate processing if we are default SMS app and receive both SMS_DELIVER and SMS_RECEIVED
        val isDefaultSms = try {
            Telephony.Sms.getDefaultSmsPackage(context) == context.packageName
        } catch (_: Exception) {
            false
        }
        if (action == Telephony.Sms.Intents.SMS_RECEIVED_ACTION && isDefaultSms) {
            return
        }

        val msgs = Telephony.Sms.Intents.getMessagesFromIntent(intent)
        if (msgs.isNullOrEmpty()) return

        val sender = msgs[0].displayOriginatingAddress ?: msgs[0].originatingAddress ?: "Unknown"
        val fullBody = StringBuilder()
        var timestamp = System.currentTimeMillis()
        for (sms in msgs) {
            fullBody.append(sms.displayMessageBody ?: sms.messageBody ?: "")
            if (sms.timestampMillis > 0) timestamp = sms.timestampMillis
        }
        val bodyStr = fullBody.toString()

        // Write to system SMS Inbox when acting as Default SMS app
        if (isDefaultSms) {
            try {
                val values = ContentValues().apply {
                    put(Telephony.Sms.ADDRESS, sender)
                    put(Telephony.Sms.BODY, bodyStr)
                    put(Telephony.Sms.DATE, timestamp)
                    put(Telephony.Sms.READ, 0)
                    put(Telephony.Sms.SEEN, 0)
                    put(Telephony.Sms.TYPE, Telephony.Sms.MESSAGE_TYPE_INBOX)
                }
                context.contentResolver.insert(Telephony.Sms.Inbox.CONTENT_URI, values)
            } catch (_: Exception) {
            }
        }

        RamSmsCache.refreshAsync(context)
        postIncomingSmsNotification(context, sender, bodyStr)
    }

    private fun postIncomingSmsNotification(context: Context, sender: String, body: String) {
        try {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channelId = "nothing_oem_sms_high"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val ch = NotificationChannel(
                    channelId,
                    "Incoming Messages",
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = "Nothing OEM SMS & OTP Notifications"
                    enableVibration(true)
                }
                nm.createNotificationChannel(ch)
            }

            val displayName = RamSmsCache.resolveContactName(sender)
            val openIntent = Intent(context, MainActivity::class.java).apply {
                putExtra("open_address", sender)
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val openPi = PendingIntent.getActivity(
                context,
                sender.hashCode(),
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Notification.Builder(context, channelId)
            } else {
                @Suppress("DEPRECATION")
                Notification.Builder(context)
            }

            val otp = OtpDetector.extractOtp(body)
            val title = if (otp != null) "$displayName · OTP $otp" else displayName

            builder.setSmallIcon(android.R.drawable.sym_action_email)
                .setContentTitle(title)
                .setContentText(body)
                .setStyle(Notification.BigTextStyle().bigText(body))
                .setColor(NothingColors.NOTHING_RED)
                .setAutoCancel(true)
                .setContentIntent(openPi)

            nm.notify(sender.hashCode(), builder.build())
        } catch (_: Exception) {
        }
    }
}

class MmsWapPushDeliverReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        RamSmsCache.refreshAsync(context)
    }
}

class HeadlessSmsSendService : Service() {
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "android.intent.action.RESPOND_VIA_MESSAGE") {
            val extras = intent.extras
            val message = extras?.getCharSequence(Intent.EXTRA_TEXT)?.toString()
            val uri = intent.data
            val recipient = uri?.schemeSpecificPart?.substringBefore("?")?.trim()
            if (!recipient.isNullOrEmpty() && !message.isNullOrEmpty()) {
                try {
                    val smsManager = SmsManager.getDefault()
                    val parts = smsManager.divideMessage(message)
                    smsManager.sendMultipartTextMessage(recipient, null, parts, null, null)
                    val values = ContentValues().apply {
                        put(Telephony.Sms.ADDRESS, recipient)
                        put(Telephony.Sms.BODY, message)
                        put(Telephony.Sms.DATE, System.currentTimeMillis())
                        put(Telephony.Sms.READ, 1)
                        put(Telephony.Sms.TYPE, Telephony.Sms.MESSAGE_TYPE_SENT)
                    }
                    contentResolver.insert(Telephony.Sms.Sent.CONTENT_URI, values)
                    RamSmsCache.refreshAsync(this)
                } catch (_: Exception) {
                }
            }
        }
        stopSelf(startId)
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null
}

// ============================================================================
// MAIN ACTIVITY: NOTHING OEM MESSAGES (Exact VoidCaller / Nothing Phone Styling)
// ============================================================================
class MainActivity : AppCompatActivity() {

    private lateinit var rootFrame: FrameLayout
    private lateinit var homeContainer: LinearLayout
    private lateinit var threadsListContainer: LinearLayout
    private lateinit var threadsScrollView: ScrollView
    private lateinit var filterChipsContainer: LinearLayout
    private lateinit var floatingBottomBar: FrameLayout

    // Overlays
    private var conversationOverlay: View? = null
    private var currentConversationAddress: String? = null
    private var currentConversationMessagesLayout: LinearLayout? = null
    private var currentConversationScrollView: ScrollView? = null
    private var currentTranslationLang: String = "OFF"

    private var searchOverlay: View? = null
    private var composeOverlay: View? = null
    private var settingsOverlay: View? = null

    private var activeFilter: String = "All"
    private val filterOptions = listOf("All", "Unread", "OTP & Codes", "Contacts")

    private val uiHandler = Handler(Looper.getMainLooper())
    private val bgExecutor = Executors.newSingleThreadExecutor()

    private val cacheListener: () -> Unit = {
        renderThreadsList(progressive = false)
        currentConversationAddress?.let { addr ->
            loadConversationMessagesAsync(addr, scrollToBottom = false)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Strictly disable auto-rotate — lock to upright portrait
        requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT

        window.statusBarColor = NothingColors.BG_BLACK
        window.navigationBarColor = NothingColors.BG_BLACK
        window.setBackgroundDrawableResource(android.R.color.black)

        RamSmsCache.loadFromDiskSnapshot(this)
        buildVoidCallerMessagesUi()

        // Frame-1 instant render from RAM/SharedPreferences snapshot
        renderThreadsList(progressive = true)

        RamSmsCache.addListener(cacheListener)

        // Post permission + role requests after Frame 1 renders
        window.decorView.post {
            ensurePermissionsAndDefaultSmsRole()
            RamSmsCache.refreshAsync(this)
            handleIncomingIntent(intent)
        }
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        if (intent != null) {
            setIntent(intent)
            handleIncomingIntent(intent)
        }
    }

    override fun onResume() {
        super.onResume()
        requestedOrientation = android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        RamSmsCache.refreshAsync(this)
    }

    override fun onDestroy() {
        RamSmsCache.removeListener(cacheListener)
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        when {
            settingsOverlay != null -> closeSettingsOverlay()
            composeOverlay != null -> closeComposeOverlay()
            searchOverlay != null -> closeSearchOverlay()
            conversationOverlay != null -> closeConversationOverlay()
            else -> moveTaskToBack(true)
        }
    }

    // ------------------------------------------------------------------------
    // PERMISSIONS, DEFAULT SMS ROLE & NON-UNINSTALLABLE DEVICE ADMIN LOCK
    // ------------------------------------------------------------------------
    private fun ensurePermissionsAndDefaultSmsRole() {
        val needed = mutableListOf(
            Manifest.permission.READ_SMS,
            Manifest.permission.SEND_SMS,
            Manifest.permission.RECEIVE_SMS,
            Manifest.permission.READ_CONTACTS,
            Manifest.permission.CALL_PHONE
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            needed.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        val missing = needed.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, missing.toTypedArray(), 201)
        }

        // Request Default SMS Role if not already default
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val roleManager = getSystemService(RoleManager::class.java)
                if (roleManager != null &&
                    roleManager.isRoleAvailable(RoleManager.ROLE_SMS) &&
                    !roleManager.isRoleHeld(RoleManager.ROLE_SMS)
                ) {
                    val roleIntent = roleManager.createRequestRoleIntent(RoleManager.ROLE_SMS)
                    startActivityForResult(roleIntent, 202)
                }
            } else if (Telephony.Sms.getDefaultSmsPackage(this) != packageName) {
                val intent = Intent(Telephony.Sms.Intents.ACTION_CHANGE_DEFAULT)
                intent.putExtra(Telephony.Sms.Intents.EXTRA_PACKAGE_NAME, packageName)
                startActivityForResult(intent, 202)
            }
        } catch (_: Exception) {
        }

        // Start persistent RAM service silently (no overlay dialogs on launch)
        try {
            startService(Intent(this, KeepAliveMessagesService::class.java))
        } catch (_: Exception) {
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        RamSmsCache.refreshAsync(this)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent == null) return
        val openAddress = intent.getStringExtra("open_address")
        if (!openAddress.isNullOrBlank()) {
            intent.removeExtra("open_address")
            openConversationByAddress(openAddress, null)
            return
        }

        val action = intent.action
        if (action == Intent.ACTION_SENDTO || action == Intent.ACTION_SEND || action == Intent.ACTION_VIEW) {
            val uri = intent.data
            val schemePart = uri?.schemeSpecificPart?.substringBefore("?")?.trim()
            val body = intent.getStringExtra("sms_body") ?: intent.getStringExtra(Intent.EXTRA_TEXT)
            if (!schemePart.isNullOrBlank()) {
                openConversationByAddress(schemePart, body)
            } else if (!body.isNullOrBlank()) {
                openComposeOverlay(prefillBody = body)
            }
        }
    }

    // ------------------------------------------------------------------------
    // HOME SCREEN UI (Exact VoidCaller / Nothing Phone Architecture)
    // ------------------------------------------------------------------------
    private fun buildVoidCallerMessagesUi() {
        rootFrame = FrameLayout(this).apply {
            setBackgroundColor(NothingColors.BG_BLACK)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        homeContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(NothingColors.BG_BLACK)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        // 1. Editorial Serif Top Header Row ("Messages" + 3-dot overflow menu)
        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(22), dp(22), dp(16), dp(8))
        }

        val titleView = TextView(this).apply {
            text = "Messages"
            setTextColor(NothingColors.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 36f)
            typeface = Typeface.create(Typeface.SERIF, Typeface.NORMAL)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        headerRow.addView(titleView)

        val menuBtn = TextView(this).apply {
            text = "⋮"
            setTextColor(NothingColors.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(6), dp(14), dp(6))
            setOnClickListener { showMainOverflowMenu(it) }
        }
        headerRow.addView(menuBtn)
        homeContainer.addView(headerRow)

        // 2. Filter Chips Row (All · Unread · OTP & Codes · Contacts)
        filterChipsContainer = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), dp(4), dp(20), dp(12))
        }
        rebuildFilterChips()
        homeContainer.addView(filterChipsContainer)

        // 3. Scrollable Conversation List
        threadsScrollView = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }

        threadsListContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(4), dp(16), dp(116))
        }
        threadsScrollView.addView(threadsListContainer)
        homeContainer.addView(threadsScrollView)
        rootFrame.addView(homeContainer)

        // 4. VoidCaller Floating Bottom Bar (Left: Compose +, Center: Messages Pill, Right: Search)
        floatingBottomBar = buildFloatingBottomBar()
        rootFrame.addView(floatingBottomBar)

        setContentView(rootFrame)
    }

    private fun rebuildFilterChips() {
        filterChipsContainer.removeAllViews()
        val prefs = getSharedPreferences("nothing_messages_settings", Context.MODE_PRIVATE)
        val otpSmartEnabled = prefs.getBoolean("smart_otp", true)

        filterOptions.forEach { option ->
            if (option == "OTP & Codes" && !otpSmartEnabled) return@forEach
            val isSelected = activeFilter == option
            val chip = TextView(this).apply {
                text = option
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                typeface = Typeface.create("sans-serif-medium", if (isSelected) Typeface.BOLD else Typeface.NORMAL)
                setTextColor(if (isSelected) NothingColors.BG_BLACK else NothingColors.TEXT_SECONDARY)
                setPadding(dp(15), dp(7), dp(15), dp(7))
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(18).toFloat()
                    setColor(if (isSelected) NothingColors.TEXT_PRIMARY else NothingColors.CARD_DARK)
                    if (!isSelected) {
                        setStroke(dp(1), NothingColors.CARD_STROKE)
                    }
                }
                val lp = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    rightMargin = dp(8)
                }
                layoutParams = lp
                setOnClickListener {
                    if (activeFilter != option) {
                        activeFilter = option
                        rebuildFilterChips()
                        renderThreadsList(progressive = false)
                    }
                }
            }
            filterChipsContainer.addView(chip)
        }
    }

    private fun buildFloatingBottomBar(): FrameLayout {
        val barContainer = FrameLayout(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(92),
                Gravity.BOTTOM
            )
            setPadding(dp(26), 0, dp(26), dp(18))
        }

        // Left floating circle button: New Message (+)
        val composeCircle = FrameLayout(this).apply {
            layoutParams = FrameLayout.LayoutParams(dp(56), dp(56), Gravity.START or Gravity.CENTER_VERTICAL)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(NothingColors.CARD_ELEVATED)
                setStroke(dp(1), 0xFF323236.toInt())
            }
            elevation = dp(8).toFloat()
            val icon = BottomBarIconView(this@MainActivity, BottomBarIconView.ICON_COMPOSE_PLUS).apply {
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            }
            addView(icon)
            setOnClickListener { openComposeOverlay() }
        }
        barContainer.addView(composeCircle)

        // Center frosted pill: Messages glyph
        val centerOuterPill = FrameLayout(this).apply {
            layoutParams = FrameLayout.LayoutParams(dp(116), dp(58), Gravity.CENTER)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(29).toFloat()
                setColor(NothingColors.CARD_DARK)
                setStroke(dp(1), NothingColors.CARD_STROKE)
            }
            elevation = dp(8).toFloat()

            val innerPill = FrameLayout(this@MainActivity).apply {
                layoutParams = FrameLayout.LayoutParams(dp(96), dp(44), Gravity.CENTER)
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(22).toFloat()
                    setColor(0xFF262629.toInt())
                }
                val icon = BottomBarIconView(
                    this@MainActivity,
                    BottomBarIconView.ICON_MESSAGES_BUBBLE
                ).apply {
                    layoutParams = FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                }
                addView(icon)
            }
            addView(innerPill)
            setOnClickListener {
                threadsScrollView.smoothScrollTo(0, 0)
            }
        }
        barContainer.addView(centerOuterPill)

        // Right floating circle button: Search (🔍)
        val searchCircle = FrameLayout(this).apply {
            layoutParams = FrameLayout.LayoutParams(dp(56), dp(56), Gravity.END or Gravity.CENTER_VERTICAL)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(NothingColors.CARD_ELEVATED)
                setStroke(dp(1), 0xFF323236.toInt())
            }
            elevation = dp(8).toFloat()
            val icon = BottomBarIconView(this@MainActivity, BottomBarIconView.ICON_SEARCH).apply {
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            }
            addView(icon)
            setOnClickListener { openSearchOverlay() }
        }
        barContainer.addView(searchCircle)

        return barContainer
    }

    // ------------------------------------------------------------------------
    // THREADS LIST RENDERING (Frame-1 Instant + Idle Batching)
    // ------------------------------------------------------------------------
    private fun renderThreadsList(progressive: Boolean) {
        uiHandler.removeCallbacksAndMessages("BATCH_THREADS")
        threadsListContainer.removeAllViews()

        val allThreads = RamSmsCache.cachedThreads
        val filtered = when (activeFilter) {
            "Unread" -> allThreads.filter { it.unreadCount > 0 }
            "OTP & Codes" -> allThreads.filter { it.otpCode != null }
            "Contacts" -> allThreads.filter {
                val key = it.key
                RamSmsCache.contactNameMap.containsKey(key) || it.address.all { ch -> ch.isDigit() || ch == '+' || ch == ' ' || ch == '-' }
            }
            else -> allThreads
        }

        if (filtered.isEmpty()) {
            val emptyBox = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(dp(24), dp(80), dp(24), dp(40))
            }
            val emptyTitle = TextView(this).apply {
                text = when (activeFilter) {
                    "Unread" -> "No unread messages"
                    "OTP & Codes" -> "No recent OTP codes detected"
                    else -> "No messages yet"
                }
                setTextColor(NothingColors.TEXT_PRIMARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                gravity = Gravity.CENTER
            }
            val emptySub = TextView(this).apply {
                text = "Tap + below to start a new conversation"
                setTextColor(NothingColors.TEXT_SECONDARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                gravity = Gravity.CENTER
                setPadding(0, dp(6), 0, 0)
            }
            emptyBox.addView(emptyTitle)
            emptyBox.addView(emptySub)
            threadsListContainer.addView(emptyBox)
            return
        }

        val firstBatchCount = if (progressive) minOf(22, filtered.size) else minOf(45, filtered.size)
        for (i in 0 until firstBatchCount) {
            threadsListContainer.addView(createThreadCard(filtered[i]))
        }

        if (filtered.size > firstBatchCount) {
            val remaining = filtered.subList(firstBatchCount, minOf(filtered.size, 140))
            uiHandler.postDelayed(
                {
                    for (item in remaining) {
                        threadsListContainer.addView(createThreadCard(item))
                    }
                },
                "BATCH_THREADS",
                48L
            )
        }
    }

    private fun createThreadCard(thread: SmsThreadItem): View {
        val isUnread = thread.unreadCount > 0
        val prefs = getSharedPreferences("nothing_messages_settings", Context.MODE_PRIVATE)
        val smartOtpEnabled = prefs.getBoolean("smart_otp", true)

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(14))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(22).toFloat()
                setColor(NothingColors.CARD_DARK)
                if (isUnread) {
                    setStroke(dp(1), 0x55E53935)
                }
            }
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(10)
            }
            layoutParams = lp
        }

        // Left: 46dp DotMatrixAvatarView
        val avatar = DotMatrixAvatarView(this, thread.displayName, isUnread).apply {
            layoutParams = LinearLayout.LayoutParams(dp(46), dp(46)).apply {
                rightMargin = dp(14)
            }
        }
        card.addView(avatar)

        // Middle: Sender Name + Unread badge + 2-line preview + OTP pill + Metadata row
        val middleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        if (isUnread) {
            val redDot = TextView(this).apply {
                text = "●  "
                setTextColor(NothingColors.NOTHING_RED)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            }
            topRow.addView(redDot)
        }

        val nameView = TextView(this).apply {
            text = thread.displayName
            setTextColor(NothingColors.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            typeface = Typeface.create(
                "sans-serif-medium",
                if (isUnread) Typeface.BOLD else Typeface.NORMAL
            )
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        topRow.addView(nameView)

        if (thread.unreadCount > 1) {
            val unreadCountPill = TextView(this).apply {
                text = "${thread.unreadCount}"
                setTextColor(NothingColors.TEXT_PRIMARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setPadding(dp(7), dp(2), dp(7), dp(2))
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(10).toFloat()
                    setColor(NothingColors.NOTHING_RED)
                }
            }
            topRow.addView(unreadCountPill)
        }
        middleCol.addView(topRow)

        val snippetView = TextView(this).apply {
            text = thread.latestBody.replace('\n', ' ')
            setTextColor(if (isUnread) NothingColors.TEXT_PRIMARY else NothingColors.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(3), 0, dp(5))
        }
        middleCol.addView(snippetView)

        // Optional inline OTP Copy chip right on the thread card
        val otpCode = if (smartOtpEnabled) thread.otpCode else null
        if (otpCode != null) {
            val otpChip = TextView(this).apply {
                text = "Copy OTP · $otpCode"
                setTextColor(NothingColors.ACCENT_YELLOW)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setPadding(dp(10), dp(4), dp(10), dp(4))
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(12).toFloat()
                    setColor(0xFF262214.toInt())
                    setStroke(dp(1), 0x66F5C518)
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    bottomMargin = dp(5)
                }
                setOnClickListener {
                    copyToClipboard("OTP", otpCode)
                    Toast.makeText(this@MainActivity, "Copied OTP: $otpCode", Toast.LENGTH_SHORT).show()
                }
            }
            middleCol.addView(otpChip)
        }

        // Metadata row: direction arrow + timestamp
        val metaRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val dirArrow = TextView(this).apply {
            val isSent = thread.latestType == Telephony.Sms.MESSAGE_TYPE_SENT
            text = if (isSent) "↗  " else "↙  "
            setTextColor(
                when {
                    isUnread -> NothingColors.NOTHING_RED
                    isSent -> NothingColors.CALL_GREEN
                    else -> NothingColors.TEXT_SECONDARY
                }
            )
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        }
        metaRow.addView(dirArrow)

        val metaText = TextView(this).apply {
            val dirLabel = if (thread.latestType == Telephony.Sms.MESSAGE_TYPE_SENT) "Sent" else "Received"
            text = "$dirLabel · ${formatRelativeTimestamp(thread.date)}"
            setTextColor(NothingColors.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        }
        metaRow.addView(metaText)
        middleCol.addView(metaRow)
        card.addView(middleCol)

        // Right: Quick Call button if sender has a callable phone number, otherwise subtle chevron
        val isCallableNumber = thread.address.any { it.isDigit() } && !thread.address.any { it.isLetter() }
        if (isCallableNumber) {
            val callBtn = TextView(this).apply {
                text = "📞"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(dp(38), dp(38)).apply {
                    leftMargin = dp(8)
                }
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(NothingColors.CARD_ELEVATED)
                    setStroke(dp(1), NothingColors.CARD_STROKE)
                }
                setOnClickListener {
                    placeDirectCall(thread.address)
                }
            }
            card.addView(callBtn)
        } else {
            val chevron = TextView(this).apply {
                text = "›"
                setTextColor(NothingColors.TEXT_SECONDARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
                setPadding(dp(10), 0, dp(4), 0)
            }
            card.addView(chevron)
        }

        card.setOnClickListener {
            openConversationByAddress(thread.address, null)
        }
        card.setOnLongClickListener {
            showThreadContextMenu(thread)
            true
        }

        return card
    }

    // ------------------------------------------------------------------------
    // CONVERSATION CHAT OVERLAY (Full-Screen SMS Thread + 6-Language Translate)
    // ------------------------------------------------------------------------
    private fun openConversationByAddress(address: String, prefillBody: String?) {
        closeConversationOverlay()
        currentConversationAddress = address
        val displayName = RamSmsCache.resolveContactName(address)

        // Mark messages from this sender as read in background
        markThreadReadAsync(address)

        val overlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(NothingColors.BG_BLACK)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            isClickable = true
            isFocusable = true
        }

        // Top Bar
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(16), dp(12), dp(12))
            setBackgroundColor(NothingColors.BG_BLACK)
        }

        val backBtn = TextView(this).apply {
            text = "←"
            setTextColor(NothingColors.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
            setPadding(dp(10), dp(4), dp(12), dp(4))
            setOnClickListener { closeConversationOverlay() }
        }
        topBar.addView(backBtn)

        val avatar = DotMatrixAvatarView(this, displayName, false).apply {
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40)).apply {
                rightMargin = dp(12)
            }
        }
        topBar.addView(avatar)

        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val titleTv = TextView(this).apply {
            text = displayName
            setTextColor(NothingColors.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        titleCol.addView(titleTv)

        if (displayName != address) {
            val subTv = TextView(this).apply {
                text = address
                setTextColor(NothingColors.TEXT_SECONDARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            titleCol.addView(subTv)
        }
        topBar.addView(titleCol)

        // 6-Language Translate Pill Button
        val translateChip = TextView(this).apply {
            text = if (currentTranslationLang == "OFF") "Translate" else "🌐 $currentTranslationLang"
            setTextColor(
                if (currentTranslationLang == "OFF") NothingColors.TEXT_SECONDARY else NothingColors.ACCENT_YELLOW
            )
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setPadding(dp(11), dp(6), dp(11), dp(6))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(14).toFloat()
                setColor(NothingColors.CARD_DARK)
                setStroke(dp(1), NothingColors.CARD_STROKE)
            }
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                rightMargin = dp(8)
            }
            layoutParams = lp
            setOnClickListener { btn ->
                showLanguageTranslateMenu(btn as TextView, address)
            }
        }
        topBar.addView(translateChip)

        // Call button if callable
        val isCallable = address.any { it.isDigit() } && !address.any { it.isLetter() }
        if (isCallable) {
            val callBtn = TextView(this).apply {
                text = "📞"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(dp(38), dp(38)).apply {
                    rightMargin = dp(4)
                }
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(NothingColors.CARD_DARK)
                    setStroke(dp(1), NothingColors.CARD_STROKE)
                }
                setOnClickListener { placeDirectCall(address) }
            }
            topBar.addView(callBtn)
        }

        val moreBtn = TextView(this).apply {
            text = "⋮"
            setTextColor(NothingColors.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            setPadding(dp(10), dp(4), dp(10), dp(4))
            setOnClickListener {
                val popup = PopupMenu(this@MainActivity, it)
                popup.menu.add(0, 1, 0, "Copy sender address")
                popup.menu.add(0, 2, 1, "Delete conversation")
                popup.setOnMenuItemClickListener { item ->
                    when (item.itemId) {
                        1 -> {
                            copyToClipboard("Address", address)
                            Toast.makeText(this@MainActivity, "Copied $address", Toast.LENGTH_SHORT).show()
                        }
                        2 -> deleteThreadByAddress(address)
                    }
                    true
                }
                popup.show()
            }
        }
        topBar.addView(moreBtn)
        overlay.addView(topBar)

        // Subtle divider
        val divider = View(this).apply {
            setBackgroundColor(0xFF1A1A1D.toInt())
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1))
        }
        overlay.addView(divider)

        // Scrollable Messages Container
        val chatScroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }
        val messagesLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(18))
        }
        chatScroll.addView(messagesLayout)
        overlay.addView(chatScroll)

        currentConversationScrollView = chatScroll
        currentConversationMessagesLayout = messagesLayout

        // Bottom Compose Bar
        val composeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(10), dp(14), dp(14))
            setBackgroundColor(NothingColors.BG_BLACK)
        }

        val inputField = EditText(this).apply {
            hint = "Text message · SMS"
            setHintTextColor(NothingColors.TEXT_SECONDARY)
            setTextColor(NothingColors.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
            setPadding(dp(18), dp(12), dp(18), dp(12))
            maxLines = 4
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(24).toFloat()
                setColor(NothingColors.CARD_DARK)
                setStroke(dp(1), NothingColors.CARD_STROKE)
            }
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = dp(10)
            }
            if (!prefillBody.isNullOrBlank()) {
                setText(prefillBody)
                setSelection(prefillBody.length)
            }
        }
        composeRow.addView(inputField)

        val sendBtn = TextView(this).apply {
            text = "↑"
            setTextColor(NothingColors.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(dp(46), dp(46))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(NothingColors.NOTHING_RED)
            }
            setOnClickListener {
                val msgText = inputField.text?.toString()?.trim().orEmpty()
                if (msgText.isNotEmpty()) {
                    inputField.setText("")
                    sendRealSmsMessage(address, msgText)
                }
            }
        }
        composeRow.addView(sendBtn)
        overlay.addView(composeRow)

        conversationOverlay = overlay
        rootFrame.addView(overlay)

        loadConversationMessagesAsync(address, scrollToBottom = true)
    }

    private fun showLanguageTranslateMenu(chipView: TextView, address: String) {
        val popup = PopupMenu(this, chipView)
        SixLanguageTranslator.LANGUAGES.forEachIndexed { index, code ->
            val label = SixLanguageTranslator.LANGUAGE_NAMES[code] ?: code
            popup.menu.add(0, index, index, "$code — $label")
        }
        popup.setOnMenuItemClickListener { item ->
            val selected = SixLanguageTranslator.LANGUAGES[item.itemId]
            currentTranslationLang = selected
            chipView.text = if (selected == "OFF") "Translate" else "🌐 $selected"
            chipView.setTextColor(
                if (selected == "OFF") NothingColors.TEXT_SECONDARY else NothingColors.ACCENT_YELLOW
            )
            loadConversationMessagesAsync(address, scrollToBottom = false)
            true
        }
        popup.show()
    }

    private fun loadConversationMessagesAsync(address: String, scrollToBottom: Boolean) {
        val normKey = RamSmsCache.normalizePhoneKey(address)
        bgExecutor.execute {
            val msgs = ArrayList<SmsMessageItem>()
            if (ContextCompat.checkSelfPermission(
                    this,
                    Manifest.permission.READ_SMS
                ) == PackageManager.PERMISSION_GRANTED
            ) {
                try {
                    contentResolver.query(
                        Telephony.Sms.CONTENT_URI,
                        arrayOf(
                            Telephony.Sms._ID,
                            Telephony.Sms.THREAD_ID,
                            Telephony.Sms.ADDRESS,
                            Telephony.Sms.BODY,
                            Telephony.Sms.DATE,
                            Telephony.Sms.TYPE,
                            Telephony.Sms.READ
                        ),
                        null,
                        null,
                        Telephony.Sms.DATE + " DESC LIMIT 800"
                    )?.use { c ->
                        val idIdx = c.getColumnIndex(Telephony.Sms._ID)
                        val threadIdx = c.getColumnIndex(Telephony.Sms.THREAD_ID)
                        val addrIdx = c.getColumnIndex(Telephony.Sms.ADDRESS)
                        val bodyIdx = c.getColumnIndex(Telephony.Sms.BODY)
                        val dateIdx = c.getColumnIndex(Telephony.Sms.DATE)
                        val typeIdx = c.getColumnIndex(Telephony.Sms.TYPE)
                        val readIdx = c.getColumnIndex(Telephony.Sms.READ)

                        while (c.moveToNext()) {
                            val rowAddr = (if (addrIdx >= 0) c.getString(addrIdx) else null)?.trim().orEmpty()
                            if (rowAddr.isEmpty()) continue
                            if (RamSmsCache.normalizePhoneKey(rowAddr) == normKey) {
                                val id = if (idIdx >= 0) c.getLong(idIdx) else 0L
                                val tId = if (threadIdx >= 0) c.getLong(threadIdx) else 0L
                                val body = (if (bodyIdx >= 0) c.getString(bodyIdx) else null) ?: ""
                                val date = if (dateIdx >= 0) c.getLong(dateIdx) else 0L
                                val type = if (typeIdx >= 0) c.getInt(typeIdx) else 1
                                val isRead = (if (readIdx >= 0) c.getInt(readIdx) else 1) == 1
                                msgs.add(
                                    SmsMessageItem(
                                        id = id,
                                        threadId = tId,
                                        address = rowAddr,
                                        body = body,
                                        date = date,
                                        type = type,
                                        isRead = isRead,
                                        otpCode = OtpDetector.extractOtp(body)
                                    )
                                )
                            }
                        }
                    }
                } catch (_: Exception) {
                }
            }
            msgs.reverse() // Chronological order (oldest -> newest)
            uiHandler.post {
                val container = currentConversationMessagesLayout ?: return@post
                if (currentConversationAddress != address) return@post
                container.removeAllViews()
                if (msgs.isEmpty()) {
                    val emptyHint = TextView(this).apply {
                        text = "No messages in this conversation yet.\nSend an SMS below."
                        setTextColor(NothingColors.TEXT_SECONDARY)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                        gravity = Gravity.CENTER
                        setPadding(dp(20), dp(60), dp(20), dp(20))
                    }
                    container.addView(emptyHint)
                } else {
                    msgs.forEach { msg ->
                        container.addView(createChatBubble(msg))
                    }
                    if (scrollToBottom) {
                        currentConversationScrollView?.post {
                            currentConversationScrollView?.fullScroll(View.FOCUS_DOWN)
                        }
                    }
                }
            }
        }
    }

    private fun createChatBubble(msg: SmsMessageItem): View {
        val isOutgoing = msg.type != Telephony.Sms.MESSAGE_TYPE_INBOX
        val wrapper = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = if (isOutgoing) Gravity.END else Gravity.START
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(10)
                if (isOutgoing) leftMargin = dp(48) else rightMargin = dp(48)
            }
        }

        val bubble = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(12))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(20).toFloat()
                if (isOutgoing) {
                    setColor(NothingColors.CARD_ELEVATED)
                    setStroke(dp(1), 0xFF3E3E44.toInt())
                } else {
                    setColor(NothingColors.CARD_DARK)
                    setStroke(dp(1), NothingColors.CARD_STROKE)
                }
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        val bodyTv = TextView(this).apply {
            text = msg.body
            setTextColor(NothingColors.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            setLineSpacing(dp(2).toFloat(), 1.05f)
        }
        bubble.addView(bodyTv)

        // Optional 6-Language Translation Caption
        val prefs = getSharedPreferences("nothing_messages_settings", Context.MODE_PRIVATE)
        val autoTranslateEnabled = prefs.getBoolean("live_translate", true)
        val effectiveLang = if (currentTranslationLang != "OFF") {
            currentTranslationLang
        } else if (autoTranslateEnabled) {
            prefs.getString("default_translate_lang", "OFF") ?: "OFF"
        } else {
            "OFF"
        }

        val translatedText = SixLanguageTranslator.translate(msg.body, effectiveLang)
        if (translatedText != null) {
            val transTv = TextView(this).apply {
                text = translatedText
                setTextColor(NothingColors.ACCENT_YELLOW)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                setPadding(0, dp(6), 0, 0)
            }
            bubble.addView(transTv)
        }

        // Optional One-Tap OTP Copy Pill inside the bubble
        if (msg.otpCode != null) {
            val otpPill = TextView(this).apply {
                text = "Copy OTP: ${msg.otpCode}"
                setTextColor(NothingColors.ACCENT_YELLOW)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setPadding(dp(12), dp(5), dp(12), dp(5))
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(12).toFloat()
                    setColor(0xFF262214.toInt())
                    setStroke(dp(1), 0x66F5C518)
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = dp(8)
                }
                setOnClickListener {
                    copyToClipboard("OTP", msg.otpCode)
                    Toast.makeText(
                        this@MainActivity,
                        "Copied OTP: ${msg.otpCode}",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
            bubble.addView(otpPill)
        }

        val timeTv = TextView(this).apply {
            val prefix = if (isOutgoing) "↗ Sent · " else "↙ "
            text = prefix + formatBubbleTimestamp(msg.date)
            setTextColor(NothingColors.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setPadding(0, dp(5), 0, 0)
        }
        bubble.addView(timeTv)

        bubble.setOnLongClickListener {
            val options = mutableListOf("Copy message text")
            if (msg.otpCode != null) options.add("Copy OTP (${msg.otpCode})")
            options.add("Delete message")
            AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Message")
                .setItems(options.toTypedArray()) { _, which ->
                    when (options[which]) {
                        "Copy message text" -> {
                            copyToClipboard("SMS", msg.body)
                            Toast.makeText(this, "Message copied", Toast.LENGTH_SHORT).show()
                        }
                        "Delete message" -> deleteSingleMessage(msg)
                        else -> {
                            msg.otpCode?.let { code ->
                                copyToClipboard("OTP", code)
                                Toast.makeText(this, "Copied OTP: $code", Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                }
                .show()
            true
        }

        wrapper.addView(bubble)
        return wrapper
    }

    private fun sendRealSmsMessage(address: String, body: String) {
        if (ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.SEND_SMS
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.SEND_SMS), 205)
            Toast.makeText(this, "Grant SMS permission to send messages", Toast.LENGTH_SHORT).show()
            return
        }

        val now = System.currentTimeMillis()
        // Immediately append optimistic outgoing bubble
        val optimisticItem = SmsMessageItem(
            id = -now,
            threadId = 0L,
            address = address,
            body = body,
            date = now,
            type = Telephony.Sms.MESSAGE_TYPE_SENT,
            isRead = true,
            otpCode = OtpDetector.extractOtp(body)
        )
        currentConversationMessagesLayout?.addView(createChatBubble(optimisticItem))
        currentConversationScrollView?.post {
            currentConversationScrollView?.fullScroll(View.FOCUS_DOWN)
        }

        bgExecutor.execute {
            try {
                val smsManager = SmsManager.getDefault()
                val parts = smsManager.divideMessage(body)
                smsManager.sendMultipartTextMessage(address, null, parts, null, null)

                // Insert into Sent provider if we are default SMS app
                try {
                    val values = ContentValues().apply {
                        put(Telephony.Sms.ADDRESS, address)
                        put(Telephony.Sms.BODY, body)
                        put(Telephony.Sms.DATE, now)
                        put(Telephony.Sms.READ, 1)
                        put(Telephony.Sms.TYPE, Telephony.Sms.MESSAGE_TYPE_SENT)
                    }
                    contentResolver.insert(Telephony.Sms.Sent.CONTENT_URI, values)
                } catch (_: Exception) {
                }

                RamSmsCache.refreshAsync(this)
            } catch (e: Exception) {
                uiHandler.post {
                    Toast.makeText(this, "SMS failed: ${e.localizedMessage}", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun closeConversationOverlay() {
        val view = conversationOverlay ?: return
        hideKeyboard(view)
        rootFrame.removeView(view)
        conversationOverlay = null
        currentConversationAddress = null
        currentConversationMessagesLayout = null
        currentConversationScrollView = null
    }

    // ------------------------------------------------------------------------
    // NEW MESSAGE (+) COMPOSE OVERLAY (Real-Time Contact & Number Search)
    // ------------------------------------------------------------------------
    private fun openComposeOverlay(prefillBody: String? = null) {
        closeComposeOverlay()

        val overlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(NothingColors.BG_BLACK)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            isClickable = true
            isFocusable = true
        }

        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(18), dp(18), dp(10))
        }
        val backBtn = TextView(this).apply {
            text = "←"
            setTextColor(NothingColors.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
            setPadding(dp(10), dp(4), dp(14), dp(4))
            setOnClickListener { closeComposeOverlay() }
        }
        headerRow.addView(backBtn)

        val titleTv = TextView(this).apply {
            text = "New message"
            setTextColor(NothingColors.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f)
            typeface = Typeface.create(Typeface.SERIF, Typeface.NORMAL)
        }
        headerRow.addView(titleTv)
        overlay.addView(headerRow)

        val recipientBox = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(10))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(20).toFloat()
                setColor(NothingColors.CARD_DARK)
                setStroke(dp(1), NothingColors.CARD_STROKE)
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                setMargins(dp(16), dp(6), dp(16), dp(10))
            }
        }

        val toLabel = TextView(this).apply {
            text = "To:  "
            setTextColor(NothingColors.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        }
        recipientBox.addView(toLabel)

        val recipientInput = EditText(this).apply {
            hint = "Name or phone number"
            setHintTextColor(NothingColors.TEXT_SECONDARY)
            setTextColor(NothingColors.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            background = null
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_DONE
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        recipientBox.addView(recipientInput)

        val goBtn = TextView(this).apply {
            text = "Chat →"
            setTextColor(NothingColors.NOTHING_RED)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setPadding(dp(10), dp(6), dp(6), dp(6))
            setOnClickListener {
                val target = recipientInput.text?.toString()?.trim().orEmpty()
                if (target.isNotEmpty()) {
                    closeComposeOverlay()
                    openConversationByAddress(target, prefillBody)
                }
            }
        }
        recipientBox.addView(goBtn)
        overlay.addView(recipientBox)

        val contactsScroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val contactsList = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(4), dp(16), dp(32))
        }
        contactsScroll.addView(contactsList)
        overlay.addView(contactsScroll)

        fun updateRecipientSuggestions(query: String) {
            contactsList.removeAllViews()
            val q = query.trim().lowercase(Locale.ROOT)
            if (q.isNotEmpty() && q.any { it.isDigit() }) {
                val directCard = createContactSuggestionCard(
                    SimpleContact("Send to $query", query.trim()),
                    prefillBody
                )
                contactsList.addView(directCard)
            }
            val matches = if (q.isEmpty()) {
                RamSmsCache.cachedContacts.take(50)
            } else {
                RamSmsCache.cachedContacts.filter {
                    it.name.lowercase(Locale.ROOT).contains(q) ||
                        it.number.replace(" ", "").contains(q)
                }.take(50)
            }
            matches.forEach { contact ->
                contactsList.addView(createContactSuggestionCard(contact, prefillBody))
            }
        }

        recipientInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                updateRecipientSuggestions(s?.toString().orEmpty())
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        recipientInput.setOnEditorActionListener { _, _, _ ->
            val target = recipientInput.text?.toString()?.trim().orEmpty()
            if (target.isNotEmpty()) {
                closeComposeOverlay()
                openConversationByAddress(target, prefillBody)
            }
            true
        }

        updateRecipientSuggestions("")
        composeOverlay = overlay
        rootFrame.addView(overlay)
        recipientInput.requestFocus()
    }

    private fun createContactSuggestionCard(contact: SimpleContact, prefillBody: String?): View {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(20).toFloat()
                setColor(NothingColors.CARD_DARK)
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(8)
            }
            setOnClickListener {
                closeComposeOverlay()
                openConversationByAddress(contact.number, prefillBody)
            }
        }

        val avatar = DotMatrixAvatarView(this, contact.name, false).apply {
            layoutParams = LinearLayout.LayoutParams(dp(42), dp(42)).apply {
                rightMargin = dp(14)
            }
        }
        card.addView(avatar)

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val nameTv = TextView(this).apply {
            text = contact.name
            setTextColor(NothingColors.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        val numTv = TextView(this).apply {
            text = contact.number
            setTextColor(NothingColors.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        }
        col.addView(nameTv)
        col.addView(numTv)
        card.addView(col)
        return card
    }

    private fun closeComposeOverlay() {
        val view = composeOverlay ?: return
        hideKeyboard(view)
        rootFrame.removeView(view)
        composeOverlay = null
    }

    // ------------------------------------------------------------------------
    // FULL-SCREEN SEARCH OVERLAY (Matches Phone App Search View)
    // ------------------------------------------------------------------------
    private fun openSearchOverlay() {
        closeSearchOverlay()

        val overlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(NothingColors.BG_BLACK)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            isClickable = true
            isFocusable = true
        }

        val searchBarRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(12))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(24).toFloat()
                setColor(NothingColors.CARD_DARK)
                setStroke(dp(1), NothingColors.CARD_STROKE)
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                setMargins(dp(16), dp(18), dp(16), dp(12))
            }
        }

        val backBtn = TextView(this).apply {
            text = "←"
            setTextColor(NothingColors.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            setPadding(dp(6), 0, dp(12), 0)
            setOnClickListener { closeSearchOverlay() }
        }
        searchBarRow.addView(backBtn)

        val searchInput = EditText(this).apply {
            hint = "Search messages, OTPs, or contacts..."
            setHintTextColor(NothingColors.TEXT_SECONDARY)
            setTextColor(NothingColors.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f)
            background = null
            isSingleLine = true
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        searchBarRow.addView(searchInput)
        overlay.addView(searchBarRow)

        val resultsScroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val resultsContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(4), dp(16), dp(32))
        }
        resultsScroll.addView(resultsContainer)
        overlay.addView(resultsScroll)

        fun runSearch(query: String) {
            resultsContainer.removeAllViews()
            val q = query.trim().lowercase(Locale.ROOT)
            val matchedThreads = if (q.isEmpty()) {
                RamSmsCache.cachedThreads.take(25)
            } else {
                RamSmsCache.cachedThreads.filter {
                    it.displayName.lowercase(Locale.ROOT).contains(q) ||
                        it.address.lowercase(Locale.ROOT).contains(q) ||
                        it.latestBody.lowercase(Locale.ROOT).contains(q) ||
                        (it.otpCode != null && it.otpCode.contains(q))
                }.take(40)
            }

            if (matchedThreads.isNotEmpty()) {
                val sectionLabel = TextView(this).apply {
                    text = "CONVERSATIONS (${matchedThreads.size})"
                    setTextColor(NothingColors.TEXT_SECONDARY)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                    setPadding(dp(6), dp(6), dp(6), dp(8))
                }
                resultsContainer.addView(sectionLabel)
                matchedThreads.forEach { thread ->
                    val card = createThreadCard(thread)
                    card.setOnClickListener {
                        closeSearchOverlay()
                        openConversationByAddress(thread.address, null)
                    }
                    resultsContainer.addView(card)
                }
            }

            if (q.isNotEmpty()) {
                val matchedContacts = RamSmsCache.cachedContacts.filter {
                    it.name.lowercase(Locale.ROOT).contains(q) ||
                        it.number.replace(" ", "").contains(q)
                }.take(20)
                if (matchedContacts.isNotEmpty()) {
                    val contactHeader = TextView(this).apply {
                        text = "CONTACTS (${matchedContacts.size})"
                        setTextColor(NothingColors.TEXT_SECONDARY)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                        setPadding(dp(6), dp(14), dp(6), dp(8))
                    }
                    resultsContainer.addView(contactHeader)
                    matchedContacts.forEach { c ->
                        val card = createContactSuggestionCard(c, null)
                        card.setOnClickListener {
                            closeSearchOverlay()
                            openConversationByAddress(c.number, null)
                        }
                        resultsContainer.addView(card)
                    }
                }
            }
        }

        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                runSearch(s?.toString().orEmpty())
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        runSearch("")
        searchOverlay = overlay
        rootFrame.addView(overlay)
        searchInput.requestFocus()
    }

    private fun closeSearchOverlay() {
        val view = searchOverlay ?: return
        hideKeyboard(view)
        rootFrame.removeView(view)
        searchOverlay = null
    }

    // ------------------------------------------------------------------------
    // SETTINGS OVERLAY (Exact Nothing Phone Settings Design — Zero Bloatware)
    // ------------------------------------------------------------------------
    private fun openSettingsOverlay() {
        closeSettingsOverlay()
        val prefs = getSharedPreferences("nothing_messages_settings", Context.MODE_PRIVATE)

        val overlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(NothingColors.BG_BLACK)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            isClickable = true
            isFocusable = true
        }

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(20), dp(18), dp(12))
        }
        val backBtn = TextView(this).apply {
            text = "←"
            setTextColor(NothingColors.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 24f)
            setPadding(dp(10), dp(4), dp(14), dp(4))
            setOnClickListener { closeSettingsOverlay() }
        }
        topBar.addView(backBtn)

        val titleTv = TextView(this).apply {
            text = "Settings"
            setTextColor(NothingColors.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 36f)
            typeface = Typeface.create(Typeface.SERIF, Typeface.NORMAL)
        }
        topBar.addView(titleTv)
        overlay.addView(topBar)

        val scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(10), dp(18), dp(40))
        }

        content.addView(
            createSettingToggleCard(
                title = "Smart OTP Auto-Detection",
                subtitle = "Automatically extract 4–8 digit verification codes with one-tap copy",
                key = "smart_otp",
                defaultVal = true
            ) {
                rebuildFilterChips()
                renderThreadsList(progressive = false)
            }
        )

        content.addView(
            createSettingToggleCard(
                title = "Live 6-Language Message Translation",
                subtitle = "Instant offline translation for Hindi, Telugu, Tamil, Kannada, Malayalam & English",
                key = "live_translate",
                defaultVal = true
            ) {}
        )

        content.addView(
            createSettingToggleCard(
                title = "SMS Delivery Reports",
                subtitle = "Request carrier delivery confirmation when sending messages",
                key = "delivery_reports",
                defaultVal = true
            ) {}
        )

        content.addView(
            createSettingToggleCard(
                title = "Keep Messages Warm in RAM",
                subtitle = "Maintain instant 0ms launch and background SMS indexing",
                key = "keep_warm_ram",
                defaultVal = true
            ) {}
        )

        val isDefaultSms = try {
            Telephony.Sms.getDefaultSmsPackage(this) == packageName
        } catch (_: Exception) {
            false
        }
        val defaultCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(16), dp(18), dp(16))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(22).toFloat()
                setColor(NothingColors.CARD_DARK)
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(12)
            }
            setOnClickListener {
                ensurePermissionsAndDefaultSmsRole()
            }
        }
        val defTitle = TextView(this).apply {
            text = "Default SMS App Status"
            setTextColor(NothingColors.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        }
        val defSub = TextView(this).apply {
            text = if (isDefaultSms) "Active · Set as system default SMS handler" else "Tap to set as Default SMS App"
            setTextColor(if (isDefaultSms) NothingColors.CALL_GREEN else NothingColors.ACCENT_YELLOW)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, dp(4), 0, 0)
        }
        defaultCard.addView(defTitle)
        defaultCard.addView(defSub)
        content.addView(defaultCard)

        scroll.addView(content)
        overlay.addView(scroll)
        settingsOverlay = overlay
        rootFrame.addView(overlay)
    }

    private fun createSettingToggleCard(
        title: String,
        subtitle: String,
        key: String,
        defaultVal: Boolean,
        onChanged: (Boolean) -> Unit
    ): View {
        val prefs = getSharedPreferences("nothing_messages_settings", Context.MODE_PRIVATE)
        var enabled = prefs.getBoolean(key, defaultVal)

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(18), dp(16), dp(18), dp(16))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(22).toFloat()
                setColor(NothingColors.CARD_DARK)
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                bottomMargin = dp(12)
            }
        }

        val textCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = dp(12)
            }
        }
        val titleTv = TextView(this).apply {
            text = title
            setTextColor(NothingColors.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        }
        val subTv = TextView(this).apply {
            text = subtitle
            setTextColor(NothingColors.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(0, dp(4), 0, 0)
        }
        textCol.addView(titleTv)
        textCol.addView(subTv)
        card.addView(textCol)

        val pillBtn = TextView(this).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setPadding(dp(14), dp(6), dp(14), dp(6))
        }

        fun updatePill() {
            pillBtn.text = if (enabled) "ON" else "OFF"
            pillBtn.setTextColor(if (enabled) NothingColors.TEXT_PRIMARY else NothingColors.TEXT_SECONDARY)
            pillBtn.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(16).toFloat()
                setColor(if (enabled) NothingColors.NOTHING_RED else NothingColors.CARD_ELEVATED)
            }
        }
        updatePill()

        card.setOnClickListener {
            enabled = !enabled
            prefs.edit().putBoolean(key, enabled).apply()
            updatePill()
            onChanged(enabled)
        }
        card.addView(pillBtn)
        return card
    }

    private fun closeSettingsOverlay() {
        val view = settingsOverlay ?: return
        rootFrame.removeView(view)
        settingsOverlay = null
    }

    // ------------------------------------------------------------------------
    // OVERFLOW MENU, THREAD ACTIONS & HELPERS
    // ------------------------------------------------------------------------
    private fun showMainOverflowMenu(anchor: View) {
        val popup = PopupMenu(this, anchor)
        popup.menu.add(0, 1, 0, "Mark all as read")
        popup.menu.add(0, 2, 1, "Settings")
        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> markAllMessagesReadAsync()
                2 -> openSettingsOverlay()
            }
            true
        }
        popup.show()
    }

    private fun showThreadContextMenu(thread: SmsThreadItem) {
        val items = mutableListOf(
            if (thread.unreadCount > 0) "Mark as read" else "Mark as unread",
            "Copy sender address (${thread.address})"
        )
        if (thread.otpCode != null) {
            items.add("Copy OTP (${thread.otpCode})")
        }
        if (thread.address.any { it.isDigit() } && !thread.address.any { it.isLetter() }) {
            items.add("Call ${thread.displayName}")
        }
        items.add("Delete conversation")

        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(thread.displayName)
            .setItems(items.toTypedArray()) { _, which ->
                val choice = items[which]
                when {
                    choice.startsWith("Mark as") -> markThreadReadAsync(thread.address)
                    choice.startsWith("Copy sender") -> {
                        copyToClipboard("Sender", thread.address)
                        Toast.makeText(this, "Copied ${thread.address}", Toast.LENGTH_SHORT).show()
                    }
                    choice.startsWith("Copy OTP") -> {
                        thread.otpCode?.let {
                            copyToClipboard("OTP", it)
                            Toast.makeText(this, "Copied OTP: $it", Toast.LENGTH_SHORT).show()
                        }
                    }
                    choice.startsWith("Call ") -> placeDirectCall(thread.address)
                    choice.startsWith("Delete") -> deleteThreadByAddress(thread.address)
                }
            }
            .show()
    }

    private fun markThreadReadAsync(address: String) {
        bgExecutor.execute {
            try {
                val values = ContentValues().apply {
                    put(Telephony.Sms.READ, 1)
                    put(Telephony.Sms.SEEN, 1)
                }
                contentResolver.update(
                    Telephony.Sms.CONTENT_URI,
                    values,
                    "${Telephony.Sms.ADDRESS} = ? AND ${Telephony.Sms.READ} = 0",
                    arrayOf(address)
                )
                RamSmsCache.refreshAsync(this)
            } catch (_: Exception) {
            }
        }
    }

    private fun markAllMessagesReadAsync() {
        bgExecutor.execute {
            try {
                val values = ContentValues().apply {
                    put(Telephony.Sms.READ, 1)
                    put(Telephony.Sms.SEEN, 1)
                }
                contentResolver.update(
                    Telephony.Sms.CONTENT_URI,
                    values,
                    "${Telephony.Sms.READ} = 0",
                    null
                )
                RamSmsCache.refreshAsync(this) {
                    Toast.makeText(this, "All messages marked as read", Toast.LENGTH_SHORT).show()
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun deleteThreadByAddress(address: String) {
        bgExecutor.execute {
            try {
                contentResolver.delete(
                    Telephony.Sms.CONTENT_URI,
                    "${Telephony.Sms.ADDRESS} = ?",
                    arrayOf(address)
                )
                RamSmsCache.refreshAsync(this) {
                    closeConversationOverlay()
                    Toast.makeText(this, "Conversation deleted", Toast.LENGTH_SHORT).show()
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun deleteSingleMessage(msg: SmsMessageItem) {
        bgExecutor.execute {
            try {
                if (msg.id > 0) {
                    contentResolver.delete(
                        Uri.withAppendedPath(Telephony.Sms.CONTENT_URI, msg.id.toString()),
                        null,
                        null
                    )
                }
                RamSmsCache.refreshAsync(this) {
                    loadConversationMessagesAsync(msg.address, scrollToBottom = false)
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun placeDirectCall(number: String) {
        val cleaned = number.trim()
        if (cleaned.isEmpty()) return
        try {
            if (ContextCompat.checkSelfPermission(
                    this,
                    Manifest.permission.CALL_PHONE
                ) == PackageManager.PERMISSION_GRANTED
            ) {
                val callIntent = Intent(Intent.ACTION_CALL, Uri.parse("tel:${Uri.encode(cleaned)}"))
                startActivity(callIntent)
            } else {
                val dialIntent = Intent(Intent.ACTION_DIAL, Uri.parse("tel:${Uri.encode(cleaned)}"))
                startActivity(dialIntent)
            }
        } catch (_: Exception) {
        }
    }

    private fun copyToClipboard(label: String, text: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
    }

    private fun hideKeyboard(view: View) {
        try {
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.hideSoftInputFromWindow(view.windowToken, 0)
        } catch (_: Exception) {
        }
    }

    private fun formatRelativeTimestamp(timestamp: Long): String {
        if (timestamp <= 0L) return ""
        val now = Calendar.getInstance()
        val msgCal = Calendar.getInstance().apply { timeInMillis = timestamp }
        return when {
            now.get(Calendar.YEAR) == msgCal.get(Calendar.YEAR) &&
                now.get(Calendar.DAY_OF_YEAR) == msgCal.get(Calendar.DAY_OF_YEAR) -> {
                SimpleDateFormat("h:mm a", Locale.getDefault()).format(Date(timestamp))
            }
            now.get(Calendar.YEAR) == msgCal.get(Calendar.YEAR) &&
                now.get(Calendar.DAY_OF_YEAR) - msgCal.get(Calendar.DAY_OF_YEAR) == 1 -> {
                "Yesterday"
            }
            now.get(Calendar.YEAR) == msgCal.get(Calendar.YEAR) -> {
                SimpleDateFormat("MMM d", Locale.getDefault()).format(Date(timestamp))
            }
            else -> {
                SimpleDateFormat("dd/MM/yy", Locale.getDefault()).format(Date(timestamp))
            }
        }
    }

    private fun formatBubbleTimestamp(timestamp: Long): String {
        if (timestamp <= 0L) return ""
        val now = Calendar.getInstance()
        val msgCal = Calendar.getInstance().apply { timeInMillis = timestamp }
        return if (now.get(Calendar.YEAR) == msgCal.get(Calendar.YEAR) &&
            now.get(Calendar.DAY_OF_YEAR) == msgCal.get(Calendar.DAY_OF_YEAR)
        ) {
            SimpleDateFormat("h:mm a", Locale.getDefault()).format(Date(timestamp))
        } else {
            SimpleDateFormat("MMM d, h:mm a", Locale.getDefault()).format(Date(timestamp))
        }
    }

    private fun dp(value: Int): Int {
        return (value * resources.displayMetrics.density).toInt()
    }
}
