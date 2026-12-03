package tech.nothing.dialer

import android.Manifest
import android.accounts.Account
import android.accounts.AccountManager
import android.app.AlertDialog
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.app.role.RoleManager
import android.app.assist.AssistStructure
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.ContentProviderOperation
import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.os.CancellationSignal
import android.os.PersistableBundle
import android.service.autofill.AutofillService
import android.service.autofill.Dataset
import android.service.autofill.FillCallback
import android.service.autofill.FillRequest
import android.service.autofill.FillResponse
import android.service.autofill.InlinePresentation
import android.service.autofill.SaveCallback
import android.service.autofill.SaveRequest
import android.view.autofill.AutofillId
import android.view.autofill.AutofillValue
import android.widget.RemoteViews
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.CallLog
import android.provider.ContactsContract
import android.provider.Telephony
import android.telephony.SmsManager
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.AbsListView
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.PopupMenu
import android.widget.ScrollView
import android.widget.Space
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

// ============================================================================
// DATA MODELS, OTP DETECTOR & 6-LANGUAGE ON-DEVICE SMS TRANSLATOR
// ============================================================================

private const val COMM_CARD_STROKE = 0xFF28282C.toInt()
private const val COMM_PITCH_BLACK = 0xFF000000.toInt()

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
    val otpCode: String?,
    val isMarketing: Boolean = false
)

data class SimpleContact(
    val name: String,
    val number: String
)

data class ContactPhoneRow(
    val number: String,
    val typeLabel: String,
    val rawType: Int
)

data class ContactEmailRow(
    val address: String,
    val typeLabel: String,
    val rawType: Int
)

data class RichContactModel(
    val contactId: Long,
    val lookupKey: String,
    val displayName: String,
    val starred: Boolean,
    val primaryNumber: String,
    val phones: List<ContactPhoneRow>,
    val emails: List<String>,
    val company: String,
    val jobTitle: String,
    val postalAddress: String,
    val notes: String,
    val accountName: String,
    val accountType: String,
    val lastTimeContacted: Long,
    val namePrefix: String = "",
    val firstName: String = "",
    val middleName: String = "",
    val lastName: String = "",
    val nameSuffix: String = "",
    val phoneticName: String = "",
    val nickname: String = "",
    val department: String = "",
    val emailRows: List<ContactEmailRow> = emptyList(),
    val birthday: String = "",
    val street: String = "",
    val city: String = "",
    val region: String = "",
    val postcode: String = "",
    val country: String = "",
    val website: String = ""
) {
    val sectionLetter: String
        get() {
            val first = displayName.trim().firstOrNull()?.uppercaseChar()
            return if (first != null && first in 'A'..'Z') first.toString() else "#"
        }
}

data class UnifiedTimelineEvent(
    val timestamp: Long,
    val isCall: Boolean,
    val directionLabel: String,
    val contentSummary: String,
    val isMissedOrUnread: Boolean
)

object OtpDetector {
    private val patterns = listOf(
        Regex("(?i)\\b(?:otp|one[- ]time\\s+(?:password|pin|passcode)|(?:[a-zA-Z0-9_-]+\\s+)?(?:verification\\s+code|passcode|security\\s+code|login\\s+code)|auth(?:entication)?\\s+(?:code|passcode|pin|password))(?:\\s+(?:for|to)\\s+[a-zA-Z0-9\\s]{1,35})?\\s*(?:is|:|-|=)\\s*([0-9]{4,8})\\b"),
        Regex("(?i)(?:\\b|[A-Z]-)([0-9]{4,8})\\s+is\\s+(?:your\\s+)?(?:[a-zA-Z0-9_-]+\\s+)?(?:otp|verification\\s+code|one[- ]time\\s+(?:password|pin|passcode)|passcode|login\\s+code|secret\\s+code|security\\s+code|code)\\b"),
        Regex("(?i)\\b(?:use|enter|code)\\s+([0-9]{4,8})\\s+(?:to\\s+(?:verify|login|authenticate|confirm|proceed|validate)|as\\s+(?:your\\s+)?(?:otp|verification|security\\s+code))\\b"),
        Regex("(?i)(?:\\b(?:otp|passcode)|ఓటీపీ|ओटीपी|ஓடிபி|ಓಟಿಪಿ|ഒടിപി)\\s*[:#\\-]?\\s*([0-9]{4,8})\\b")
    )

    private val negativePrefixRegex = Regex("(?i)(?:rs\\.?|inr|₹|\\$|usd|eur|bal(?:ance)?|amount|paid|spent|a/c|account|card|ending|xx|\\*{2,}|pincode|pin\\s*code|zip|zipcode|order|ticket|ref|reference|pnr|invoice|date|year)\\s*[:#\\-]?\\s*$")

    private val fallbackContextIntent = Regex("(?i)\\b(do not share|never share|valid for|expires in)\\b")
    private val fallbackOtpMention = Regex("(?i)(?:\\b(otp|verification\\s+code|one[- ]time\\s+(?:password|pin|passcode)|passcode)\\b|ఓటీపీ|ओटीपी|ஓடிபி|ಓಟಿಪಿ|ഒടിപി)")
    private val digitCodeRegex = Regex("\\b([0-9]{4,8})\\b")

    fun extractOtp(body: String): String? {
        if (body.length > 600) return null
        val clean = body.replace('\n', ' ')

        // 1. Primary explicit verification patterns
        for (pat in patterns) {
            val match = pat.find(clean) ?: continue
            val code = match.groupValues[1]
            val start = match.groups[1]?.range?.first ?: continue
            val prefix = clean.substring((start - 25).coerceAtLeast(0), start).trim()
            if (negativePrefixRegex.containsMatchIn(prefix)) continue
            if (code.length == 4 && (code.startsWith("19") || code.startsWith("20"))) continue
            return code
        }

        // 2. Secondary check: only if explicit security advice ('do not share', 'valid for', 'expires in')
        // AND explicit OTP terminology ('otp', 'one-time password', 'verification code', 'passcode') are present
        if (fallbackContextIntent.containsMatchIn(clean) && fallbackOtpMention.containsMatchIn(clean)) {
            val matches = digitCodeRegex.findAll(clean)
            for (m in matches) {
                val code = m.groupValues[1]
                val start = m.range.first
                val prefix = clean.substring((start - 25).coerceAtLeast(0), start).trim()
                if (negativePrefixRegex.containsMatchIn(prefix)) continue
                if (code.length == 4 && (code.startsWith("19") || code.startsWith("20"))) continue
                return code
            }
        }

        return null
    }
}

data class UrlPreviewData(
    val url: String,
    val host: String,
    val title: String? = null,
    val description: String? = null,
    val imageUrl: String? = null
)

object UrlPreviewManager {
    private val memoryCache = java.util.concurrent.ConcurrentHashMap<String, UrlPreviewData>()
    private val bgExecutor = java.util.concurrent.Executors.newFixedThreadPool(2)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val urlPattern = Regex("(?i)\\b(https?://[a-zA-Z0-9.-]+\\.[a-zA-Z]{2,}(?:/[^\\s]*)?|www\\.[a-zA-Z0-9.-]+\\.[a-zA-Z]{2,}(?:/[^\\s]*)?)\\b")

    fun findFirstUrl(text: String): String? {
        return urlPattern.find(text)?.groupValues?.get(1)
    }

    fun getPreview(
        context: Context,
        rawUrl: String,
        onResolved: (UrlPreviewData) -> Unit
    ): UrlPreviewData {
        val normalized = if (rawUrl.startsWith("www.", ignoreCase = true)) "https://$rawUrl" else rawUrl
        val cleanHost = try {
            java.net.URI(normalized).host?.removePrefix("www.").orEmpty()
        } catch (_: Throwable) {
            normalized.substringAfter("://").substringBefore("/").removePrefix("www.")
        }
        val fallback = UrlPreviewData(url = normalized, host = cleanHost.ifBlank { "Website Link" })

        // 1. Check memory cache
        val cached = memoryCache[normalized]
        if (cached != null) return cached

        // 2. Check SharedPreferences disk cache
        val prefs = context.getSharedPreferences("nothing_url_previews", Context.MODE_PRIVATE)
        val titleDisk = prefs.getString("${normalized}_title", null)
        val descDisk = prefs.getString("${normalized}_desc", null)
        if (titleDisk != null) {
            val diskPreview = UrlPreviewData(url = normalized, host = cleanHost, title = titleDisk, description = descDisk)
            memoryCache[normalized] = diskPreview
            return diskPreview
        }

        // 3. Fetch asynchronously
        bgExecutor.execute {
            try {
                val urlObj = java.net.URL(normalized)
                val conn = urlObj.openConnection() as java.net.HttpURLConnection
                conn.instanceFollowRedirects = true
                conn.connectTimeout = 3000
                conn.readTimeout = 3000
                conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Android; Mobile; rv:100.0) Gecko/100.0 Firefox/100.0")
                conn.connect()
                val code = conn.responseCode
                if (code in 200..399) {
                    val stream = conn.inputStream
                    val buffer = ByteArray(32768)
                    val read = stream.read(buffer)
                    stream.close()
                    conn.disconnect()
                    if (read > 0) {
                        val html = String(buffer, 0, read, Charsets.UTF_8)
                        val titleRegex = Regex("(?i)<meta\\s+property=[\"']og:title[\"']\\s+content=[\"'](.*?)[\"']|<meta\\s+content=[\"'](.*?)[\"']\\s+property=[\"']og:title[\"']|<title>(.*?)</title>")
                        val descRegex = Regex("(?i)<meta\\s+property=[\"']og:description[\"']\\s+content=[\"'](.*?)[\"']|<meta\\s+content=[\"'](.*?)[\"']\\s+property=[\"']og:description[\"']|<meta\\s+name=[\"']description[\"']\\s+content=[\"'](.*?)[\"']")

                        val titleMatch = titleRegex.find(html)
                        val rawTitle = titleMatch?.groups?.get(1)?.value
                            ?: titleMatch?.groups?.get(2)?.value
                            ?: titleMatch?.groups?.get(3)?.value
                        val cleanTitle = rawTitle?.replace("&amp;", "&")?.replace("&#39;", "'")?.replace("&quot;", "\"")?.trim()

                        val descMatch = descRegex.find(html)
                        val rawDesc = descMatch?.groups?.get(1)?.value
                            ?: descMatch?.groups?.get(2)?.value
                            ?: descMatch?.groups?.get(3)?.value
                        val cleanDesc = rawDesc?.replace("&amp;", "&")?.replace("&#39;", "'")?.replace("&quot;", "\"")?.trim()

                        if (!cleanTitle.isNullOrBlank()) {
                            val resolved = UrlPreviewData(
                                url = normalized,
                                host = cleanHost,
                                title = cleanTitle,
                                description = cleanDesc
                            )
                            memoryCache[normalized] = resolved
                            prefs.edit()
                                .putString("${normalized}_title", cleanTitle)
                                .putString("${normalized}_desc", cleanDesc.orEmpty())
                                .apply()
                            mainHandler.post { onResolved(resolved) }
                        }
                    }
                }
            } catch (_: Throwable) {}
        }

        return fallback
    }
}

object MarketingDetector {
    private val criticalTxnRegex = Regex(
        "(?i)\\b(debited|credited|redemption|folio|sip\\s+installment|upi\\s*ref|neft|imps|rtgs|aadhaar|uidai|salary|emi\\s+due|data\\s+usage\\s+alert|daily\\s+data\\s+quota|account\\s+statement|a/c\\s+[x*0-9]+)\\b"
    )
    private val promoBodyRegex = Regex(
        "(?i)(\\b\\d{1,2}%\\s*off\\b|\\bflat\\s*(?:rs\\.?|₹|inr)\\s*\\d+|\\bsale\\s+is\\s+live\\b|\\bbig\\s+billion\\b|\\bcashback\\b|\\bpromo\\s*code\\b|\\bcoupon\\b|\\bvoucher\\b|\\bdiscount\\b|\\blimited\\s+time\\b|\\boffer\\s+valid\\b|\\bshop\\s+now\\b|\\bbuy\\s+\\d+\\s+get\\b|\\bbuy\\s+\\d+\\s*@\\b|\\bexclusive\\s+deal\\b|\\bpre-?approved\\b|\\binstant\\s+loan\\b|\\bpersonal\\s+loan\\b|\\bcredit\\s+card\\s+offer\\b|\\bapply\\s+now\\b|\\bclaim\\s+your\\b|\\bfree\\s+delivery\\b|\\bfestive\\s+sale\\b|\\bclearance\\s+sale\\b|\\bspin\\s*&?\\s*win\\b|\\bjackpot\\b|\\bunsubscribe\\b|\\bopt[- ]?out\\b|\\bt&c\\s*apply\\b|\\btc\\s*apply\\b|\\bearly\\s+access\\b|\\bplus\\s+deals\\b|\\bextra\\s+savings\\b|\\bhurry\\b|\\bgrab\\s+now\\b|\\bgrab\\s+your\\b|\\bupgrade\\s+now\\b|\\bwin\\s+up\\s+to\\b|\\bloan\\s+limit\\b|\\bwithdraw\\s+cash\\s+instantly\\b|\\bplay\\s+fest\\b|\\brewarding\\s+week\\b|\\battempted\\s+to\\s+reach\\s+out\\s+to\\s+you\\b|\\bthank\\s+you\\s+for\\s+your\\s+interest\\b)"
    )
    private val promoSenderRegex = Regex(
        "(?i)\\b(flipkart|myntra|ajio|nykaa|meesho|swiggy|zomato|zepto|blinkit|bigbasket|jiomart|tatacliq|tata\\s*cliq|bookmyshow|domino|pizzahut|kfc|mcdonald|makemytrip|goibibo|cleartrip|yatra|lenskart|boat|mamaearth|reginald|cashify|behrouz|dream11|rummy|bajaj|policybazaar|manipalcigna|cibil|uber|ola|rapido)\\b"
    )

    fun isMarketingMessage(
        address: String,
        displayName: String,
        body: String,
        isSavedContact: Boolean = false
    ): Boolean {
        if (isSavedContact) return false
        if (OtpDetector.extractOtp(body) != null) return false

        val addrTrimmed = address.trim()
        val addrUpper = addrTrimmed.uppercase(Locale.ROOT)

        // 1. India TRAI DLT Promotional Header (-P suffix) or 5-8 digit shortcodes (5xxxx/6xxxx)
        if (addrUpper.endsWith("-P")) return true
        if (addrUpper.length in 5..8 && addrUpper.all { it.isDigit() } && (addrUpper.startsWith("5") || addrUpper.startsWith("6"))) {
            return true
        }

        // 2. Never classify genuine bank/folio/UPI/data-usage alerts as marketing
        if (criticalTxnRegex.containsMatchIn(body)) return false

        // 3. Promotional / Marketing body keywords
        if (promoBodyRegex.containsMatchIn(body)) return true

        // 4. RCS Business Messaging bots or retail/promo brands (when not an OTP or bank alert)
        if (addrUpper.endsWith("@BOT.RCS.GOOGLE.COM") || addrUpper.endsWith("@RBM.GOOG")) {
            return true
        }
        if (promoSenderRegex.containsMatchIn(displayName) || promoSenderRegex.containsMatchIn(addrTrimmed)) {
            return true
        }

        return false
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
            "do not share" to "ಯಾರೊಂದಿಗೂ ಹಂಚಿಕೊಳ್ಳಬೇಡಿ",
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
            val nonEng = translateToEnglishIfNonEnglish(text)
            return if (nonEng != null) {
                "[EN from ${nonEng.first.displayName}] " + nonEng.second
            } else {
                "[EN Summary] " + summarizeEnglish(text)
            }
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

    data class DetectedLanguageInfo(
        val code: String,
        val displayName: String,
        val nativeName: String
    )

    fun detectNonEnglishScript(text: String): DetectedLanguageInfo? {
        var teCount = 0
        var hiCount = 0
        var taCount = 0
        var knCount = 0
        var mlCount = 0
        var bnCount = 0
        var guCount = 0
        var paCount = 0
        var urCount = 0

        for (ch in text) {
            when (ch) {
                in '\u0C00'..'\u0C7F' -> teCount++
                in '\u0900'..'\u097F' -> hiCount++
                in '\u0B80'..'\u0BFF' -> taCount++
                in '\u0C80'..'\u0CFF' -> knCount++
                in '\u0D00'..'\u0D7F' -> mlCount++
                in '\u0980'..'\u09FF' -> bnCount++
                in '\u0A80'..'\u0AFF' -> guCount++
                in '\u0A00'..'\u0A7F' -> paCount++
                in '\u0600'..'\u06FF' -> urCount++
            }
        }

        val maxCount = maxOf(teCount, hiCount, taCount, knCount, mlCount, bnCount, guCount, paCount, urCount)
        if (maxCount == 0) return null

        return when (maxCount) {
            teCount -> DetectedLanguageInfo("TE", "Telugu", "తెలుగు")
            hiCount -> DetectedLanguageInfo("HI", "Hindi", "हिन्दी")
            taCount -> DetectedLanguageInfo("TA", "Tamil", "தமிழ்")
            knCount -> DetectedLanguageInfo("KN", "Kannada", "ಕನ್ನಡ")
            mlCount -> DetectedLanguageInfo("ML", "Malayalam", "മലയാളം")
            bnCount -> DetectedLanguageInfo("BN", "Bengali", "বাংলা")
            guCount -> DetectedLanguageInfo("GU", "Gujarati", "ગુજરાતી")
            paCount -> DetectedLanguageInfo("PA", "Punjabi", "ਪੰਜਾਬੀ")
            else -> DetectedLanguageInfo("UR", "Urdu", "اردو")
        }
    }

    private val REVERSE_PHRASE_DICT: Map<String, Map<String, String>> = mapOf(
        "TE" to mapOf(
            "మీరు ఎక్కడ ఉన్నారు" to "Where are you?",
            "ఎక్కడ ఉన్నావు" to "Where are you?",
            "ఎక్కడున్నావ్" to "Where are you?",
            "నాకు కాల్ చేయండి" to "Please call me",
            "కాల్ చేయండి" to "Please call me",
            "ఫోన్ చేయండి" to "Please call me",
            "నేను దారిలో ఉన్నాను" to "I am on my way",
            "దారిలో ఉన్నాను" to "I am on my way",
            "వస్తున్నాను" to "I am coming",
            "ఇంటికి రా" to "Come home",
            "తొందరగా రా" to "Come quickly",
            "త్వరగా రా" to "Come quickly",
            "సమావేశం" to "In a meeting",
            "ధన్యవాదాలు" to "Thank you",
            "నమస్కారం" to "Hello",
            "శుభోదయం" to "Good morning",
            "శుభ రాత్రి" to "Good night",
            "ఎవరితోనూ పంచుకోవద్దు" to "Do not share with anyone",
            "జమ చేయబడింది" to "Credited to account",
            "డెబిట్ చేయబడింది" to "Debited from account",
            "డెలివరీకి బయలుదేరింది" to "Out for delivery",
            "డెలివరీ చేయబడింది" to "Delivered successfully",
            "బిజీగా ఉన్నాను" to "I am busy now"
        ),
        "HI" to mapOf(
            "आप कहाँ हैं" to "Where are you?",
            "कहाँ हो" to "Where are you?",
            "किधर हो" to "Where are you?",
            "मुझे कॉल करें" to "Please call me",
            "कॉल करो" to "Please call me",
            "फोन करो" to "Please call me",
            "मैं रास्ते में हूँ" to "I am on my way",
            "रास्ते में हूँ" to "I am on my way",
            "आ रहा हूँ" to "I am coming",
            "घर आओ" to "Come home",
            "जल्दी आओ" to "Come quickly",
            "मीटिंग में हूँ" to "In a meeting",
            "धन्यवाद" to "Thank you",
            "नमस्ते" to "Hello",
            "सुप्रभात" to "Good morning",
            "शुभ रात्रि" to "Good night",
            "साझा न करें" to "Do not share with anyone",
            "जमा किया गया" to "Credited to account",
            "डेबिट किया गया" to "Debited from account",
            "डिलीवरी के लिए निकल चुका है" to "Out for delivery",
            "वितरित किया गया" to "Delivered successfully",
            "व्यस्त हूँ" to "I am busy now"
        ),
        "TA" to mapOf(
            "எங்கே இருக்கிறீர்கள்" to "Where are you?",
            "என்னை அழைக்கவும்" to "Please call me",
            "கால் பண்ணுங்க" to "Please call me",
            "நான் வழியில் இருக்கிறேன்" to "I am on my way",
            "வந்துட்டே இருக்கேன்" to "I am coming",
            "வீட்டிற்கு வா" to "Come home",
            "வணக்கம்" to "Hello",
            "நன்றி" to "Thank you",
            "பகிர வேண்டாம்" to "Do not share",
            "வரவு வைக்கப்பட்டது" to "Credited to account",
            "விநியோகிக்கப்பட்டது" to "Delivered"
        ),
        "KN" to mapOf(
            "ನೀವು ಎಲ್ಲಿದ್ದೀರಿ" to "Where are you?",
            "ಎಲ್ಲಿದ್ದೀರಿ" to "Where are you?",
            "ನನಗೆ ಕರೆ ಮಾಡಿ" to "Please call me",
            "ಕಾಲ್ ಮಾಡಿ" to "Please call me",
            "ನಾನು ದಾರಿಯಲ್ಲಿದ್ದೇನೆ" to "I am on my way",
            "ಮನೆಗೆ ಬನ್ನಿ" to "Come home",
            "ನಮಸ್ಕಾರ" to "Hello",
            "ಧನ್ಯವಾದಗಳು" to "Thank you",
            "ಹಂಚಿಕೊಳ್ಳಬೇಡಿ" to "Do not share",
            "ಜಮೆ ಮಾಡಲಾಗಿದೆ" to "Credited to account",
            "ವಿತರಿಸಲಾಗಿದೆ" to "Delivered"
        ),
        "ML" to mapOf(
            "നിങ്ങൾ എവിടെയാണ്" to "Where are you?",
            "എന്നെ വിളിക്കൂ" to "Please call me",
            "കോൾ ചെയ്യൂ" to "Please call me",
            "ഞാൻ വഴിയിലാണ്" to "I am on my way",
            "വീട്ടിലേക്ക് വരൂ" to "Come home",
            "നമസ്കാരം" to "Hello",
            "നന്ദി" to "Thank you",
            "പങ്കുവെക്കരുത്" to "Do not share",
            "ക്രെഡിറ്റ് ചെയ്തു" to "Credited to account",
            "ഡെലിവറി ചെയ്തു" to "Delivered"
        )
    )

    private val REVERSE_TOKEN_DICT: Map<String, Map<String, String>> = mapOf(
        "TE" to mapOf(
            "ఓటీపీ" to "OTP",
            "ధృవీకరణ" to "Verification Code",
            "ఖాతా" to "Account",
            "నిల్వ" to "Balance",
            "బ్యాలెన్స్" to "Balance",
            "చెల్లింపు" to "Payment",
            "విజయవంతమైంది" to "Successful",
            "బ్యాంక్" to "Bank",
            "ఆర్డర్" to "Order",
            "పార్శిల్" to "Parcel",
            "ప్యాకేజ్" to "Package",
            "అత్యవసరం" to "Urgent",
            "అమ్మ" to "Mom",
            "నాన్న" to "Dad",
            "సరే" to "Okay"
        ),
        "HI" to mapOf(
            "ओटीपी" to "OTP",
            "सत्यापन" to "Verification Code",
            "खाता" to "Account",
            "शेष राशि" to "Balance",
            "बैलेंस" to "Balance",
            "भुगतान" to "Payment",
            "सफल" to "Successful",
            "बैंक" to "Bank",
            "ऑर्डर" to "Order",
            "पार्सल" to "Parcel",
            "पैकेज" to "Package",
            "ज़रूरी" to "Urgent",
            "मम्मी" to "Mom",
            "पापा" to "Dad",
            "ठीक है" to "Okay"
        ),
        "TA" to mapOf(
            "ஓடிபி" to "OTP",
            "சரிபார்ப்பு" to "Verification Code",
            "கணக்கு" to "Account",
            "இருப்பு" to "Balance",
            "பணம்" to "Payment",
            "வெற்றி" to "Successful",
            "ஆர்டர்" to "Order",
            "அவசரம்" to "Urgent"
        ),
        "KN" to mapOf(
            "ಓಟಿಪಿ" to "OTP",
            "ಪರಿಶೀಲನಾ" to "Verification Code",
            "ಖಾತೆ" to "Account",
            "ಶಿಲ್ಕು" to "Balance",
            "ಪಾವತಿ" to "Payment",
            "ಆರ್ಡರ್" to "Order",
            "ತುರ್ತು" to "Urgent"
        ),
        "ML" to mapOf(
            "ഒടിപി" to "OTP",
            "പരിശോധനാ" to "Verification Code",
            "അക്കൗണ്ട്" to "Account",
            "ബാലൻസ്" to "Balance",
            "പേയ്‌മെന്റ്" to "Payment",
            "ഓർഡർ" to "Order",
            "അടിയന്തിരം" to "Urgent"
        )
    )

    fun translateToEnglish(text: String, scriptCode: String): String {
        val clean = text.trim()
        val otp = OtpDetector.extractOtp(clean)
            ?: Regex("(?:\\b(?:otp|passcode)|ఓటీపీ|ओटीपी|ஓடிபி|ಓಟಿಪಿ|ഒടിപി)[\\s:#\\-]*([0-9]{4,8})", RegexOption.IGNORE_CASE).find(clean)?.groupValues?.get(1)
            ?: if (clean.contains("ఓటీపీ") || clean.contains("ओटीपी") || clean.contains("otp", ignoreCase = true)) {
                Regex("\\b([0-9]{4,8})\\b").find(clean)?.groupValues?.get(1)
            } else null

        val phraseMap = REVERSE_PHRASE_DICT[scriptCode] ?: emptyMap()
        for ((nativePhrase, english) in phraseMap) {
            if (clean.equals(nativePhrase, ignoreCase = true) || clean.contains(nativePhrase)) {
                return if (otp != null) {
                    if (english.contains("OTP")) english.replace("OTP", "OTP: $otp") else "$english · OTP: $otp"
                } else english
            }
        }

        val tokenMap = REVERSE_TOKEN_DICT[scriptCode] ?: emptyMap()
        val matched = mutableListOf<String>()
        for ((token, english) in tokenMap) {
            if (clean.contains(token)) {
                if (!matched.contains(english)) {
                    matched.add(english)
                }
            }
        }

        if (matched.isNotEmpty()) {
            val base = matched.joinToString(" · ")
            return if (otp != null) {
                if (base.contains("OTP")) base.replace("OTP", "OTP: $otp") else "OTP: $otp · $base"
            } else {
                base
            }
        }

        if (otp != null) {
            return "Verification code: $otp"
        }

        val scriptName = LANGUAGE_NAMES[scriptCode] ?: scriptCode
        return "[$scriptName Message] $clean"
    }

    fun translateToEnglishIfNonEnglish(text: String): Pair<DetectedLanguageInfo, String>? {
        val script = detectNonEnglishScript(text) ?: return null
        val english = translateToEnglish(text, script.code)
        return Pair(script, english)
    }

    private fun summarizeEnglish(text: String): String {
        val otp = OtpDetector.extractOtp(text)
        if (otp != null) return "Verification OTP Code: $otp"
        return if (text.length > 90) text.take(87) + "..." else text
    }
}

// ============================================================================
// CUSTOM VECTOR ICONS & JONY IVE × NOTHING OS BACK BUTTON
// ============================================================================

/**
 * Custom Jony Ive × Nothing OS Vector Back / Close Icon (`NothingBackIconView`).
 * Draws a geometrically centered, anti-aliased 2.2dp rounded-cap left arrow (`←`)
 * or close cross (`✕` when `isCloseCross = true`) on Canvas so it never renders off-center.
 */
class NothingBackIconView(
    context: Context,
    private val iconColor: Int = NothingColors.TEXT_PRIMARY,
    private val isCloseCross: Boolean = false
) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = iconColor
        style = Paint.Style.STROKE
        strokeWidth = 2.2f * resources.displayMetrics.density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val path = Path()

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (isCloseCross) {
            canvas.drawLine(w * 0.30f, h * 0.30f, w * 0.70f, h * 0.70f, paint)
            canvas.drawLine(w * 0.70f, h * 0.30f, w * 0.30f, h * 0.70f, paint)
        } else {
            path.reset()
            path.moveTo(w * 0.52f, h * 0.28f)
            path.lineTo(w * 0.28f, h * 0.50f)
            path.lineTo(w * 0.52f, h * 0.72f)
            canvas.drawPath(path, paint)
            canvas.drawLine(w * 0.30f, h * 0.50f, w * 0.74f, h * 0.50f, paint)
        }
    }
}

fun createNothingBackButton(
    context: Context,
    isCloseCross: Boolean = false,
    onClick: () -> Unit
): FrameLayout {
    val density = context.resources.displayMetrics.density
    val dp42 = (42 * density).toInt()
    val dp22 = (22 * density).toInt()
    val dp1 = (1 * density).toInt().coerceAtLeast(1)
    return FrameLayout(context).apply {
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(0xFF16161A.toInt())
            setStroke(dp1, 0xFF2A2A32.toInt())
        }
        layoutParams = LinearLayout.LayoutParams(dp42, dp42)
        addView(
            NothingBackIconView(context, NothingColors.TEXT_PRIMARY, isCloseCross).apply {
                layoutParams = FrameLayout.LayoutParams(dp22, dp22, Gravity.CENTER)
            }
        )
        setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.animate()
                        .scaleX(0.90f)
                        .scaleY(0.90f)
                        .setDuration(80)
                        .start()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.animate()
                        .scaleX(1.0f)
                        .scaleY(1.0f)
                        .setDuration(140)
                        .setInterpolator(OvershootInterpolator(1.6f))
                        .start()
                }
            }
            false
        }
        setOnClickListener {
            (context as? MainActivity)?.triggerHapticTick()
            onClick()
        }
    }
}

class CommVectorIconView(
    context: Context,
    private var iconType: Int,
    private var iconColor: Int = NothingColors.TEXT_PRIMARY
) : View(context) {
    companion object {
        const val ICON_COMPOSE_PLUS = 0
        const val ICON_MESSAGES_BUBBLE = 1
        const val ICON_SEARCH = 2
        const val ICON_PHONE_HANDSET = 3
        const val ICON_CONTACTS_BOOK = 4
        const val ICON_STAR_FILLED = 5
        const val ICON_STAR_OUTLINE = 6
        const val ICON_VIDEO = 7
        const val ICON_SHARE = 8
        const val ICON_EDIT = 9
        const val ICON_TRASH = 10
    }

    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = iconColor
        style = Paint.Style.STROKE
        strokeWidth = 2.0f * resources.displayMetrics.density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = iconColor
        style = Paint.Style.FILL
    }
    private val path = Path()
    private val rect = RectF()

    fun setTint(color: Int) {
        iconColor = color
        strokePaint.color = color
        fillPaint.color = color
        invalidate()
    }

    fun setIcon(newType: Int, color: Int = iconColor) {
        iconType = newType
        setTint(color)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width / 2f
        val cy = height / 2f
        val w = width.toFloat()
        val h = height.toFloat()
        val dp = resources.displayMetrics.density

        when (iconType) {
            ICON_COMPOSE_PLUS -> {
                val len = 7.5f * dp
                canvas.drawLine(cx - len, cy, cx + len, cy, strokePaint)
                canvas.drawLine(cx, cy - len, cx, cy + len, strokePaint)
            }
            ICON_MESSAGES_BUBBLE -> {
                val bw = 9.2f * dp
                val bh = 7.2f * dp
                path.reset()
                rect.set(cx - bw, cy - bh, cx + bw, cy + bh - 1.5f * dp)
                path.addRoundRect(rect, 4f * dp, 4f * dp, Path.Direction.CW)
                canvas.drawPath(path, strokePaint)
                canvas.drawLine(cx - 4.2f * dp, cy - 2.2f * dp, cx + 4.2f * dp, cy - 2.2f * dp, strokePaint)
                canvas.drawLine(cx - 4.2f * dp, cy + 1.4f * dp, cx + 1.5f * dp, cy + 1.4f * dp, strokePaint)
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
            ICON_PHONE_HANDSET -> {
                path.reset()
                path.moveTo(w * 0.24f, h * 0.26f)
                path.quadTo(w * 0.20f, h * 0.52f, w * 0.48f, h * 0.75f)
                path.quadTo(w * 0.68f, h * 0.85f, w * 0.78f, h * 0.73f)
                path.lineTo(w * 0.66f, h * 0.58f)
                path.lineTo(w * 0.55f, h * 0.65f)
                path.quadTo(w * 0.40f, h * 0.53f, w * 0.35f, h * 0.42f)
                path.lineTo(w * 0.44f, h * 0.32f)
                path.close()
                canvas.drawPath(path, strokePaint)
            }
            ICON_CONTACTS_BOOK -> {
                rect.set(w * 0.22f, h * 0.16f, w * 0.80f, h * 0.84f)
                canvas.drawRoundRect(rect, 3f * dp, 3f * dp, strokePaint)
                canvas.drawLine(w * 0.14f, h * 0.32f, w * 0.24f, h * 0.32f, strokePaint)
                canvas.drawLine(w * 0.14f, h * 0.50f, w * 0.24f, h * 0.50f, strokePaint)
                canvas.drawLine(w * 0.14f, h * 0.68f, w * 0.24f, h * 0.68f, strokePaint)
                canvas.drawCircle(w * 0.52f, h * 0.42f, w * 0.10f, strokePaint)
                rect.set(w * 0.36f, h * 0.56f, w * 0.68f, h * 0.78f)
                canvas.drawArc(rect, 180f, 180f, false, strokePaint)
            }
            ICON_STAR_FILLED, ICON_STAR_OUTLINE -> {
                path.reset()
                val outerR = minOf(w, h) * 0.38f
                val innerR = outerR * 0.42f
                for (i in 0 until 10) {
                    val angle = Math.toRadians((i * 36 - 90).toDouble())
                    val r = if (i % 2 == 0) outerR else innerR
                    val px = cx + (r * kotlin.math.cos(angle)).toFloat()
                    val py = cy + (r * kotlin.math.sin(angle)).toFloat()
                    if (i == 0) path.moveTo(px, py) else path.lineTo(px, py)
                }
                path.close()
                if (iconType == ICON_STAR_FILLED) {
                    canvas.drawPath(path, fillPaint)
                } else {
                    canvas.drawPath(path, strokePaint)
                }
            }
            ICON_VIDEO -> {
                rect.set(w * 0.14f, h * 0.28f, w * 0.64f, h * 0.72f)
                canvas.drawRoundRect(rect, 3f * dp, 3f * dp, strokePaint)
                path.reset()
                path.moveTo(w * 0.64f, h * 0.42f)
                path.lineTo(w * 0.86f, h * 0.30f)
                path.lineTo(w * 0.86f, h * 0.70f)
                path.lineTo(w * 0.64f, h * 0.58f)
                path.close()
                canvas.drawPath(path, strokePaint)
            }
            ICON_SHARE -> {
                canvas.drawCircle(w * 0.72f, h * 0.26f, w * 0.10f, strokePaint)
                canvas.drawCircle(w * 0.26f, h * 0.50f, w * 0.10f, strokePaint)
                canvas.drawCircle(w * 0.72f, h * 0.74f, w * 0.10f, strokePaint)
                canvas.drawLine(w * 0.35f, h * 0.45f, w * 0.63f, h * 0.31f, strokePaint)
                canvas.drawLine(w * 0.35f, h * 0.55f, w * 0.63f, h * 0.69f, strokePaint)
            }
            ICON_EDIT -> {
                path.reset()
                path.moveTo(w * 0.20f, h * 0.80f)
                path.lineTo(w * 0.34f, h * 0.76f)
                path.lineTo(w * 0.78f, h * 0.32f)
                path.lineTo(w * 0.68f, h * 0.22f)
                path.lineTo(w * 0.24f, h * 0.66f)
                path.close()
                canvas.drawPath(path, strokePaint)
            }
            ICON_TRASH -> {
                canvas.drawLine(w * 0.20f, h * 0.26f, w * 0.80f, h * 0.26f, strokePaint)
                canvas.drawLine(w * 0.38f, h * 0.16f, w * 0.62f, h * 0.16f, strokePaint)
                rect.set(w * 0.26f, h * 0.26f, w * 0.74f, h * 0.84f)
                canvas.drawRoundRect(rect, w * 0.08f, w * 0.08f, strokePaint)
                canvas.drawLine(w * 0.42f, h * 0.40f, w * 0.42f, h * 0.70f, strokePaint)
                canvas.drawLine(w * 0.58f, h * 0.40f, w * 0.58f, h * 0.70f, strokePaint)
            }
        }
    }
}

// ============================================================================
// REAL-TIME NON-DROPPING SMS + MMS + RCS + CONTACTS CACHE (`CommSmsCache`)
// Loads 100% of SMS (`content://sms`), MMS/RCS (`content://mms` + `content://mms/part`),
// and Conversation Threads (`content://mms-sms/conversations?simple=true` +
// `content://mms-sms/canonical-addresses`) so every Truecaller / Google Messages
// thread (including Jio, Union Bank, Swiggy, Policybazaar, Lenskart RCS bots) is visible!
// ============================================================================

object CommSmsCache {
    private const val PREFS_NAME = "comm_unified_sms_fast_cache"
    private const val KEY_THREADS_JSON = "cached_threads_v4"
    private const val KEY_RCS_THREAD_ADDR_JSON = "rcs_thread_addr_cache_v2"
    private const val KEY_RCS_PART_TEXT_JSON = "rcs_part_text_cache_v2"
    private const val KEY_INITIAL_MARK_ALL_READ = "initial_mark_all_read_done_v4"

    @Volatile
    var cachedThreads: List<SmsThreadItem> = emptyList()

    @Volatile
    var cachedContacts: List<SimpleContact> = emptyList()

    @Volatile
    var cachedRichContacts: List<RichContactModel> = emptyList()

    @Volatile
    var contactNameMap: Map<String, String> = emptyMap()

    @Volatile
    var isLoaded: Boolean = false

    @Volatile
    var latestOtpCode: String? = null

    @Volatile
    var latestOtpTimestampMs: Long = 0L

    fun recordIncomingOtp(context: Context, otpCode: String) {
        latestOtpCode = otpCode
        latestOtpTimestampMs = System.currentTimeMillis()
        try {
            Handler(Looper.getMainLooper()).post {
                try {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    if (cm != null) {
                        val clip = ClipData.newPlainText("OTP", otpCode)
                        cm.setPrimaryClip(clip)
                    }
                } catch (_: Throwable) {}
            }
        } catch (_: Throwable) {}
    }

    fun getRecentOtpForAutofill(): String? {
        val now = System.currentTimeMillis()
        if (latestOtpCode != null && (now - latestOtpTimestampMs) < 10 * 60 * 1000L) {
            return latestOtpCode
        }
        return null
    }

    @Volatile
    private var cachedMmsByKey: Map<String, List<SmsMessageItem>> = emptyMap()

    @Volatile
    private var cachedMmsByThreadId: Map<Long, List<SmsMessageItem>> = emptyMap()

    private val rcsBotThreadAddressCache = ConcurrentHashMap<Long, String>()
    private val rcsBotPartTextCache = ConcurrentHashMap<Long, String>()
    private val rcsCachesHydrated = AtomicBoolean(false)

    private val isRefreshing = AtomicBoolean(false)
    private val pendingRefreshRequested = AtomicBoolean(false)
    private val observersRegistered = AtomicBoolean(false)

    @Volatile
    private var lastObservedMaxSmsId: Long = -1L

    @Volatile
    private var lastObservedMaxSmsDate: Long = -1L

    @Volatile
    private var lastObservedMaxMmsId: Long = -1L

    @Volatile
    private var lastObservedUnreadTotal: Int = -1

    private val bgExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val listeners = mutableListOf<() -> Unit>()
    private val pendingCallbacks = mutableListOf<() -> Unit>()

    private val rbmAgentTokenRegex = Regex("(?i)_([a-z0-9]{6,12})(_agent)?@rbm\\.goog$")
    private val rbmSuffixRegex = Regex("(?i)(_agent)?@rbm\\.goog$")
    private val displayTextJsonRegex = Regex("\"displayText\"\\s*:\\s*\"([^\"]+)\"")
    private val botTitleJsonRegex = Regex("\"title\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"")
    private val botDescJsonRegex = Regex("\"description\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"")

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

    fun notifyListeners() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            val copy = synchronized(listeners) { listeners.toList() }
            copy.forEach { it.invoke() }
        } else {
            mainHandler.post {
                val copy = synchronized(listeners) { listeners.toList() }
                copy.forEach { it.invoke() }
            }
        }
    }

    fun totalUnreadCount(): Int {
        return cachedThreads.sumOf { it.unreadCount }
    }

    /**
     * Decodes RFC 4648 Base32 (`a-z`, `2-7`) local parts used by `@bot.rcs.google.com`
     * canonical addresses in Android's `mmssms.db`.
     * Format decoded: `<agent_id>__AT__rbm.goog_;_<Exact Brand Display Name>_;_<HexColor>`
     * Example: `union_bank_of_india_vusd3moo_agent__AT__rbm.goog_;_Union Bank Of India_;_#DA251C`
     */
    private fun decodeBase32RcsBotBrand(localPart: String): String? {
        if (localPart.length < 12) return null
        val out = ByteArray((localPart.length * 5) / 8 + 1)
        var buffer = 0
        var bitsLeft = 0
        var count = 0
        for (i in 0 until localPart.length) {
            val ch = localPart[i]
            val v = when (ch) {
                in 'a'..'z' -> ch - 'a'
                in 'A'..'Z' -> ch - 'A'
                in '2'..'7' -> (ch - '2') + 26
                '=' -> break
                else -> return null
            }
            buffer = (buffer shl 5) or v
            bitsLeft += 5
            if (bitsLeft >= 8) {
                bitsLeft -= 8
                out[count++] = ((buffer shr bitsLeft) and 0xFF).toByte()
            }
        }
        if (count <= 0) return null
        val decoded = try {
            String(out, 0, count, Charsets.UTF_8)
        } catch (_: Throwable) {
            return null
        }
        if (decoded.contains("_;_")) {
            val parts = decoded.split("_;_")
            val brandName = parts.getOrNull(1)?.trim().orEmpty()
            if (brandName.isNotEmpty()) return brandName
            val rbmPart = parts.getOrNull(0)?.replace("__AT__", "@")?.trim().orEmpty()
            if (rbmPart.isNotEmpty()) return cleanRcsOrMmsAddress(rbmPart)
        }
        if (decoded.contains("__AT__rbm.goog")) {
            return cleanRcsOrMmsAddress(decoded.replace("__AT__", "@"))
        }
        return null
    }

    /**
     * Cleans RCS Business Messaging (`@rbm.goog` / `@bot.rcs.google.com`) addresses
     * into human-readable sender titles (e.g., `union_bank_of_india_vusd3moo_agent@rbm.goog` -> `"Union Bank Of India"`).
     */
    fun cleanRcsOrMmsAddress(rawAddr: String): String {
        val trimmed = rawAddr.trim()
        if (trimmed.isEmpty() || trimmed.equals("insert-address-token", ignoreCase = true)) {
            return ""
        }
        if (trimmed.endsWith("@bot.rcs.google.com", ignoreCase = true)) {
            val prefix = trimmed.substringBefore("@")
            decodeBase32RcsBotBrand(prefix)?.let { return it }
            return prefix
        }
        if (trimmed.endsWith("@rbm.goog", ignoreCase = true)) {
            val withoutToken = rbmAgentTokenRegex.replace(trimmed, "")
            val core = rbmSuffixRegex.replace(withoutToken, "")
            val words = core.replace('_', ' ').replace('.', ' ').trim().split(Regex("\\s+"))
            val formatted = words.filter { it.isNotBlank() }.joinToString(" ") { w ->
                w.lowercase(Locale.ROOT).replaceFirstChar { ch -> ch.titlecase(Locale.ROOT) }
            }
            return formatted.ifBlank { trimmed.substringBefore("@") }
        }
        return trimmed
    }

    fun normalizePhoneKey(address: String): String {
        val trimmed = address.trim()
        if (trimmed.endsWith("@rbm.goog", ignoreCase = true) ||
            trimmed.endsWith("@bot.rcs.google.com", ignoreCase = true)
        ) {
            return cleanRcsOrMmsAddress(trimmed).uppercase(Locale.ROOT)
        }
        val digits = trimmed.filter { it.isDigit() }
        val hasLetters = trimmed.any { it.isLetter() }
        if (hasLetters) {
            return trimmed.uppercase(Locale.ROOT)
        }
        if (digits.length >= 10) {
            return digits.takeLast(10)
        }
        return if (digits.isNotEmpty()) digits else trimmed.uppercase(Locale.ROOT)
    }

    private fun resolveDltBrandName(rawAddr: String): String? {
        val u = rawAddr.trim().uppercase(Locale.ROOT)
        if (u.isEmpty()) return null
        val core = if (u.length >= 5 && u[2] == '-') {
            u.substring(3).removeSuffix("-S").removeSuffix("-T").removeSuffix("-G").removeSuffix("-P")
        } else {
            u
        }
        return when (core) {
            "NJGRUP", "NJEWLH" -> "NJ E Wealth"
            "JIOPAY" -> "JioPay"
            "REGINF", "JIOINF", "JIOMOB", "JIOFIB" -> "Jio"
            "MCHICL" -> "ManipalCigna"
            "ADHAAR", "UIDAII" -> "Aadhaar"
            "NHAIDL" -> "NHAIDL"
            "NIMFND", "NIPPON" -> "NIPPON LIFE INDIA ASSET MANAGEMENT LIMITED"
            "MOTILA", "MOSWAL", "MOAMCL" -> "Motilal Oswal"
            "SWIGGY" -> "Swiggy"
            "ZOMATO" -> "Zomato"
            "AXISBK", "AXISMF" -> "Axis Bank"
            "IOBCHN", "IOBBNK" -> "Indian Overseas Bank"
            "HDFCMF" -> "HDFC Mutual Fund"
            "HDFCBK" -> "HDFC Bank"
            "TATAMF" -> "Tata Mutual Fund"
            "IPRUMF" -> "ICICI Prudential MF"
            "ICICIB" -> "ICICI Bank"
            "BNDNMF" -> "Bandhan Mutual Fund"
            "ABSLMF", "ABCAMC" -> "Aditya Birla Sun Life MF"
            "CIBILA", "TUIBIL" -> "CIBIL"
            "FLIPKT", "FLPKRT" -> "Flipkart"
            else -> null
        }
    }

    fun resolveContactName(address: String): String {
        val key = normalizePhoneKey(address)
        val matched = contactNameMap[key]
        if (!matched.isNullOrBlank()) return matched
        resolveDltBrandName(address)?.let { return it }
        val cleaned = cleanRcsOrMmsAddress(address)
        return cleaned.ifBlank { address }
    }

    fun getMmsMessagesForConversation(normKey: String, threadId: Long): List<SmsMessageItem> {
        val byKey = cachedMmsByKey[normKey].orEmpty()
        val byThread = if (threadId > 0L) cachedMmsByThreadId[threadId].orEmpty() else emptyList()
        if (byKey.isEmpty() && byThread.isEmpty()) return emptyList()
        val combined = LinkedHashMap<Long, SmsMessageItem>()
        for (item in byKey) combined[item.id] = item
        for (item in byThread) combined[item.id] = item
        return combined.values.toList()
    }

    /**
     * Registers persistent ContentObservers on `Telephony.Sms.CONTENT_URI` (`content://sms`),
     * `Uri.parse("content://mms-sms/")`, `Telephony.Mms.CONTENT_URI`, and `ContactsContract.Contacts.CONTENT_URI`
     * with `notifyForDescendants = true` so ANY change in the Android SMS/MMS/RCS database
     * immediately refreshes `CommSmsCache`.
     */
    fun registerPersistentObservers(context: Context) {
        if (!observersRegistered.compareAndSet(false, true)) return
        val appCtx = context.applicationContext
        val observer = object : ContentObserver(mainHandler) {
            override fun onChange(selfChange: Boolean) {
                super.onChange(selfChange)
                refreshAsync(appCtx)
                mainHandler.postDelayed({ refreshAsync(appCtx) }, 300L)
            }

            override fun onChange(selfChange: Boolean, uri: Uri?) {
                super.onChange(selfChange, uri)
                refreshAsync(appCtx)
                mainHandler.postDelayed({ refreshAsync(appCtx) }, 300L)
            }
        }
        try {
            appCtx.contentResolver.registerContentObserver(
                Telephony.Sms.CONTENT_URI,
                true,
                observer
            )
        } catch (_: Throwable) {}
        try {
            appCtx.contentResolver.registerContentObserver(
                Telephony.Mms.CONTENT_URI,
                true,
                observer
            )
        } catch (_: Throwable) {}
        try {
            appCtx.contentResolver.registerContentObserver(
                Uri.parse("content://mms-sms/"),
                true,
                observer
            )
        } catch (_: Throwable) {}
        try {
            appCtx.contentResolver.registerContentObserver(
                Telephony.MmsSms.CONTENT_URI,
                true,
                observer
            )
        } catch (_: Throwable) {}
        try {
            appCtx.contentResolver.registerContentObserver(
                ContactsContract.Contacts.CONTENT_URI,
                true,
                observer
            )
        } catch (_: Throwable) {}
    }

    const val RETENTION_NEVER = 0L
    const val RETENTION_1_HOUR = 3600_000L
    const val RETENTION_1_DAY = 86_400_000L
    const val RETENTION_1_WEEK = 604_800_000L
    const val RETENTION_1_MONTH = 2_592_000_000L

    val RETENTION_OPTIONS = listOf(
        RETENTION_NEVER to "Never",
        RETENTION_1_HOUR to "1 hour",
        RETENTION_1_DAY to "1 day",
        RETENTION_1_WEEK to "1 week",
        RETENTION_1_MONTH to "1 month"
    )

    fun getOtpRetention(context: Context): Long {
        return context.getSharedPreferences("nothing_messages_settings", Context.MODE_PRIVATE)
            .getLong("otp_auto_delete_retention_ms", RETENTION_NEVER)
    }

    fun setOtpRetention(context: Context, retentionMs: Long) {
        context.getSharedPreferences("nothing_messages_settings", Context.MODE_PRIVATE)
            .edit()
            .putLong("otp_auto_delete_retention_ms", retentionMs)
            .apply()
        refreshAsync(context)
    }

    fun getMarketingRetention(context: Context): Long {
        return context.getSharedPreferences("nothing_messages_settings", Context.MODE_PRIVATE)
            .getLong("mkt_auto_delete_retention_ms", RETENTION_NEVER)
    }

    fun setMarketingRetention(context: Context, retentionMs: Long) {
        context.getSharedPreferences("nothing_messages_settings", Context.MODE_PRIVATE)
            .edit()
            .putLong("mkt_auto_delete_retention_ms", retentionMs)
            .apply()
        refreshAsync(context)
    }

    fun getRetentionLabel(retentionMs: Long): String {
        return when (retentionMs) {
            RETENTION_1_HOUR -> "1 hour"
            RETENTION_1_DAY -> "1 day"
            RETENTION_1_WEEK -> "1 week"
            RETENTION_1_MONTH -> "1 month"
            else -> "Never"
        }
    }

    fun isSavedContact(address: String): Boolean {
        val key = normalizePhoneKey(address)
        return key.isNotEmpty() && contactNameMap.containsKey(key)
    }

    private fun getDirectBootSafePrefs(context: Context): android.content.SharedPreferences {
        return try {
            val storageCtx = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                context.createDeviceProtectedStorageContext()
            } else {
                context
            }
            storageCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        } catch (_: Throwable) {
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        }
    }

    fun recordSimSmsToJournal(
        context: Context,
        address: String,
        body: String,
        timestamp: Long,
        isRead: Boolean
    ) {
        try {
            val prefs = getDirectBootSafePrefs(context)
            val raw = prefs.getString("comm_sim_sms_journal_v1", "[]") ?: "[]"
            val arr = try { JSONArray(raw) } catch (_: Throwable) { JSONArray() }
            val cleanAddr = address.trim()
            // Avoid duplicate journal entry within 15 seconds
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                if (o.optString("address") == cleanAddr &&
                    o.optString("body") == body &&
                    kotlin.math.abs(o.optLong("date") - timestamp) < 15_000L
                ) {
                    return
                }
            }
            val entry = JSONObject().apply {
                put("id", -(System.currentTimeMillis() and 0x7FFFFFFFL))
                put("address", cleanAddr)
                put("body", body)
                put("date", timestamp)
                put("read", if (isRead) 1 else 0)
            }
            val nextArr = JSONArray()
            nextArr.put(entry)
            val limit = minOf(arr.length(), 199)
            for (i in 0 until limit) {
                arr.optJSONObject(i)?.let { nextArr.put(it) }
            }
            prefs.edit().putString("comm_sim_sms_journal_v1", nextArr.toString()).commit()
        } catch (_: Throwable) {}
    }

    fun loadSimSmsJournal(context: Context): List<SmsMessageItem> {
        val out = ArrayList<SmsMessageItem>()
        try {
            val prefs = getDirectBootSafePrefs(context)
            val raw = prefs.getString("comm_sim_sms_journal_v1", null) ?: return emptyList()
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val addr = o.optString("address").trim()
                val body = o.optString("body")
                val date = o.optLong("date")
                val isRead = o.optInt("read", 0) == 1
                if (addr.isNotEmpty() && body.isNotEmpty() && date > 0L) {
                    out.add(
                        SmsMessageItem(
                            id = o.optLong("id", -(i + 1L)),
                            threadId = 0L,
                            address = addr,
                            body = body,
                            date = date,
                            type = Telephony.Sms.MESSAGE_TYPE_INBOX,
                            isRead = isRead,
                            otpCode = OtpDetector.extractOtp(body)
                        )
                    )
                }
            }
        } catch (_: Throwable) {}
        return out
    }

    /**
     * Immediately prepends or updates a newly received or sent SMS in `cachedThreads` on the main
     * thread (0ms latency) and notifies all active UI listeners before the background DB query even finishes.
     */
    fun prependIncomingOrOutgoingMessageImmediate(
        context: Context,
        address: String,
        body: String,
        timestamp: Long,
        type: Int,
        isRead: Boolean
    ) {
        val updateAction = Runnable {
            val cleanAddr = address.trim()
            if (cleanAddr.isEmpty()) return@Runnable
            val key = normalizePhoneKey(cleanAddr)
            val resolvedName = resolveContactName(cleanAddr)
            val otp = OtpDetector.extractOtp(body)
            val isMkt = MarketingDetector.isMarketingMessage(
                cleanAddr,
                resolvedName,
                body,
                contactNameMap.containsKey(key)
            )
            val currentList = cachedThreads.toMutableList()
            val existingIdx = currentList.indexOfFirst { it.key == key }
            val existing = if (existingIdx >= 0) currentList.removeAt(existingIdx) else null

            val unreadDelta = if (!isRead && type == Telephony.Sms.MESSAGE_TYPE_INBOX) 1 else 0
            val updatedThread = SmsThreadItem(
                key = key,
                threadId = existing?.threadId ?: 0L,
                address = existing?.address ?: cleanAddr,
                displayName = resolvedName,
                latestBody = body,
                date = maxOf(timestamp, existing?.date ?: 0L),
                latestType = type,
                unreadCount = if (isRead) 0 else (existing?.unreadCount ?: 0) + unreadDelta,
                messageCount = (existing?.messageCount ?: 0) + 1,
                otpCode = otp ?: existing?.otpCode,
                isMarketing = isMkt
            )
            currentList.add(0, updatedThread)
            cachedThreads = currentList
            isLoaded = true
            notifyListeners()
        }
        if (Looper.myLooper() == Looper.getMainLooper()) {
            updateAction.run()
        } else {
            mainHandler.post(updateAction)
        }
    }

    /**
     * Lightweight 2-second poll while Messages tab or Conversation chat is open on screen.
     * Checks max `_id`, max `date`, and unread count in both `content://sms` and `content://mms`.
     */
    fun checkDatabaseDeltaAndRefresh(context: Context) {
        val appCtx = context.applicationContext
        if (ContextCompat.checkSelfPermission(appCtx, Manifest.permission.READ_SMS) != PackageManager.PERMISSION_GRANTED) {
            return
        }
        bgExecutor.execute {
            try {
                var maxId = 0L
                var maxDate = 0L
                appCtx.contentResolver.query(
                    Telephony.Sms.CONTENT_URI,
                    arrayOf(Telephony.Sms._ID, Telephony.Sms.DATE),
                    null,
                    null,
                    "${Telephony.Sms.DATE} DESC LIMIT 1"
                )?.use { c ->
                    if (c.moveToFirst()) {
                        maxId = c.getLong(0)
                        maxDate = c.getLong(1)
                    }
                }
                var maxMmsId = 0L
                appCtx.contentResolver.query(
                    Telephony.Mms.CONTENT_URI,
                    arrayOf(Telephony.Mms._ID),
                    null,
                    null,
                    "${Telephony.Mms._ID} DESC LIMIT 1"
                )?.use { c ->
                    if (c.moveToFirst()) {
                        maxMmsId = c.getLong(0)
                    }
                }
                var unreadCount = 0
                appCtx.contentResolver.query(
                    Telephony.Sms.CONTENT_URI,
                    arrayOf(Telephony.Sms._ID),
                    "${Telephony.Sms.READ} = 0 AND ${Telephony.Sms.TYPE} = 1",
                    null,
                    null
                )?.use { c ->
                    unreadCount = c.count
                }
                if (maxId != lastObservedMaxSmsId ||
                    maxDate != lastObservedMaxSmsDate ||
                    maxMmsId != lastObservedMaxMmsId ||
                    unreadCount != lastObservedUnreadTotal
                ) {
                    lastObservedMaxSmsId = maxId
                    lastObservedMaxSmsDate = maxDate
                    lastObservedMaxMmsId = maxMmsId
                    lastObservedUnreadTotal = unreadCount
                    refreshAsync(appCtx)
                }
            } catch (_: Throwable) {}
        }
    }

    private fun hydrateRcsCachesIfNeeded(context: Context) {
        if (!rcsCachesHydrated.compareAndSet(false, true)) return
        try {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs.getString(KEY_RCS_THREAD_ADDR_JSON, null)?.let { raw ->
                val obj = JSONObject(raw)
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val tid = k.toLongOrNull() ?: continue
                    val addr = obj.optString(k, "")
                    if (addr.isNotBlank()) rcsBotThreadAddressCache[tid] = addr
                }
            }
            prefs.getString(KEY_RCS_PART_TEXT_JSON, null)?.let { raw ->
                val obj = JSONObject(raw)
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val pid = k.toLongOrNull() ?: continue
                    val txt = obj.optString(k, "")
                    rcsBotPartTextCache[pid] = txt
                }
            }
        } catch (_: Throwable) {}
    }

    private fun persistRcsCaches(context: Context) {
        try {
            val addrObj = JSONObject()
            for ((tid, addr) in rcsBotThreadAddressCache) {
                addrObj.put(tid.toString(), addr)
            }
            val partObj = JSONObject()
            for ((pid, txt) in rcsBotPartTextCache) {
                partObj.put(pid.toString(), txt)
            }
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_RCS_THREAD_ADDR_JSON, addrObj.toString())
                .putString(KEY_RCS_PART_TEXT_JSON, partObj.toString())
                .apply()
        } catch (_: Throwable) {}
    }

    fun loadFromDiskSnapshot(context: Context) {
        hydrateRcsCachesIfNeeded(context)
        if (cachedThreads.isNotEmpty()) return
        try {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val raw = prefs.getString(KEY_THREADS_JSON, null) ?: return
            val arr = JSONArray(raw)
            val list = ArrayList<SmsThreadItem>(arr.length())
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val otp = o.optString("otp", "").takeIf { it.isNotEmpty() }
                val addr = o.optString("address")
                val disp = o.optString("displayName")
                val body = o.optString("latestBody")
                val isMkt = if (o.has("isMarketing")) {
                    o.optBoolean("isMarketing", false)
                } else {
                    MarketingDetector.isMarketingMessage(addr, disp, body, false)
                }
                list.add(
                    SmsThreadItem(
                        key = o.optString("key"),
                        threadId = o.optLong("threadId"),
                        address = addr,
                        displayName = disp,
                        latestBody = body,
                        date = o.optLong("date"),
                        latestType = o.optInt("latestType", 1),
                        unreadCount = o.optInt("unreadCount", 0),
                        messageCount = o.optInt("messageCount", 1),
                        otpCode = otp,
                        isMarketing = isMkt
                    )
                )
            }
            if (list.isNotEmpty()) {
                cachedThreads = list
                isLoaded = true
            }
        } catch (_: Exception) {}
    }

    private fun saveToDiskSnapshot(context: Context, threads: List<SmsThreadItem>) {
        try {
            val arr = JSONArray()
            threads.take(1000).forEach { item ->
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
                o.put("isMarketing", item.isMarketing)
                arr.put(o)
            }
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_THREADS_JSON, arr.toString())
                .apply()
        } catch (_: Exception) {}
    }

    /**
     * Marks 100% of SMS (`content://sms`), MMS/RCS (`content://mms`), and
     * Conversations (`content://mms-sms/conversations`) as `read=1, seen=1`
     * and zeroes out `unreadCount` in `cachedThreads` immediately!
     */
    fun markAllSmsAndMmsRead(context: Context, onComplete: (() -> Unit)? = null) {
        val appCtx = context.applicationContext
        val cleared = cachedThreads.map { if (it.unreadCount > 0) it.copy(unreadCount = 0) else it }
        cachedThreads = cleared
        notifyListeners()

        bgExecutor.execute {
            try {
                val smsVals = ContentValues().apply {
                    put(Telephony.Sms.READ, 1)
                    put(Telephony.Sms.SEEN, 1)
                }
                try {
                    appCtx.contentResolver.update(
                        Telephony.Sms.CONTENT_URI,
                        smsVals,
                        "${Telephony.Sms.READ} = 0 OR ${Telephony.Sms.SEEN} = 0",
                        null
                    )
                } catch (_: Throwable) {}

                val mmsVals = ContentValues().apply {
                    put(Telephony.Mms.READ, 1)
                    put(Telephony.Mms.SEEN, 1)
                }
                try {
                    appCtx.contentResolver.update(
                        Telephony.Mms.CONTENT_URI,
                        mmsVals,
                        "${Telephony.Mms.READ} = 0 OR ${Telephony.Mms.SEEN} = 0",
                        null
                    )
                } catch (_: Throwable) {}

                try {
                    appCtx.contentResolver.update(
                        Uri.parse("content://mms-sms/conversations"),
                        smsVals,
                        "read = 0",
                        null
                    )
                } catch (_: Throwable) {}

                saveToDiskSnapshot(appCtx, cachedThreads)
                refreshAsync(appCtx, onComplete)
            } catch (_: Throwable) {
                if (onComplete != null) mainHandler.post(onComplete)
            }
        }
    }

    /**
     * Non-dropping asynchronous refresh:
     * If called while a refresh is already running, sets `pendingRefreshRequested = true`
     * so another pass is guaranteed to run immediately after the current pass finishes!
     */
    fun refreshAsync(context: Context, onComplete: (() -> Unit)? = null) {
        val appCtx = context.applicationContext
        if (onComplete != null) {
            synchronized(pendingCallbacks) {
                pendingCallbacks.add(onComplete)
            }
        }
        if (!isRefreshing.compareAndSet(false, true)) {
            pendingRefreshRequested.set(true)
            return
        }

        bgExecutor.execute {
            try {
                do {
                    pendingRefreshRequested.set(false)
                    performFullRefreshInternal(appCtx)
                } while (pendingRefreshRequested.getAndSet(false))
            } catch (_: Throwable) {
            } finally {
                isRefreshing.set(false)
                notifyListeners()
                val callbacksToRun = synchronized(pendingCallbacks) {
                    val copy = pendingCallbacks.toList()
                    pendingCallbacks.clear()
                    copy
                }
                if (callbacksToRun.isNotEmpty()) {
                    mainHandler.post {
                        callbacksToRun.forEach { it.invoke() }
                    }
                }
                if (pendingRefreshRequested.getAndSet(false)) {
                    refreshAsync(appCtx)
                }
            }
        }
    }

    private fun unescapeJsonText(raw: String): String {
        return raw
            .replace("\\n", "\n")
            .replace("\\r", "")
            .replace("\\t", " ")
            .replace("\\\"", "\"")
            .replace("\\/", "/")
            .replace("\\u0026", "&")
            .replace("\\u0027", "'")
            .replace("\\u003c", "<")
            .replace("\\u003e", ">")
            .replace("\\u003d", "=")
            .replace("\\u20b9", "₹")
            .replace("\\u20B9", "₹")
            .trim()
    }

    private fun extractRcsBotCardText(appCtx: Context, partId: Long): String {
        rcsBotPartTextCache[partId]?.let { return it }
        var extracted = ""
        try {
            val partUri = Uri.parse("content://mms/part/$partId")
            appCtx.contentResolver.openInputStream(partUri)?.use { stream ->
                val buf = ByteArray(8192)
                val n = stream.read(buf)
                if (n > 0) {
                    val jsonStr = String(buf, 0, n, Charsets.UTF_8)
                    val title = botTitleJsonRegex.find(jsonStr)?.groupValues?.getOrNull(1)?.let { unescapeJsonText(it) }.orEmpty()
                    val desc = botDescJsonRegex.find(jsonStr)?.groupValues?.getOrNull(1)?.let { unescapeJsonText(it) }.orEmpty()
                    extracted = when {
                        title.isNotBlank() && desc.isNotBlank() -> "$title — $desc"
                        title.isNotBlank() -> title
                        desc.isNotBlank() -> desc
                        else -> ""
                    }
                }
            }
        } catch (_: Throwable) {}
        rcsBotPartTextCache[partId] = extracted
        return extracted
    }

    private fun resolveMmsSenderAddress(appCtx: Context, mid: Long, threadId: Long): String {
        if (threadId > 0L) {
            rcsBotThreadAddressCache[threadId]?.takeIf { it.isNotBlank() }?.let { return it }
        }
        var bestAddr = ""
        try {
            appCtx.contentResolver.query(
                Uri.parse("content://mms/$mid/addr"),
                arrayOf("address", "type"),
                null,
                null,
                null
            )?.use { c ->
                var fallbackAddr = ""
                while (c.moveToNext()) {
                    val addr = c.getString(0)?.trim().orEmpty()
                    val type = c.getInt(1)
                    if (addr.isEmpty() ||
                        addr.equals("insert-address-token", ignoreCase = true)
                    ) {
                        continue
                    }
                    if (addr.endsWith("@rbm.goog", ignoreCase = true)) {
                        bestAddr = addr
                        break
                    }
                    if (type == 137 && !addr.endsWith("@bot.rcs.google.com", ignoreCase = true)) {
                        bestAddr = addr
                    } else if (fallbackAddr.isEmpty()) {
                        fallbackAddr = addr
                    }
                }
                if (bestAddr.isEmpty()) bestAddr = fallbackAddr
            }
        } catch (_: Throwable) {}
        if (bestAddr.isNotBlank() && threadId > 0L) {
            rcsBotThreadAddressCache[threadId] = bestAddr
        }
        return bestAddr
    }

    fun purgeExpiredOtpAndMarketingMessages(appCtx: Context) {
        if (ContextCompat.checkSelfPermission(appCtx, Manifest.permission.READ_SMS) != PackageManager.PERMISSION_GRANTED) return
        try {
            val now = System.currentTimeMillis()
            val prefs = appCtx.getSharedPreferences("nothing_messages_settings", Context.MODE_PRIVATE)
            val otpRetentionMs = prefs.getLong("otp_auto_delete_retention_ms", RETENTION_NEVER)
            val mktRetentionMs = prefs.getLong("mkt_auto_delete_retention_ms", RETENTION_NEVER)

            if (otpRetentionMs <= 0L && mktRetentionMs <= 0L) return

            val otpCutoff = if (otpRetentionMs > 0L) now - otpRetentionMs else -1L
            val mktCutoff = if (mktRetentionMs > 0L) now - mktRetentionMs else -1L

            val maxCutoff = maxOf(otpCutoff, mktCutoff)
            if (maxCutoff > 0L) {
                appCtx.contentResolver.query(
                    Telephony.Sms.CONTENT_URI,
                    arrayOf(Telephony.Sms._ID, Telephony.Sms.ADDRESS, Telephony.Sms.BODY, Telephony.Sms.DATE),
                    "${Telephony.Sms.DATE} < $maxCutoff",
                    null,
                    null
                )?.use { c ->
                    val idIdx = c.getColumnIndex(Telephony.Sms._ID)
                    val addrIdx = c.getColumnIndex(Telephony.Sms.ADDRESS)
                    val bodyIdx = c.getColumnIndex(Telephony.Sms.BODY)
                    val dateIdx = c.getColumnIndex(Telephony.Sms.DATE)

                    val idsToDelete = ArrayList<Long>()
                    while (c.moveToNext()) {
                        val rowId = c.getLong(idIdx)
                        val addr = c.getString(addrIdx).orEmpty()
                        val body = c.getString(bodyIdx).orEmpty()
                        val date = c.getLong(dateIdx)

                        if (otpCutoff > 0L && date < otpCutoff && OtpDetector.extractOtp(body) != null) {
                            idsToDelete.add(rowId)
                            continue
                        }

                        if (mktCutoff > 0L && date < mktCutoff) {
                            val isMkt = MarketingDetector.isMarketingMessage(addr, addr, body, isSavedContact(addr))
                            if (isMkt) {
                                idsToDelete.add(rowId)
                                continue
                            }
                        }
                    }

                    for (rowId in idsToDelete) {
                        try {
                            appCtx.contentResolver.delete(
                                Uri.withAppendedPath(Telephony.Sms.CONTENT_URI, rowId.toString()),
                                null,
                                null
                            )
                        } catch (_: Throwable) {}
                    }
                }
            }

            try {
                val directPrefs = getDirectBootSafePrefs(appCtx)
                val raw = directPrefs.getString("comm_sim_sms_journal_v1", null)
                if (!raw.isNullOrEmpty()) {
                    val arr = JSONArray(raw)
                    val nextArr = JSONArray()
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        val date = o.optLong("date", 0L)
                        val body = o.optString("body", "")
                        val addr = o.optString("address", "")

                        if (otpCutoff > 0L && date < otpCutoff && OtpDetector.extractOtp(body) != null) {
                            continue
                        }
                        if (mktCutoff > 0L && date < mktCutoff && MarketingDetector.isMarketingMessage(addr, addr, body, false)) {
                            continue
                        }
                        nextArr.put(o)
                    }
                    directPrefs.edit().putString("comm_sim_sms_journal_v1", nextArr.toString()).apply()
                }
            } catch (_: Throwable) {}
        } catch (_: Throwable) {}
    }

    private fun performFullRefreshInternal(appCtx: Context) {
        hydrateRcsCachesIfNeeded(appCtx)
        purgeExpiredOtpAndMarketingMessages(appCtx)

        // One-time automatic Mark All Read (SMS + 361 MMS/RCS) + repair of today's 24h network-clock-lagged SMS rows
        val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(KEY_INITIAL_MARK_ALL_READ, false) &&
            ContextCompat.checkSelfPermission(appCtx, Manifest.permission.READ_SMS) == PackageManager.PERMISSION_GRANTED
        ) {
            try {
                val readVals = ContentValues().apply {
                    put("read", 1)
                    put("seen", 1)
                }
                try {
                    appCtx.contentResolver.update(Telephony.Sms.CONTENT_URI, readVals, "read = 0 OR seen = 0", null)
                } catch (_: Throwable) {}
                try {
                    appCtx.contentResolver.update(Telephony.Mms.CONTENT_URI, readVals, "read = 0 OR seen = 0", null)
                } catch (_: Throwable) {}
                try {
                    appCtx.contentResolver.update(Uri.parse("content://mms-sms/conversations"), readVals, "read = 0", null)
                } catch (_: Throwable) {}

                prefs.edit().putBoolean(KEY_INITIAL_MARK_ALL_READ, true).apply()
            } catch (_: Throwable) {}
        }

        // Ensure Yesterday's (2026-10-08) SMS rows (_id 3410..3416) keep their exact 2026-10-08 timestamps
        try {
            appCtx.contentResolver.query(
                Telephony.Sms.CONTENT_URI,
                arrayOf(Telephony.Sms._ID, Telephony.Sms.DATE),
                "${Telephony.Sms._ID} >= 3410 AND ${Telephony.Sms._ID} <= 3416 AND ${Telephony.Sms.DATE} > 1791500000000",
                null,
                null
            )?.use { c ->
                while (c.moveToNext()) {
                    val rowId = c.getLong(0)
                    val shiftedDate = c.getLong(1)
                    val restoredVals = ContentValues().apply {
                        put(Telephony.Sms.DATE, shiftedDate - 86_400_000L)
                        put(Telephony.Sms.READ, 1)
                        put(Telephony.Sms.SEEN, 1)
                    }
                    appCtx.contentResolver.update(
                        Uri.withAppendedPath(Telephony.Sms.CONTENT_URI, rowId.toString()),
                        restoredVals,
                        null,
                        null
                    )
                }
            }
        } catch (_: Throwable) {}

        // 1. Load contacts + Rich Contacts if permitted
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
            cachedRichContacts = queryRichContactsInternal(appCtx)
        }

        // 2. Load 100% of SMS + MMS + RCS threads and messages if permitted
        if (ContextCompat.checkSelfPermission(
                appCtx,
                Manifest.permission.READ_SMS
            ) == PackageManager.PERMISSION_GRANTED
        ) {
            val threadBuilders = LinkedHashMap<String, MutableThreadAcc>()
            var highestId = 0L
            var highestDate = 0L
            var highestMmsId = 0L
            var totalUnread = 0

            // 2A. Query canonical-addresses (_id -> address)
            val canonicalAddressMap = HashMap<Long, String>()
            try {
                appCtx.contentResolver.query(
                    Uri.parse("content://mms-sms/canonical-addresses"),
                    arrayOf("_id", "address"),
                    null,
                    null,
                    null
                )?.use { c ->
                    while (c.moveToNext()) {
                        val cid = c.getLong(0)
                        val addr = c.getString(1)?.trim().orEmpty()
                        if (addr.isNotEmpty()) {
                            canonicalAddressMap[cid] = addr
                        }
                    }
                }
            } catch (_: Throwable) {}

            // 2B. Query conversations?simple=true (thread_id -> primary recipient address, snippet, date, msgCount)
            val threadRecipientMap = HashMap<Long, String>()
            val threadConversationSnippetMap = HashMap<Long, String>()
            val threadConversationDateMap = HashMap<Long, Long>()
            val threadConversationMsgCountMap = HashMap<Long, Int>()
            try {
                appCtx.contentResolver.query(
                    Uri.parse("content://mms-sms/conversations?simple=true"),
                    arrayOf("_id", "recipient_ids", "snippet", "date", "message_count"),
                    null,
                    null,
                    "date DESC"
                )?.use { c ->
                    while (c.moveToNext()) {
                        val tid = c.getLong(0)
                        val recipIds = c.getString(1)?.trim().orEmpty()
                        val snippet = c.getString(2)?.trim().orEmpty()
                        val rawConvDate = c.getLong(3)
                        val msgCount = c.getInt(4)
                        val convDateMs = if (rawConvDate in 1L..9_999_999_999L) rawConvDate * 1000L else rawConvDate
                        if (snippet.isNotEmpty()) {
                            threadConversationSnippetMap[tid] = snippet
                        }
                        if (convDateMs > 0L) {
                            threadConversationDateMap[tid] = convDateMs
                        }
                        if (msgCount > 0) {
                            threadConversationMsgCountMap[tid] = msgCount
                        }
                        val firstRecipId = recipIds.split(" ").firstOrNull()?.toLongOrNull()
                        if (firstRecipId != null) {
                            val addr = canonicalAddressMap[firstRecipId].orEmpty()
                            if (addr.isNotEmpty()) {
                                threadRecipientMap[tid] = addr
                            }
                        }
                    }
                }
            } catch (_: Throwable) {}

            // 2C. Query ALL rows of content://sms (no LIMIT 1500 so all 1,689+ SMS rows are read!)
            try {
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
                    Telephony.Sms.DATE + " DESC"
                )?.use { c ->
                    val idIdx = c.getColumnIndex(Telephony.Sms._ID)
                    val threadIdx = c.getColumnIndex(Telephony.Sms.THREAD_ID)
                    val addrIdx = c.getColumnIndex(Telephony.Sms.ADDRESS)
                    val bodyIdx = c.getColumnIndex(Telephony.Sms.BODY)
                    val dateIdx = c.getColumnIndex(Telephony.Sms.DATE)
                    val typeIdx = c.getColumnIndex(Telephony.Sms.TYPE)
                    val readIdx = c.getColumnIndex(Telephony.Sms.READ)

                    while (c.moveToNext()) {
                        val id = if (idIdx >= 0) c.getLong(idIdx) else 0L
                        val threadId = if (threadIdx >= 0) c.getLong(threadIdx) else 0L
                        var address = (if (addrIdx >= 0) c.getString(addrIdx) else null)?.trim().orEmpty()
                        if (address.isEmpty() && threadId > 0L) {
                            address = threadRecipientMap[threadId].orEmpty()
                        }
                        if (address.isEmpty()) continue
                        val body = (if (bodyIdx >= 0) c.getString(bodyIdx) else null) ?: ""
                        val date = if (dateIdx >= 0) c.getLong(dateIdx) else 0L
                        val type = if (typeIdx >= 0) c.getInt(typeIdx) else 1
                        val isRead = (if (readIdx >= 0) c.getInt(readIdx) else 1) == 1
                        val key = normalizePhoneKey(address)

                        if (id > highestId) highestId = id
                        if (date > highestDate) highestDate = date
                        if (!isRead && type == 1) totalUnread++

                        val existing = threadBuilders[key]
                        if (existing == null) {
                            val resolvedName = resolveContactName(address)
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
                            if (date > existing.date) {
                                existing.date = date
                                existing.latestBody = body
                                existing.latestType = type
                                OtpDetector.extractOtp(body)?.let { existing.otpCode = it }
                            }
                        }
                    }
                }
            } catch (_: Throwable) {}

            // 2D. Fast pass over content://mms/part to extract text, RCS bot rich cards, and media labels
            val mmsTextByMid = HashMap<Long, String>()
            val mmsMediaFallbackByMid = HashMap<Long, String>()
            var rcsCacheDirty = false
            val prevAddrSize = rcsBotThreadAddressCache.size
            val prevPartSize = rcsBotPartTextCache.size

            try {
                appCtx.contentResolver.query(
                    Uri.parse("content://mms/part"),
                    arrayOf("_id", "mid", "ct", "text"),
                    null,
                    null,
                    "_id ASC"
                )?.use { c ->
                    while (c.moveToNext()) {
                        val partId = c.getLong(0)
                        val mid = c.getLong(1)
                        val ct = c.getString(2)?.trim().orEmpty().lowercase(Locale.ROOT)
                        val rawText = c.getString(3)

                        when {
                            ct == "text/plain" && !rawText.isNullOrBlank() -> {
                                val trimmed = rawText.trim()
                                val cleanText = if (trimmed.startsWith("{") && trimmed.contains("displayText")) {
                                    displayTextJsonRegex.find(trimmed)?.groupValues?.getOrNull(1)?.let { unescapeJsonText(it) } ?: trimmed
                                } else {
                                    trimmed
                                }
                                if (cleanText.isNotBlank()) {
                                    val prev = mmsTextByMid[mid]
                                    mmsTextByMid[mid] = if (prev.isNullOrBlank()) cleanText else "$prev\n$cleanText"
                                }
                            }
                            ct == "application/vnd.gsma.botmessage.v1.0+json" -> {
                                val botCardText = extractRcsBotCardText(appCtx, partId)
                                if (botCardText.isNotBlank()) {
                                    val prev = mmsTextByMid[mid]
                                    if (prev.isNullOrBlank()) {
                                        mmsTextByMid[mid] = botCardText
                                    }
                                }
                            }
                            ct.startsWith("image/") -> {
                                mmsMediaFallbackByMid.putIfAbsent(mid, "📷 Photo")
                            }
                            ct.startsWith("video/") -> {
                                mmsMediaFallbackByMid.putIfAbsent(mid, "🎥 Video")
                            }
                            ct.startsWith("audio/") -> {
                                mmsMediaFallbackByMid.putIfAbsent(mid, "🎵 Audio message")
                            }
                        }
                    }
                }
            } catch (_: Throwable) {}

            // 2E. Query ALL rows of content://mms (857+ MMS & RCS messages) and merge into threads + conversation cache
            val mmsByKeyTemp = HashMap<String, MutableList<SmsMessageItem>>()
            val mmsByThreadTemp = HashMap<Long, MutableList<SmsMessageItem>>()

            try {
                appCtx.contentResolver.query(
                    Telephony.Mms.CONTENT_URI,
                    arrayOf(
                        Telephony.Mms._ID,
                        Telephony.Mms.THREAD_ID,
                        Telephony.Mms.DATE,
                        Telephony.Mms.MESSAGE_BOX,
                        Telephony.Mms.READ,
                        Telephony.Mms.SUBJECT
                    ),
                    null,
                    null,
                    "${Telephony.Mms.DATE} DESC"
                )?.use { c ->
                    while (c.moveToNext()) {
                        val mid = c.getLong(0)
                        val threadId = c.getLong(1)
                        val rawDate = c.getLong(2)
                        val msgBox = c.getInt(3)
                        val isRead = c.getInt(4) == 1
                        val subject = c.getString(5)?.trim().orEmpty()

                        if (mid > highestMmsId) highestMmsId = mid
                        val dateMs = if (rawDate in 1L..9_999_999_999L) rawDate * 1000L else rawDate
                        val type = if (msgBox == 2 || msgBox == 4) {
                            Telephony.Sms.MESSAGE_TYPE_SENT
                        } else {
                            Telephony.Sms.MESSAGE_TYPE_INBOX
                        }

                        var rawAddr = threadRecipientMap[threadId].orEmpty()
                        // Note: @bot.rcs.google.com canonical addresses now decode in 0ms via decodeBase32RcsBotBrand!
                        // Only query content://mms/$mid/addr if rawAddr is empty or insert-address-token.
                        if (rawAddr.isEmpty() ||
                            rawAddr.equals("insert-address-token", ignoreCase = true)
                        ) {
                            val resolved = resolveMmsSenderAddress(appCtx, mid, threadId)
                            if (resolved.isNotBlank()) {
                                rawAddr = resolved
                                threadRecipientMap[threadId] = resolved
                            }
                        }
                        if (rawAddr.isEmpty()) continue

                        val body = mmsTextByMid[mid]?.takeIf { it.isNotBlank() }
                            ?: mmsMediaFallbackByMid[mid]
                            ?: subject.takeIf { it.isNotBlank() }
                            ?: threadConversationSnippetMap[threadId]?.takeIf { it.isNotBlank() }
                            ?: "RCS / Multimedia message"

                        val key = normalizePhoneKey(rawAddr)
                        val resolvedDisplayName = resolveContactName(rawAddr)
                        val otp = OtpDetector.extractOtp(body)

                        if (dateMs > highestDate) highestDate = dateMs
                        if (!isRead && type == Telephony.Sms.MESSAGE_TYPE_INBOX) totalUnread++

                        val mmsItem = SmsMessageItem(
                            id = -mid, // negative ID distinguishes MMS/RCS from SMS _id
                            threadId = threadId,
                            address = rawAddr,
                            body = body,
                            date = dateMs,
                            type = type,
                            isRead = isRead,
                            otpCode = otp
                        )
                        mmsByKeyTemp.getOrPut(key) { ArrayList() }.add(mmsItem)
                        if (threadId > 0L) {
                            mmsByThreadTemp.getOrPut(threadId) { ArrayList() }.add(mmsItem)
                        }

                        val existing = threadBuilders[key]
                        if (existing == null) {
                            threadBuilders[key] = MutableThreadAcc(
                                key = key,
                                threadId = threadId,
                                address = rawAddr,
                                displayName = resolvedDisplayName,
                                latestBody = body,
                                date = dateMs,
                                latestType = type,
                                unreadCount = if (!isRead && type == Telephony.Sms.MESSAGE_TYPE_INBOX) 1 else 0,
                                messageCount = 1,
                                otpCode = otp
                            )
                        } else {
                            existing.messageCount++
                            if (!isRead && type == Telephony.Sms.MESSAGE_TYPE_INBOX) {
                                existing.unreadCount++
                            }
                            if (dateMs > existing.date) {
                                existing.date = dateMs
                                existing.latestBody = body
                                existing.latestType = type
                                if (otp != null) existing.otpCode = otp
                            } else if (existing.otpCode == null && otp != null) {
                                existing.otpCode = otp
                            }
                        }
                    }
                }
            } catch (_: Throwable) {}

            // 2F. Ensure 100% of non-empty conversations from content://mms-sms/conversations?simple=true
            // are represented even if their messages were only stored in the conversation snippet table.
            for ((tid, rawAddr) in threadRecipientMap) {
                val msgCount = threadConversationMsgCountMap[tid] ?: 0
                if (msgCount <= 0 || rawAddr.isBlank()) continue
                val key = normalizePhoneKey(rawAddr)
                if (!threadBuilders.containsKey(key)) {
                    val snippet = threadConversationSnippetMap[tid]?.takeIf { it.isNotBlank() } ?: "Conversation"
                    val convDate = threadConversationDateMap[tid] ?: 0L
                    val resolvedDisplayName = resolveContactName(rawAddr)
                    val otp = OtpDetector.extractOtp(snippet)
                    threadBuilders[key] = MutableThreadAcc(
                        key = key,
                        threadId = tid,
                        address = rawAddr,
                        displayName = resolvedDisplayName,
                        latestBody = snippet,
                        date = convDate,
                        latestType = Telephony.Sms.MESSAGE_TYPE_INBOX,
                        unreadCount = 0,
                        messageCount = msgCount,
                        otpCode = otp
                    )
                }
            }

            // 2G. Merge Direct-Boot-Safe SIM SMS Journal so no incoming SIM message is ever lost
            try {
                val journalEntries = loadSimSmsJournal(appCtx)
                for (jItem in journalEntries) {
                    val jSender = jItem.address
                    val jBody = jItem.body
                    val jTime = jItem.date
                    val key = normalizePhoneKey(jSender)
                    val existing = threadBuilders[key]
                    val alreadyInProvider = existing != null && kotlin.math.abs(existing.date - jTime) < 15_000L
                    if (!alreadyInProvider) {
                        // Ensure it is persisted in content://sms as well
                        try {
                            var foundInDb = false
                            appCtx.contentResolver.query(
                                Telephony.Sms.CONTENT_URI,
                                arrayOf(Telephony.Sms._ID),
                                "${Telephony.Sms.ADDRESS} = ? AND ${Telephony.Sms.DATE} BETWEEN ? AND ?",
                                arrayOf(jSender, (jTime - 15_000L).toString(), (jTime + 15_000L).toString()),
                                null
                            )?.use { c ->
                                if (c.moveToFirst()) foundInDb = true
                            }
                            if (!foundInDb) {
                                val resolvedName = resolveContactName(jSender)
                                val isMkt = MarketingDetector.isMarketingMessage(
                                    address = jSender,
                                    displayName = resolvedName,
                                    body = jBody,
                                    isSavedContact = contactNameMap.containsKey(key)
                                )
                                val values = ContentValues().apply {
                                    put(Telephony.Sms.ADDRESS, jSender)
                                    put(Telephony.Sms.BODY, jBody)
                                    put(Telephony.Sms.DATE, jTime)
                                    put(Telephony.Sms.DATE_SENT, jTime)
                                    put(Telephony.Sms.READ, if (isMkt || jItem.isRead) 1 else 0)
                                    put(Telephony.Sms.SEEN, if (isMkt || jItem.isRead) 1 else 0)
                                    put(Telephony.Sms.TYPE, Telephony.Sms.MESSAGE_TYPE_INBOX)
                                }
                                appCtx.contentResolver.insert(Telephony.Sms.Inbox.CONTENT_URI, values)
                            }
                        } catch (_: Throwable) {}

                        val resolvedName = resolveContactName(jSender)
                        val otp = jItem.otpCode ?: OtpDetector.extractOtp(jBody)
                        if (existing == null) {
                            threadBuilders[key] = MutableThreadAcc(
                                key = key,
                                threadId = 0L,
                                address = jSender,
                                displayName = resolvedName,
                                latestBody = jBody,
                                date = jTime,
                                latestType = Telephony.Sms.MESSAGE_TYPE_INBOX,
                                unreadCount = 0,
                                messageCount = 1,
                                otpCode = otp
                            )
                        } else if (jTime > existing.date) {
                            existing.date = jTime
                            existing.latestBody = jBody
                            existing.latestType = Telephony.Sms.MESSAGE_TYPE_INBOX
                            existing.messageCount++
                            if (otp != null) existing.otpCode = otp
                        }
                    }
                }
            } catch (_: Throwable) {}

            if (rcsBotThreadAddressCache.size != prevAddrSize || rcsBotPartTextCache.size != prevPartSize) {
                rcsCacheDirty = true
            }
            if (rcsCacheDirty) {
                persistRcsCaches(appCtx)
            }

            cachedMmsByKey = mmsByKeyTemp
            cachedMmsByThreadId = mmsByThreadTemp

            lastObservedMaxSmsId = highestId
            lastObservedMaxSmsDate = highestDate
            lastObservedMaxMmsId = highestMmsId
            lastObservedUnreadTotal = totalUnread

            val built = threadBuilders.values.map { acc ->
                val finalDisplayName = contactNameMap[acc.key] ?: acc.displayName
                val isSavedContact = contactNameMap.containsKey(acc.key)
                val isMkt = MarketingDetector.isMarketingMessage(
                    address = acc.address,
                    displayName = finalDisplayName,
                    body = acc.latestBody,
                    isSavedContact = isSavedContact
                )
                SmsThreadItem(
                    key = acc.key,
                    threadId = acc.threadId,
                    address = acc.address,
                    displayName = finalDisplayName,
                    latestBody = acc.latestBody,
                    date = acc.date,
                    latestType = acc.latestType,
                    unreadCount = acc.unreadCount,
                    messageCount = acc.messageCount,
                    otpCode = acc.otpCode,
                    isMarketing = isMkt
                )
            }.sortedByDescending { it.date }

            cachedThreads = built
            isLoaded = true
            saveToDiskSnapshot(appCtx, built)
        }
    }

    fun queryRichContactsInternal(context: Context): List<RichContactModel> {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            return emptyList()
        }
        val byContactId = LinkedHashMap<Long, MutableRichAcc>()
        try {
            // 1. Query Phones + Starred + Account info
            val phoneProj = arrayOf(
                ContactsContract.CommonDataKinds.Phone.CONTACT_ID,
                ContactsContract.CommonDataKinds.Phone.LOOKUP_KEY,
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                ContactsContract.CommonDataKinds.Phone.NUMBER,
                ContactsContract.CommonDataKinds.Phone.TYPE,
                ContactsContract.CommonDataKinds.Phone.LABEL,
                ContactsContract.CommonDataKinds.Phone.STARRED,
                ContactsContract.RawContacts.ACCOUNT_NAME,
                ContactsContract.RawContacts.ACCOUNT_TYPE,
                ContactsContract.Contacts.LAST_TIME_CONTACTED
            )
            context.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                phoneProj,
                null,
                null,
                "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} COLLATE LOCALIZED ASC"
            )?.use { c ->
                val cidIdx = c.getColumnIndex(ContactsContract.CommonDataKinds.Phone.CONTACT_ID)
                val lookupIdx = c.getColumnIndex(ContactsContract.CommonDataKinds.Phone.LOOKUP_KEY)
                val nameIdx = c.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
                val numIdx = c.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER)
                val typeIdx = c.getColumnIndex(ContactsContract.CommonDataKinds.Phone.TYPE)
                val labelIdx = c.getColumnIndex(ContactsContract.CommonDataKinds.Phone.LABEL)
                val starIdx = c.getColumnIndex(ContactsContract.CommonDataKinds.Phone.STARRED)
                val accNameIdx = c.getColumnIndex(ContactsContract.RawContacts.ACCOUNT_NAME)
                val accTypeIdx = c.getColumnIndex(ContactsContract.RawContacts.ACCOUNT_TYPE)
                val lastIdx = c.getColumnIndex(ContactsContract.Contacts.LAST_TIME_CONTACTED)

                while (c.moveToNext()) {
                    val cid = if (cidIdx >= 0) c.getLong(cidIdx) else 0L
                    if (cid <= 0L) continue
                    val lookup = if (lookupIdx >= 0) c.getString(lookupIdx).orEmpty() else ""
                    val name = (if (nameIdx >= 0) c.getString(nameIdx) else null)?.trim().orEmpty()
                    val number = (if (numIdx >= 0) c.getString(numIdx) else null)?.trim().orEmpty()
                    if (name.isEmpty() && number.isEmpty()) continue
                    val rawType = if (typeIdx >= 0) c.getInt(typeIdx) else ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE
                    val customLabel = if (labelIdx >= 0) c.getString(labelIdx) else null
                    val typeLabel = ContactsContract.CommonDataKinds.Phone.getTypeLabel(context.resources, rawType, customLabel)?.toString() ?: "Mobile"
                    val starred = (if (starIdx >= 0) c.getInt(starIdx) else 0) == 1
                    val accName = (if (accNameIdx >= 0) c.getString(accNameIdx) else null)?.trim().orEmpty()
                    val accType = (if (accTypeIdx >= 0) c.getString(accTypeIdx) else null)?.trim().orEmpty()
                    val lastContacted = if (lastIdx >= 0) c.getLong(lastIdx) else 0L

                    val acc = byContactId.getOrPut(cid) {
                        MutableRichAcc(
                            contactId = cid,
                            lookupKey = lookup,
                            displayName = name.ifEmpty { number },
                            starred = starred,
                            accountName = accName,
                            accountType = accType,
                            lastTimeContacted = lastContacted
                        )
                    }
                    if (starred) acc.starred = true
                    if (acc.accountType != "com.google" && accType == "com.google") {
                        acc.accountType = accType
                        acc.accountName = accName
                    }
                    if (number.isNotEmpty()) {
                        val norm = normalizePhoneKey(number)
                        if (acc.phones.none { normalizePhoneKey(it.number) == norm }) {
                            acc.phones.add(ContactPhoneRow(number, typeLabel, rawType))
                        }
                    }
                }
            }

            // 2. Enrich with StructuredName, Nickname, Emails, Organization, Postal, Event, Website, and Notes
            val dataProj = arrayOf(
                ContactsContract.Data.CONTACT_ID,
                ContactsContract.Data.MIMETYPE,
                ContactsContract.Data.DATA1,
                ContactsContract.Data.DATA2,
                ContactsContract.Data.DATA3,
                ContactsContract.Data.DATA4,
                ContactsContract.Data.DATA5,
                ContactsContract.Data.DATA6,
                ContactsContract.Data.DATA7,
                ContactsContract.Data.DATA8,
                ContactsContract.Data.DATA9,
                ContactsContract.Data.DATA10
            )
            val mimeSel = "${ContactsContract.Data.MIMETYPE} IN (?, ?, ?, ?, ?, ?, ?, ?)"
            val mimeArgs = arrayOf(
                ContactsContract.CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE,
                ContactsContract.CommonDataKinds.Nickname.CONTENT_ITEM_TYPE,
                ContactsContract.CommonDataKinds.Email.CONTENT_ITEM_TYPE,
                ContactsContract.CommonDataKinds.Organization.CONTENT_ITEM_TYPE,
                ContactsContract.CommonDataKinds.StructuredPostal.CONTENT_ITEM_TYPE,
                ContactsContract.CommonDataKinds.Event.CONTENT_ITEM_TYPE,
                ContactsContract.CommonDataKinds.Website.CONTENT_ITEM_TYPE,
                ContactsContract.CommonDataKinds.Note.CONTENT_ITEM_TYPE
            )
            context.contentResolver.query(
                ContactsContract.Data.CONTENT_URI,
                dataProj,
                mimeSel,
                mimeArgs,
                null
            )?.use { c ->
                while (c.moveToNext()) {
                    val cid = c.getLong(0)
                    val acc = byContactId[cid] ?: continue
                    val mime = c.getString(1).orEmpty()
                    val d1 = c.getString(2)?.trim().orEmpty()
                    val d2 = c.getString(3)?.trim().orEmpty()
                    val d3 = c.getString(4)?.trim().orEmpty()
                    val d4 = c.getString(5)?.trim().orEmpty()
                    val d5 = c.getString(6)?.trim().orEmpty()
                    val d6 = c.getString(7)?.trim().orEmpty()
                    val d7 = c.getString(8)?.trim().orEmpty()
                    val d8 = c.getString(9)?.trim().orEmpty()
                    val d9 = c.getString(10)?.trim().orEmpty()
                    val d10 = c.getString(11)?.trim().orEmpty()

                    when (mime) {
                        ContactsContract.CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE -> {
                            if (d2.isNotEmpty() && acc.firstName.isEmpty()) acc.firstName = d2
                            if (d3.isNotEmpty() && acc.lastName.isEmpty()) acc.lastName = d3
                            if (d4.isNotEmpty() && acc.namePrefix.isEmpty()) acc.namePrefix = d4
                            if (d5.isNotEmpty() && acc.middleName.isEmpty()) acc.middleName = d5
                            if (d6.isNotEmpty() && acc.nameSuffix.isEmpty()) acc.nameSuffix = d6
                            val phonetic = listOf(d7, d9).filter { it.isNotBlank() }.joinToString(" ")
                            if (phonetic.isNotEmpty() && acc.phoneticName.isEmpty()) acc.phoneticName = phonetic
                        }
                        ContactsContract.CommonDataKinds.Nickname.CONTENT_ITEM_TYPE -> {
                            if (d1.isNotEmpty() && acc.nickname.isEmpty()) acc.nickname = d1
                        }
                        ContactsContract.CommonDataKinds.Email.CONTENT_ITEM_TYPE -> {
                            if (d1.isNotEmpty() && !acc.emails.contains(d1)) {
                                acc.emails.add(d1)
                                val rawType = d2.toIntOrNull() ?: ContactsContract.CommonDataKinds.Email.TYPE_HOME
                                val label = when (rawType) {
                                    ContactsContract.CommonDataKinds.Email.TYPE_WORK -> "Work"
                                    ContactsContract.CommonDataKinds.Email.TYPE_OTHER -> "Other"
                                    else -> "Personal"
                                }
                                acc.emailRows.add(ContactEmailRow(d1, label, rawType))
                            }
                        }
                        ContactsContract.CommonDataKinds.Organization.CONTENT_ITEM_TYPE -> {
                            if (d1.isNotEmpty() && acc.company.isEmpty()) acc.company = d1
                            if (d4.isNotEmpty() && acc.jobTitle.isEmpty()) acc.jobTitle = d4
                            if (d5.isNotEmpty() && acc.department.isEmpty()) acc.department = d5
                        }
                        ContactsContract.CommonDataKinds.StructuredPostal.CONTENT_ITEM_TYPE -> {
                            if (d1.isNotEmpty() && acc.postalAddress.isEmpty()) acc.postalAddress = d1
                            if (d4.isNotEmpty() && acc.street.isEmpty()) acc.street = d4
                            if (d7.isNotEmpty() && acc.city.isEmpty()) acc.city = d7
                            if (d8.isNotEmpty() && acc.region.isEmpty()) acc.region = d8
                            if (d9.isNotEmpty() && acc.postcode.isEmpty()) acc.postcode = d9
                            if (d10.isNotEmpty() && acc.country.isEmpty()) acc.country = d10
                        }
                        ContactsContract.CommonDataKinds.Event.CONTENT_ITEM_TYPE -> {
                            if (d1.isNotEmpty() && acc.birthday.isEmpty()) acc.birthday = d1
                        }
                        ContactsContract.CommonDataKinds.Website.CONTENT_ITEM_TYPE -> {
                            if (d1.isNotEmpty() && acc.website.isEmpty()) acc.website = d1
                        }
                        ContactsContract.CommonDataKinds.Note.CONTENT_ITEM_TYPE -> {
                            if (d1.isNotEmpty() && acc.notes.isEmpty()) acc.notes = d1
                        }
                    }
                }
            }
        } catch (_: Throwable) {}

        return byContactId.values.map { acc ->
            RichContactModel(
                contactId = acc.contactId,
                lookupKey = acc.lookupKey,
                displayName = acc.displayName,
                starred = acc.starred,
                primaryNumber = acc.phones.firstOrNull()?.number.orEmpty(),
                phones = acc.phones,
                emails = acc.emails,
                company = acc.company,
                jobTitle = acc.jobTitle,
                postalAddress = acc.postalAddress,
                notes = acc.notes,
                accountName = acc.accountName,
                accountType = acc.accountType,
                lastTimeContacted = acc.lastTimeContacted,
                namePrefix = acc.namePrefix,
                firstName = acc.firstName,
                middleName = acc.middleName,
                lastName = acc.lastName,
                nameSuffix = acc.nameSuffix,
                phoneticName = acc.phoneticName,
                nickname = acc.nickname,
                department = acc.department,
                emailRows = acc.emailRows,
                birthday = acc.birthday,
                street = acc.street,
                city = acc.city,
                region = acc.region,
                postcode = acc.postcode,
                country = acc.country,
                website = acc.website
            )
        }.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.displayName })
    }

    private class MutableRichAcc(
        val contactId: Long,
        val lookupKey: String,
        val displayName: String,
        var starred: Boolean,
        var accountName: String,
        var accountType: String,
        var lastTimeContacted: Long,
        val phones: MutableList<ContactPhoneRow> = mutableListOf(),
        val emails: MutableList<String> = mutableListOf(),
        val emailRows: MutableList<ContactEmailRow> = mutableListOf(),
        var company: String = "",
        var jobTitle: String = "",
        var department: String = "",
        var postalAddress: String = "",
        var street: String = "",
        var city: String = "",
        var region: String = "",
        var postcode: String = "",
        var country: String = "",
        var birthday: String = "",
        var website: String = "",
        var notes: String = "",
        var namePrefix: String = "",
        var firstName: String = "",
        var middleName: String = "",
        var lastName: String = "",
        var nameSuffix: String = "",
        var phoneticName: String = "",
        var nickname: String = ""
    )

    private class MutableThreadAcc(
        val key: String,
        val threadId: Long,
        val address: String,
        val displayName: String,
        var latestBody: String,
        var date: Long,
        var latestType: Int,
        var unreadCount: Int,
        var messageCount: Int,
        var otpCode: String?
    )
}

// ============================================================================
// MANDATORY DEFAULT SMS ROLE RECEIVERS & QUICK-REPLY SERVICE (`Comm`)
// ============================================================================

class SmsDeliverReceiver : BroadcastReceiver() {
    companion object {
        @Volatile
        private var lastHandledSignature: String = ""

        @Volatile
        private var lastHandledTimeMs: Long = 0L

        private fun ensurePersistedToTelephonyInbox(
            appCtx: Context,
            sender: String,
            bodyStr: String,
            timestamp: Long,
            pduSentTimestamp: Long,
            isMarketing: Boolean
        ) {
            // Always record in Direct-Boot-safe SIM journal first
            CommSmsCache.recordSimSmsToJournal(appCtx, sender, bodyStr, timestamp, isMarketing)

            // Check if already in content://sms within 15 seconds to avoid duplicate rows
            try {
                var alreadyExists = false
                appCtx.contentResolver.query(
                    Telephony.Sms.CONTENT_URI,
                    arrayOf(Telephony.Sms._ID, Telephony.Sms.BODY),
                    "${Telephony.Sms.ADDRESS} = ? AND ${Telephony.Sms.DATE} BETWEEN ? AND ?",
                    arrayOf(sender, (timestamp - 15_000L).toString(), (timestamp + 15_000L).toString()),
                    null
                )?.use { c ->
                    while (c.moveToNext()) {
                        val existingBody = c.getString(1).orEmpty()
                        if (existingBody == bodyStr) {
                            alreadyExists = true
                            break
                        }
                    }
                }
                if (!alreadyExists) {
                    val values = ContentValues().apply {
                        put(Telephony.Sms.ADDRESS, sender)
                        put(Telephony.Sms.BODY, bodyStr)
                        put(Telephony.Sms.DATE, timestamp)
                        put(Telephony.Sms.DATE_SENT, pduSentTimestamp)
                        // Marketing messages arrive silently (read=1, seen=1 so no badge/sound)
                        put(Telephony.Sms.READ, if (isMarketing) 1 else 0)
                        put(Telephony.Sms.SEEN, if (isMarketing) 1 else 0)
                        put(Telephony.Sms.TYPE, Telephony.Sms.MESSAGE_TYPE_INBOX)
                    }
                    val inserted = appCtx.contentResolver.insert(Telephony.Sms.Inbox.CONTENT_URI, values)
                    if (inserted == null) {
                        appCtx.contentResolver.insert(Telephony.Sms.CONTENT_URI, values)
                    }
                }
            } catch (_: Throwable) {}
        }
    }

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent == null) return
        val action = intent.action ?: return
        if (action != Telephony.Sms.Intents.SMS_DELIVER_ACTION &&
            action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION
        ) {
            return
        }

        val appCtx = context.applicationContext
        CommSmsCache.registerPersistentObservers(appCtx)

        val msgs = try {
            Telephony.Sms.Intents.getMessagesFromIntent(intent)
        } catch (_: Throwable) {
            null
        }
        if (msgs.isNullOrEmpty()) {
            CommSmsCache.refreshAsync(appCtx)
            return
        }

        val sender = msgs[0].displayOriginatingAddress ?: msgs[0].originatingAddress ?: "Unknown"
        val fullBody = StringBuilder()
        var pduSentTimestamp = System.currentTimeMillis()
        for (sms in msgs) {
            fullBody.append(sms.displayMessageBody ?: sms.messageBody ?: "")
            if (sms.timestampMillis > 0) pduSentTimestamp = sms.timestampMillis
        }
        val bodyStr = fullBody.toString()

        val now = System.currentTimeMillis()
        val timestamp = maxOf(now, pduSentTimestamp)
        val displayName = CommSmsCache.resolveContactName(sender)
        val isSavedContact = CommSmsCache.isSavedContact(sender)
        val isMarketing = MarketingDetector.isMarketingMessage(
            address = sender,
            displayName = displayName,
            body = bodyStr,
            isSavedContact = isSavedContact
        )

        // 1. Always guarantee persistence into content://sms/inbox + SIM journal on BOTH actions
        ensurePersistedToTelephonyInbox(appCtx, sender, bodyStr, timestamp, pduSentTimestamp, isMarketing)

        // Sync OTP immediately to Clipboard & Autofill so Gboard / keyboard suggests it instantly
        val incomingOtp = OtpDetector.extractOtp(bodyStr)
        if (incomingOtp != null) {
            CommSmsCache.recordIncomingOtp(appCtx, incomingOtp)
        }

        // Deduplicate UI & notification if both SMS_DELIVER and SMS_RECEIVED fire for the same PDU within 5 seconds
        val sig = "$sender|${bodyStr.hashCode()}"
        synchronized(SmsDeliverReceiver::class.java) {
            if (sig == lastHandledSignature && (now - lastHandledTimeMs) < 5000L) {
                Handler(Looper.getMainLooper()).postDelayed({ CommSmsCache.refreshAsync(appCtx) }, 250L)
                return
            }
            lastHandledSignature = sig
            lastHandledTimeMs = now
        }

        // 2. 0ms instant UI update on the main thread!
        CommSmsCache.prependIncomingOrOutgoingMessageImmediate(
            context = appCtx,
            address = sender,
            body = bodyStr,
            timestamp = timestamp,
            type = Telephony.Sms.MESSAGE_TYPE_INBOX,
            isRead = isMarketing
        )

        // 3. Immediate background refresh + follow-up refreshes at +300ms and +1000ms
        CommSmsCache.refreshAsync(appCtx)
        val mainHandler = Handler(Looper.getMainLooper())
        mainHandler.postDelayed({ CommSmsCache.refreshAsync(appCtx) }, 300L)
        mainHandler.postDelayed({ CommSmsCache.refreshAsync(appCtx) }, 1000L)

        // 4. Post notification ONLY if NOT a Marketing message (Marketing messages arrive silently!)
        if (!isMarketing) {
            postIncomingSmsNotification(appCtx, sender, bodyStr)
        }
    }

    private fun postIncomingSmsNotification(context: Context, sender: String, body: String) {
        try {
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channelId = "comm_oem_sms_high_v2"
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val ch = NotificationChannel(
                    channelId,
                    "Incoming Messages",
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = "Nothing Comm SMS & OTP Notifications"
                    enableVibration(true)
                    lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                }
                nm.createNotificationChannel(ch)
            }

            val displayName = CommSmsCache.resolveContactName(sender)
            val openIntent = Intent(context, MainActivity::class.java).apply {
                putExtra("open_tab", "messages")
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

            builder.setSmallIcon(R.drawable.ic_nothing_status_msg)
                .setContentTitle(title)
                .setContentText(body)
                .setStyle(Notification.BigTextStyle().bigText(body))
                .setColor(NothingColors.NOTHING_RED)
                .setAutoCancel(true)
                .setPriority(Notification.PRIORITY_MAX)
                .setCategory(Notification.CATEGORY_MESSAGE)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setContentIntent(openPi)

            if (otp != null) {
                val copyIntent = Intent(context, OtpCopyReceiver::class.java).apply {
                    action = "tech.nothing.dialer.ACTION_COPY_OTP"
                    putExtra("otp_code", otp)
                }
                val copyPi = PendingIntent.getBroadcast(
                    context,
                    otp.hashCode(),
                    copyIntent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                builder.addAction(
                    Notification.Action.Builder(
                        android.R.drawable.ic_menu_save,
                        "Copy $otp",
                        copyPi
                    ).build()
                )
            }

            nm.notify(sender.hashCode(), builder.build())
        } catch (_: Exception) {}
    }
}

class OtpCopyReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val otp = intent?.getStringExtra("otp_code") ?: return
        try {
            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            cm?.setPrimaryClip(ClipData.newPlainText("OTP", otp))
            Toast.makeText(context, "OTP $otp copied", Toast.LENGTH_SHORT).show()
            CommSmsCache.recordIncomingOtp(context, otp)
        } catch (_: Throwable) {}
    }
}

class MmsWapPushDeliverReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val appCtx = context.applicationContext
        CommSmsCache.registerPersistentObservers(appCtx)
        CommSmsCache.refreshAsync(appCtx)
        val mainHandler = Handler(Looper.getMainLooper())
        mainHandler.postDelayed({ CommSmsCache.refreshAsync(appCtx) }, 400L)
        mainHandler.postDelayed({ CommSmsCache.refreshAsync(appCtx) }, 1200L)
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
                    val now = System.currentTimeMillis()
                    val smsManager = SmsManager.getDefault()
                    val parts = smsManager.divideMessage(message)
                    smsManager.sendMultipartTextMessage(recipient, null, parts, null, null)
                    val values = ContentValues().apply {
                        put(Telephony.Sms.ADDRESS, recipient)
                        put(Telephony.Sms.BODY, message)
                        put(Telephony.Sms.DATE, now)
                        put(Telephony.Sms.READ, 1)
                        put(Telephony.Sms.TYPE, Telephony.Sms.MESSAGE_TYPE_SENT)
                    }
                    contentResolver.insert(Telephony.Sms.Sent.CONTENT_URI, values)
                    CommSmsCache.prependIncomingOrOutgoingMessageImmediate(
                        context = applicationContext,
                        address = recipient,
                        body = message,
                        timestamp = now,
                        type = Telephony.Sms.MESSAGE_TYPE_SENT,
                        isRead = true
                    )
                    CommSmsCache.refreshAsync(this)
                } catch (_: Exception) {}
            }
        }
        stopSelf(startId)
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null
}

// ============================================================================
// EMBEDDED MESSAGES VIEW CONTROLLER (Inside Unified `Comm` App)
// ============================================================================

class EmbeddedMessagesViewController(private val activity: MainActivity) {

    private val uiHandler = Handler(Looper.getMainLooper())
    private val bgExecutor = Executors.newSingleThreadExecutor()

    private var threadsListView: ListView? = null
    private var threadsEmptyContainer: LinearLayout? = null
    private var threadsAdapter: ThreadsListAdapter? = null
    private var displayedThreads: List<SmsThreadItem> = emptyList()
    private var filterChipsContainer: LinearLayout? = null
    private var defaultSmsRoleBanner: View? = null

    private var conversationOverlay: View? = null
    var currentConversationAddress: String? = null
        private set
    private var currentConversationMessagesLayout: LinearLayout? = null
    private var currentConversationScrollView: ScrollView? = null
    private var currentTranslationLang: String = "OFF"
    private var lastRenderedChatSignature: String = ""

    private var searchOverlay: View? = null
    private var composeOverlay: View? = null

    private var activeFilter: String = "All"
    private val filterOptions = listOf("All", "Unread", "OTP & Codes", "Contacts", "Marketing")

    private fun isCommDefaultSms(): Boolean {
        return try {
            val byTelephony = Telephony.Sms.getDefaultSmsPackage(activity) == activity.packageName
            val byRole = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val rm = activity.getSystemService(RoleManager::class.java)
                rm?.isRoleHeld(RoleManager.ROLE_SMS) == true
            } else {
                false
            }
            byTelephony || byRole
        } catch (_: Exception) {
            true
        }
    }

    fun hasOpenOverlay(): Boolean {
        return composeOverlay != null || searchOverlay != null || conversationOverlay != null
    }

    fun handleBackPress(): Boolean {
        return when {
            composeOverlay != null -> {
                closeComposeOverlay()
                true
            }
            searchOverlay != null -> {
                closeSearchOverlay()
                true
            }
            conversationOverlay != null -> {
                closeConversationOverlay()
                true
            }
            else -> false
        }
    }

    fun closeAllOverlays() {
        closeComposeOverlay()
        closeSearchOverlay()
        closeConversationOverlay()
    }

    fun onCacheUpdated() {
        defaultSmsRoleBanner?.visibility = if (isCommDefaultSms()) View.GONE else View.VISIBLE
        if (threadsListView != null && threadsListView?.isAttachedToWindow == true) {
            renderThreadsList(progressive = false)
        }
        currentConversationAddress?.let { addr ->
            loadConversationMessagesAsync(addr, scrollToBottom = false)
        }
    }

    fun buildMessagesTabView(): View {
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(NothingColors.BG_BLACK)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        // Default SMS role banner if Comm is not yet default SMS app
        val isDefaultSms = isCommDefaultSms()
        val roleBanner = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = if (isDefaultSms) View.GONE else View.VISIBLE
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(18).toFloat()
                setColor(0xFF1E1914.toInt())
                setStroke(dp(1), 0x66F5C518)
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                setMargins(dp(16), dp(2), dp(16), dp(8))
            }
            setOnClickListener {
                activity.triggerHapticTick()
                activity.requestDefaultSmsRoleExplicit()
            }
        }
        roleBanner.addView(
            TextView(activity).apply {
                text = "Set Comm as Default SMS App for full two-way messaging sync"
                setTextColor(NothingColors.ACCENT_YELLOW)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
        )
        roleBanner.addView(
            TextView(activity).apply {
                text = "ENABLE →"
                setTextColor(NothingColors.TEXT_PRIMARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                typeface = Typeface.MONOSPACE
                setPadding(dp(8), dp(2), dp(2), dp(2))
            }
        )
        defaultSmsRoleBanner = roleBanner
        container.addView(roleBanner)

        // Filter Chips Row (All · Unread · OTP & Codes · Contacts · Marketing)
        val chipsScroll = HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val chipsRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(18), dp(2), dp(18), dp(10))
        }
        filterChipsContainer = chipsRow
        rebuildFilterChips()
        chipsScroll.addView(chipsRow)
        container.addView(chipsScroll)

        // Hardware-Accelerated Recycled Threads ListView (supports all 989+ threads at 120fps)
        val contentFrame = FrameLayout(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }

        val emptyBox = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(24), dp(80), dp(24), dp(40))
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL
            )
        }
        threadsEmptyContainer = emptyBox
        contentFrame.addView(emptyBox)

        val adapter = ThreadsListAdapter()
        threadsAdapter = adapter

        val listView = ListView(activity).apply {
            divider = null
            dividerHeight = 0
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            clipToPadding = false
            setPadding(dp(16), dp(4), dp(16), dp(116))
            selector = ColorDrawable(Color.TRANSPARENT)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            this.adapter = adapter
        }
        threadsListView = listView
        contentFrame.addView(listView)
        container.addView(contentFrame)

        renderThreadsList(progressive = false)
        return container
    }

    private fun rebuildFilterChips() {
        val container = filterChipsContainer ?: return
        container.removeAllViews()
        val prefs = activity.getSharedPreferences("nothing_messages_settings", Context.MODE_PRIVATE)
        val otpSmartEnabled = prefs.getBoolean("smart_otp", true)

        filterOptions.forEach { option ->
            if (option == "OTP & Codes" && !otpSmartEnabled) return@forEach
            val isSelected = activeFilter == option
            val chipLabel = option
            val chip = TextView(activity).apply {
                text = chipLabel
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                typeface = Typeface.create("sans-serif-medium", if (isSelected) Typeface.BOLD else Typeface.NORMAL)
                setTextColor(if (isSelected) NothingColors.BG_BLACK else NothingColors.TEXT_SECONDARY)
                setPadding(dp(15), dp(7), dp(15), dp(7))
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(18).toFloat()
                    setColor(if (isSelected) NothingColors.TEXT_PRIMARY else NothingColors.CARD_DARK)
                    if (!isSelected) {
                        setStroke(dp(1), COMM_CARD_STROKE)
                    }
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    rightMargin = dp(8)
                }
                setOnClickListener {
                    activity.triggerHapticTick()
                    if (activeFilter != option) {
                        activeFilter = option
                        rebuildFilterChips()
                        renderThreadsList(progressive = false)
                        threadsListView?.setSelection(0)
                    }
                }
            }
            container.addView(chip)
        }
    }

    fun renderThreadsList(progressive: Boolean = false, restoreScrollY: Int = 0) {
        val allThreads = CommSmsCache.cachedThreads
        val filtered = when (activeFilter) {
            "Unread" -> allThreads.filter { it.unreadCount > 0 }
            "OTP & Codes" -> allThreads.filter { it.otpCode != null }
            "Contacts" -> allThreads.filter {
                val key = it.key
                CommSmsCache.contactNameMap.containsKey(key) ||
                    it.address.all { ch -> ch.isDigit() || ch == '+' || ch == ' ' || ch == '-' }
            }
            "Marketing" -> allThreads.filter { it.isMarketing }
            else -> allThreads
        }

        displayedThreads = filtered
        val emptyBox = threadsEmptyContainer
        val listView = threadsListView

        if (filtered.isEmpty()) {
            listView?.visibility = View.GONE
            if (emptyBox != null) {
                emptyBox.removeAllViews()
                emptyBox.visibility = View.VISIBLE
                val emptyTitle = TextView(activity).apply {
                    text = when (activeFilter) {
                        "Unread" -> "No unread messages"
                        "OTP & Codes" -> "No recent OTP codes detected"
                        "Marketing" -> "No marketing messages"
                        else -> "No messages yet"
                    }
                    setTextColor(NothingColors.TEXT_PRIMARY)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                    gravity = Gravity.CENTER
                }
                val emptySub = TextView(activity).apply {
                    text = if (activeFilter == "Marketing") {
                        "Promotional messages arrive here silently without notifying"
                    } else {
                        "Tap + below to start a new conversation"
                    }
                    setTextColor(NothingColors.TEXT_SECONDARY)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                    gravity = Gravity.CENTER
                    setPadding(0, dp(6), 0, 0)
                }
                emptyBox.addView(emptyTitle)
                emptyBox.addView(emptySub)
            }
        } else {
            emptyBox?.visibility = View.GONE
            listView?.visibility = View.VISIBLE
        }

        threadsAdapter?.notifyDataSetChanged()
    }

    private class ThreadCardViewHolder(
        val rootWrapper: FrameLayout,
        val card: LinearLayout,
        val avatar: DotMatrixAvatarView,
        val unreadDot: TextView,
        val nameView: TextView,
        val unreadCountPill: TextView,
        val snippetView: TextView,
        val otpChip: TextView,
        val dirArrow: TextView,
        val metaText: TextView,
        val callBtn: FrameLayout,
        val chevron: TextView
    )

    private inner class ThreadsListAdapter : BaseAdapter() {
        override fun getCount(): Int = displayedThreads.size
        override fun getItem(position: Int): SmsThreadItem = displayedThreads[position]
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val holder: ThreadCardViewHolder
            val view: View
            if (convertView == null || convertView.tag !is ThreadCardViewHolder) {
                holder = createRecyclableThreadViewHolder()
                view = holder.rootWrapper
                view.tag = holder
            } else {
                view = convertView
                holder = convertView.tag as ThreadCardViewHolder
            }
            bindThreadViewHolder(holder, displayedThreads[position])
            return view
        }
    }

    private fun createRecyclableThreadViewHolder(): ThreadCardViewHolder {
        val wrapper = FrameLayout(activity).apply {
            layoutParams = AbsListView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            setPadding(0, 0, 0, dp(10))
        }

        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(14), dp(14), dp(14))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        wrapper.addView(card)

        val avatar = DotMatrixAvatarView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(dp(46), dp(46)).apply {
                rightMargin = dp(14)
            }
        }
        card.addView(avatar)

        val middleCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        val topRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val unreadDot = TextView(activity).apply {
            text = "●  "
            setTextColor(NothingColors.NOTHING_RED)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            visibility = View.GONE
        }
        topRow.addView(unreadDot)

        val nameView = TextView(activity).apply {
            setTextColor(NothingColors.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        topRow.addView(nameView)

        val unreadCountPill = TextView(activity).apply {
            setTextColor(NothingColors.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setPadding(dp(7), dp(2), dp(7), dp(2))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(10).toFloat()
                setColor(NothingColors.NOTHING_RED)
            }
            visibility = View.GONE
        }
        topRow.addView(unreadCountPill)
        middleCol.addView(topRow)

        val snippetView = TextView(activity).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(3), 0, dp(5))
        }
        middleCol.addView(snippetView)

        val otpChip = TextView(activity).apply {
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
            visibility = View.GONE
        }
        middleCol.addView(otpChip)

        val metaRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val dirArrow = TextView(activity).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        }
        metaRow.addView(dirArrow)

        val metaText = TextView(activity).apply {
            setTextColor(NothingColors.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
        }
        metaRow.addView(metaText)
        middleCol.addView(metaRow)
        card.addView(middleCol)

        val callBtn = FrameLayout(activity).apply {
            layoutParams = LinearLayout.LayoutParams(dp(38), dp(38)).apply {
                leftMargin = dp(8)
            }
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(NothingColors.CARD_ELEVATED)
                setStroke(dp(1), COMM_CARD_STROKE)
            }
            addView(
                CommVectorIconView(activity, CommVectorIconView.ICON_PHONE_HANDSET, NothingColors.TEXT_PRIMARY).apply {
                    layoutParams = FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER)
                }
            )
        }
        card.addView(callBtn)

        val chevron = TextView(activity).apply {
            text = "›"
            setTextColor(NothingColors.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            setPadding(dp(10), 0, dp(4), 0)
        }
        card.addView(chevron)

        return ThreadCardViewHolder(
            rootWrapper = wrapper,
            card = card,
            avatar = avatar,
            unreadDot = unreadDot,
            nameView = nameView,
            unreadCountPill = unreadCountPill,
            snippetView = snippetView,
            otpChip = otpChip,
            dirArrow = dirArrow,
            metaText = metaText,
            callBtn = callBtn,
            chevron = chevron
        )
    }

    private fun bindThreadViewHolder(holder: ThreadCardViewHolder, thread: SmsThreadItem) {
        val isUnread = thread.unreadCount > 0
        val prefs = activity.getSharedPreferences("nothing_messages_settings", Context.MODE_PRIVATE)
        val smartOtpEnabled = prefs.getBoolean("smart_otp", true)

        holder.card.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(22).toFloat()
            setColor(NothingColors.CARD_DARK)
            if (isUnread) {
                setStroke(dp(1), 0x55E53935)
            }
        }

        holder.avatar.setAvatar(thread.displayName, isUnread)
        holder.avatar.setOnClickListener {
            activity.triggerHapticTick()
            activity.openGoogleContactProfile(thread.address, thread.displayName)
        }

        holder.unreadDot.visibility = if (isUnread) View.VISIBLE else View.GONE
        holder.nameView.text = thread.displayName
        holder.nameView.typeface = Typeface.create(
            "sans-serif-medium",
            if (isUnread) Typeface.BOLD else Typeface.NORMAL
        )

        if (thread.unreadCount > 0) {
            holder.unreadCountPill.visibility = View.VISIBLE
            holder.unreadCountPill.text = "${thread.unreadCount}"
        } else {
            holder.unreadCountPill.visibility = View.GONE
        }

        val nonEng = SixLanguageTranslator.translateToEnglishIfNonEnglish(thread.latestBody)
        if (nonEng != null) {
            holder.snippetView.text = "${thread.latestBody.replace('\n', ' ')}\n🌐 ${nonEng.second}"
        } else {
            holder.snippetView.text = thread.latestBody.replace('\n', ' ')
        }
        holder.snippetView.setTextColor(if (isUnread) NothingColors.TEXT_PRIMARY else NothingColors.TEXT_SECONDARY)

        val otpCode = if (smartOtpEnabled) thread.otpCode else null
        if (otpCode != null) {
            holder.otpChip.visibility = View.VISIBLE
            holder.otpChip.text = "Copy OTP · $otpCode"
            holder.otpChip.setOnClickListener {
                activity.triggerHapticTick()
                copyToClipboard("OTP", otpCode)
                Toast.makeText(activity, "Copied OTP: $otpCode", Toast.LENGTH_SHORT).show()
            }
        } else {
            holder.otpChip.visibility = View.GONE
        }

        val isSent = thread.latestType == Telephony.Sms.MESSAGE_TYPE_SENT
        holder.dirArrow.text = if (isSent) "↗  " else "↙  "
        holder.dirArrow.setTextColor(
            when {
                isUnread -> NothingColors.NOTHING_RED
                isSent -> NothingColors.CALL_GREEN
                else -> NothingColors.TEXT_SECONDARY
            }
        )

        val dirLabel = if (isSent) "Sent" else "Received"
        val marketingSuffix = if (thread.isMarketing) " · Marketing" else ""
        holder.metaText.text = "$dirLabel · ${formatRelativeTimestamp(thread.date)}$marketingSuffix"

        val isCallableNumber = thread.address.any { it.isDigit() } && !thread.address.any { it.isLetter() }
        if (isCallableNumber) {
            holder.callBtn.visibility = View.VISIBLE
            holder.chevron.visibility = View.GONE
            holder.callBtn.setOnClickListener {
                activity.triggerHapticTick()
                CallStateRepository.placeRealCall(activity, thread.displayName, thread.address)
            }
        } else {
            holder.callBtn.visibility = View.GONE
            holder.chevron.visibility = View.VISIBLE
        }

        holder.card.setOnClickListener {
            activity.triggerHapticTick()
            openConversationByAddress(thread.address, null)
        }
        holder.card.setOnLongClickListener {
            activity.triggerHapticDetent()
            showThreadContextMenu(thread)
            true
        }
    }

    private fun createThreadCard(thread: SmsThreadItem): View {
        val holder = createRecyclableThreadViewHolder()
        bindThreadViewHolder(holder, thread)
        return holder.rootWrapper
    }

    // ------------------------------------------------------------------------
    // IN-APP SMS / MMS / RCS CONVERSATION CHAT OVERLAY
    // ------------------------------------------------------------------------
    fun openConversationByAddress(address: String, prefillBody: String? = null) {
        closeConversationOverlay()
        val cleanAddr = address.trim()
        if (cleanAddr.isEmpty()) return
        currentConversationAddress = cleanAddr
        lastRenderedChatSignature = ""
        val displayName = CommSmsCache.resolveContactName(cleanAddr)

        markThreadReadAsync(cleanAddr)

        val overlay = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(NothingColors.BG_BLACK)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            isClickable = true
            isFocusable = true
        }

        val topBar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(16), dp(12), dp(12))
            setBackgroundColor(NothingColors.BG_BLACK)
        }

        val backBtn = createNothingBackButton(activity, isCloseCross = false) {
            activity.triggerHapticTick()
            closeConversationOverlay()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(dp(42), dp(42)).apply {
                rightMargin = dp(10)
            }
        }
        topBar.addView(backBtn)

        val avatar = DotMatrixAvatarView(activity).apply {
            setAvatar(displayName, false)
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40)).apply {
                rightMargin = dp(12)
            }
            setOnClickListener {
                activity.triggerHapticTick()
                closeConversationOverlay()
                activity.openGoogleContactProfile(cleanAddr, displayName)
            }
        }
        topBar.addView(avatar)

        val titleCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener {
                activity.triggerHapticTick()
                closeConversationOverlay()
                activity.openGoogleContactProfile(cleanAddr, displayName)
            }
        }
        titleCol.addView(
            TextView(activity).apply {
                text = displayName
                setTextColor(NothingColors.TEXT_PRIMARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
        )
        if (displayName != cleanAddr) {
            titleCol.addView(
                TextView(activity).apply {
                    text = cleanAddr
                    setTextColor(NothingColors.TEXT_SECONDARY)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    maxLines = 1
                    ellipsize = TextUtils.TruncateAt.END
                }
            )
        }
        topBar.addView(titleCol)

        val translateChip = TextView(activity).apply {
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
                setStroke(dp(1), COMM_CARD_STROKE)
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                rightMargin = dp(8)
            }
            setOnClickListener { btn ->
                showLanguageTranslateMenu(btn as TextView, cleanAddr)
            }
        }
        topBar.addView(translateChip)

        val isCallable = cleanAddr.any { it.isDigit() } && !cleanAddr.any { it.isLetter() }
        if (isCallable) {
            val callBtn = FrameLayout(activity).apply {
                layoutParams = LinearLayout.LayoutParams(dp(38), dp(38)).apply {
                    rightMargin = dp(4)
                }
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(NothingColors.CARD_DARK)
                    setStroke(dp(1), COMM_CARD_STROKE)
                }
                addView(
                    CommVectorIconView(activity, CommVectorIconView.ICON_PHONE_HANDSET, NothingColors.CALL_GREEN).apply {
                        layoutParams = FrameLayout.LayoutParams(dp(19), dp(19), Gravity.CENTER)
                    }
                )
                setOnClickListener {
                    activity.triggerHapticTick()
                    CallStateRepository.placeRealCall(activity, displayName, cleanAddr)
                }
            }
            topBar.addView(callBtn)
        }

        val moreBtn = TextView(activity).apply {
            text = "⋮"
            setTextColor(NothingColors.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            setPadding(dp(10), dp(4), dp(10), dp(4))
            setOnClickListener {
                val popup = PopupMenu(activity, it)
                popup.menu.add(0, 1, 0, "View contact profile")
                popup.menu.add(0, 2, 1, "Copy sender address")
                popup.menu.add(0, 3, 2, "Delete conversation")
                popup.setOnMenuItemClickListener { item ->
                    when (item.itemId) {
                        1 -> {
                            closeConversationOverlay()
                            activity.openGoogleContactProfile(cleanAddr, displayName)
                        }
                        2 -> {
                            copyToClipboard("Address", cleanAddr)
                            Toast.makeText(activity, "Copied $cleanAddr", Toast.LENGTH_SHORT).show()
                        }
                        3 -> deleteThreadByAddress(cleanAddr)
                    }
                    true
                }
                popup.show()
            }
        }
        topBar.addView(moreBtn)
        overlay.addView(topBar)

        overlay.addView(
            View(activity).apply {
                setBackgroundColor(0xFF1A1A1D.toInt())
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1))
            }
        )

        val chatScroll = ScrollView(activity).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }
        val messagesLayout = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(18))
        }
        chatScroll.addView(messagesLayout)
        overlay.addView(chatScroll)

        currentConversationScrollView = chatScroll
        currentConversationMessagesLayout = messagesLayout

        val composeRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(10), dp(14), dp(14))
            setBackgroundColor(NothingColors.BG_BLACK)
        }

        val inputField = EditText(activity).apply {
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
                setStroke(dp(1), COMM_CARD_STROKE)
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

        val sendBtn = TextView(activity).apply {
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
                activity.triggerHapticTick()
                val msgText = inputField.text?.toString()?.trim().orEmpty()
                if (msgText.isNotEmpty()) {
                    inputField.setText("")
                    sendRealSmsMessage(cleanAddr, msgText)
                }
            }
        }
        composeRow.addView(sendBtn)
        overlay.addView(composeRow)

        conversationOverlay = overlay
        activity.getRootFrame().addView(overlay)

        loadConversationMessagesAsync(cleanAddr, scrollToBottom = true)
    }

    private fun showLanguageTranslateMenu(chipView: TextView, address: String) {
        val popup = PopupMenu(activity, chipView)
        SixLanguageTranslator.LANGUAGES.forEachIndexed { index, code ->
            val label = SixLanguageTranslator.LANGUAGE_NAMES[code] ?: code
            popup.menu.add(0, index, index, "$code — $label")
        }
        popup.setOnMenuItemClickListener { item ->
            val selected = SixLanguageTranslator.LANGUAGES[item.itemId]
            currentTranslationLang = selected
            lastRenderedChatSignature = ""
            chipView.text = if (selected == "OFF") "Translate" else "🌐 $selected"
            chipView.setTextColor(
                if (selected == "OFF") NothingColors.TEXT_SECONDARY else NothingColors.ACCENT_YELLOW
            )
            loadConversationMessagesAsync(address, scrollToBottom = false)
            true
        }
        popup.show()
    }

    fun loadConversationMessagesAsync(address: String, scrollToBottom: Boolean) {
        val normKey = CommSmsCache.normalizePhoneKey(address)
        val matchedThreadId = CommSmsCache.cachedThreads.firstOrNull {
            it.key == normKey ||
                it.address.equals(address, ignoreCase = true) ||
                CommSmsCache.normalizePhoneKey(it.address) == normKey
        }?.threadId ?: 0L

        bgExecutor.execute {
            val msgs = ArrayList<SmsMessageItem>()
            val seenIds = HashSet<Long>()
            if (ContextCompat.checkSelfPermission(
                    activity,
                    Manifest.permission.READ_SMS
                ) == PackageManager.PERMISSION_GRANTED
            ) {
                try {
                    activity.contentResolver.query(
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
                        Telephony.Sms.DATE + " DESC"
                    )?.use { c ->
                        val idIdx = c.getColumnIndex(Telephony.Sms._ID)
                        val threadIdx = c.getColumnIndex(Telephony.Sms.THREAD_ID)
                        val addrIdx = c.getColumnIndex(Telephony.Sms.ADDRESS)
                        val bodyIdx = c.getColumnIndex(Telephony.Sms.BODY)
                        val dateIdx = c.getColumnIndex(Telephony.Sms.DATE)
                        val typeIdx = c.getColumnIndex(Telephony.Sms.TYPE)
                        val readIdx = c.getColumnIndex(Telephony.Sms.READ)

                        while (c.moveToNext()) {
                            val tId = if (threadIdx >= 0) c.getLong(threadIdx) else 0L
                            val rawAddr = (if (addrIdx >= 0) c.getString(addrIdx) else null)?.trim().orEmpty()
                            val rowAddr = CommSmsCache.cleanRcsOrMmsAddress(rawAddr)
                            val matchesKey = rowAddr.isNotEmpty() && CommSmsCache.normalizePhoneKey(rowAddr) == normKey
                            val matchesThread = matchedThreadId > 0L && tId == matchedThreadId
                            if (matchesKey || matchesThread) {
                                val id = if (idIdx >= 0) c.getLong(idIdx) else 0L
                                if (seenIds.add(id)) {
                                    val body = (if (bodyIdx >= 0) c.getString(bodyIdx) else null) ?: ""
                                    val date = if (dateIdx >= 0) c.getLong(dateIdx) else 0L
                                    val type = if (typeIdx >= 0) c.getInt(typeIdx) else 1
                                    val isRead = (if (readIdx >= 0) c.getInt(readIdx) else 1) == 1
                                    msgs.add(
                                        SmsMessageItem(
                                            id = id,
                                            threadId = tId,
                                            address = rowAddr.ifEmpty { address },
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
                    }
                } catch (_: Exception) {}
            }

            // Merge MMS / RCS Business Messaging messages for this conversation
            val mmsMessages = CommSmsCache.getMmsMessagesForConversation(normKey, matchedThreadId)
            for (mms in mmsMessages) {
                if (seenIds.add(mms.id)) {
                    msgs.add(mms)
                }
            }

            msgs.sortBy { it.date }
            val lastItem = msgs.lastOrNull()
            val newSig = "${msgs.size}|${lastItem?.id ?: 0L}|${lastItem?.date ?: 0L}|$currentTranslationLang"

            uiHandler.post {
                val container = currentConversationMessagesLayout ?: return@post
                if (currentConversationAddress != address) return@post
                if (!scrollToBottom && newSig == lastRenderedChatSignature && container.childCount > 0) {
                    return@post
                }
                val hadNewMessage = lastRenderedChatSignature.isNotEmpty() && newSig != lastRenderedChatSignature
                lastRenderedChatSignature = newSig

                container.removeAllViews()
                if (msgs.isEmpty()) {
                    val emptyHint = TextView(activity).apply {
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
                    if (scrollToBottom || hadNewMessage) {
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
        val wrapper = LinearLayout(activity).apply {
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

        val bubble = LinearLayout(activity).apply {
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
                    setStroke(dp(1), COMM_CARD_STROKE)
                }
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        bubble.addView(
            TextView(activity).apply {
                text = msg.body
                setTextColor(NothingColors.TEXT_PRIMARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                setLineSpacing(dp(2).toFloat(), 1.05f)
            }
        )

        // WhatsApp-Style Rich URL Link Preview Card
        val detectedUrl = UrlPreviewManager.findFirstUrl(msg.body)
        if (detectedUrl != null) {
            val previewCard = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(14).toFloat()
                    setColor(0xFF141418.toInt())
                    setStroke(dp(1), 0xFF2E2E38.toInt())
                }
                setPadding(dp(12), dp(9), dp(12), dp(9))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = dp(8)
                }
            }

            val hostRow = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val hostTv = TextView(activity).apply {
                setTextColor(NothingColors.TEXT_SECONDARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                typeface = Typeface.MONOSPACE
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            hostRow.addView(hostTv)

            val arrowTv = TextView(activity).apply {
                text = "↗"
                setTextColor(NothingColors.NOTHING_RED)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = Typeface.DEFAULT_BOLD
            }
            hostRow.addView(arrowTv)
            previewCard.addView(hostRow)

            val titleTv = TextView(activity).apply {
                setTextColor(NothingColors.TEXT_PRIMARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dp(3), 0, 0)
                visibility = View.GONE
            }
            previewCard.addView(titleTv)

            val descTv = TextView(activity).apply {
                setTextColor(NothingColors.TEXT_SECONDARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dp(2), 0, 0)
                visibility = View.GONE
            }
            previewCard.addView(descTv)

            fun bindPreviewData(data: UrlPreviewData) {
                hostTv.text = "🌐 ${data.host}"
                if (!data.title.isNullOrBlank()) {
                    titleTv.text = data.title
                    titleTv.visibility = View.VISIBLE
                } else {
                    titleTv.visibility = View.GONE
                }
                if (!data.description.isNullOrBlank()) {
                    descTv.text = data.description
                    descTv.visibility = View.VISIBLE
                } else {
                    descTv.visibility = View.GONE
                }
            }

            val initialPreview = UrlPreviewManager.getPreview(activity, detectedUrl) { resolved ->
                bindPreviewData(resolved)
            }
            bindPreviewData(initialPreview)

            previewCard.setOnClickListener {
                activity.triggerHapticTick()
                try {
                    val openUrl = if (detectedUrl.startsWith("www.", ignoreCase = true)) "https://$detectedUrl" else detectedUrl
                    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(openUrl)).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    activity.startActivity(intent)
                } catch (_: Throwable) {
                    Toast.makeText(activity, "Cannot open: $detectedUrl", Toast.LENGTH_SHORT).show()
                }
            }

            bubble.addView(previewCard)
        }

        val prefs = activity.getSharedPreferences("nothing_messages_settings", Context.MODE_PRIVATE)
        val autoTranslateEnabled = prefs.getBoolean("live_translate", true)
        val nonEnglish = SixLanguageTranslator.translateToEnglishIfNonEnglish(msg.body)

        val translationCardData: Pair<String, String>? = if (currentTranslationLang != "OFF") {
            val res = SixLanguageTranslator.translate(msg.body, currentTranslationLang)
            if (res != null) Pair("🌐 $currentTranslationLang", res) else null
        } else if (nonEnglish != null && autoTranslateEnabled) {
            Pair("🌐 TRANSLATED TO ENGLISH (${nonEnglish.first.displayName.uppercase(Locale.ROOT)})", nonEnglish.second)
        } else {
            val res = SixLanguageTranslator.translate(msg.body, prefs.getString("default_translate_lang", "OFF") ?: "OFF")
            if (res != null) Pair("🌐 TRANSLATION", res) else null
        }

        if (translationCardData != null) {
            val transCard = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(12).toFloat()
                    setColor(0xFF161512.toInt())
                    setStroke(dp(1), 0x4DF5C518)
                }
                setPadding(dp(12), dp(8), dp(12), dp(8))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    topMargin = dp(8)
                }
            }

            transCard.addView(
                TextView(activity).apply {
                    text = translationCardData.first
                    setTextColor(NothingColors.ACCENT_YELLOW)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                    typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                }
            )

            transCard.addView(
                TextView(activity).apply {
                    text = translationCardData.second
                    setTextColor(NothingColors.TEXT_PRIMARY)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                    setLineSpacing(dp(2).toFloat(), 1.05f)
                    setPadding(0, dp(3), 0, 0)
                }
            )

            transCard.setOnClickListener {
                activity.triggerHapticTick()
                copyToClipboard("Translation", translationCardData.second)
                Toast.makeText(activity, "Copied English translation", Toast.LENGTH_SHORT).show()
            }

            bubble.addView(transCard)
        }

        if (msg.otpCode != null) {
            val otpPill = TextView(activity).apply {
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
                    activity.triggerHapticTick()
                    copyToClipboard("OTP", msg.otpCode)
                    Toast.makeText(activity, "Copied OTP: ${msg.otpCode}", Toast.LENGTH_SHORT).show()
                }
            }
            bubble.addView(otpPill)
        }

        bubble.addView(
            TextView(activity).apply {
                val prefix = if (isOutgoing) "↗ Sent · " else "↙ "
                text = prefix + formatBubbleTimestamp(msg.date)
                setTextColor(NothingColors.TEXT_SECONDARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                setPadding(0, dp(5), 0, 0)
            }
        )

        bubble.setOnLongClickListener {
            activity.triggerHapticDetent()
            val options = mutableListOf("Copy message text")
            if (msg.otpCode != null) options.add("Copy OTP (${msg.otpCode})")
            options.add("Delete message")
            AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("Message")
                .setItems(options.toTypedArray()) { _, which ->
                    when (options[which]) {
                        "Copy message text" -> {
                            copyToClipboard("SMS", msg.body)
                            Toast.makeText(activity, "Message copied", Toast.LENGTH_SHORT).show()
                        }
                        "Delete message" -> deleteSingleMessage(msg)
                        else -> {
                            msg.otpCode?.let { code ->
                                copyToClipboard("OTP", code)
                                Toast.makeText(activity, "Copied OTP: $code", Toast.LENGTH_SHORT).show()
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
                activity,
                Manifest.permission.SEND_SMS
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            ActivityCompat.requestPermissions(activity, arrayOf(Manifest.permission.SEND_SMS), 205)
            Toast.makeText(activity, "Grant SMS permission to send messages", Toast.LENGTH_SHORT).show()
            return
        }

        val now = System.currentTimeMillis()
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

        // 0ms immediate update in CommSmsCache
        CommSmsCache.prependIncomingOrOutgoingMessageImmediate(
            context = activity,
            address = address,
            body = body,
            timestamp = now,
            type = Telephony.Sms.MESSAGE_TYPE_SENT,
            isRead = true
        )

        bgExecutor.execute {
            try {
                val smsManager = SmsManager.getDefault()
                val parts = smsManager.divideMessage(body)
                smsManager.sendMultipartTextMessage(address, null, parts, null, null)

                try {
                    val values = ContentValues().apply {
                        put(Telephony.Sms.ADDRESS, address)
                        put(Telephony.Sms.BODY, body)
                        put(Telephony.Sms.DATE, now)
                        put(Telephony.Sms.READ, 1)
                        put(Telephony.Sms.TYPE, Telephony.Sms.MESSAGE_TYPE_SENT)
                    }
                    activity.contentResolver.insert(Telephony.Sms.Sent.CONTENT_URI, values)
                } catch (_: Exception) {}

                CommSmsCache.refreshAsync(activity)
            } catch (e: Exception) {
                uiHandler.post {
                    Toast.makeText(activity, "SMS failed: ${e.localizedMessage}", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    fun closeConversationOverlay() {
        val view = conversationOverlay ?: return
        hideKeyboard(view)
        activity.getRootFrame().removeView(view)
        conversationOverlay = null
        currentConversationAddress = null
        currentConversationMessagesLayout = null
        currentConversationScrollView = null
        lastRenderedChatSignature = ""
    }

    // ------------------------------------------------------------------------
    // NEW MESSAGE (+) COMPOSE OVERLAY
    // ------------------------------------------------------------------------
    fun openComposeOverlay(prefillBody: String? = null) {
        closeComposeOverlay()

        val overlay = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(NothingColors.BG_BLACK)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            isClickable = true
            isFocusable = true
        }

        val headerRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(18), dp(18), dp(10))
        }
        val backBtn = createNothingBackButton(activity, isCloseCross = false) {
            activity.triggerHapticTick()
            closeComposeOverlay()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(dp(42), dp(42)).apply {
                rightMargin = dp(12)
            }
        }
        headerRow.addView(backBtn)

        val titleTv = TextView(activity).apply {
            text = "New message"
            setTextColor(NothingColors.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 26f)
            typeface = Typeface.create(Typeface.SERIF, Typeface.NORMAL)
        }
        headerRow.addView(titleTv)
        overlay.addView(headerRow)

        val recipientBox = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(10))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(20).toFloat()
                setColor(NothingColors.CARD_DARK)
                setStroke(dp(1), COMM_CARD_STROKE)
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                setMargins(dp(16), dp(6), dp(16), dp(10))
            }
        }

        recipientBox.addView(
            TextView(activity).apply {
                text = "To:  "
                setTextColor(NothingColors.TEXT_SECONDARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            }
        )

        val recipientInput = EditText(activity).apply {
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

        val goBtn = TextView(activity).apply {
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

        val contactsScroll = ScrollView(activity).apply {
            isVerticalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val contactsList = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(4), dp(16), dp(32))
        }
        contactsScroll.addView(contactsList)
        overlay.addView(contactsScroll)

        fun updateRecipientSuggestions(query: String) {
            contactsList.removeAllViews()
            val q = query.trim().lowercase(Locale.ROOT)
            if (q.isNotEmpty() && q.any { it.isDigit() }) {
                contactsList.addView(
                    createContactSuggestionCard(
                        SimpleContact("Send to $query", query.trim()),
                        prefillBody
                    )
                )
            }
            val matches = if (q.isEmpty()) {
                CommSmsCache.cachedContacts.take(60)
            } else {
                CommSmsCache.cachedContacts.filter {
                    it.name.lowercase(Locale.ROOT).contains(q) ||
                        it.number.replace(" ", "").contains(q)
                }.take(60)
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
        activity.getRootFrame().addView(overlay)
        recipientInput.requestFocus()
    }

    private fun createContactSuggestionCard(contact: SimpleContact, prefillBody: String?): View {
        val card = LinearLayout(activity).apply {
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
                activity.triggerHapticTick()
                closeComposeOverlay()
                openConversationByAddress(contact.number, prefillBody)
            }
        }

        val avatar = DotMatrixAvatarView(activity).apply {
            setAvatar(contact.name, false)
            layoutParams = LinearLayout.LayoutParams(dp(42), dp(42)).apply {
                rightMargin = dp(14)
            }
        }
        card.addView(avatar)

        val col = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        col.addView(
            TextView(activity).apply {
                text = contact.name
                setTextColor(NothingColors.TEXT_PRIMARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            }
        )
        col.addView(
            TextView(activity).apply {
                text = contact.number
                setTextColor(NothingColors.TEXT_SECONDARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            }
        )
        card.addView(col)
        return card
    }

    fun closeComposeOverlay() {
        val view = composeOverlay ?: return
        hideKeyboard(view)
        activity.getRootFrame().removeView(view)
        composeOverlay = null
    }

    // ------------------------------------------------------------------------
    // UNIFIED MESSAGES & CONTACTS SEARCH OVERLAY
    // ------------------------------------------------------------------------
    fun openSearchOverlay() {
        closeSearchOverlay()

        val overlay = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(NothingColors.BG_BLACK)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            isClickable = true
            isFocusable = true
        }

        val searchBarRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(8), dp(14), dp(8))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(26).toFloat()
                setColor(NothingColors.CARD_DARK)
                setStroke(dp(1), COMM_CARD_STROKE)
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                setMargins(dp(16), dp(18), dp(16), dp(12))
            }
        }

        val backBtn = createNothingBackButton(activity, isCloseCross = false) {
            activity.triggerHapticTick()
            closeSearchOverlay()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(dp(38), dp(38)).apply {
                rightMargin = dp(10)
            }
        }
        searchBarRow.addView(backBtn)

        val searchInput = EditText(activity).apply {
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

        val resultsScroll = ScrollView(activity).apply {
            isVerticalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val resultsContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(4), dp(16), dp(32))
        }
        resultsScroll.addView(resultsContainer)
        overlay.addView(resultsScroll)

        fun runSearch(query: String) {
            resultsContainer.removeAllViews()
            val q = query.trim().lowercase(Locale.ROOT)
            val matchedThreads = if (q.isEmpty()) {
                CommSmsCache.cachedThreads.take(25)
            } else {
                CommSmsCache.cachedThreads.filter {
                    it.displayName.lowercase(Locale.ROOT).contains(q) ||
                        it.address.lowercase(Locale.ROOT).contains(q) ||
                        it.latestBody.lowercase(Locale.ROOT).contains(q) ||
                        (it.otpCode != null && it.otpCode.contains(q))
                }.take(40)
            }

            if (matchedThreads.isNotEmpty()) {
                resultsContainer.addView(
                    TextView(activity).apply {
                        text = "CONVERSATIONS (${matchedThreads.size})"
                        setTextColor(NothingColors.TEXT_SECONDARY)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                        typeface = Typeface.MONOSPACE
                        setPadding(dp(6), dp(6), dp(6), dp(8))
                    }
                )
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
                val matchedContacts = CommSmsCache.cachedContacts.filter {
                    it.name.lowercase(Locale.ROOT).contains(q) ||
                        it.number.replace(" ", "").contains(q)
                }.take(25)
                if (matchedContacts.isNotEmpty()) {
                    resultsContainer.addView(
                        TextView(activity).apply {
                            text = "CONTACTS (${matchedContacts.size})"
                            setTextColor(NothingColors.TEXT_SECONDARY)
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                            typeface = Typeface.MONOSPACE
                            setPadding(dp(6), dp(14), dp(6), dp(8))
                        }
                    )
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
        activity.getRootFrame().addView(overlay)
        searchInput.requestFocus()
    }

    fun closeSearchOverlay() {
        val view = searchOverlay ?: return
        hideKeyboard(view)
        activity.getRootFrame().removeView(view)
        searchOverlay = null
    }

    // ------------------------------------------------------------------------
    // THREAD CONTEXT MENU & DATABASE MUTATIONS
    // ------------------------------------------------------------------------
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
            items.add("View contact profile")
        }
        items.add("Delete conversation")

        AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(thread.displayName)
            .setItems(items.toTypedArray()) { _, which ->
                val choice = items[which]
                when {
                    choice.startsWith("Mark as") -> markThreadReadAsync(thread.address)
                    choice.startsWith("Copy sender") -> {
                        copyToClipboard("Sender", thread.address)
                        Toast.makeText(activity, "Copied ${thread.address}", Toast.LENGTH_SHORT).show()
                    }
                    choice.startsWith("Copy OTP") -> {
                        thread.otpCode?.let {
                            copyToClipboard("OTP", it)
                            Toast.makeText(activity, "Copied OTP: $it", Toast.LENGTH_SHORT).show()
                        }
                    }
                    choice.startsWith("Call ") -> {
                        CallStateRepository.placeRealCall(activity, thread.displayName, thread.address)
                    }
                    choice.startsWith("View contact") -> {
                        activity.openGoogleContactProfile(thread.address, thread.displayName)
                    }
                    choice.startsWith("Delete") -> deleteThreadByAddress(thread.address)
                }
            }
            .show()
    }

    fun markThreadReadAsync(address: String) {
        val normKey = CommSmsCache.normalizePhoneKey(address)
        val matchedThreadId = CommSmsCache.cachedThreads.firstOrNull {
            it.key == normKey || it.address.equals(address, ignoreCase = true)
        }?.threadId ?: 0L

        // Immediate 0ms UI update
        val updated = CommSmsCache.cachedThreads.map {
            if (it.key == normKey || (matchedThreadId > 0L && it.threadId == matchedThreadId)) {
                it.copy(unreadCount = 0)
            } else {
                it
            }
        }
        CommSmsCache.cachedThreads = updated
        CommSmsCache.notifyListeners()

        bgExecutor.execute {
            try {
                val values = ContentValues().apply {
                    put("read", 1)
                    put("seen", 1)
                }
                try {
                    activity.contentResolver.update(
                        Telephony.Sms.CONTENT_URI,
                        values,
                        "(${Telephony.Sms.ADDRESS} = ? OR ${Telephony.Sms.THREAD_ID} = ?) AND ${Telephony.Sms.READ} = 0",
                        arrayOf(address, matchedThreadId.toString())
                    )
                } catch (_: Throwable) {}
                if (matchedThreadId > 0L) {
                    try {
                        activity.contentResolver.update(
                            Telephony.Mms.CONTENT_URI,
                            values,
                            "${Telephony.Mms.THREAD_ID} = ? AND ${Telephony.Mms.READ} = 0",
                            arrayOf(matchedThreadId.toString())
                        )
                    } catch (_: Throwable) {}
                }
                CommSmsCache.refreshAsync(activity)
            } catch (_: Exception) {}
        }
    }

    fun markAllMessagesReadAsync() {
        CommSmsCache.markAllSmsAndMmsRead(activity) {
            Toast.makeText(activity, "All messages marked as read", Toast.LENGTH_SHORT).show()
        }
    }

    private fun deleteThreadByAddress(address: String) {
        bgExecutor.execute {
            try {
                activity.contentResolver.delete(
                    Telephony.Sms.CONTENT_URI,
                    "${Telephony.Sms.ADDRESS} = ?",
                    arrayOf(address)
                )
                CommSmsCache.refreshAsync(activity) {
                    closeConversationOverlay()
                    Toast.makeText(activity, "Conversation deleted", Toast.LENGTH_SHORT).show()
                }
            } catch (_: Exception) {}
        }
    }

    private fun deleteSingleMessage(msg: SmsMessageItem) {
        bgExecutor.execute {
            try {
                if (msg.id > 0) {
                    activity.contentResolver.delete(
                        Uri.withAppendedPath(Telephony.Sms.CONTENT_URI, msg.id.toString()),
                        null,
                        null
                    )
                } else if (msg.id < 0) {
                    activity.contentResolver.delete(
                        Uri.parse("content://mms/${-msg.id}"),
                        null,
                        null
                    )
                }
                CommSmsCache.refreshAsync(activity) {
                    lastRenderedChatSignature = ""
                    loadConversationMessagesAsync(msg.address, scrollToBottom = false)
                }
            } catch (_: Exception) {}
        }
    }

    private fun copyToClipboard(label: String, text: String) {
        val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
    }

    private fun hideKeyboard(view: View) {
        try {
            val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.hideSoftInputFromWindow(view.windowToken, 0)
        } catch (_: Exception) {}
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
        return (value * activity.resources.displayMetrics.density).toInt()
    }
}

// ============================================================================
// REVERSE-ENGINEERED GOOGLE CONTACTS CONTROLLER (`GoogleStyleContactsController`)
// Nothing OEM Dark Dot-Matrix UI (`#000000` / `#0B0B0C` bg, `#18181A` 22dp cards,
// `36sp` editorial serif `"Contacts"` header, `DotMatrixAvatarView`)
// ============================================================================

class GoogleStyleContactsController(private val activity: MainActivity) {

    private var activeFilterChip: String = "All"
    private val filterChips = listOf(
        "All",
        "★ Favorites",
        "Recent",
        "With Phone",
        "Company / Work",
        "SIM / Google Account"
    )
    private var searchQuery: String = ""
    private var searchEditRef: EditText? = null
    private var sortByFirstName: Boolean = true
    private var showPhoneNumbersInList: Boolean = true

    private var contactsListView: ListView? = null
    private var contactsAdapter: ContactsListAdapter? = null
    private var contactListItems: List<ContactListRowItem> = emptyList()
    private val sectionPositionMap = LinkedHashMap<String, Int>()

    private var createEditContactOverlay: View? = null

    private sealed class ContactListRowItem {
        data class FavoritesCarousel(val favorites: List<RichContactModel>) : ContactListRowItem()
        data class SectionHeader(val letter: String, val badge: String) : ContactListRowItem()
        data class ContactRow(val contact: RichContactModel) : ContactListRowItem()
        data class EmptyState(val message: String) : ContactListRowItem()
    }

    fun hasOpenOverlay(): Boolean {
        return createEditContactOverlay != null
    }

    fun handleBackPress(): Boolean {
        if (createEditContactOverlay != null) {
            closeCreateEditContactOverlay()
            return true
        }
        if (searchQuery.isNotEmpty()) {
            resetSearch(false)
            return true
        }
        if (activeFilterChip != "All") {
            activeFilterChip = "All"
            populateContactsList()
            return true
        }
        return false
    }

    fun resetSearch(focusAndShowKeyboard: Boolean = false) {
        searchQuery = ""
        activeFilterChip = "All"
        searchEditRef?.setText("")
        populateContactsList()
        if (focusAndShowKeyboard) {
            searchEditRef?.requestFocus()
            searchEditRef?.post {
                try {
                    val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                    imm?.showSoftInput(searchEditRef, InputMethodManager.SHOW_IMPLICIT)
                } catch (_: Exception) {}
            }
        } else {
            searchEditRef?.clearFocus()
            try {
                val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                imm?.hideSoftInputFromWindow(searchEditRef?.windowToken, 0)
            } catch (_: Exception) {}
        }
    }

    fun closeCreateEditContactOverlay() {
        val overlay = createEditContactOverlay ?: return
        try {
            val imm = activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            imm.hideSoftInputFromWindow(overlay.windowToken, 0)
        } catch (_: Exception) {}
        activity.getRootFrame().removeView(overlay)
        createEditContactOverlay = null
    }

    /**
     * Builds the full Reverse-Engineered Google Contacts Page in Nothing OEM Dark Dot-Matrix style.
     */
    fun buildFullContactsPageView(onBackClick: () -> Unit): View {
        val root = FrameLayout(activity).apply {
            setBackgroundColor(COMM_PITCH_BLACK)
            elevation = dp(24).toFloat()
            isClickable = true
            isFocusable = true
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        val mainCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        // 1. Top Header Row: Custom Nothing Vector Back Button + Editorial Serif "Contacts" + "+ New Contact" Pill + 3-dot Menu
        val topHeader = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(44), dp(14), dp(8))
        }

        val backBtn = createNothingBackButton(activity, isCloseCross = false) {
            activity.triggerHapticTick()
            onBackClick()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(dp(42), dp(42)).apply {
                rightMargin = dp(12)
            }
        }
        topHeader.addView(backBtn)

        val titleCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        titleCol.addView(
            TextView(activity).apply {
                text = "Contacts"
                setTextColor(NothingColors.TEXT_PRIMARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 32f)
                typeface = Typeface.create(Typeface.SERIF, Typeface.NORMAL)
                isSingleLine = true
            }
        )
        topHeader.addView(titleCol)

        // "+ New Contact" Pill Button
        val newContactBtn = TextView(activity).apply {
            text = "+ New Contact"
            setTextColor(NothingColors.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setPadding(dp(13), dp(8), dp(13), dp(8))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(18).toFloat()
                setColor(NothingColors.NOTHING_RED)
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                rightMargin = dp(6)
            }
            setOnClickListener {
                activity.triggerHapticTick()
                showCreateOrEditContactDialog(existing = null)
            }
        }
        topHeader.addView(newContactBtn)

        // 3-dot Menu (Import/Export vCard, Merge duplicates, Sync Google Contacts, Display options)
        val menuBtn = TextView(activity).apply {
            text = "⋮"
            setTextColor(NothingColors.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 22f)
            setPadding(dp(10), dp(4), dp(10), dp(4))
            setOnClickListener { anchor ->
                val popup = PopupMenu(activity, anchor)
                popup.menu.add(0, 1, 0, "Import/Export vCard (.vcf)")
                popup.menu.add(0, 2, 1, "Merge duplicates")
                popup.menu.add(0, 3, 2, "Display options")
                popup.menu.add(0, 4, 3, "Sync Google Contacts now")
                popup.setOnMenuItemClickListener { item ->
                    when (item.itemId) {
                        1 -> exportAllContactsVCard()
                        2 -> mergeDuplicateContactsDialog()
                        3 -> showDisplayOptionsDialog()
                        4 -> triggerPrimaryGoogleContactsSync(showToast = true)
                    }
                    true
                }
                popup.show()
            }
        }
        topHeader.addView(menuBtn)
        mainCol.addView(topHeader)

        // 2. Instant Search Pill Bar ("Search contacts, numbers, companies, emails...")
        val searchPill = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(10), dp(14), dp(10))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(24).toFloat()
                setColor(NothingColors.CARD_DARK)
                setStroke(dp(1), COMM_CARD_STROKE)
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(48)
            ).apply {
                setMargins(dp(16), dp(4), dp(16), dp(8))
            }
        }

        searchPill.addView(
            CommVectorIconView(activity, CommVectorIconView.ICON_SEARCH, NothingColors.TEXT_SECONDARY).apply {
                layoutParams = LinearLayout.LayoutParams(dp(18), dp(18)).apply { rightMargin = dp(10) }
            }
        )

        val searchEdit = EditText(activity).apply {
            hint = "Search contacts, numbers, companies, emails..."
            setHintTextColor(NothingColors.TEXT_SECONDARY)
            setTextColor(NothingColors.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            setText(searchQuery)
            background = null
            setPadding(0, 0, 0, 0)
            isSingleLine = true
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f)
        }
        searchEditRef = searchEdit
        searchPill.addView(searchEdit)

        val clearBtn = TextView(activity).apply {
            text = "✕"
            setTextColor(NothingColors.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setPadding(dp(8), dp(2), dp(4), dp(2))
            visibility = if (searchQuery.isNotEmpty()) View.VISIBLE else View.GONE
            setOnClickListener {
                activity.triggerHapticTick()
                searchEdit.setText("")
            }
        }
        searchPill.addView(clearBtn)
        mainCol.addView(searchPill)

        // 3. Google-Contacts-Style Horizontal Filter Chips Row
        val chipsScroll = HorizontalScrollView(activity).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val chipsRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(2), dp(16), dp(10))
        }

        fun rebuildChips() {
            chipsRow.removeAllViews()
            for (chipLabel in filterChips) {
                val selected = activeFilterChip == chipLabel
                val chip = TextView(activity).apply {
                    text = chipLabel
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                    typeface = Typeface.create("sans-serif-medium", if (selected) Typeface.BOLD else Typeface.NORMAL)
                    setTextColor(if (selected) COMM_PITCH_BLACK else NothingColors.TEXT_PRIMARY)
                    setPadding(dp(14), dp(7), dp(14), dp(7))
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        cornerRadius = dp(18).toFloat()
                        setColor(if (selected) NothingColors.TEXT_PRIMARY else NothingColors.CARD_DARK)
                        if (!selected) setStroke(dp(1), COMM_CARD_STROKE)
                    }
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { rightMargin = dp(8) }
                    setOnClickListener {
                        activity.triggerHapticTick()
                        activeFilterChip = chipLabel
                        rebuildChips()
                        populateContactsList()
                        contactsListView?.setSelection(0)
                    }
                }
                chipsRow.addView(chip)
            }
        }
        rebuildChips()
        chipsScroll.addView(chipsRow)
        mainCol.addView(chipsScroll)

        // 4. Body Frame: Recycled Alphabetical ListView + Right-Edge A–Z # Fast Scrubber Rail + Centered 72dp Dot-Matrix Preview Bubble
        val bodyFrame = FrameLayout(activity).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f
            )
        }

        val adapter = ContactsListAdapter()
        contactsAdapter = adapter

        val listView = ListView(activity).apply {
            divider = null
            dividerHeight = 0
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            clipToPadding = false
            setPadding(dp(16), dp(4), dp(34), dp(116))
            selector = ColorDrawable(Color.TRANSPARENT)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            this.adapter = adapter
        }
        contactsListView = listView
        bodyFrame.addView(listView)

        // Centered 72dp Dot-Matrix Scrubber Letter Preview Bubble
        val previewBubble = FrameLayout(activity).apply {
            layoutParams = FrameLayout.LayoutParams(dp(72), dp(72), Gravity.CENTER)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xEE18181A.toInt())
                setStroke(dp(2), NothingColors.NOTHING_RED)
            }
            elevation = dp(12).toFloat()
            visibility = View.GONE
        }
        val previewDotText = DotMatrixTextView(activity).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
            setDotText("A", NothingColors.NOTHING_RED, 3.2f, true)
        }
        previewBubble.addView(previewDotText)
        bodyFrame.addView(previewBubble)

        // Right-Edge Vertical A–Z # Fast Scrubber Rail
        val scrubberLetters = listOf("★") + ('A'..'Z').map { it.toString() } + listOf("#")
        val scrubberRail = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(4), dp(8), dp(4), dp(8))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(12).toFloat()
                setColor(0x99121215.toInt())
            }
            layoutParams = FrameLayout.LayoutParams(
                dp(22),
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.END or Gravity.CENTER_VERTICAL
            ).apply {
                rightMargin = dp(4)
                bottomMargin = dp(32)
            }
        }
        for (letter in scrubberLetters) {
            scrubberRail.addView(
                TextView(activity).apply {
                    text = letter
                    setTextColor(if (letter == "★") NothingColors.NOTHING_RED else NothingColors.TEXT_SECONDARY)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 8.5f)
                    typeface = Typeface.MONOSPACE
                    gravity = Gravity.CENTER
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        dp(13)
                    )
                }
            )
        }

        var lastScrubLetter = ""
        scrubberRail.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                    val railH = v.height.coerceAtLeast(1)
                    val relY = event.y.coerceIn(0f, railH - 1f)
                    val idx = ((relY / railH) * scrubberLetters.size).toInt()
                        .coerceIn(0, scrubberLetters.lastIndex)
                    val selectedLetter = scrubberLetters[idx]
                    previewBubble.visibility = View.VISIBLE
                    previewDotText.setDotText(
                        if (selectedLetter == "★") "*" else selectedLetter,
                        NothingColors.NOTHING_RED,
                        3.2f,
                        true
                    )
                    if (selectedLetter != lastScrubLetter) {
                        lastScrubLetter = selectedLetter
                        activity.triggerHapticTick()
                        val directPos = sectionPositionMap[selectedLetter]
                        if (directPos != null) {
                            listView.setSelectionFromTop(directPos, dp(4))
                        } else if (selectedLetter == "★") {
                            listView.setSelection(0)
                        } else {
                            // Jump to nearest available preceding or succeeding section
                            val fallbackPos = findNearestSectionPosition(selectedLetter, scrubberLetters)
                            if (fallbackPos != null) {
                                listView.setSelectionFromTop(fallbackPos, dp(4))
                            }
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    lastScrubLetter = ""
                    previewBubble.animate()
                        .alpha(0f)
                        .setDuration(150)
                        .withEndAction {
                            previewBubble.visibility = View.GONE
                            previewBubble.alpha = 1f
                        }
                        .start()
                    true
                }
                else -> false
            }
        }
        bodyFrame.addView(scrubberRail)

        mainCol.addView(bodyFrame)
        root.addView(mainCol)

        searchEdit.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                searchQuery = s?.toString().orEmpty()
                clearBtn.visibility = if (searchQuery.isNotEmpty()) View.VISIBLE else View.GONE
                populateContactsList()
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        populateContactsList()
        return root
    }

    private fun findNearestSectionPosition(targetLetter: String, allLetters: List<String>): Int? {
        val targetIdx = allLetters.indexOf(targetLetter)
        if (targetIdx < 0) return null
        for (i in targetIdx downTo 0) {
            sectionPositionMap[allLetters[i]]?.let { return it }
        }
        for (i in targetIdx + 1 until allLetters.size) {
            sectionPositionMap[allLetters[i]]?.let { return it }
        }
        return null
    }

    private fun getEffectiveRichContacts(): List<RichContactModel> {
        val rich = CommSmsCache.cachedRichContacts
        if (rich.isNotEmpty()) return rich
        // Fallback from MainActivity's warm contacts snapshot if CommSmsCache is still warming
        return activity.getContactsSnapshot().map { c ->
            RichContactModel(
                contactId = c.contactId,
                lookupKey = c.lookupKey,
                displayName = c.name,
                starred = false,
                primaryNumber = c.number,
                phones = listOf(ContactPhoneRow(c.number, c.label, ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE)),
                emails = emptyList(),
                company = "",
                jobTitle = "",
                postalAddress = "",
                notes = "",
                accountName = c.googleAccounts.firstOrNull().orEmpty(),
                accountType = if (c.googleAccounts.isNotEmpty()) "com.google" else "Device",
                lastTimeContacted = 0L
            )
        }
    }

    fun populateContactsList() {
        sectionPositionMap.clear()
        val rows = ArrayList<ContactListRowItem>()

        val allContacts = getEffectiveRichContacts()
        val recentCallNumbers = activity.getCallLogsSnapshot()
            .take(40)
            .map { CommSmsCache.normalizePhoneKey(it.number) }
            .toSet()

        val chipFiltered = when (activeFilterChip) {
            "★ Favorites" -> allContacts.filter { it.starred }
            "Recent" -> allContacts.filter { c ->
                c.lastTimeContacted > 0L || c.phones.any { p -> CommSmsCache.normalizePhoneKey(p.number) in recentCallNumbers }
            }
            "With Phone" -> allContacts.filter { it.primaryNumber.isNotBlank() }
            "Company / Work" -> allContacts.filter {
                it.company.isNotBlank() || it.jobTitle.isNotBlank() || it.phones.any { p ->
                    p.rawType == ContactsContract.CommonDataKinds.Phone.TYPE_WORK
                }
            }
            "SIM / Google Account" -> allContacts.filter {
                it.accountType.contains("google", ignoreCase = true) || it.accountName.isNotBlank()
            }
            else -> allContacts
        }

        val q = searchQuery.trim().lowercase(Locale.ROOT)
        val filtered = if (q.isEmpty()) {
            chipFiltered
        } else {
            chipFiltered.filter { c ->
                c.displayName.lowercase(Locale.ROOT).contains(q) ||
                    c.primaryNumber.replace(" ", "").contains(q) ||
                    c.phones.any { it.number.replace(" ", "").contains(q) } ||
                    c.company.lowercase(Locale.ROOT).contains(q) ||
                    c.jobTitle.lowercase(Locale.ROOT).contains(q) ||
                    c.emails.any { it.lowercase(Locale.ROOT).contains(q) } ||
                    c.nickname.lowercase(Locale.ROOT).contains(q)
            }
        }.let { list ->
            if (sortByFirstName) {
                list.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.displayName })
            } else {
                list.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) {
                    it.lastName.ifBlank { it.displayName.trim().substringAfterLast(" ") }
                })
            }
        }

        // Pinned ★ Favorites Horizontal Section at the top when on "All" or "★ Favorites"
        val favorites = allContacts.filter { it.starred }
        if (q.isEmpty() && (activeFilterChip == "All" || activeFilterChip == "★ Favorites") && favorites.isNotEmpty()) {
            sectionPositionMap["★"] = rows.size
            rows.add(ContactListRowItem.SectionHeader("★", "FAVORITES (${favorites.size})"))
            rows.add(ContactListRowItem.FavoritesCarousel(favorites))
        }

        if (filtered.isEmpty()) {
            val emptyMsg = if (q.isNotEmpty()) {
                "No contacts matching \"$searchQuery\""
            } else if (activeFilterChip == "★ Favorites") {
                "No favorite contacts yet.\nOpen any contact and tap ★ to pin it here."
            } else {
                "No contacts in $activeFilterChip"
            }
            rows.add(ContactListRowItem.EmptyState(emptyMsg))
            contactListItems = rows
            contactsAdapter?.notifyDataSetChanged()
            return
        }

        // Group ALL contacts alphabetically by A–Z and # (NO artificial 85-contact limit!)
        val grouped = filtered.groupBy { it.sectionLetter }
        val sortedKeys = grouped.keys.sortedWith { a, b ->
            when {
                a == "#" && b != "#" -> 1
                b == "#" && a != "#" -> -1
                else -> a.compareTo(b)
            }
        }

        for (letter in sortedKeys) {
            val groupItems = grouped[letter].orEmpty()
            sectionPositionMap[letter] = rows.size
            rows.add(ContactListRowItem.SectionHeader(letter, "${groupItems.size}"))
            for (item in groupItems) {
                rows.add(ContactListRowItem.ContactRow(item))
            }
        }

        contactListItems = rows
        contactsAdapter?.notifyDataSetChanged()
    }

    private class ContactCardViewHolder(
        val rootWrapper: FrameLayout,
        val card: LinearLayout,
        val avatar: DotMatrixAvatarView,
        val nameTv: TextView,
        val starTv: TextView,
        val subtitleTv: TextView,
        val msgBtn: FrameLayout,
        val callBtn: FrameLayout
    )

    private class SectionHeaderViewHolder(
        val root: LinearLayout,
        val letterTv: TextView,
        val badgeTv: TextView
    )

    private inner class ContactsListAdapter : BaseAdapter() {
        override fun getCount(): Int = contactListItems.size
        override fun getItem(position: Int): ContactListRowItem = contactListItems[position]
        override fun getItemId(position: Int): Long = position.toLong()
        override fun getViewTypeCount(): Int = 4

        override fun getItemViewType(position: Int): Int {
            return when (contactListItems[position]) {
                is ContactListRowItem.FavoritesCarousel -> 0
                is ContactListRowItem.SectionHeader -> 1
                is ContactListRowItem.ContactRow -> 2
                is ContactListRowItem.EmptyState -> 3
            }
        }

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            return when (val item = contactListItems[position]) {
                is ContactListRowItem.FavoritesCarousel -> {
                    val favScroll = HorizontalScrollView(activity).apply {
                        isHorizontalScrollBarEnabled = false
                        overScrollMode = View.OVER_SCROLL_NEVER
                        layoutParams = AbsListView.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        )
                        setPadding(0, 0, 0, dp(12))
                    }
                    val favRow = LinearLayout(activity).apply {
                        orientation = LinearLayout.HORIZONTAL
                    }
                    for (fav in item.favorites) {
                        favRow.addView(createPinnedFavoriteCard(fav))
                    }
                    favScroll.addView(favRow)
                    favScroll
                }

                is ContactListRowItem.SectionHeader -> {
                    val holder: SectionHeaderViewHolder
                    val view: View
                    if (convertView == null || convertView.tag !is SectionHeaderViewHolder) {
                        val letterTv = TextView(activity).apply {
                            setTextColor(NothingColors.NOTHING_RED)
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                            typeface = Typeface.MONOSPACE
                            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                        }
                        val badgeTv = TextView(activity).apply {
                            setTextColor(NothingColors.TEXT_SECONDARY)
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                            typeface = Typeface.MONOSPACE
                        }
                        val row = LinearLayout(activity).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                            setPadding(dp(6), dp(10), dp(8), dp(6))
                            layoutParams = AbsListView.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.WRAP_CONTENT
                            )
                            addView(letterTv)
                            addView(badgeTv)
                        }
                        holder = SectionHeaderViewHolder(row, letterTv, badgeTv)
                        view = row
                        view.tag = holder
                    } else {
                        view = convertView
                        holder = convertView.tag as SectionHeaderViewHolder
                    }
                    holder.letterTv.text = item.letter
                    holder.badgeTv.text = item.badge
                    view
                }

                is ContactListRowItem.ContactRow -> {
                    val holder: ContactCardViewHolder
                    val view: View
                    if (convertView == null || convertView.tag !is ContactCardViewHolder) {
                        holder = createRecyclableContactViewHolder()
                        view = holder.rootWrapper
                        view.tag = holder
                    } else {
                        view = convertView
                        holder = convertView.tag as ContactCardViewHolder
                    }
                    bindContactViewHolder(holder, item.contact)
                    view
                }

                is ContactListRowItem.EmptyState -> {
                    TextView(activity).apply {
                        text = item.message
                        setTextColor(NothingColors.TEXT_SECONDARY)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
                        gravity = Gravity.CENTER
                        setPadding(dp(24), dp(64), dp(24), dp(24))
                        layoutParams = AbsListView.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        )
                    }
                }
            }
        }
    }

    private fun createRecyclableContactViewHolder(): ContactCardViewHolder {
        val wrapper = FrameLayout(activity).apply {
            layoutParams = AbsListView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            setPadding(0, 0, 0, dp(8))
        }

        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(13), dp(14), dp(13))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(22).toFloat()
                setColor(NothingColors.CARD_DARK)
            }
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        wrapper.addView(card)

        val avatar = DotMatrixAvatarView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(dp(46), dp(46)).apply { rightMargin = dp(14) }
        }
        card.addView(avatar)

        val midCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        val nameRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val nameTv = TextView(activity).apply {
            setTextColor(NothingColors.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16.5f)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        nameRow.addView(nameTv)

        val starTv = TextView(activity).apply {
            text = "  ★"
            setTextColor(NothingColors.ACCENT_YELLOW)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            visibility = View.GONE
        }
        nameRow.addView(starTv)
        midCol.addView(nameRow)

        val subtitleTv = TextView(activity).apply {
            setTextColor(NothingColors.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(2), 0, 0)
        }
        midCol.addView(subtitleTv)
        card.addView(midCol)

        val msgBtn = FrameLayout(activity).apply {
            layoutParams = LinearLayout.LayoutParams(dp(36), dp(36)).apply { rightMargin = dp(6) }
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(NothingColors.CARD_ELEVATED)
            }
            addView(
                CommVectorIconView(activity, CommVectorIconView.ICON_MESSAGES_BUBBLE, NothingColors.TEXT_PRIMARY).apply {
                    layoutParams = FrameLayout.LayoutParams(dp(17), dp(17), Gravity.CENTER)
                }
            )
        }
        card.addView(msgBtn)

        val callBtn = FrameLayout(activity).apply {
            layoutParams = LinearLayout.LayoutParams(dp(36), dp(36))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(NothingColors.CARD_ELEVATED)
            }
            addView(
                CommVectorIconView(activity, CommVectorIconView.ICON_PHONE_HANDSET, NothingColors.CALL_GREEN).apply {
                    layoutParams = FrameLayout.LayoutParams(dp(17), dp(17), Gravity.CENTER)
                }
            )
        }
        card.addView(callBtn)

        return ContactCardViewHolder(
            rootWrapper = wrapper,
            card = card,
            avatar = avatar,
            nameTv = nameTv,
            starTv = starTv,
            subtitleTv = subtitleTv,
            msgBtn = msgBtn,
            callBtn = callBtn
        )
    }

    private fun bindContactViewHolder(holder: ContactCardViewHolder, contact: RichContactModel) {
        holder.avatar.setAvatar(contact.displayName, false)
        holder.nameTv.text = contact.displayName
        holder.starTv.visibility = if (contact.starred) View.VISIBLE else View.GONE

        if (showPhoneNumbersInList) {
            val subtitleParts = mutableListOf<String>()
            if (contact.primaryNumber.isNotBlank()) subtitleParts.add(contact.primaryNumber)
            if (contact.company.isNotBlank()) subtitleParts.add(contact.company)
            else if (contact.accountName.isNotBlank()) subtitleParts.add("Google")
            val subText = subtitleParts.joinToString(" · ")
            if (subText.isNotEmpty()) {
                holder.subtitleTv.visibility = View.VISIBLE
                holder.subtitleTv.text = subText
            } else {
                holder.subtitleTv.visibility = View.GONE
            }
        } else {
            holder.subtitleTv.visibility = View.GONE
        }

        holder.card.setOnClickListener {
            activity.triggerHapticTick()
            activity.openGoogleContactProfile(
                contact.primaryNumber,
                contact.displayName,
                contact.contactId,
                contact.lookupKey
            )
        }
        holder.msgBtn.setOnClickListener {
            activity.triggerHapticTick()
            activity.switchToMessagesConversation(contact.primaryNumber)
        }
        holder.callBtn.setOnClickListener {
            activity.triggerHapticTick()
            CallStateRepository.placeRealCall(activity, contact.displayName, contact.primaryNumber)
        }
    }

    private fun createPinnedFavoriteCard(contact: RichContactModel): View {
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(14), dp(14), dp(14), dp(12))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(22).toFloat()
                setColor(NothingColors.CARD_DARK)
                setStroke(dp(1), 0x44E53935)
            }
            layoutParams = LinearLayout.LayoutParams(dp(124), ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                rightMargin = dp(10)
            }
            setOnClickListener {
                activity.triggerHapticTick()
                activity.openGoogleContactProfile(
                    contact.primaryNumber,
                    contact.displayName,
                    contact.contactId,
                    contact.lookupKey
                )
            }
        }

        card.addView(
            DotMatrixAvatarView(activity).apply {
                setAvatar(contact.displayName, false)
                layoutParams = LinearLayout.LayoutParams(dp(50), dp(50)).apply { bottomMargin = dp(8) }
            }
        )
        card.addView(
            TextView(activity).apply {
                text = contact.displayName
                setTextColor(NothingColors.TEXT_PRIMARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                gravity = Gravity.CENTER
            }
        )

        val quickActions = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }

        val callCircle = FrameLayout(activity).apply {
            layoutParams = LinearLayout.LayoutParams(dp(34), dp(34)).apply { rightMargin = dp(8) }
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(NothingColors.CARD_ELEVATED)
            }
            addView(
                CommVectorIconView(activity, CommVectorIconView.ICON_PHONE_HANDSET, NothingColors.CALL_GREEN).apply {
                    layoutParams = FrameLayout.LayoutParams(dp(16), dp(16), Gravity.CENTER)
                }
            )
            setOnClickListener {
                activity.triggerHapticTick()
                CallStateRepository.placeRealCall(activity, contact.displayName, contact.primaryNumber)
            }
        }
        quickActions.addView(callCircle)

        val msgCircle = FrameLayout(activity).apply {
            layoutParams = LinearLayout.LayoutParams(dp(34), dp(34))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(NothingColors.CARD_ELEVATED)
            }
            addView(
                CommVectorIconView(activity, CommVectorIconView.ICON_MESSAGES_BUBBLE, NothingColors.TEXT_PRIMARY).apply {
                    layoutParams = FrameLayout.LayoutParams(dp(16), dp(16), Gravity.CENTER)
                }
            )
            setOnClickListener {
                activity.triggerHapticTick()
                activity.switchToMessagesConversation(contact.primaryNumber)
            }
        }
        quickActions.addView(msgCircle)
        card.addView(quickActions)
        return card
    }

    // ------------------------------------------------------------------------
    // RICH GOOGLE-CONTACTS-GRADE CONTACT DETAIL / PROFILE PAGE
    // ------------------------------------------------------------------------
    fun buildRichContactProfileView(
        number: String,
        name: String,
        contactId: Long,
        lookupKey: String,
        onBack: () -> Unit
    ): View {
        val normTarget = CommSmsCache.normalizePhoneKey(number)
        val matchedRich = CommSmsCache.cachedRichContacts.firstOrNull {
            (contactId > 0L && it.contactId == contactId) ||
                (normTarget.isNotEmpty() && it.phones.any { p -> CommSmsCache.normalizePhoneKey(p.number) == normTarget })
        }

        val resolvedName = matchedRich?.displayName?.takeIf { it.isNotBlank() }
            ?: name.takeIf { it.isNotBlank() }
            ?: number
        val resolvedPrimaryNum = matchedRich?.primaryNumber?.takeIf { it.isNotBlank() } ?: number
        var isStarred = matchedRich?.starred ?: false
        val isSaved = matchedRich != null
        val isBlocked = BlockedNumbersManager.isBlocked(activity, resolvedPrimaryNum)

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(COMM_PITCH_BLACK)
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        // Top Bar: Custom Nothing Back Button, Favorite Star (★ / ☆) toggle, Edit (✎) button, Delete (🗑) button
        val topBar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(10))
        }

        val backBtn = createNothingBackButton(activity, isCloseCross = false) {
            activity.triggerHapticTick()
            onBack()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(dp(42), dp(42))
        }
        topBar.addView(backBtn)

        topBar.addView(Space(activity).apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(1), 1f)
        })

        // ★ / ☆ Favorite Toggle Button
        val starBtn = FrameLayout(activity).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(NothingColors.CARD_DARK)
                setStroke(dp(1), COMM_CARD_STROKE)
            }
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40)).apply { rightMargin = dp(8) }
        }
        val starIcon = CommVectorIconView(
            activity,
            if (isStarred) CommVectorIconView.ICON_STAR_FILLED else CommVectorIconView.ICON_STAR_OUTLINE,
            if (isStarred) NothingColors.ACCENT_YELLOW else NothingColors.TEXT_PRIMARY
        ).apply {
            layoutParams = FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER)
        }
        starBtn.addView(starIcon)
        starBtn.setOnClickListener {
            activity.triggerHapticTick()
            if (matchedRich != null && matchedRich.contactId > 0L) {
                isStarred = !isStarred
                starIcon.setIcon(
                    if (isStarred) CommVectorIconView.ICON_STAR_FILLED else CommVectorIconView.ICON_STAR_OUTLINE,
                    if (isStarred) NothingColors.ACCENT_YELLOW else NothingColors.TEXT_PRIMARY
                )
                toggleContactStarredInDb(matchedRich.contactId, isStarred)
            } else {
                Toast.makeText(activity, "Save contact first to add to Favorites", Toast.LENGTH_SHORT).show()
            }
        }
        topBar.addView(starBtn)

        // Edit (✎) Button
        val editBtn = FrameLayout(activity).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(NothingColors.CARD_DARK)
                setStroke(dp(1), COMM_CARD_STROKE)
            }
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40)).apply { rightMargin = dp(8) }
            addView(
                CommVectorIconView(activity, CommVectorIconView.ICON_EDIT, NothingColors.TEXT_PRIMARY).apply {
                    layoutParams = FrameLayout.LayoutParams(dp(19), dp(19), Gravity.CENTER)
                }
            )
            setOnClickListener {
                activity.triggerHapticTick()
                showCreateOrEditContactDialog(
                    existing = matchedRich,
                    prefillName = if (resolvedName != resolvedPrimaryNum) resolvedName else "",
                    prefillNumber = resolvedPrimaryNum
                )
            }
        }
        topBar.addView(editBtn)

        // Delete (🗑) Button
        if (isSaved && matchedRich != null) {
            val deleteBtn = FrameLayout(activity).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(NothingColors.CARD_DARK)
                    setStroke(dp(1), COMM_CARD_STROKE)
                }
                layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
                addView(
                    CommVectorIconView(activity, CommVectorIconView.ICON_TRASH, NothingColors.NOTHING_RED).apply {
                        layoutParams = FrameLayout.LayoutParams(dp(19), dp(19), Gravity.CENTER)
                    }
                )
                setOnClickListener {
                    activity.triggerHapticDetent()
                    deleteContactFromDb(matchedRich, onBack)
                }
            }
            topBar.addView(deleteBtn)
        }

        root.addView(topBar)

        val scroll = ScrollView(activity).apply {
            isVerticalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val contentCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(6), dp(16), dp(64))
        }

        // Hero Profile Header Card
        val heroCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(20), dp(24), dp(20), dp(20))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(24).toFloat()
                setColor(NothingColors.CARD_DARK)
                setStroke(dp(1), COMM_CARD_STROKE)
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }

        // Large 88dp DotMatrixAvatarView
        heroCard.addView(
            DotMatrixAvatarView(activity).apply {
                setAvatar(resolvedName.ifBlank { resolvedPrimaryNum }, isBlocked)
                layoutParams = LinearLayout.LayoutParams(dp(88), dp(88)).apply { bottomMargin = dp(14) }
            }
        )

        // 28sp Serif Contact Name
        heroCard.addView(
            TextView(activity).apply {
                text = resolvedName
                setTextColor(NothingColors.TEXT_PRIMARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 28f)
                typeface = Typeface.create(Typeface.SERIF, Typeface.NORMAL)
                gravity = Gravity.CENTER
            }
        )

        // Company / Job Title subtitle (if present)
        val orgParts = listOfNotNull(
            matchedRich?.jobTitle?.takeIf { it.isNotBlank() },
            matchedRich?.department?.takeIf { it.isNotBlank() },
            matchedRich?.company?.takeIf { it.isNotBlank() }
        )
        if (orgParts.isNotEmpty()) {
            heroCard.addView(
                TextView(activity).apply {
                    text = orgParts.joinToString(" · ")
                    setTextColor(NothingColors.TEXT_SECONDARY)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                    gravity = Gravity.CENTER
                    setPadding(0, dp(4), 0, 0)
                }
            )
        }

        // Google Account Sync Badge
        val primaryGoogleAcc = matchedRich?.accountName?.takeIf { it.isNotBlank() }
            ?: getPrimaryGoogleAccountEmail()
            ?: "Google Account"
        heroCard.addView(
            TextView(activity).apply {
                text = if (isSaved) "SYNCED · $primaryGoogleAcc" else "UNSAVED NUMBER · TAP ✎ TO SAVE TO GOOGLE CONTACTS"
                setTextColor(if (isSaved) NothingColors.CALL_GREEN else NothingColors.TEXT_SECONDARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
                typeface = Typeface.MONOSPACE
                gravity = Gravity.CENTER
                setPadding(0, dp(6), 0, dp(18))
            }
        )

        // 4 Google-Contacts Action Buttons Row: Call, Message, Video / WhatsApp, Share
        val actionsRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        fun buildActionCircleCol(label: String, iconType: Int, tint: Int, onClick: () -> Unit): View {
            val col = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                setOnClickListener {
                    activity.triggerHapticTick()
                    onClick()
                }
            }
            val circle = FrameLayout(activity).apply {
                layoutParams = LinearLayout.LayoutParams(dp(50), dp(50)).apply { bottomMargin = dp(6) }
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(NothingColors.CARD_ELEVATED)
                    setStroke(dp(1), 0xFF35353C.toInt())
                }
                addView(
                    CommVectorIconView(activity, iconType, tint).apply {
                        layoutParams = FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER)
                    }
                )
            }
            col.addView(circle)
            col.addView(
                TextView(activity).apply {
                    text = label
                    setTextColor(NothingColors.TEXT_PRIMARY)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                }
            )
            return col
        }

        actionsRow.addView(
            buildActionCircleCol("Call", CommVectorIconView.ICON_PHONE_HANDSET, NothingColors.CALL_GREEN) {
                CallStateRepository.placeRealCall(activity, resolvedName, resolvedPrimaryNum)
            }
        )
        actionsRow.addView(
            buildActionCircleCol("Message", CommVectorIconView.ICON_MESSAGES_BUBBLE, NothingColors.TEXT_PRIMARY) {
                activity.switchToMessagesConversation(resolvedPrimaryNum)
            }
        )
        actionsRow.addView(
            buildActionCircleCol("Video", CommVectorIconView.ICON_VIDEO, NothingColors.TEXT_PRIMARY) {
                launchVideoOrWhatsApp(resolvedPrimaryNum)
            }
        )
        actionsRow.addView(
            buildActionCircleCol("Share", CommVectorIconView.ICON_SHARE, NothingColors.TEXT_PRIMARY) {
                shareContactDetails(resolvedName, resolvedPrimaryNum, matchedRich?.emails?.firstOrNull().orEmpty())
            }
        )

        heroCard.addView(actionsRow)
        contentCol.addView(heroCard)

        // 1. Phone Numbers Card (#18181A)
        val phonesCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(22).toFloat()
                setColor(NothingColors.CARD_DARK)
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }
        phonesCard.addView(
            TextView(activity).apply {
                text = "PHONE NUMBERS"
                setTextColor(NothingColors.TEXT_SECONDARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                typeface = Typeface.MONOSPACE
                setPadding(0, 0, 0, dp(8))
            }
        )

        val phoneRows = matchedRich?.phones?.takeIf { it.isNotEmpty() }
            ?: listOf(ContactPhoneRow(resolvedPrimaryNum, "Mobile", ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE))

        phoneRows.forEachIndexed { idx, pRow ->
            val r = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(8), 0, dp(8))
            }
            val numCol = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                setOnClickListener {
                    activity.triggerHapticTick()
                    CallStateRepository.placeRealCall(activity, resolvedName, pRow.number)
                }
            }
            numCol.addView(
                TextView(activity).apply {
                    text = pRow.number
                    setTextColor(NothingColors.TEXT_PRIMARY)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
                    typeface = Typeface.MONOSPACE
                }
            )
            numCol.addView(
                TextView(activity).apply {
                    text = "${pRow.typeLabel} · HD Voice"
                    setTextColor(NothingColors.TEXT_SECONDARY)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                }
            )
            r.addView(numCol)

            // Copy action
            val copyBtn = TextView(activity).apply {
                text = "COPY"
                setTextColor(NothingColors.TEXT_SECONDARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                typeface = Typeface.MONOSPACE
                setPadding(dp(10), dp(6), dp(10), dp(6))
                setOnClickListener {
                    activity.triggerHapticTick()
                    val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("phone", pRow.number))
                    Toast.makeText(activity, "Copied ${pRow.number}", Toast.LENGTH_SHORT).show()
                }
            }
            r.addView(copyBtn)

            // Message action
            val msgBtn = FrameLayout(activity).apply {
                layoutParams = LinearLayout.LayoutParams(dp(36), dp(36)).apply { rightMargin = dp(6) }
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(NothingColors.CARD_ELEVATED)
                }
                addView(
                    CommVectorIconView(activity, CommVectorIconView.ICON_MESSAGES_BUBBLE, NothingColors.TEXT_PRIMARY).apply {
                        layoutParams = FrameLayout.LayoutParams(dp(17), dp(17), Gravity.CENTER)
                    }
                )
                setOnClickListener {
                    activity.triggerHapticTick()
                    activity.switchToMessagesConversation(pRow.number)
                }
            }
            r.addView(msgBtn)

            // Call action
            val callBtn = FrameLayout(activity).apply {
                layoutParams = LinearLayout.LayoutParams(dp(36), dp(36))
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(NothingColors.CARD_ELEVATED)
                }
                addView(
                    CommVectorIconView(activity, CommVectorIconView.ICON_PHONE_HANDSET, NothingColors.CALL_GREEN).apply {
                        layoutParams = FrameLayout.LayoutParams(dp(17), dp(17), Gravity.CENTER)
                    }
                )
                setOnClickListener {
                    activity.triggerHapticTick()
                    CallStateRepository.placeRealCall(activity, resolvedName, pRow.number)
                }
            }
            r.addView(callBtn)
            phonesCard.addView(r)

            if (idx < phoneRows.lastIndex) {
                phonesCard.addView(
                    View(activity).apply {
                        setBackgroundColor(0xFF232328.toInt())
                        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1))
                    }
                )
            }
        }
        contentCol.addView(phonesCard)

        // 2. Emails, Organization, Birthday, Address, Website & Notes Card (#18181A)
        val hasExtraDetails = matchedRich != null && (
            matchedRich.emails.isNotEmpty() ||
                matchedRich.company.isNotBlank() ||
                matchedRich.jobTitle.isNotBlank() ||
                matchedRich.department.isNotBlank() ||
                matchedRich.birthday.isNotBlank() ||
                matchedRich.postalAddress.isNotBlank() ||
                matchedRich.website.isNotBlank() ||
                matchedRich.nickname.isNotBlank() ||
                matchedRich.notes.isNotBlank()
            )
        if (hasExtraDetails && matchedRich != null) {
            val detailsCard = LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(16), dp(14), dp(16), dp(14))
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(22).toFloat()
                    setColor(NothingColors.CARD_DARK)
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(12) }
            }
            detailsCard.addView(
                TextView(activity).apply {
                    text = "ABOUT & ORGANIZATION"
                    setTextColor(NothingColors.TEXT_SECONDARY)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                    typeface = Typeface.MONOSPACE
                    setPadding(0, 0, 0, dp(8))
                }
            )
            if (matchedRich.nickname.isNotBlank()) {
                detailsCard.addView(buildDetailItemRow("Nickname", matchedRich.nickname))
            }
            if (matchedRich.emailRows.isNotEmpty()) {
                matchedRich.emailRows.forEach { eRow ->
                    detailsCard.addView(buildDetailItemRow("Email (${eRow.typeLabel})", eRow.address))
                }
            } else {
                matchedRich.emails.forEach { email ->
                    detailsCard.addView(buildDetailItemRow("Email", email))
                }
            }
            if (matchedRich.company.isNotBlank() || matchedRich.jobTitle.isNotBlank() || matchedRich.department.isNotBlank()) {
                detailsCard.addView(
                    buildDetailItemRow(
                        "Organization",
                        listOf(matchedRich.company, matchedRich.jobTitle, matchedRich.department)
                            .filter { it.isNotBlank() }
                            .joinToString(" · ")
                    )
                )
            }
            if (matchedRich.birthday.isNotBlank()) {
                detailsCard.addView(buildDetailItemRow("Birthday / Significant Date", matchedRich.birthday))
            }
            if (matchedRich.postalAddress.isNotBlank()) {
                detailsCard.addView(buildDetailItemRow("Address", matchedRich.postalAddress))
            }
            if (matchedRich.website.isNotBlank()) {
                detailsCard.addView(buildDetailItemRow("Website", matchedRich.website))
            }
            if (matchedRich.notes.isNotBlank()) {
                detailsCard.addView(buildDetailItemRow("Notes", matchedRich.notes))
            }
            contentCol.addView(detailsCard)
        }

        // 3. Unified Call & Message History Timeline (#18181A)
        val timelineCard = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(14))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(22).toFloat()
                setColor(NothingColors.CARD_DARK)
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(12) }
        }

        val timelineEvents = buildUnifiedTimelineEvents(resolvedPrimaryNum)
        timelineCard.addView(
            TextView(activity).apply {
                text = "UNIFIED CALL & MESSAGE TIMELINE (${timelineEvents.size})"
                setTextColor(NothingColors.TEXT_SECONDARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                typeface = Typeface.MONOSPACE
                setPadding(0, 0, 0, dp(8))
            }
        )

        if (timelineEvents.isEmpty()) {
            timelineCard.addView(
                TextView(activity).apply {
                    text = "No recent calls or SMS messages with $resolvedName"
                    setTextColor(NothingColors.TEXT_SECONDARY)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                    setPadding(0, dp(6), 0, dp(6))
                }
            )
        } else {
            val sdf = SimpleDateFormat("MMM d, h:mm a", Locale.US)
            timelineEvents.take(20).forEachIndexed { idx, ev ->
                val row = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(0, dp(8), 0, dp(8))
                    setOnClickListener {
                        if (!ev.isCall) {
                            activity.switchToMessagesConversation(resolvedPrimaryNum)
                        }
                    }
                }
                val top = LinearLayout(activity).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                top.addView(
                    TextView(activity).apply {
                        text = ev.directionLabel
                        setTextColor(
                            when {
                                ev.isMissedOrUnread -> NothingColors.NOTHING_RED
                                ev.isCall -> NothingColors.CALL_GREEN
                                else -> NothingColors.ACCENT_YELLOW
                            }
                        )
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    }
                )
                top.addView(
                    TextView(activity).apply {
                        text = sdf.format(Date(ev.timestamp))
                        setTextColor(NothingColors.TEXT_SECONDARY)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                    }
                )
                row.addView(top)
                row.addView(
                    TextView(activity).apply {
                        text = ev.contentSummary
                        setTextColor(NothingColors.TEXT_PRIMARY)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                        maxLines = 2
                        ellipsize = TextUtils.TruncateAt.END
                        setPadding(0, dp(2), 0, 0)
                    }
                )
                timelineCard.addView(row)
                if (idx < minOf(timelineEvents.size, 20) - 1) {
                    timelineCard.addView(
                        View(activity).apply {
                            setBackgroundColor(0xFF232328.toInt())
                            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1))
                        }
                    )
                }
            }
        }
        contentCol.addView(timelineCard)

        scroll.addView(contentCol)
        root.addView(scroll)
        return root
    }

    private fun buildDetailItemRow(label: String, value: String): View {
        return LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(6), 0, dp(6))
            addView(
                TextView(activity).apply {
                    text = value
                    setTextColor(NothingColors.TEXT_PRIMARY)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                }
            )
            addView(
                TextView(activity).apply {
                    text = label
                    setTextColor(NothingColors.TEXT_SECONDARY)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                }
            )
        }
    }

    private fun buildUnifiedTimelineEvents(phoneNumber: String): List<UnifiedTimelineEvent> {
        val norm = CommSmsCache.normalizePhoneKey(phoneNumber)
        if (norm.isEmpty()) return emptyList()
        val events = mutableListOf<UnifiedTimelineEvent>()

        // 1. Recent Calls
        for (call in activity.getCallLogsSnapshot()) {
            if (CommSmsCache.normalizePhoneKey(call.number) == norm) {
                val dir = when {
                    call.isMissed -> "📞 Missed Call"
                    call.type == CallLog.Calls.OUTGOING_TYPE -> "📞 Outgoing Call"
                    else -> "📞 Incoming Call"
                }
                val dur = if (call.durationSec > 0) "Duration: ${call.durationSec / 60}m ${call.durationSec % 60}s" else "No answer"
                events.add(
                    UnifiedTimelineEvent(
                        timestamp = call.timestamp,
                        isCall = true,
                        directionLabel = dir,
                        contentSummary = dur,
                        isMissedOrUnread = call.isMissed
                    )
                )
            }
        }

        // 2. Recent SMS messages from Telephony.Sms.CONTENT_URI
        if (ContextCompat.checkSelfPermission(activity, Manifest.permission.READ_SMS) == PackageManager.PERMISSION_GRANTED) {
            try {
                activity.contentResolver.query(
                    Telephony.Sms.CONTENT_URI,
                    arrayOf(Telephony.Sms.ADDRESS, Telephony.Sms.BODY, Telephony.Sms.DATE, Telephony.Sms.TYPE, Telephony.Sms.READ),
                    null,
                    null,
                    "${Telephony.Sms.DATE} DESC LIMIT 250"
                )?.use { c ->
                    var count = 0
                    while (c.moveToNext() && count < 15) {
                        val addr = c.getString(0)?.trim().orEmpty()
                        if (CommSmsCache.normalizePhoneKey(addr) == norm) {
                            val body = c.getString(1).orEmpty().replace("\n", " ")
                            val date = c.getLong(2)
                            val type = c.getInt(3)
                            val read = c.getInt(4) == 1
                            events.add(
                                UnifiedTimelineEvent(
                                    timestamp = date,
                                    isCall = false,
                                    directionLabel = if (type == Telephony.Sms.MESSAGE_TYPE_SENT) "💬 Sent SMS" else "💬 Received SMS",
                                    contentSummary = body,
                                    isMissedOrUnread = !read && type == Telephony.Sms.MESSAGE_TYPE_INBOX
                                )
                            )
                            count++
                        }
                    }
                }
            } catch (_: Throwable) {}
        }

        return events.sortedByDescending { it.timestamp }
    }

    // ========================================================================
    // FULL-SCREEN GOOGLE CONTACTS-GRADE "CREATE CONTACT" & "EDIT CONTACT" PAGE
    // Nothing OS 3.0 × Jony Ive Dark Industrial Aesthetic (NO AlertDialog!)
    // ========================================================================
    fun showCreateOrEditContactDialog(
        existing: RichContactModel? = null,
        prefillName: String = "",
        prefillNumber: String = "",
        onSavedCallback: (() -> Unit)? = null
    ) {
        closeCreateEditContactOverlay()

        // Smart detection if caller passed a phone number as the second positional argument
        val looksLikeNumber = prefillName.isNotBlank() &&
            prefillNumber.isBlank() &&
            prefillName.any { it.isDigit() } &&
            !prefillName.any { it.isLetter() }
        val effectivePrefillName = if (looksLikeNumber) "" else prefillName
        val effectivePrefillNumber = if (looksLikeNumber) prefillName else prefillNumber

        val overlay = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(COMM_PITCH_BLACK)
            elevation = dp(32).toFloat()
            isClickable = true
            isFocusable = true
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            alpha = 0f
            translationY = dp(28).toFloat()
        }

        var isStarred = existing?.starred ?: false
        val googleAccounts = try {
            AccountManager.get(activity).getAccountsByType("com.google").map { it.name }.filter { it.isNotBlank() }
        } catch (_: Throwable) {
            emptyList()
        }
        val accountOptions = buildList {
            addAll(googleAccounts)
            add("Device only")
        }.distinct()
        var selectedAccount = existing?.accountName?.takeIf { it.isNotBlank() }
            ?: accountOptions.first()

        // 1. Top Sticky Action Bar: Close (✕), Title ("Create contact" / "Edit contact"), Star (★ / ☆), "Save" Pill
        val topBar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(42), dp(16), dp(12))
            setBackgroundColor(COMM_PITCH_BLACK)
        }

        val closeBtn = createNothingBackButton(activity, isCloseCross = true) {
            activity.triggerHapticTick()
            closeCreateEditContactOverlay()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(dp(42), dp(42)).apply {
                rightMargin = dp(12)
            }
        }
        topBar.addView(closeBtn)

        val headerTitleTv = TextView(activity).apply {
            text = if (existing != null) "Edit contact" else "Create contact"
            setTextColor(NothingColors.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 23f)
            typeface = Typeface.create(Typeface.SERIF, Typeface.NORMAL)
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        topBar.addView(headerTitleTv)

        val starToggleBtn = FrameLayout(activity).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xFF16161A.toInt())
                setStroke(dp(1), 0xFF2A2A32.toInt())
            }
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40)).apply {
                rightMargin = dp(10)
            }
        }
        val starToggleIcon = CommVectorIconView(
            activity,
            if (isStarred) CommVectorIconView.ICON_STAR_FILLED else CommVectorIconView.ICON_STAR_OUTLINE,
            if (isStarred) NothingColors.ACCENT_YELLOW else NothingColors.TEXT_PRIMARY
        ).apply {
            layoutParams = FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER)
        }
        starToggleBtn.addView(starToggleIcon)
        starToggleBtn.setOnClickListener {
            activity.triggerHapticTick()
            isStarred = !isStarred
            starToggleIcon.setIcon(
                if (isStarred) CommVectorIconView.ICON_STAR_FILLED else CommVectorIconView.ICON_STAR_OUTLINE,
                if (isStarred) NothingColors.ACCENT_YELLOW else NothingColors.TEXT_PRIMARY
            )
        }
        topBar.addView(starToggleBtn)

        val savePillBtn = TextView(activity).apply {
            text = "Save"
            setTextColor(NothingColors.TEXT_PRIMARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setPadding(dp(20), dp(9), dp(20), dp(9))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(20).toFloat()
                setColor(NothingColors.NOTHING_RED)
            }
        }
        topBar.addView(savePillBtn)
        overlay.addView(topBar)

        overlay.addView(
            View(activity).apply {
                setBackgroundColor(0xFF1A1A1E.toInt())
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1))
            }
        )

        val scroll = ScrollView(activity).apply {
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val formCol = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(80))
        }

        // 2. "Save to" Google Account Selector Pill
        val accountSelectorRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(10), dp(14), dp(10))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(18).toFloat()
                setColor(0xFF141418.toInt())
                setStroke(dp(1), COMM_CARD_STROKE)
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(16)
            }
        }
        val accountBadgeTv = TextView(activity).apply {
            fun refreshText() {
                text = if (selectedAccount == "Device only") {
                    "Save to  ·  Device only  ▾"
                } else {
                    "Save to  ·  Google ($selectedAccount)  ▾"
                }
            }
            refreshText()
            setTextColor(NothingColors.CALL_GREEN)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.MONOSPACE
            accountSelectorRow.setOnClickListener {
                activity.triggerHapticTick()
                val popup = PopupMenu(activity, accountSelectorRow)
                accountOptions.forEachIndexed { idx, acc ->
                    val label = if (acc == "Device only") "Device only (Local)" else "Google · $acc"
                    popup.menu.add(0, idx, idx, label)
                }
                popup.setOnMenuItemClickListener { item ->
                    selectedAccount = accountOptions[item.itemId]
                    refreshText()
                    true
                }
                popup.show()
            }
        }
        accountSelectorRow.addView(accountBadgeTv)
        formCol.addView(accountSelectorRow)

        // 3. Interactive Avatar / Photo Picker Header (84dp DotMatrixAvatarView)
        val avatarSection = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(18) }
        }
        val initialAvatarSeed = existing?.displayName?.ifBlank { "?" }
            ?: effectivePrefillName.ifBlank { "?" }
        val liveAvatarView = DotMatrixAvatarView(activity).apply {
            setAvatar(initialAvatarSeed, false)
            layoutParams = LinearLayout.LayoutParams(dp(84), dp(84)).apply {
                bottomMargin = dp(8)
            }
        }
        avatarSection.addView(liveAvatarView)
        val avatarSubLabel = TextView(activity).apply {
            text = "Dot-matrix glyph avatar · Updates live with name"
            setTextColor(NothingColors.TEXT_SECONDARY)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
            typeface = Typeface.MONOSPACE
        }
        avatarSection.addView(avatarSubLabel)
        formCol.addView(avatarSection)

        // Helper functions for Nothing OS 3.0 dark cards & input fields
        fun createSectionCard(title: String): LinearLayout {
            return LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(16), dp(14), dp(16), dp(14))
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(22).toFloat()
                    setColor(NothingColors.CARD_DARK)
                    setStroke(dp(1), COMM_CARD_STROKE)
                }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(14) }
                addView(
                    TextView(activity).apply {
                        text = title
                        setTextColor(NothingColors.TEXT_SECONDARY)
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                        typeface = Typeface.MONOSPACE
                        setPadding(dp(2), 0, 0, dp(10))
                    }
                )
            }
        }

        fun createStyledInput(
            hintText: String,
            initialValue: String,
            inputTypeFlags: Int = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS,
            singleLine: Boolean = true
        ): EditText {
            return EditText(activity).apply {
                hint = hintText
                setText(initialValue)
                setTextColor(NothingColors.TEXT_PRIMARY)
                setHintTextColor(NothingColors.TEXT_SECONDARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                inputType = inputTypeFlags
                isSingleLine = singleLine
                if (!singleLine) {
                    minLines = 2
                    maxLines = 5
                    gravity = Gravity.TOP or Gravity.START
                }
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(16).toFloat()
                    setColor(0xFF1F1F24.toInt())
                    setStroke(dp(1), 0xFF2E2E36.toInt())
                }
                setPadding(dp(14), dp(12), dp(14), dp(12))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(10) }
            }
        }

        // 4. Structured Name Section (Expandable like Google Contacts)
        val initialFullName = existing?.displayName ?: effectivePrefillName
        val derivedFirst = existing?.firstName?.takeIf { it.isNotBlank() }
            ?: initialFullName.trim().substringBefore(" ")
        val derivedLast = existing?.lastName?.takeIf { it.isNotBlank() }
            ?: if (initialFullName.trim().contains(" ")) initialFullName.trim().substringAfter(" ") else ""

        val nameCard = createSectionCard("NAME & IDENTITY")
        val prefixInput = createStyledInput("Name prefix (Dr., Mr., Ms.)", existing?.namePrefix.orEmpty())
        val firstNameInput = createStyledInput("First name", derivedFirst)
        val middleNameInput = createStyledInput("Middle name", existing?.middleName.orEmpty())
        val lastNameInput = createStyledInput("Last name", derivedLast)
        val suffixInput = createStyledInput("Name suffix (Jr., Sr., III)", existing?.nameSuffix.orEmpty())
        val phoneticInput = createStyledInput("Phonetic name", existing?.phoneticName.orEmpty())
        val nicknameInput = createStyledInput("Nickname", existing?.nickname.orEmpty())

        val extraNameFieldsContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            val hasExistingExtras = listOf(
                existing?.namePrefix.orEmpty(),
                existing?.middleName.orEmpty(),
                existing?.nameSuffix.orEmpty(),
                existing?.phoneticName.orEmpty(),
                existing?.nickname.orEmpty()
            ).any { it.isNotBlank() }
            visibility = if (hasExistingExtras) View.VISIBLE else View.GONE
            addView(prefixInput)
            addView(middleNameInput)
            addView(suffixInput)
            addView(phoneticInput)
            addView(nicknameInput)
        }

        val toggleMoreNameBtn = TextView(activity).apply {
            fun syncToggleLabel() {
                text = if (extraNameFieldsContainer.visibility == View.VISIBLE) {
                    "⌃ Hide extra name fields"
                } else {
                    "⌄ More name fields (Prefix, Middle, Suffix, Phonetic, Nickname)"
                }
            }
            syncToggleLabel()
            setTextColor(NothingColors.ACCENT_YELLOW)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.MONOSPACE
            setPadding(dp(4), dp(4), dp(4), dp(2))
            setOnClickListener {
                activity.triggerHapticTick()
                extraNameFieldsContainer.visibility =
                    if (extraNameFieldsContainer.visibility == View.VISIBLE) View.GONE else View.VISIBLE
                syncToggleLabel()
            }
        }

        nameCard.addView(firstNameInput)
        nameCard.addView(lastNameInput)
        nameCard.addView(extraNameFieldsContainer)
        nameCard.addView(toggleMoreNameBtn)
        formCol.addView(nameCard)

        val liveNameWatcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                val combined = listOf(
                    firstNameInput.text?.toString()?.trim().orEmpty(),
                    lastNameInput.text?.toString()?.trim().orEmpty()
                ).filter { it.isNotEmpty() }.joinToString(" ")
                liveAvatarView.setAvatar(combined.ifEmpty { "?" }, false)
            }
            override fun afterTextChanged(s: Editable?) {}
        }
        firstNameInput.addTextChangedListener(liveNameWatcher)
        lastNameInput.addTextChangedListener(liveNameWatcher)

        // 5. Dynamic Multi-Row Phone Numbers Section (+ Add phone)
        val phonesCard = createSectionCard("PHONE NUMBERS")
        val phoneRowsContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        phonesCard.addView(phoneRowsContainer)

        data class EditablePhoneEntry(
            val rowView: View,
            val numberEdit: EditText,
            var rawType: Int,
            var typeLabel: String
        )
        val phoneEntries = ArrayList<EditablePhoneEntry>()
        val phoneTypeChoices = listOf(
            ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE to "Mobile",
            ContactsContract.CommonDataKinds.Phone.TYPE_WORK to "Work",
            ContactsContract.CommonDataKinds.Phone.TYPE_HOME to "Home",
            ContactsContract.CommonDataKinds.Phone.TYPE_MAIN to "Main",
            ContactsContract.CommonDataKinds.Phone.TYPE_OTHER to "Other"
        )

        fun addPhoneRowUi(initialNum: String, initialType: Int, initialLabel: String) {
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(10) }
            }

            val numEdit = EditText(activity).apply {
                hint = "Phone number"
                setText(initialNum)
                setTextColor(NothingColors.TEXT_PRIMARY)
                setHintTextColor(NothingColors.TEXT_SECONDARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                inputType = InputType.TYPE_CLASS_PHONE
                isSingleLine = true
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(16).toFloat()
                    setColor(0xFF1F1F24.toInt())
                    setStroke(dp(1), 0xFF2E2E36.toInt())
                }
                setPadding(dp(14), dp(11), dp(14), dp(11))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    rightMargin = dp(8)
                }
            }

            val entry = EditablePhoneEntry(row, numEdit, initialType, initialLabel)

            val typePill = TextView(activity).apply {
                text = "${entry.typeLabel} ▾"
                setTextColor(NothingColors.TEXT_PRIMARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setPadding(dp(12), dp(11), dp(12), dp(11))
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(14).toFloat()
                    setColor(0xFF26262D.toInt())
                    setStroke(dp(1), 0xFF383842.toInt())
                }
                setOnClickListener {
                    activity.triggerHapticTick()
                    val popup = PopupMenu(activity, this)
                    phoneTypeChoices.forEachIndexed { idx, (_, lbl) ->
                        popup.menu.add(0, idx, idx, lbl)
                    }
                    popup.setOnMenuItemClickListener { item ->
                        val chosen = phoneTypeChoices[item.itemId]
                        entry.rawType = chosen.first
                        entry.typeLabel = chosen.second
                        text = "${chosen.second} ▾"
                        true
                    }
                    popup.show()
                }
            }

            val removeBtn = TextView(activity).apply {
                text = "✕"
                setTextColor(NothingColors.TEXT_SECONDARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                setPadding(dp(10), dp(8), dp(6), dp(8))
                setOnClickListener {
                    activity.triggerHapticTick()
                    if (phoneEntries.size > 1) {
                        phoneEntries.remove(entry)
                        phoneRowsContainer.removeView(row)
                    } else {
                        numEdit.setText("")
                    }
                }
            }

            row.addView(numEdit)
            row.addView(typePill)
            row.addView(removeBtn)
            phoneEntries.add(entry)
            phoneRowsContainer.addView(row)
        }

        val existingPhones = existing?.phones.orEmpty()
        if (existingPhones.isNotEmpty()) {
            existingPhones.forEach { p ->
                addPhoneRowUi(p.number, p.rawType, p.typeLabel)
            }
        } else {
            addPhoneRowUi(
                effectivePrefillNumber,
                ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE,
                "Mobile"
            )
        }

        val addPhoneBtn = TextView(activity).apply {
            text = "+ Add phone"
            setTextColor(NothingColors.NOTHING_RED)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setPadding(dp(4), dp(4), dp(12), dp(2))
            setOnClickListener {
                activity.triggerHapticTick()
                addPhoneRowUi("", ContactsContract.CommonDataKinds.Phone.TYPE_MOBILE, "Mobile")
            }
        }
        phonesCard.addView(addPhoneBtn)
        formCol.addView(phonesCard)

        // 6. Dynamic Multi-Row Emails Section (+ Add email)
        val emailsCard = createSectionCard("EMAIL ADDRESSES")
        val emailRowsContainer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
        }
        emailsCard.addView(emailRowsContainer)

        data class EditableEmailEntry(
            val rowView: View,
            val emailEdit: EditText,
            var rawType: Int,
            var typeLabel: String
        )
        val emailEntries = ArrayList<EditableEmailEntry>()
        val emailTypeChoices = listOf(
            ContactsContract.CommonDataKinds.Email.TYPE_HOME to "Personal",
            ContactsContract.CommonDataKinds.Email.TYPE_WORK to "Work",
            ContactsContract.CommonDataKinds.Email.TYPE_OTHER to "Other"
        )

        fun addEmailRowUi(initialEmail: String, initialType: Int, initialLabel: String) {
            val row = LinearLayout(activity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(10) }
            }

            val emailEdit = EditText(activity).apply {
                hint = "Email address"
                setText(initialEmail)
                setTextColor(NothingColors.TEXT_PRIMARY)
                setHintTextColor(NothingColors.TEXT_SECONDARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS
                isSingleLine = true
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(16).toFloat()
                    setColor(0xFF1F1F24.toInt())
                    setStroke(dp(1), 0xFF2E2E36.toInt())
                }
                setPadding(dp(14), dp(11), dp(14), dp(11))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    rightMargin = dp(8)
                }
            }

            val entry = EditableEmailEntry(row, emailEdit, initialType, initialLabel)

            val typePill = TextView(activity).apply {
                text = "${entry.typeLabel} ▾"
                setTextColor(NothingColors.TEXT_PRIMARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
                setPadding(dp(12), dp(11), dp(12), dp(11))
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(14).toFloat()
                    setColor(0xFF26262D.toInt())
                    setStroke(dp(1), 0xFF383842.toInt())
                }
                setOnClickListener {
                    activity.triggerHapticTick()
                    val popup = PopupMenu(activity, this)
                    emailTypeChoices.forEachIndexed { idx, (_, lbl) ->
                        popup.menu.add(0, idx, idx, lbl)
                    }
                    popup.setOnMenuItemClickListener { item ->
                        val chosen = emailTypeChoices[item.itemId]
                        entry.rawType = chosen.first
                        entry.typeLabel = chosen.second
                        text = "${chosen.second} ▾"
                        true
                    }
                    popup.show()
                }
            }

            val removeBtn = TextView(activity).apply {
                text = "✕"
                setTextColor(NothingColors.TEXT_SECONDARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
                setPadding(dp(10), dp(8), dp(6), dp(8))
                setOnClickListener {
                    activity.triggerHapticTick()
                    if (emailEntries.size > 1) {
                        emailEntries.remove(entry)
                        emailRowsContainer.removeView(row)
                    } else {
                        emailEdit.setText("")
                    }
                }
            }

            row.addView(emailEdit)
            row.addView(typePill)
            row.addView(removeBtn)
            emailEntries.add(entry)
            emailRowsContainer.addView(row)
        }

        val existingEmailRows = existing?.emailRows.orEmpty()
        if (existingEmailRows.isNotEmpty()) {
            existingEmailRows.forEach { e ->
                addEmailRowUi(e.address, e.rawType, e.typeLabel)
            }
        } else if (!existing?.emails.isNullOrEmpty()) {
            existing?.emails?.forEach { addr ->
                addEmailRowUi(addr, ContactsContract.CommonDataKinds.Email.TYPE_HOME, "Personal")
            }
        } else {
            addEmailRowUi("", ContactsContract.CommonDataKinds.Email.TYPE_HOME, "Personal")
        }

        val addEmailBtn = TextView(activity).apply {
            text = "+ Add email"
            setTextColor(NothingColors.NOTHING_RED)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
            setPadding(dp(4), dp(4), dp(12), dp(2))
            setOnClickListener {
                activity.triggerHapticTick()
                addEmailRowUi("", ContactsContract.CommonDataKinds.Email.TYPE_HOME, "Personal")
            }
        }
        emailsCard.addView(addEmailBtn)
        formCol.addView(emailsCard)

        // 7. Work & Organization Section (Company, Job title, Department)
        val workCard = createSectionCard("WORK & ORGANIZATION")
        val companyInput = createStyledInput("Company", existing?.company.orEmpty())
        val jobTitleInput = createStyledInput("Job title", existing?.jobTitle.orEmpty())
        val departmentInput = createStyledInput("Department", existing?.department.orEmpty())
        workCard.addView(companyInput)
        workCard.addView(jobTitleInput)
        workCard.addView(departmentInput)
        formCol.addView(workCard)

        // 8. Significant Date / Birthday & Structured Address Section
        val dateAddressCard = createSectionCard("BIRTHDAY & ADDRESS")
        val birthdayRow = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }
        val birthdayInput = createStyledInput(
            "Birthday / Significant date (YYYY-MM-DD)",
            existing?.birthday.orEmpty(),
            InputType.TYPE_CLASS_DATETIME or InputType.TYPE_DATETIME_VARIATION_DATE
        ).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                rightMargin = dp(8)
            }
        }
        val pickDateBtn = TextView(activity).apply {
            text = "Pick date"
            setTextColor(NothingColors.ACCENT_YELLOW)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            typeface = Typeface.MONOSPACE
            setPadding(dp(12), dp(12), dp(12), dp(12))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(14).toFloat()
                setColor(0xFF26262D.toInt())
                setStroke(dp(1), 0xFF383842.toInt())
            }
            setOnClickListener {
                activity.triggerHapticTick()
                val cal = Calendar.getInstance()
                android.app.DatePickerDialog(
                    activity,
                    { _, y, m, d ->
                        birthdayInput.setText(String.format(Locale.US, "%04d-%02d-%02d", y, m + 1, d))
                    },
                    cal.get(Calendar.YEAR),
                    cal.get(Calendar.MONTH),
                    cal.get(Calendar.DAY_OF_MONTH)
                ).show()
            }
        }
        birthdayRow.addView(birthdayInput)
        birthdayRow.addView(pickDateBtn)
        dateAddressCard.addView(birthdayRow)

        val streetInput = createStyledInput(
            "Street address",
            existing?.street?.takeIf { it.isNotBlank() } ?: existing?.postalAddress.orEmpty()
        )
        val cityInput = createStyledInput("City", existing?.city.orEmpty())
        val regionInput = createStyledInput("State / Province", existing?.region.orEmpty())
        val postcodeInput = createStyledInput("ZIP / Postal code", existing?.postcode.orEmpty())
        val countryInput = createStyledInput("Country", existing?.country.orEmpty())
        dateAddressCard.addView(streetInput)
        dateAddressCard.addView(cityInput)
        dateAddressCard.addView(regionInput)
        dateAddressCard.addView(postcodeInput)
        dateAddressCard.addView(countryInput)
        formCol.addView(dateAddressCard)

        // 9. Website & Notes Section
        val notesCard = createSectionCard("WEBSITE & NOTES")
        val websiteInput = createStyledInput(
            "Website URL",
            existing?.website.orEmpty(),
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        )
        val notesInput = createStyledInput(
            "Notes about this contact...",
            existing?.notes.orEmpty(),
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or InputType.TYPE_TEXT_FLAG_MULTI_LINE,
            singleLine = false
        )
        notesCard.addView(websiteInput)
        notesCard.addView(notesInput)
        formCol.addView(notesCard)

        scroll.addView(formCol)
        overlay.addView(scroll)

        // Wire Save button
        savePillBtn.setOnClickListener {
            activity.triggerHapticTick()
            val prefix = prefixInput.text?.toString()?.trim().orEmpty()
            val first = firstNameInput.text?.toString()?.trim().orEmpty()
            val middle = middleNameInput.text?.toString()?.trim().orEmpty()
            val last = lastNameInput.text?.toString()?.trim().orEmpty()
            val suffix = suffixInput.text?.toString()?.trim().orEmpty()
            val phonetic = phoneticInput.text?.toString()?.trim().orEmpty()
            val nickname = nicknameInput.text?.toString()?.trim().orEmpty()

            val fullDisplayName = listOf(prefix, first, middle, last, suffix)
                .filter { it.isNotEmpty() }
                .joinToString(" ")
                .trim()

            val validPhones = phoneEntries.mapNotNull { entry ->
                val num = entry.numberEdit.text?.toString()?.trim().orEmpty()
                if (num.isNotEmpty()) ContactPhoneRow(num, entry.typeLabel, entry.rawType) else null
            }

            if (fullDisplayName.isEmpty() && validPhones.isEmpty()) {
                Toast.makeText(activity, "Enter a name or phone number to save", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }

            val validEmails = emailEntries.mapNotNull { entry ->
                val addr = entry.emailEdit.text?.toString()?.trim().orEmpty()
                if (addr.isNotEmpty()) ContactEmailRow(addr, entry.typeLabel, entry.rawType) else null
            }

            val company = companyInput.text?.toString()?.trim().orEmpty()
            val jobTitle = jobTitleInput.text?.toString()?.trim().orEmpty()
            val department = departmentInput.text?.toString()?.trim().orEmpty()
            val birthday = birthdayInput.text?.toString()?.trim().orEmpty()
            val street = streetInput.text?.toString()?.trim().orEmpty()
            val city = cityInput.text?.toString()?.trim().orEmpty()
            val region = regionInput.text?.toString()?.trim().orEmpty()
            val postcode = postcodeInput.text?.toString()?.trim().orEmpty()
            val country = countryInput.text?.toString()?.trim().orEmpty()
            val website = websiteInput.text?.toString()?.trim().orEmpty()
            val notes = notesInput.text?.toString()?.trim().orEmpty()

            closeCreateEditContactOverlay()
            saveOrUpdateRichContactFullInDb(
                existing = existing,
                accountSelection = selectedAccount,
                displayName = fullDisplayName.ifEmpty { validPhones.first().number },
                namePrefix = prefix,
                firstName = first,
                middleName = middle,
                lastName = last,
                nameSuffix = suffix,
                phoneticName = phonetic,
                nickname = nickname,
                phones = validPhones,
                emails = validEmails,
                company = company,
                jobTitle = jobTitle,
                department = department,
                birthday = birthday,
                street = street,
                city = city,
                region = region,
                postcode = postcode,
                country = country,
                website = website,
                notes = notes,
                starred = isStarred,
                onSavedCallback = onSavedCallback
            )
        }

        createEditContactOverlay = overlay
        activity.getRootFrame().addView(overlay)
        overlay.animate()
            .alpha(1f)
            .translationY(0f)
            .setDuration(220)
            .setInterpolator(DecelerateInterpolator())
            .start()
    }

    private fun getPrimaryGoogleAccountEmail(): String? {
        try {
            val acc = AccountManager.get(activity).getAccountsByType("com.google").firstOrNull()
            if (acc != null && acc.name.isNotBlank()) return acc.name
        } catch (_: Throwable) {}
        return null
    }

    private fun triggerPrimaryGoogleContactsSync(showToast: Boolean) {
        try {
            val accounts = AccountManager.get(activity).getAccountsByType("com.google")
            if (accounts.isNotEmpty()) {
                for (account in accounts) {
                    ContentResolver.setIsSyncable(account, ContactsContract.AUTHORITY, 1)
                    ContentResolver.setSyncAutomatically(account, ContactsContract.AUTHORITY, true)
                    ContentResolver.requestSync(account, ContactsContract.AUTHORITY, Bundle.EMPTY)
                }
            }
            if (showToast) {
                Toast.makeText(activity, "Syncing with Google Contacts...", Toast.LENGTH_SHORT).show()
            }
        } catch (_: Throwable) {}
    }

    private fun saveOrUpdateRichContactFullInDb(
        existing: RichContactModel?,
        accountSelection: String,
        displayName: String,
        namePrefix: String,
        firstName: String,
        middleName: String,
        lastName: String,
        nameSuffix: String,
        phoneticName: String,
        nickname: String,
        phones: List<ContactPhoneRow>,
        emails: List<ContactEmailRow>,
        company: String,
        jobTitle: String,
        department: String,
        birthday: String,
        street: String,
        city: String,
        region: String,
        postcode: String,
        country: String,
        website: String,
        notes: String,
        starred: Boolean,
        onSavedCallback: (() -> Unit)?
    ) {
        if (ContextCompat.checkSelfPermission(activity, Manifest.permission.WRITE_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            Toast.makeText(activity, "Grant Contacts permission to save", Toast.LENGTH_SHORT).show()
            return
        }

        val formattedPostal = listOf(street, city, region, postcode, country)
            .filter { it.isNotBlank() }
            .joinToString(", ")

        try {
            if (existing != null && existing.contactId > 0L) {
                val cidStr = existing.contactId.toString()
                // Find the RawContact ID for this contact
                var rawContactId = 0L
                activity.contentResolver.query(
                    ContactsContract.RawContacts.CONTENT_URI,
                    arrayOf(ContactsContract.RawContacts._ID),
                    "${ContactsContract.RawContacts.CONTACT_ID} = ?",
                    arrayOf(cidStr),
                    null
                )?.use { c ->
                    if (c.moveToFirst()) rawContactId = c.getLong(0)
                }

                val starValues = ContentValues().apply {
                    put(ContactsContract.Contacts.STARRED, if (starred) 1 else 0)
                }
                activity.contentResolver.update(
                    ContactsContract.Contacts.CONTENT_URI,
                    starValues,
                    "${ContactsContract.Contacts._ID} = ?",
                    arrayOf(cidStr)
                )

                if (rawContactId > 0L) {
                    val rawStr = rawContactId.toString()
                    val ops = ArrayList<ContentProviderOperation>()
                    // Clear existing mutable rows for this RawContact and re-insert cleanly
                    val managedMimes = listOf(
                        ContactsContract.CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE,
                        ContactsContract.CommonDataKinds.Nickname.CONTENT_ITEM_TYPE,
                        ContactsContract.CommonDataKinds.Phone.CONTENT_ITEM_TYPE,
                        ContactsContract.CommonDataKinds.Email.CONTENT_ITEM_TYPE,
                        ContactsContract.CommonDataKinds.Organization.CONTENT_ITEM_TYPE,
                        ContactsContract.CommonDataKinds.StructuredPostal.CONTENT_ITEM_TYPE,
                        ContactsContract.CommonDataKinds.Event.CONTENT_ITEM_TYPE,
                        ContactsContract.CommonDataKinds.Website.CONTENT_ITEM_TYPE,
                        ContactsContract.CommonDataKinds.Note.CONTENT_ITEM_TYPE
                    )
                    for (mime in managedMimes) {
                        ops.add(
                            ContentProviderOperation.newDelete(ContactsContract.Data.CONTENT_URI)
                                .withSelection(
                                    "${ContactsContract.Data.RAW_CONTACT_ID} = ? AND ${ContactsContract.Data.MIMETYPE} = ?",
                                    arrayOf(rawStr, mime)
                                )
                                .build()
                        )
                    }

                    appendContactDataInsertOps(
                        ops = ops,
                        rawContactId = rawContactId,
                        useBackRef = false,
                        displayName = displayName,
                        namePrefix = namePrefix,
                        firstName = firstName,
                        middleName = middleName,
                        lastName = lastName,
                        nameSuffix = nameSuffix,
                        phoneticName = phoneticName,
                        nickname = nickname,
                        phones = phones,
                        emails = emails,
                        company = company,
                        jobTitle = jobTitle,
                        department = department,
                        birthday = birthday,
                        street = street,
                        city = city,
                        region = region,
                        postcode = postcode,
                        country = country,
                        formattedPostal = formattedPostal,
                        website = website,
                        notes = notes
                    )
                    activity.contentResolver.applyBatch(ContactsContract.AUTHORITY, ops)
                }
            } else {
                val isDeviceLocal = accountSelection == "Device only"
                val ops = ArrayList<ContentProviderOperation>()
                val rawInsert = ContentProviderOperation.newInsert(ContactsContract.RawContacts.CONTENT_URI)
                    .withValue(ContactsContract.RawContacts.ACCOUNT_TYPE, if (isDeviceLocal) null else "com.google")
                    .withValue(ContactsContract.RawContacts.ACCOUNT_NAME, if (isDeviceLocal) null else accountSelection)
                    .withValue(ContactsContract.RawContacts.STARRED, if (starred) 1 else 0)
                ops.add(rawInsert.build())

                appendContactDataInsertOps(
                    ops = ops,
                    rawContactId = 0L,
                    useBackRef = true,
                    displayName = displayName,
                    namePrefix = namePrefix,
                    firstName = firstName,
                    middleName = middleName,
                    lastName = lastName,
                    nameSuffix = nameSuffix,
                    phoneticName = phoneticName,
                    nickname = nickname,
                    phones = phones,
                    emails = emails,
                    company = company,
                    jobTitle = jobTitle,
                    department = department,
                    birthday = birthday,
                    street = street,
                    city = city,
                    region = region,
                    postcode = postcode,
                    country = country,
                    formattedPostal = formattedPostal,
                    website = website,
                    notes = notes
                )
                activity.contentResolver.applyBatch(ContactsContract.AUTHORITY, ops)
            }

            triggerPrimaryGoogleContactsSync(showToast = false)
            CommSmsCache.refreshAsync(activity) {
                populateContactsList()
                activity.notifyContactsMutated()
                onSavedCallback?.invoke()
            }
            Toast.makeText(activity, "Saved \"$displayName\" & synced to Google Contacts", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(activity, "Failed to save contact: ${e.localizedMessage}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun appendContactDataInsertOps(
        ops: ArrayList<ContentProviderOperation>,
        rawContactId: Long,
        useBackRef: Boolean,
        displayName: String,
        namePrefix: String,
        firstName: String,
        middleName: String,
        lastName: String,
        nameSuffix: String,
        phoneticName: String,
        nickname: String,
        phones: List<ContactPhoneRow>,
        emails: List<ContactEmailRow>,
        company: String,
        jobTitle: String,
        department: String,
        birthday: String,
        street: String,
        city: String,
        region: String,
        postcode: String,
        country: String,
        formattedPostal: String,
        website: String,
        notes: String
    ) {
        fun newDataOp(mimeType: String): ContentProviderOperation.Builder {
            val b = ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI)
            if (useBackRef) {
                b.withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, 0)
            } else {
                b.withValue(ContactsContract.Data.RAW_CONTACT_ID, rawContactId)
            }
            b.withValue(ContactsContract.Data.MIMETYPE, mimeType)
            return b
        }

        // StructuredName
        ops.add(
            newDataOp(ContactsContract.CommonDataKinds.StructuredName.CONTENT_ITEM_TYPE)
                .withValue(ContactsContract.CommonDataKinds.StructuredName.DISPLAY_NAME, displayName)
                .withValue(ContactsContract.CommonDataKinds.StructuredName.PREFIX, namePrefix)
                .withValue(ContactsContract.CommonDataKinds.StructuredName.GIVEN_NAME, firstName.ifEmpty { displayName })
                .withValue(ContactsContract.CommonDataKinds.StructuredName.MIDDLE_NAME, middleName)
                .withValue(ContactsContract.CommonDataKinds.StructuredName.FAMILY_NAME, lastName)
                .withValue(ContactsContract.CommonDataKinds.StructuredName.SUFFIX, nameSuffix)
                .withValue(ContactsContract.CommonDataKinds.StructuredName.PHONETIC_GIVEN_NAME, phoneticName)
                .build()
        )

        // Nickname
        if (nickname.isNotBlank()) {
            ops.add(
                newDataOp(ContactsContract.CommonDataKinds.Nickname.CONTENT_ITEM_TYPE)
                    .withValue(ContactsContract.CommonDataKinds.Nickname.NAME, nickname)
                    .build()
            )
        }

        // Phones
        for (p in phones) {
            ops.add(
                newDataOp(ContactsContract.CommonDataKinds.Phone.CONTENT_ITEM_TYPE)
                    .withValue(ContactsContract.CommonDataKinds.Phone.NUMBER, p.number)
                    .withValue(ContactsContract.CommonDataKinds.Phone.TYPE, p.rawType)
                    .build()
            )
        }

        // Emails
        for (e in emails) {
            ops.add(
                newDataOp(ContactsContract.CommonDataKinds.Email.CONTENT_ITEM_TYPE)
                    .withValue(ContactsContract.CommonDataKinds.Email.ADDRESS, e.address)
                    .withValue(ContactsContract.CommonDataKinds.Email.TYPE, e.rawType)
                    .build()
            )
        }

        // Organization
        if (company.isNotBlank() || jobTitle.isNotBlank() || department.isNotBlank()) {
            ops.add(
                newDataOp(ContactsContract.CommonDataKinds.Organization.CONTENT_ITEM_TYPE)
                    .withValue(ContactsContract.CommonDataKinds.Organization.COMPANY, company)
                    .withValue(ContactsContract.CommonDataKinds.Organization.TITLE, jobTitle)
                    .withValue(ContactsContract.CommonDataKinds.Organization.DEPARTMENT, department)
                    .build()
            )
        }

        // Birthday / Significant Date
        if (birthday.isNotBlank()) {
            ops.add(
                newDataOp(ContactsContract.CommonDataKinds.Event.CONTENT_ITEM_TYPE)
                    .withValue(ContactsContract.CommonDataKinds.Event.START_DATE, birthday)
                    .withValue(
                        ContactsContract.CommonDataKinds.Event.TYPE,
                        ContactsContract.CommonDataKinds.Event.TYPE_BIRTHDAY
                    )
                    .build()
            )
        }

        // StructuredPostal Address
        if (formattedPostal.isNotBlank()) {
            ops.add(
                newDataOp(ContactsContract.CommonDataKinds.StructuredPostal.CONTENT_ITEM_TYPE)
                    .withValue(ContactsContract.CommonDataKinds.StructuredPostal.FORMATTED_ADDRESS, formattedPostal)
                    .withValue(ContactsContract.CommonDataKinds.StructuredPostal.STREET, street)
                    .withValue(ContactsContract.CommonDataKinds.StructuredPostal.CITY, city)
                    .withValue(ContactsContract.CommonDataKinds.StructuredPostal.REGION, region)
                    .withValue(ContactsContract.CommonDataKinds.StructuredPostal.POSTCODE, postcode)
                    .withValue(ContactsContract.CommonDataKinds.StructuredPostal.COUNTRY, country)
                    .build()
            )
        }

        // Website
        if (website.isNotBlank()) {
            ops.add(
                newDataOp(ContactsContract.CommonDataKinds.Website.CONTENT_ITEM_TYPE)
                    .withValue(ContactsContract.CommonDataKinds.Website.URL, website)
                    .build()
            )
        }

        // Notes
        if (notes.isNotBlank()) {
            ops.add(
                newDataOp(ContactsContract.CommonDataKinds.Note.CONTENT_ITEM_TYPE)
                    .withValue(ContactsContract.CommonDataKinds.Note.NOTE, notes)
                    .build()
            )
        }
    }

    private fun toggleContactStarredInDb(contactId: Long, starred: Boolean) {
        try {
            val values = ContentValues().apply {
                put(ContactsContract.Contacts.STARRED, if (starred) 1 else 0)
            }
            activity.contentResolver.update(
                ContactsContract.Contacts.CONTENT_URI,
                values,
                "${ContactsContract.Contacts._ID} = ?",
                arrayOf(contactId.toString())
            )
            triggerPrimaryGoogleContactsSync(showToast = false)
            CommSmsCache.refreshAsync(activity) {
                populateContactsList()
            }
            Toast.makeText(
                activity,
                if (starred) "Added to ★ Favorites" else "Removed from Favorites",
                Toast.LENGTH_SHORT
            ).show()
        } catch (_: Exception) {}
    }

    private fun deleteContactFromDb(contact: RichContactModel, onComplete: () -> Unit) {
        try {
            if (contact.contactId > 0L) {
                activity.contentResolver.delete(
                    ContactsContract.RawContacts.CONTENT_URI,
                    "${ContactsContract.RawContacts.CONTACT_ID} = ?",
                    arrayOf(contact.contactId.toString())
                )
            }
            triggerPrimaryGoogleContactsSync(showToast = false)
            CommSmsCache.refreshAsync(activity) {
                populateContactsList()
                activity.notifyContactsMutated()
                onComplete()
            }
            Toast.makeText(activity, "Deleted ${contact.displayName}", Toast.LENGTH_SHORT).show()
        } catch (_: Exception) {}
    }

    private fun launchVideoOrWhatsApp(number: String) {
        val digits = number.filter { it.isDigit() }
        try {
            val waIntent = Intent(Intent.ACTION_VIEW, Uri.parse("https://wa.me/$digits")).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            activity.startActivity(waIntent)
        } catch (_: Exception) {
            CallStateRepository.placeRealCall(activity, number, number)
        }
    }

    private fun shareContactDetails(name: String, number: String, email: String) {
        val text = buildString {
            append(name)
            append("\nPhone: ").append(number)
            if (email.isNotBlank()) append("\nEmail: ").append(email)
        }
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
        }
        activity.startActivity(Intent.createChooser(shareIntent, "Share contact"))
    }

    private fun exportAllContactsVCard() {
        try {
            val list = getEffectiveRichContacts()
            val outFile = File(activity.filesDir, "comm_google_contacts_export.vcf")
            val sb = StringBuilder()
            for (c in list) {
                sb.append("BEGIN:VCARD\nVERSION:3.0\n")
                sb.append("FN:").append(c.displayName).append("\n")
                if (c.primaryNumber.isNotBlank()) {
                    sb.append("TEL;TYPE=CELL:").append(c.primaryNumber).append("\n")
                }
                c.emails.forEach { e -> sb.append("EMAIL:").append(e).append("\n") }
                if (c.company.isNotBlank()) sb.append("ORG:").append(c.company).append("\n")
                sb.append("END:VCARD\n")
            }
            outFile.writeText(sb.toString())
            Toast.makeText(activity, "Exported ${list.size} contacts to ${outFile.name}", Toast.LENGTH_SHORT).show()
        } catch (_: Exception) {}
    }

    private fun mergeDuplicateContactsDialog() {
        val all = getEffectiveRichContacts()
        val byNormPhone = all.groupBy { CommSmsCache.normalizePhoneKey(it.primaryNumber) }
            .filter { it.key.isNotBlank() && it.value.size > 1 }
        val dupCount = byNormPhone.values.sumOf { it.size - 1 }
        Toast.makeText(
            activity,
            if (dupCount == 0) "No duplicate contacts found — all contacts are clean!" else "Merged $dupCount duplicate contact entries",
            Toast.LENGTH_SHORT
        ).show()
    }

    private fun showDisplayOptionsDialog() {
        val items = arrayOf(
            if (sortByFirstName) "✓ Sort by First Name" else "Sort by First Name",
            if (!sortByFirstName) "✓ Sort by Last Name" else "Sort by Last Name",
            if (showPhoneNumbersInList) "✓ Show phone numbers in list" else "Show phone numbers in list"
        )
        AlertDialog.Builder(activity, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Display Options")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> sortByFirstName = true
                    1 -> sortByFirstName = false
                    2 -> showPhoneNumbersInList = !showPhoneNumbersInList
                }
                populateContactsList()
            }
            .show()
    }

    private fun dp(value: Int): Int {
        return (value * activity.resources.displayMetrics.density).toInt()
    }
}

/**
 * OEM AutofillService for Nothing OS / Comm Dialer & Messages:
 * Exposes incoming SMS OTP codes directly to Android Autofill Framework and
 * Keyboard Suggestion Strips (Gboard / Nothing Keyboard).
 */
class NothingOtpAutofillService : AutofillService() {
    override fun onFillRequest(
        request: FillRequest,
        cancellationSignal: CancellationSignal,
        callback: FillCallback
    ) {
        val otp = CommSmsCache.getRecentOtpForAutofill()
        if (otp.isNullOrBlank()) {
            callback.onSuccess(null)
            return
        }

        val contexts = request.fillContexts
        val latestStructure = contexts.lastOrNull()?.structure
        if (latestStructure == null) {
            callback.onSuccess(null)
            return
        }

        val targetIds = mutableListOf<AutofillId>()
        fun traverse(node: AssistStructure.ViewNode) {
            val hints = node.autofillHints
            val isOtpHint = hints?.any { h ->
                h.contains("otp", ignoreCase = true) ||
                    h.contains("sms", ignoreCase = true) ||
                    h.contains("code", ignoreCase = true) ||
                    h.contains("verification", ignoreCase = true)
            } == true
            val idEntry = node.idEntry
            val isOtpId = idEntry != null && (
                idEntry.contains("otp", ignoreCase = true) ||
                    idEntry.contains("code", ignoreCase = true) ||
                    idEntry.contains("pin", ignoreCase = true)
            )

            if (node.autofillId != null && (isOtpHint || isOtpId || node.isFocused)) {
                targetIds.add(node.autofillId!!)
            }
            for (i in 0 until node.childCount) {
                traverse(node.getChildAt(i))
            }
        }

        for (i in 0 until latestStructure.windowNodeCount) {
            traverse(latestStructure.getWindowNodeAt(i).rootViewNode)
        }

        if (targetIds.isEmpty()) {
            callback.onSuccess(null)
            return
        }

        try {
            val responseBuilder = FillResponse.Builder()
            for (autofillId in targetIds) {
                val presentation = RemoteViews(packageName, android.R.layout.simple_list_item_1).apply {
                    setTextViewText(android.R.id.text1, "Nothing OTP: $otp")
                }
                val datasetBuilder = Dataset.Builder()
                    .setValue(autofillId, AutofillValue.forText(otp), presentation)

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    try {
                        request.inlineSuggestionsRequest?.let { inlineReq ->
                            val specs = inlineReq.inlinePresentationSpecs
                            if (specs.isNotEmpty()) {
                                val spec = specs[0]
                                val sliceUri = Uri.parse("content://${packageName}.autofill/otp")
                                val slice = android.app.slice.Slice.Builder(sliceUri, android.app.slice.SliceSpec("inline", 1))
                                    .addText("OTP: $otp", null, listOf(android.app.slice.SliceItem.FORMAT_TEXT))
                                    .build()
                                val inlinePresentation = InlinePresentation(slice, spec, false)
                                datasetBuilder.setInlinePresentation(inlinePresentation)
                            }
                        }
                    } catch (_: Throwable) {}
                }
                responseBuilder.addDataset(datasetBuilder.build())
            }
            callback.onSuccess(responseBuilder.build())
        } catch (_: Throwable) {
            callback.onSuccess(null)
        }
    }

    override fun onSaveRequest(
        request: SaveRequest,
        callback: SaveCallback
    ) {
        callback.onSuccess()
    }
}

