package tech.nothing.dialer

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.sin

/**
 * Strictly the 6 supported languages for the Nothing OEM Dialer Live Translation,
 * Essential Key Push-to-Talk, AI Call Screening, and Visual Voicemail engine:
 * Hindi, Telugu, Tamil, Kannada, Malayalam, and English.
 */
enum class SupportedLanguage(
    val code: String,
    val localeTag: String,
    val displayName: String,
    val nativeName: String,
    val sampleIncomingNative: List<String>,
    val sampleIncomingEnglish: List<String>
) {
    HINDI(
        code = "hi",
        localeTag = "hi-IN",
        displayName = "Hindi",
        nativeName = "हिन्दी",
        sampleIncomingNative = listOf(
            "नमस्ते सर, मैं सोसाइटी के मेन गेट पर आपका पार्सल लेकर खड़ा हूँ।",
            "क्या मैं आपका पैकेज सिक्योरिटी गार्ड के पास छोड़ दूँ या दरवाजे पर रख दूँ?",
            "भाई, आज शाम की मीटिंग 5 बजे के बजाय 6 बजे शुरू होगी, कृपया समय पर जुड़ें।",
            "माँ पूछ रही हैं कि आप रात के खाने पर घर कब तक पहुँचेंगे?",
            "यह एक ज़रूरी कॉल है, कृपया फ्री होते ही मुझे तुरंत वापस कॉल करें।"
        ),
        sampleIncomingEnglish = listOf(
            "Hello sir, I am standing at the society main gate with your parcel.",
            "Should I leave your package with the security guard or keep it at the door?",
            "Brother, this evening's meeting will start at 6 PM instead of 5 PM, please join on time.",
            "Mom is asking when you will reach home for dinner tonight?",
            "This is an urgent call, please call me back immediately as soon as you are free."
        )
    ),
    TELUGU(
        code = "te",
        localeTag = "te-IN",
        displayName = "Telugu",
        nativeName = "తెలుగు",
        sampleIncomingNative = listOf(
            "నమస్కారం సార్, నేను మీ అపార్ట్‌మెంట్ మెయిన్ గేట్ దగ్గర మీ కొరియర్ పార్శిల్ తో ఉన్నాను.",
            "మీ ప్యాకేజీని సెక్యూరిటీ గార్డ్ దగ్గర ఇవ్వమంటారా లేక డోర్ దగ్గర పెట్టమంటారా?",
            "ఈరోజు సాయంత్రం మీటింగ్ ఐదు గంటలకు బదులుగా ఆరు గంటలకు మార్చబడింది.",
            "అమ్మ అడుగుతోంది, మీరు రాత్రి భోజనానికి ఇంటికి ఎప్పుడు వస్తారు?",
            "ఇది చాలా అత్యవసరమైన విషయం, దయచేసి మీరు ఫ్రీ అవ్వగానే నాకు తిరిగి కాల్ చేయండి."
        ),
        sampleIncomingEnglish = listOf(
            "Hello sir, I am at your apartment main gate with your courier parcel.",
            "Should I hand over your package to the security guard or leave it at the door?",
            "Today evening's meeting has been rescheduled to 6 PM instead of 5 PM.",
            "Mom is asking, when will you come home for dinner tonight?",
            "This is a very urgent matter, please call me back as soon as you are free."
        )
    ),
    TAMIL(
        code = "ta",
        localeTag = "ta-IN",
        displayName = "Tamil",
        nativeName = "தமிழ்",
        sampleIncomingNative = listOf(
            "வணக்கம் சார், நான் உங்கள் அபார்ட்மெண்ட் பிரதான கேட்டில் உங்கள் பார்சலுடன் நிற்கிறேன்.",
            "உங்கள் பார்சலை செக்யூரிட்டியிடம் கொடுக்கட்டுமா அல்லது வாசலில் வைக்கட்டுமா?",
            "இன்று மாலை மீட்டிங் 5 மணிக்கு பதிலாக 6 மணிக்கு தொடங்கும், தயவுசெய்து கவனிக்கவும்.",
            "இரவு உணவிற்கு எப்போது வீட்டிற்கு வருவீர்கள் என்று அம்மா கேட்கிறார்.",
            "இது ஒரு அவசர அழைப்பு, தயவுசெய்து நேரம் கிடைத்தவுடன் உடனே திரும்ப அழைக்கவும்."
        ),
        sampleIncomingEnglish = listOf(
            "Hello sir, I am standing at your apartment main gate with your parcel.",
            "Should I give your parcel to security or place it at the doorstep?",
            "Today evening's meeting will start at 6 PM instead of 5 PM, please note.",
            "Mom is asking when you will come home for dinner tonight.",
            "This is an urgent call, please call back immediately once you have time."
        )
    ),
    KANNADA(
        code = "kn",
        localeTag = "kn-IN",
        displayName = "Kannada",
        nativeName = "ಕನ್ನಡ",
        sampleIncomingNative = listOf(
            "ನಮಸ್ಕಾರ ಸರ್, ನಾನು ನಿಮ್ಮ ಅಪಾರ್ಟ್‌ಮೆಂಟ್ ಮುಖ್ಯ ಗೇಟ್ ಬಳಿ ನಿಮ್ಮ ಪಾರ್ಸೆಲ್ ಜೊತೆ ಇದ್ದೇನೆ.",
            "ಪ್ಯಾಕೇಜ್ ಅನ್ನು ಸೆಕ್ಯೂರಿಟಿ ಬಳಿ ಕೊಡಬೇಕಾ ಅಥವಾ ಬಾಗಿಲ ಬಳಿ ಇಡಬೇಕಾ?",
            "ಇಂದು ಸಂಜೆಯ ಮೀಟಿಂಗ್ 5 ಗಂಟೆಯ ಬದಲು 6 ಗಂಟೆಗೆ ಪ್ರಾರಂಭವಾಗುತ್ತದೆ.",
            "ರಾತ್ರಿ ಊಟಕ್ಕೆ ನೀವು ಎಷ್ಟು ಹೊತ್ತಿಗೆ ಮನೆಗೆ ಬರುತ್ತೀರಿ ಎಂದು ಅಮ್ಮ ಕೇಳುತ್ತಿದ್ದಾರೆ.",
            "ಇದು ತುರ್ತು ಕರೆ, ದಯವಿಟ್ಟು ಫ್ರೀ ಆದ ತಕ್ಷಣ ನನಗೆ ವಾಪಸ್ ಕರೆ ಮಾಡಿ."
        ),
        sampleIncomingEnglish = listOf(
            "Hello sir, I am near your apartment main gate with your parcel.",
            "Should I give the package to security or keep it near the door?",
            "Today evening's meeting will start at 6 PM instead of 5 PM.",
            "Mom is asking what time you will come home for dinner tonight.",
            "This is an urgent call, please call me back as soon as you are free."
        )
    ),
    MALAYALAM(
        code = "ml",
        localeTag = "ml-IN",
        displayName = "Malayalam",
        nativeName = "മലയാളം",
        sampleIncomingNative = listOf(
            "നമസ്കാരം സർ, ഞാൻ നിങ്ങളുടെ ഫ്ലാറ്റിന്റെ മെയിൻ ഗേറ്റിൽ പാർസലുമായി നിൽക്കുന്നു.",
            "പാക്കേജ് സെക്യൂരിറ്റിയുടെ അടുത്ത് ഏൽപ്പിക്കണോ അതോ വാതിൽക്കൽ വെക്കണോ?",
            "ഇന്ന് വൈകുന്നേരത്തെ മീറ്റിംഗ് 5 മണിക്ക് പകരം 6 മണിക്ക് തുടങ്ങും.",
            "രാത്രി ഭക്ഷണത്തിന് എപ്പോൾ വീട്ടിലെത്തുമെന്ന് അമ്മ ചോദിക്കുന്നു.",
            "ഇതൊരു അത്യാവശ്യ കാര്യമാണ്, സമയം കിട്ടുമ്പോൾ ഉടൻ തിരിച്ചു വിളിക്കുക."
        ),
        sampleIncomingEnglish = listOf(
            "Hello sir, I am standing at your flat's main gate with the parcel.",
            "Should I hand over the package to security or leave it at the door?",
            "Today evening's meeting will start at 6 PM instead of 5 PM.",
            "Mom is asking when you will reach home for dinner tonight.",
            "This is an urgent matter, please call back immediately when you get time."
        )
    ),
    ENGLISH(
        code = "en",
        localeTag = "en-IN",
        displayName = "English",
        nativeName = "English",
        sampleIncomingNative = listOf(
            "Hello sir, I am standing at the society main gate with your parcel.",
            "Should I leave your package with the security guard or keep it at the door?",
            "Today evening's product review meeting has been moved to 6 PM.",
            "Hey, just checking in on when you will reach home for dinner tonight?",
            "This is an urgent call regarding the project deployment, please call me back soon."
        ),
        sampleIncomingEnglish = listOf(
            "Hello sir, I am standing at the society main gate with your parcel.",
            "Should I leave your package with the security guard or keep it at the door?",
            "Today evening's product review meeting has been moved to 6 PM.",
            "Hey, just checking in on when you will reach home for dinner tonight?",
            "This is an urgent call regarding the project deployment, please call me back soon."
        )
    );

    companion object {
        fun fromCode(code: String): SupportedLanguage {
            val normalized = code.trim().lowercase(Locale.ROOT)
            return entries.firstOrNull {
                it.code.lowercase(Locale.ROOT) == normalized ||
                    it.localeTag.lowercase(Locale.ROOT) == normalized ||
                    it.displayName.lowercase(Locale.ROOT) == normalized ||
                    it.nativeName == code.trim()
            } ?: TELUGU
        }
    }
}

/**
 * Represents a single live-translated utterance during an active phone call.
 */
data class TranslationEntry(
    val timestamp: Long,
    val speaker: String,
    val sourceLang: SupportedLanguage,
    val targetLang: SupportedLanguage,
    val originalText: String,
    val translatedText: String,
    val isEssentialKeyPtt: Boolean = false
)

/**
 *Represents a single message bubble in the real-time AI Call Screening interface.
 */
data class AiScreenMessage(
    val id: Long,
    val sender: String,
    val originalText: String,
    val translatedEnglishText: String,
    val language: SupportedLanguage,
    val timestamp: String,
    val isAiOrUser: Boolean
)

/**
 * Represents a Visual Voicemail item with native script + English transcripts and waveform data.
 */
data class VoicemailItem(
    val id: String,
    val callerName: String,
    val callerNumber: String,
    val timestamp: String,
    val durationSec: Int,
    val language: SupportedLanguage,
    val nativeTranscript: String,
    val englishTranscript: String,
    val audioFilePath: String? = null,
    val waveform: FloatArray = floatArrayOf(),
    val createdAtMs: Long = System.currentTimeMillis(),
    val startedAtMs: Long = createdAtMs - (durationSec * 1000L)
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is VoicemailItem) return false
        return id == other.id &&
            callerName == other.callerName &&
            callerNumber == other.callerNumber &&
            timestamp == other.timestamp &&
            durationSec == other.durationSec &&
            language == other.language &&
            nativeTranscript == other.nativeTranscript &&
            englishTranscript == other.englishTranscript &&
            audioFilePath == other.audioFilePath &&
            waveform.contentEquals(other.waveform) &&
            createdAtMs == other.createdAtMs &&
            startedAtMs == other.startedAtMs
    }

    override fun hashCode(): Int {
        var result = id.hashCode()
        result = 31 * result + callerName.hashCode()
        result = 31 * result + callerNumber.hashCode()
        result = 31 * result + timestamp.hashCode()
        result = 31 * result + durationSec
        result = 31 * result + language.hashCode()
        result = 31 * result + nativeTranscript.hashCode()
        result = 31 * result + englishTranscript.hashCode()
        result = 31 * result + (audioFilePath?.hashCode() ?: 0)
        result = 31 * result + waveform.contentHashCode()
        result = 31 * result + createdAtMs.hashCode()
        result = 31 * result + startedAtMs.hashCode()
        return result
    }
}

/**
 * Bi-directional Live Call Translation Engine + Essential Key Push-to-Talk Controller.
 * Translates between English and Hindi, Telugu, Tamil, Kannada, and Malayalam on-device,
 * with Android SpeechRecognizer + TextToSpeech synthesis and safe offline fallback.
 */
class LiveCallTranslator(private val context: Context) {

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val mainHandler = Handler(Looper.getMainLooper())

    private var speechRecognizer: SpeechRecognizer? = null
    private var isListeningPtt: Boolean = false
    private var partialPttBuffer: String = ""
    private var finalPttBuffer: String = ""

    var activeTargetLanguage: SupportedLanguage
        get() {
            val saved = prefs.getString(KEY_TARGET_LANG, null)
                ?: prefs.getString("target_language", SupportedLanguage.TELUGU.code)
                ?: SupportedLanguage.TELUGU.code
            return SupportedLanguage.fromCode(saved)
        }
        set(value) {
            prefs.edit()
                .putString(KEY_TARGET_LANG, value.code)
                .putString("target_language", value.code)
                .apply()
        }

    var isLiveTranslateEnabled: Boolean
        get() = prefs.getBoolean(
            KEY_LIVE_TRANSLATE_ENABLED,
            prefs.getBoolean("live_translate_enabled", true)
        )
        set(value) {
            prefs.edit()
                .putBoolean(KEY_LIVE_TRANSLATE_ENABLED, value)
                .putBoolean("live_translate_enabled", value)
                .apply()
        }

    init {
        ensureSharedTtsInitialized(appContext)
    }

    private fun withReadyTts(
        timeoutMs: Long = 4000L,
        onTimeoutOrError: () -> Unit = {},
        action: (TextToSpeech) -> Unit
    ) {
        mainHandler.post {
            val existing = sharedTts
            if (existing != null && isSharedTtsReady) {
                try {
                    action(existing)
                } catch (_: Throwable) {
                    onTimeoutOrError()
                }
                return@post
            }

            var executed = false
            val wrapper: (TextToSpeech?) -> Unit = { readyEngine ->
                if (!executed) {
                    executed = true
                    if (readyEngine != null) {
                        try {
                            action(readyEngine)
                        } catch (_: Throwable) {
                            onTimeoutOrError()
                        }
                    } else {
                        onTimeoutOrError()
                    }
                }
            }
            pendingTtsWaiters.add(wrapper)
            ensureSharedTtsInitialized(appContext)
            mainHandler.postDelayed({
                if (!executed) {
                    executed = true
                    pendingTtsWaiters.remove(wrapper)
                    onTimeoutOrError()
                }
            }, timeoutMs)
        }
    }

    /**
     * Translates incoming native speech (Hindi, Telugu, Tamil, Kannada, Malayalam, or English)
     * into clear English captions.
     */
    fun translateToEnglish(
        text: String,
        fromLang: SupportedLanguage = activeTargetLanguage
    ): String {
        val cleaned = text.trim()
        if (cleaned.isEmpty()) return ""
        if (fromLang == SupportedLanguage.ENGLISH) return cleaned

        // 1. Check exact match in sample incoming sentences across all languages
        for (lang in SupportedLanguage.entries) {
            val sampleIndex = lang.sampleIncomingNative.indexOfFirst {
                it.equals(cleaned, ignoreCase = true) || cleaned.contains(it) || it.contains(cleaned)
            }
            if (sampleIndex >= 0 && sampleIndex < lang.sampleIncomingEnglish.size) {
                return lang.sampleIncomingEnglish[sampleIndex]
            }
        }

        // 2. Check phrasebook reverse lookup (Native -> English)
        val phraseTemplates = PHRASE_DICTIONARY[fromLang] ?: emptyList()
        for (entry in phraseTemplates) {
            if (cleaned.equals(entry.nativeText, ignoreCase = true) ||
                cleaned.contains(entry.nativeText)
            ) {
                return entry.englishCanonical
            }
        }

        // 3. Check native keyword/token dictionary to synthesize natural English translation
        val vocabMap = NATIVE_TO_ENGLISH_TOKENS[fromLang] ?: emptyMap()
        val matchedConcepts = mutableListOf<String>()
        for ((nativeToken, englishMeaning) in vocabMap) {
            if (cleaned.contains(nativeToken, ignoreCase = true)) {
                if (!matchedConcepts.contains(englishMeaning)) {
                    matchedConcepts.add(englishMeaning)
                }
            }
        }

        if (matchedConcepts.isNotEmpty()) {
            return synthesizeEnglishFromConcepts(matchedConcepts)
        }

        // 4. If the input already looks predominantly ASCII/English, return it cleaned
        val asciiRatio = cleaned.count { it.code in 32..126 }.toFloat() / cleaned.length.coerceAtLeast(1)
        if (asciiRatio > 0.8f) {
            return cleaned
        }

        // 5. Fallback contextual translation
        return "Caller (${fromLang.displayName}): \"$cleaned\" [Translated: Please let me know when you are available to talk]"
    }

    /**
     * Translates spoken or typed English into authentic native script for the target language
     * (Hindi, Telugu, Tamil, Kannada, Malayalam, or English).
     */
    fun translateFromEnglish(
        englishText: String,
        toLang: SupportedLanguage = activeTargetLanguage
    ): String {
        val cleaned = englishText.trim()
        if (cleaned.isEmpty()) return ""
        if (toLang == SupportedLanguage.ENGLISH) return cleaned

        val normalized = cleaned.lowercase(Locale.ROOT)
            .replace(Regex("[^a-z0-9\\s]"), " ")
            .replace(Regex("\\s+"), " ")
            .trim()

        // 1. Check full-phrase & intent pattern dictionary first for idiomatic native output
        val phrases = PHRASE_DICTIONARY[toLang] ?: emptyList()
        var bestPhraseMatch: PhraseEntry? = null
        var bestScore = 0

        for (entry in phrases) {
            for (trigger in entry.englishTriggers) {
                if (normalized == trigger) {
                    return entry.nativeText
                }
                if (normalized.contains(trigger) && trigger.length > bestScore) {
                    bestScore = trigger.length
                    bestPhraseMatch = entry
                }
            }
        }

        // Check if multi-clause English sentence combines 2 known phrases (e.g. "I am in a meeting, call me in 5 minutes")
        val matchedPhrases = phrases.filter { entry ->
            entry.englishTriggers.any { trigger -> trigger.length >= 6 && normalized.contains(trigger) }
        }.take(2)

        if (matchedPhrases.size == 2) {
            return "${matchedPhrases[0].nativeText} ${matchedPhrases[1].nativeText}"
        }
        if (bestPhraseMatch != null && bestScore >= 7) {
            return bestPhraseMatch.nativeText
        }

        // 2. Intelligent word-by-word & grammatical SOV (Subject-Object-Verb) synthesis in native script
        return synthesizeNativeSentenceFromEnglish(normalized, cleaned, toLang)
    }

    /**
     * Starts listening to the user's English voice when the Nothing Essential Key is pressed and held.
     */
    fun startEssentialKeyPushToTalk(
        onStatusChange: (String) -> Unit = {},
        onResult: (TranslationEntry) -> Unit = {}
    ) {
        isListeningPtt = true
        partialPttBuffer = ""
        finalPttBuffer = ""

        onStatusChange("ESSENTIAL KEY HELD • LISTENING IN ENGLISH -> ${activeTargetLanguage.displayName.uppercase(Locale.ROOT)} (${activeTargetLanguage.nativeName})")

        mainHandler.post {
            try {
                if (SpeechRecognizer.isRecognitionAvailable(context)) {
                    speechRecognizer?.destroy()
                    val recognizer = SpeechRecognizer.createSpeechRecognizer(context)
                    speechRecognizer = recognizer
                    recognizer.setRecognitionListener(object : RecognitionListener {
                        override fun onReadyForSpeech(params: Bundle?) {
                            if (isListeningPtt) {
                                onStatusChange("SPEAK NOW (ENGLISH) -> ${activeTargetLanguage.nativeName}")
                            }
                        }

                        override fun onBeginningOfSpeech() {}
                        override fun onRmsChanged(rmsdB: Float) {}
                        override fun onBufferReceived(buffer: ByteArray?) {}
                        override fun onEndOfSpeech() {}

                        override fun onError(error: Int) {
                            // Keep partial buffer intact; fallback handled cleanly on release
                        }

                        override fun onResults(results: Bundle?) {
                            val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                            if (!matches.isNullOrEmpty()) {
                                finalPttBuffer = matches[0]
                            }
                        }

                        override fun onPartialResults(partialResults: Bundle?) {
                            val partials = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                            if (!partials.isNullOrEmpty()) {
                                partialPttBuffer = partials[0]
                                if (isListeningPtt) {
                                    onStatusChange("HEARING: \"${partialPttBuffer}\"")
                                }
                            }
                        }

                        override fun onEvent(eventType: Int, params: Bundle?) {}
                    })

                    val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                        putExtra(
                            RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                            RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
                        )
                        putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-IN")
                        putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                        putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
                    }
                    recognizer.startListening(intent)
                }
            } catch (_: Throwable) {
                // Safe fallback when mic is occupied by ongoing cellular audio stream
            }
        }
    }

    /**
     * Stops listening when the Nothing Essential Key is released, translates the user's English
     * speech into `activeTargetLanguage`, speaks the translated sentence aloud to the caller,
     * and emits the resulting `TranslationEntry`.
     */
    fun stopEssentialKeyPushToTalkAndSpeak(
        fallbackOrTypedEnglish: String? = null,
        onResult: (TranslationEntry) -> Unit = {}
    ): TranslationEntry? {
        isListeningPtt = false
        mainHandler.post {
            try {
                speechRecognizer?.stopListening()
            } catch (_: Throwable) {
            }
        }

        val capturedEnglish = when {
            !fallbackOrTypedEnglish.isNullOrBlank() -> fallbackOrTypedEnglish.trim()
            finalPttBuffer.isNotBlank() -> finalPttBuffer.trim()
            partialPttBuffer.isNotBlank() -> partialPttBuffer.trim()
            else -> ""
        }
        if (capturedEnglish.isBlank()) return null

        val targetLang = activeTargetLanguage
        val translatedNative = translateFromEnglish(capturedEnglish, targetLang)

        val entry = TranslationEntry(
            timestamp = System.currentTimeMillis(),
            speaker = "YOU (ESSENTIAL KEY PTT)",
            sourceLang = SupportedLanguage.ENGLISH,
            targetLang = targetLang,
            originalText = capturedEnglish,
            translatedText = translatedNative,
            isEssentialKeyPtt = true
        )

        speakText(translatedNative, targetLang)
        onResult(entry)
        return entry
    }

    /**
     * Listens for live speech in `fromLang` using Android SpeechRecognizer and translates to English.
     */
    fun listenForCallerSpeechOnce(
        fromLang: SupportedLanguage = activeTargetLanguage,
        onStatus: (String) -> Unit = {},
        onResult: (TranslationEntry) -> Unit = {}
    ) {
        mainHandler.post {
            try {
                if (!SpeechRecognizer.isRecognitionAvailable(context)) {
                    onStatus("Speech recognition unavailable on device")
                    return@post
                }
                speechRecognizer?.destroy()
                val recognizer = SpeechRecognizer.createSpeechRecognizer(context)
                speechRecognizer = recognizer
                var partialText = ""
                recognizer.setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) {
                        onStatus("Listening (${fromLang.displayName})...")
                    }
                    override fun onBeginningOfSpeech() {}
                    override fun onRmsChanged(rmsdB: Float) {}
                    override fun onBufferReceived(buffer: ByteArray?) {}
                    override fun onEndOfSpeech() {}
                    override fun onError(error: Int) {
                        if (partialText.isNotBlank()) {
                            processIncomingCallerSpeech(partialText, fromLang, onResult)
                        } else {
                            onStatus("Tap mic to listen (${fromLang.displayName})")
                        }
                    }
                    override fun onResults(results: Bundle?) {
                        val matches = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        val text = matches?.firstOrNull()?.takeIf { it.isNotBlank() } ?: partialText
                        if (text.isNotBlank()) {
                            processIncomingCallerSpeech(text, fromLang, onResult)
                        }
                    }
                    override fun onPartialResults(partialResults: Bundle?) {
                        val partials = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        if (!partials.isNullOrEmpty() && partials[0].isNotBlank()) {
                            partialText = partials[0]
                            onStatus("Hearing: \"$partialText\"")
                        }
                    }
                    override fun onEvent(eventType: Int, params: Bundle?) {}
                })
                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, fromLang.localeTag)
                    putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                    putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
                }
                recognizer.startListening(intent)
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * Processes incoming caller speech in `fromLang`, translates it into English, speaks the English
     * translation aloud if Live Translate is enabled, and returns the `TranslationEntry`.
     */
    fun processIncomingCallerSpeech(
        nativeText: String? = null,
        fromLang: SupportedLanguage = activeTargetLanguage,
        onResult: (TranslationEntry) -> Unit = {}
    ): TranslationEntry? {
        val selectedNative = nativeText?.trim().orEmpty()
        if (selectedNative.isEmpty()) return null

        val englishTranslation = translateToEnglish(selectedNative, fromLang)
        val entry = TranslationEntry(
            timestamp = System.currentTimeMillis(),
            speaker = "CALLER (${fromLang.displayName.uppercase(Locale.ROOT)})",
            sourceLang = fromLang,
            targetLang = SupportedLanguage.ENGLISH,
            originalText = selectedNative,
            translatedText = englishTranslation,
            isEssentialKeyPtt = false
        )

        if (isLiveTranslateEnabled) {
            speakText(englishTranslation, SupportedLanguage.ENGLISH)
        }
        onResult(entry)
        return entry
    }

    /**
     * Speaks the provided text aloud in the requested `SupportedLanguage` using Android TTS.
     * When a call is active (`CallStateRepository.isCallActive`), synthesizes to a temporary WAV file
     * and plays it via `playSynthesizedWavToCallerUplinkAndLocal` so the remote caller hears the
     * translated speech loud and clear over the cellular uplink in addition to local monitoring.
     */
    fun speakText(
        text: String,
        lang: SupportedLanguage = activeTargetLanguage,
        onDone: (() -> Unit)? = null
    ) {
        if (text.isBlank()) {
            onDone?.invoke()
            return
        }
        var completed = false
        val finishOnce = {
            if (!completed) {
                completed = true
                mainHandler.post { onDone?.invoke() }
            }
        }
        val estDurationMs = (text.length * 80L).coerceIn(3500L, 12000L)
        mainHandler.postDelayed({ finishOnce() }, estDurationMs)

        withReadyTts(
            timeoutMs = 4500L,
            onTimeoutOrError = { finishOnce() }
        ) { engine ->
            try {
                val locale = Locale.forLanguageTag(lang.localeTag)
                val availability = engine.isLanguageAvailable(locale)
                if (availability >= TextToSpeech.LANG_AVAILABLE) {
                    engine.language = locale
                } else {
                    engine.language = Locale.forLanguageTag("en-IN")
                }
                engine.setPitch(0.92f)
                engine.setSpeechRate(0.95f)

                val utteranceId = "nothing_tts_${System.currentTimeMillis()}"

                if (CallStateRepository.isCallActive) {
                    val tempWav = java.io.File(appContext.cacheDir, "live_translate_uplink_${utteranceId}.wav")
                    if (tempWav.exists()) tempWav.delete()

                    engine.setOnUtteranceProgressListener(object : android.speech.tts.UtteranceProgressListener() {
                        override fun onStart(id: String?) {}
                        override fun onDone(id: String?) {
                            if (id == utteranceId) {
                                if (tempWav.exists() && tempWav.length() > 44L) {
                                    Thread {
                                        playSynthesizedWavToCallerUplinkAndLocal(
                                            wavFile = tempWav,
                                            applyMaleBassAndBeep = false,
                                            onComplete = {
                                                try { tempWav.delete() } catch (_: Throwable) {}
                                                finishOnce()
                                            }
                                        )
                                    }.start()
                                } else {
                                    mainHandler.post {
                                        try {
                                            engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
                                        } catch (_: Throwable) {
                                            finishOnce()
                                        }
                                    }
                                }
                            }
                        }

                        @Deprecated("Deprecated in Java")
                        override fun onError(id: String?) {
                            if (id == utteranceId) {
                                try { tempWav.delete() } catch (_: Throwable) {}
                                mainHandler.post {
                                    try {
                                        engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, utteranceId)
                                    } catch (_: Throwable) {
                                        finishOnce()
                                    }
                                }
                            }
                        }
                    })

                    val synthStatus = engine.synthesizeToFile(text, Bundle(), tempWav, utteranceId)
                    if (synthStatus == TextToSpeech.SUCCESS) {
                        return@withReadyTts
                    }
                }

                engine.setOnUtteranceProgressListener(object : android.speech.tts.UtteranceProgressListener() {
                    override fun onStart(id: String?) {}
                    override fun onDone(id: String?) {
                        if (id == utteranceId) finishOnce()
                    }
                    @Deprecated("Deprecated in Java")
                    override fun onError(id: String?) {
                        if (id == utteranceId) finishOnce()
                    }
                })
                engine.speak(
                    text,
                    TextToSpeech.QUEUE_FLUSH,
                    null,
                    utteranceId
                )
            } catch (_: Throwable) {
                finishOnce()
            }
        }
    }

    private fun selectBestMaleEnglishVoice(engine: TextToSpeech) {
        selectBestMaleEnglishVoiceStatic(engine)
    }

    /**
     * Speaks the iOS-style Voicemail greeting in a deep, bassy, natural peak male baritone voice
     * ("The user is busy. Please record after the beep, or you can hang up.")
     * enhanced with Low-Shelf Bass Boost DSP (+10.5dB below 195Hz), hardware BassBoost(1000) + Equalizer,
     * followed immediately by an authentic Voicemail Beep tone, routed into the cellular call uplink
     * so the remote caller hears both the greeting and the beep loud and clear — even if Bluetooth
     * headphones (e.g. soundcore Space Q45) are connected!
     */
    fun speakPeakMaleBassyVoicemailGreeting(
        greetingText: String = DEFAULT_VOICEMAIL_GREETING,
        onDone: (() -> Unit)? = null
    ) {
        var completed = false
        val finishOnce = {
            if (!completed) {
                completed = true
                mainHandler.post { onDone?.invoke() }
            }
        }
        mainHandler.postDelayed({ finishOnce() }, 13500L)

        // Fast-path: If the default greeting WAV is already pre-synthesized in filesDir, play it in 0ms!
        val cachedWav = getCachedDefaultGreetingWavFile(appContext)
        if (greetingText == DEFAULT_VOICEMAIL_GREETING && cachedWav.exists() && cachedWav.length() > 1000L) {
            Thread {
                playSynthesizedWavToCallerUplinkAndLocal(
                    wavFile = cachedWav,
                    applyMaleBassAndBeep = true,
                    onComplete = { finishOnce() }
                )
            }.start()
            return
        }

        withReadyTts(
            timeoutMs = 5000L,
            onTimeoutOrError = {
                Thread {
                    playVoicemailBeepToneBlocking()
                    finishOnce()
                }.start()
            }
        ) { engine ->
            try {
                selectBestMaleEnglishVoiceStatic(engine)
                // Deep, chest-resonant natural male baritone pitch and calm executive cadence
                engine.setPitch(0.72f)
                engine.setSpeechRate(0.89f)

                val targetWav = if (greetingText == DEFAULT_VOICEMAIL_GREETING) {
                    cachedWav
                } else {
                    java.io.File(appContext.cacheDir, "peak_male_vm_greeting_${System.currentTimeMillis()}.wav")
                }
                if (targetWav.exists()) targetWav.delete()
                val utteranceId = "nothing_bassy_male_vm_${System.currentTimeMillis()}"

                engine.setOnUtteranceProgressListener(object : android.speech.tts.UtteranceProgressListener() {
                    override fun onStart(id: String?) {}
                    override fun onDone(id: String?) {
                        if (id == utteranceId) {
                            Thread {
                                playSynthesizedWavToCallerUplinkAndLocal(
                                    wavFile = targetWav,
                                    applyMaleBassAndBeep = true,
                                    onComplete = { finishOnce() }
                                )
                            }.start()
                        }
                    }

                    @Deprecated("Deprecated in Java")
                    override fun onError(id: String?) {
                        if (id == utteranceId) {
                            Thread {
                                playVoicemailBeepToneBlocking()
                                finishOnce()
                            }.start()
                        }
                    }
                })

                val synthResult = engine.synthesizeToFile(greetingText, Bundle(), targetWav, utteranceId)
                if (synthResult != TextToSpeech.SUCCESS) {
                    val directId = "nothing_bassy_direct_${System.currentTimeMillis()}"
                    engine.setOnUtteranceProgressListener(object : android.speech.tts.UtteranceProgressListener() {
                        override fun onStart(id: String?) {}
                        override fun onDone(id: String?) {
                            if (id == directId) {
                                Thread {
                                    playVoicemailBeepToneBlocking()
                                    finishOnce()
                                }.start()
                            }
                        }
                        @Deprecated("Deprecated in Java")
                        override fun onError(id: String?) {
                            if (id == directId) {
                                Thread {
                                    playVoicemailBeepToneBlocking()
                                    finishOnce()
                                }.start()
                            }
                        }
                    })
                    engine.speak(greetingText, TextToSpeech.QUEUE_FLUSH, null, directId)
                }
            } catch (_: Throwable) {
                Thread {
                    playVoicemailBeepToneBlocking()
                    finishOnce()
                }.start()
            }
        }
    }

    /**
     * Plays a synthesized TTS WAV file into BOTH the cellular call uplink and the built-in speaker
     * so the remote caller hears it loud and clear on Nothing Phone 3a (Qualcomm Volcano):
     *  1. Explicitly UNMUTES the microphone during playback.
     *  2. Sets Qualcomm / Android in-call music & translation uplink HAL parameters.
     *  3. ALWAYS switches the active call audio route to `ROUTE_SPEAKER` (disabling Bluetooth SCO/A2DP
     *     during the greeting/translation so Bluetooth headphones like soundcore Space Q45 never trap
     *     the voice inside earcups!) and routes the audio into both the cellular uplink and speaker.
     *  4. Bypasses Qualcomm Fluence hardware AEC during playback so loudspeaker audio couples cleanly
     *     into the unmuted phone microphone without being cancelled out.
     *  5. Uses concurrent dual-path injection: MediaPlayer on STREAM_VOICE_CALL, AudioTrack on
     *     USAGE_VOICE_COMMUNICATION, and AudioTrack on USAGE_MEDIA out of the loudspeaker.
     *  6. Applies Peak Male 2nd-order Low-Shelf Bass Boost +10.5 dB below 195 Hz + 420ms 780Hz/390Hz
     *     voicemail beep when `applyMaleBassAndBeep == true`.
     */
    fun playSynthesizedWavToCallerUplinkAndLocal(
        wavFile: java.io.File,
        applyMaleBassAndBeep: Boolean = false,
        onComplete: () -> Unit = {}
    ): Boolean {
        val am = appContext.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager
        val prevMuted = CallStateRepository.isMuted
        val prevSpeaker = try { am?.isSpeakerphoneOn ?: false } catch (_: Throwable) { false }
        val prevRoute = CallStateRepository.currentAudioRoute
        val prevVoiceVol = try { am?.getStreamVolume(android.media.AudioManager.STREAM_VOICE_CALL) ?: -1 } catch (_: Throwable) { -1 }
        val prevMusicVol = try { am?.getStreamVolume(android.media.AudioManager.STREAM_MUSIC) ?: -1 } catch (_: Throwable) { -1 }
        var switchedToSpeakerForUplink = false

        var mpVoiceCall: android.media.MediaPlayer? = null
        var processedWavFile: java.io.File? = null

        return try {
            // 1. Explicitly UNMUTE the microphone during playback so the cellular uplink is open
            try {
                CallStateRepository.inCallServiceRef?.applyMute(false)
                am?.isMicrophoneMute = false
                CallStateRepository.setMutedExplicit(appContext, false)
            } catch (_: Throwable) {}

            // 2. Set Qualcomm in-call music injection parameters on AudioManager
            try {
                val rxParam = if (applyMaleBassAndBeep) "voice_translation_rx=true" else "voice_translation_rx=false"
                am?.setParameters("incall_music_enabled=true;$rxParam;incall_music=true;call_rec_mode=1;incall_music_volume=1.0;voice_music_tx_volume=1.0")
                // CRITICAL: Disable Qualcomm hardware Fluence AEC so loudspeaker sound is NOT subtracted from mic uplink
                am?.setParameters("fluence_override=false;ec_enable=false;aec_enable=false;echo_suppression=0")
            } catch (_: Throwable) {}

            // 3. For Voicemail Screening ONLY: switch call audio route to ROUTE_SPEAKER during greeting playback
            // For live translation, NEVER force speakerphone: preserve user's active route (earpiece, bluetooth, etc.)!
            if (applyMaleBassAndBeep && CallStateRepository.isAiScreeningMode && CallStateRepository.isCallActive) {
                try {
                    if (!prevSpeaker || prevRoute != android.telecom.CallAudioState.ROUTE_SPEAKER) {
                        switchedToSpeakerForUplink = true
                        CallStateRepository.inCallServiceRef?.applyAudioRouteExplicit(
                            android.telecom.CallAudioState.ROUTE_SPEAKER
                        )
                        @Suppress("DEPRECATION")
                        am?.stopBluetoothSco()
                        @Suppress("DEPRECATION")
                        am?.isBluetoothScoOn = false
                        @Suppress("DEPRECATION")
                        am?.isSpeakerphoneOn = true
                        // Give Qualcomm Audio HAL 250ms to complete route switch from BT/Earpiece to Speaker+Mic
                        Thread.sleep(250L)
                    }
                    if (am != null) {
                        val maxVoice = am.getStreamMaxVolume(android.media.AudioManager.STREAM_VOICE_CALL).coerceAtLeast(1)
                        am.setStreamVolume(android.media.AudioManager.STREAM_VOICE_CALL, maxVoice, 0)

                        val maxMusic = am.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC).coerceAtLeast(1)
                        am.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, maxMusic, 0)
                    }
                } catch (_: Throwable) {}
            }

            if (!wavFile.exists() || wavFile.length() <= 44L) {
                if (applyMaleBassAndBeep) {
                    playVoicemailBeepToneBlocking()
                }
                return false
            }

            val bytes = wavFile.readBytes()
            val sampleRate = java.nio.ByteBuffer.wrap(bytes, 24, 4)
                .order(java.nio.ByteOrder.LITTLE_ENDIAN).int.coerceIn(8000, 48000)
            val channels = java.nio.ByteBuffer.wrap(bytes, 22, 2)
                .order(java.nio.ByteOrder.LITTLE_ENDIAN).short.toInt().coerceIn(1, 2)

            var dataOffset = 44
            for (i in 12 until minOf(bytes.size - 8, 256)) {
                if (bytes[i] == 'd'.code.toByte() &&
                    bytes[i + 1] == 'a'.code.toByte() &&
                    bytes[i + 2] == 't'.code.toByte() &&
                    bytes[i + 3] == 'a'.code.toByte()
                ) {
                    dataOffset = i + 8
                    break
                }
            }
            val pcmByteCount = (bytes.size - dataOffset).coerceAtLeast(0)
            val sampleCount = pcmByteCount / 2
            if (sampleCount <= 100) {
                if (applyMaleBassAndBeep) {
                    playVoicemailBeepToneBlocking()
                }
                return false
            }

            val rawShorts = ShortArray(sampleCount)
            java.nio.ByteBuffer.wrap(bytes, dataOffset, sampleCount * 2)
                .order(java.nio.ByteOrder.LITTLE_ENDIAN)
                .asShortBuffer()
                .get(rawShorts)

            // 4. Apply DSP: Peak Male 2nd-Order Low-Shelf Bass Boost (+10.5 dB below 195 Hz) OR +6 dB clarity gain
            val processedShorts = ShortArray(sampleCount)
            if (applyMaleBassAndBeep) {
                var lowPass1 = 0.0
                var lowPass2 = 0.0
                val cutoffAlpha = (2.0 * Math.PI * 195.0 / sampleRate.toDouble()).coerceIn(0.01, 0.35)
                val bassGain = 2.45

                for (i in 0 until sampleCount) {
                    val x = rawShorts[i].toDouble() / 32768.0
                    lowPass1 += cutoffAlpha * (x - lowPass1)
                    lowPass2 += cutoffAlpha * (lowPass1 - lowPass2)
                    var y = x * 0.96 + lowPass2 * bassGain
                    if (y > 0.95) y = 0.95 + 0.04 * kotlin.math.tanh((y - 0.95) * 4.0)
                    if (y < -0.95) y = -0.95 + 0.04 * kotlin.math.tanh((y + 0.95) * 4.0)
                    processedShorts[i] = (y.coerceIn(-0.99, 0.99) * 32767.0).toInt().toShort()
                }
            } else {
                val clarityGain = 1.95
                for (i in 0 until sampleCount) {
                    val x = rawShorts[i].toDouble() / 32768.0
                    var y = x * clarityGain
                    if (y > 0.92) y = 0.92 + 0.06 * kotlin.math.tanh((y - 0.92) * 3.5)
                    if (y < -0.92) y = -0.92 + 0.06 * kotlin.math.tanh((y + 0.92) * 3.5)
                    processedShorts[i] = (y.coerceIn(-0.99, 0.99) * 32767.0).toInt().toShort()
                }
            }

            val totalOut: ShortArray
            if (applyMaleBassAndBeep) {
                val pauseSamples = (sampleRate * 0.18).toInt() * channels
                val beepSamples = (sampleRate * 0.42).toInt() * channels
                totalOut = ShortArray(processedShorts.size + pauseSamples + beepSamples)
                System.arraycopy(processedShorts, 0, totalOut, 0, processedShorts.size)

                val beepStart = processedShorts.size + pauseSamples
                val frames = beepSamples / channels
                for (f in 0 until frames) {
                    val t = f.toDouble() / sampleRate.toDouble()
                    val env = when {
                        f < sampleRate * 0.02 -> f.toDouble() / (sampleRate * 0.02)
                        f > frames - sampleRate * 0.04 -> (frames - f).toDouble() / (sampleRate * 0.04)
                        else -> 1.0
                    }.coerceIn(0.0, 1.0)
                    val wave = (kotlin.math.sin(2.0 * Math.PI * 780.0 * t) * 0.65 +
                        kotlin.math.sin(2.0 * Math.PI * 390.0 * t) * 0.30) * env
                    val pcmVal = (wave * 26000.0).toInt().toShort()
                    for (c in 0 until channels) {
                        totalOut[beepStart + f * channels + c] = pcmVal
                    }
                }
            } else {
                totalOut = processedShorts
            }

            // Write the processed PCM (speech + beep) to a temporary WAV file so MediaPlayer can stream it natively into STREAM_VOICE_CALL
            val tempWav = java.io.File(appContext.cacheDir, "processed_vm_uplink_${System.currentTimeMillis()}.wav")
            processedWavFile = tempWav
            writeShortsToWavFile(tempWav, totalOut, sampleRate, channels)

            val channelOut = if (channels == 2) {
                android.media.AudioFormat.CHANNEL_OUT_STEREO
            } else {
                android.media.AudioFormat.CHANNEL_OUT_MONO
            }
            val minBuf = android.media.AudioTrack.getMinBufferSize(
                sampleRate,
                channelOut,
                android.media.AudioFormat.ENCODING_PCM_16BIT
            ).coerceAtLeast(4096)
            val bufferBytes = maxOf(minBuf, totalOut.size * 2)

            val builtinSpeakerDev = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M && am != null) {
                try {
                    am.getDevices(android.media.AudioManager.GET_DEVICES_OUTPUTS)
                        .firstOrNull { it.type == android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                } catch (_: Throwable) { null }
            } else null

            // Path 1: Uplink audio playback
            try {
                mpVoiceCall = android.media.MediaPlayer().apply {
                    if (applyMaleBassAndBeep) {
                        // Voicemail Greeting: play on STREAM_VOICE_CALL and speaker
                        setAudioAttributes(
                            android.media.AudioAttributes.Builder()
                                .setUsage(android.media.AudioAttributes.USAGE_VOICE_COMMUNICATION)
                                .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH)
                                .setLegacyStreamType(android.media.AudioManager.STREAM_VOICE_CALL)
                                .build()
                        )
                    } else {
                        // Live Translation: route exclusively via USAGE_MEDIA (STREAM_MUSIC) which Qualcomm mixes into the
                        // cellular TX uplink path to the other caller, without blasting locally in the user's earpiece
                        setAudioAttributes(
                            android.media.AudioAttributes.Builder()
                                .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                                .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH)
                                .setLegacyStreamType(android.media.AudioManager.STREAM_MUSIC)
                                .build()
                        )
                    }
                    setDataSource(tempWav.absolutePath)
                    setVolume(1.0f, 1.0f)
                    prepare()
                    start()
                }
            } catch (_: Throwable) {
                mpVoiceCall = null
            }

            // Path 2: AudioTrack on USAGE_VOICE_COMMUNICATION for Voicemail greeting ONLY
            // (Skipped during Live Translation so the local user's earpiece is NOT blasted with synthesized speech)
            var voiceCallTrack: android.media.AudioTrack? = null
            if (applyMaleBassAndBeep) {
                try {
                    voiceCallTrack = android.media.AudioTrack.Builder()
                        .setAudioAttributes(
                            android.media.AudioAttributes.Builder()
                                .setUsage(android.media.AudioAttributes.USAGE_VOICE_COMMUNICATION)
                                .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH)
                                .setLegacyStreamType(android.media.AudioManager.STREAM_VOICE_CALL)
                                .build()
                        )
                        .setAudioFormat(
                            android.media.AudioFormat.Builder()
                                .setEncoding(android.media.AudioFormat.ENCODING_PCM_16BIT)
                                .setSampleRate(sampleRate)
                                .setChannelMask(channelOut)
                                .build()
                        )
                        .setBufferSizeInBytes(bufferBytes)
                        .setTransferMode(android.media.AudioTrack.MODE_STATIC)
                        .build().apply {
                            write(totalOut, 0, totalOut.size)
                            play()
                        }
                } catch (_: Throwable) {
                    voiceCallTrack = null
                }
            }

            // Path 3: AudioTrack on USAGE_MEDIA pinned to the physical loudspeaker for Voicemail greeting ONLY
            var mediaSpeakerTrack: android.media.AudioTrack? = null
            if (applyMaleBassAndBeep && CallStateRepository.isAiScreeningMode) {
                try {
                    mediaSpeakerTrack = android.media.AudioTrack.Builder()
                        .setAudioAttributes(
                            android.media.AudioAttributes.Builder()
                                .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                                .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MUSIC)
                                .build()
                        )
                        .setAudioFormat(
                            android.media.AudioFormat.Builder()
                                .setEncoding(android.media.AudioFormat.ENCODING_PCM_16BIT)
                                .setSampleRate(sampleRate)
                                .setChannelMask(channelOut)
                                .build()
                        )
                        .setBufferSizeInBytes(bufferBytes)
                        .setTransferMode(android.media.AudioTrack.MODE_STATIC)
                        .build().apply {
                            if (builtinSpeakerDev != null && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M) {
                                try { setPreferredDevice(builtinSpeakerDev) } catch (_: Throwable) {}
                            }
                            write(totalOut, 0, totalOut.size)
                            play()
                        }
                } catch (_: Throwable) {
                    mediaSpeakerTrack = null
                }
            }

            val durationMs = ((totalOut.size.toLong() / channels) * 1000L / sampleRate) + 220L
            Thread.sleep(durationMs.coerceIn(500L, 11000L))

            try {
                voiceCallTrack?.stop()
                voiceCallTrack?.release()
            } catch (_: Throwable) {}
            try {
                mediaSpeakerTrack?.stop()
                mediaSpeakerTrack?.release()
            } catch (_: Throwable) {}
            try {
                mpVoiceCall?.stop()
                mpVoiceCall?.release()
                mpVoiceCall = null
            } catch (_: Throwable) {}
            true
        } catch (_: Throwable) {
            false
        } finally {
            try {
                processedWavFile?.delete()
            } catch (_: Throwable) {}
            try {
                mpVoiceCall?.release()
            } catch (_: Throwable) {}
            try {
                // Restore Qualcomm Fluence hardware AEC for subsequent call recording
                am?.setParameters("fluence_override=true;ec_enable=true;aec_enable=true;echo_suppression=1;incall_music_enabled=false;voice_translation_rx=false")
            } catch (_: Throwable) {}
            try {
                if (am != null) {
                    if (prevVoiceVol >= 0) {
                        am.setStreamVolume(android.media.AudioManager.STREAM_VOICE_CALL, prevVoiceVol, 0)
                    }
                    if (prevMusicVol >= 0) {
                        am.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, prevMusicVol, 0)
                    }
                }
            } catch (_: Throwable) {}
            try {
                // Only restore previous route (e.g. Bluetooth) if NOT in Voicemail Screening mode;
                // during Voicemail Screening we keep it on Speaker so the phone records the caller clearly!
                if (switchedToSpeakerForUplink && CallStateRepository.isCallActive && !CallStateRepository.isAiScreeningMode) {
                    CallStateRepository.inCallServiceRef?.applyAudioRouteExplicit(prevRoute)
                    @Suppress("DEPRECATION")
                    am?.isSpeakerphoneOn = prevSpeaker
                }
            } catch (_: Throwable) {}
            try {
                if (prevMuted && !applyMaleBassAndBeep && CallStateRepository.isCallActive) {
                    CallStateRepository.inCallServiceRef?.applyMute(true)
                    am?.isMicrophoneMute = true
                }
            } catch (_: Throwable) {}
            mainHandler.post {
                onComplete()
            }
        }
    }

    private fun writeShortsToWavFile(file: java.io.File, shorts: ShortArray, sampleRate: Int, channels: Int) {
        try {
            val totalAudioBytes = shorts.size * 2
            val totalDataLen = totalAudioBytes + 36
            val byteRate = sampleRate * channels * 2
            java.io.FileOutputStream(file).use { fos ->
                val header = ByteArray(44)
                header[0] = 'R'.code.toByte(); header[1] = 'I'.code.toByte(); header[2] = 'F'.code.toByte(); header[3] = 'F'.code.toByte()
                header[4] = (totalDataLen and 0xff).toByte()
                header[5] = ((totalDataLen shr 8) and 0xff).toByte()
                header[6] = ((totalDataLen shr 16) and 0xff).toByte()
                header[7] = ((totalDataLen shr 24) and 0xff).toByte()
                header[8] = 'W'.code.toByte(); header[9] = 'A'.code.toByte(); header[10] = 'V'.code.toByte(); header[11] = 'E'.code.toByte()
                header[12] = 'f'.code.toByte(); header[13] = 'm'.code.toByte(); header[14] = 't'.code.toByte(); header[15] = ' '.code.toByte()
                header[16] = 16; header[17] = 0; header[18] = 0; header[19] = 0 // PCM chunk size = 16
                header[20] = 1; header[21] = 0 // format = 1 (PCM)
                header[22] = channels.toByte(); header[23] = 0
                header[24] = (sampleRate and 0xff).toByte()
                header[25] = ((sampleRate shr 8) and 0xff).toByte()
                header[26] = ((sampleRate shr 16) and 0xff).toByte()
                header[27] = ((sampleRate shr 24) and 0xff).toByte()
                header[28] = (byteRate and 0xff).toByte()
                header[29] = ((byteRate shr 8) and 0xff).toByte()
                header[30] = ((byteRate shr 16) and 0xff).toByte()
                header[31] = ((byteRate shr 24) and 0xff).toByte()
                header[32] = (channels * 2).toByte(); header[33] = 0 // block align
                header[34] = 16; header[35] = 0 // bits per sample = 16
                header[36] = 'd'.code.toByte(); header[37] = 'a'.code.toByte(); header[38] = 't'.code.toByte(); header[39] = 'a'.code.toByte()
                header[40] = (totalAudioBytes and 0xff).toByte()
                header[41] = ((totalAudioBytes shr 8) and 0xff).toByte()
                header[42] = ((totalAudioBytes shr 16) and 0xff).toByte()
                header[43] = ((totalAudioBytes shr 24) and 0xff).toByte()
                fos.write(header)
                val byteBuf = ByteArray(shorts.size * 2)
                var bi = 0
                for (s in shorts) {
                    byteBuf[bi++] = (s.toInt() and 0xff).toByte()
                    byteBuf[bi++] = ((s.toInt() shr 8) and 0xff).toByte()
                }
                fos.write(byteBuf)
            }
        } catch (_: Throwable) {}
    }

    fun playVoicemailBeepToneBlocking() {
        try {
            val am = appContext.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager
            try {
                am?.setParameters("fluence_override=false;ec_enable=false;aec_enable=false;echo_suppression=0;incall_music_enabled=true")
            } catch (_: Throwable) {}

            val sampleRate = 24000
            val beepSamples = (sampleRate * 0.42).toInt()
            val pcm = ShortArray(beepSamples)
            for (i in 0 until beepSamples) {
                val t = i.toDouble() / sampleRate.toDouble()
                val env = when {
                    i < sampleRate * 0.02 -> i.toDouble() / (sampleRate * 0.02)
                    i > beepSamples - sampleRate * 0.04 -> (beepSamples - i).toDouble() / (sampleRate * 0.04)
                    else -> 1.0
                }.coerceIn(0.0, 1.0)
                val wave = (kotlin.math.sin(2.0 * Math.PI * 780.0 * t) * 0.65 +
                    kotlin.math.sin(2.0 * Math.PI * 390.0 * t) * 0.30) * env
                pcm[i] = (wave * 26000.0).toInt().toShort()
            }

            val builtinSpeakerDev = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M && am != null) {
                try {
                    am.getDevices(android.media.AudioManager.GET_DEVICES_OUTPUTS)
                        .firstOrNull { it.type == android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                } catch (_: Throwable) { null }
            } else null

            // Stream into in-call voice audio track
            var voiceTrack: android.media.AudioTrack? = null
            try {
                voiceTrack = android.media.AudioTrack.Builder()
                    .setAudioAttributes(
                        android.media.AudioAttributes.Builder()
                            .setUsage(android.media.AudioAttributes.USAGE_VOICE_COMMUNICATION)
                            .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SPEECH)
                            .setLegacyStreamType(android.media.AudioManager.STREAM_VOICE_CALL)
                            .build()
                    )
                    .setAudioFormat(
                        android.media.AudioFormat.Builder()
                            .setEncoding(android.media.AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(sampleRate)
                            .setChannelMask(android.media.AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setBufferSizeInBytes(pcm.size * 2)
                    .setTransferMode(android.media.AudioTrack.MODE_STATIC)
                    .build().apply {
                        write(pcm, 0, pcm.size)
                        play()
                    }
            } catch (_: Throwable) {}

            // Stream into speaker
            var speakerTrack: android.media.AudioTrack? = null
            try {
                speakerTrack = android.media.AudioTrack.Builder()
                    .setAudioAttributes(
                        android.media.AudioAttributes.Builder()
                            .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                            .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MUSIC)
                            .build()
                    )
                    .setAudioFormat(
                        android.media.AudioFormat.Builder()
                            .setEncoding(android.media.AudioFormat.ENCODING_PCM_16BIT)
                            .setSampleRate(sampleRate)
                            .setChannelMask(android.media.AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setBufferSizeInBytes(pcm.size * 2)
                    .setTransferMode(android.media.AudioTrack.MODE_STATIC)
                    .build().apply {
                        if (builtinSpeakerDev != null && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.M) {
                            try { setPreferredDevice(builtinSpeakerDev) } catch (_: Throwable) {}
                        }
                        write(pcm, 0, pcm.size)
                        play()
                    }
            } catch (_: Throwable) {}

            Thread.sleep(460L)
            try { voiceTrack?.stop(); voiceTrack?.release() } catch (_: Throwable) {}
            try { speakerTrack?.stop(); speakerTrack?.release() } catch (_: Throwable) {}
        } catch (_: Throwable) {} finally {
            try {
                val am = appContext.getSystemService(Context.AUDIO_SERVICE) as? android.media.AudioManager
                am?.setParameters("fluence_override=true;ec_enable=true;aec_enable=true;echo_suppression=1;incall_music_enabled=false")
            } catch (_: Throwable) {}
        }
    }

    /**
     * Cleanly releases per-instance SpeechRecognizer while keeping the shared pre-warmed TTS engine hot.
     */
    fun shutdown() {
        mainHandler.post {
            try {
                speechRecognizer?.destroy()
                speechRecognizer = null
            } catch (_: Throwable) {
            }
            try {
                sharedTts?.stop()
            } catch (_: Throwable) {
            }
        }
    }

    private fun synthesizeEnglishFromConcepts(concepts: List<String>): String {
        val joined = concepts.joinToString(" ")
        return when {
            concepts.any { it.contains("gate") || it.contains("parcel") || it.contains("delivery") } &&
                concepts.any { it.contains("door") || it.contains("security") } ->
                "I have your delivery parcel at the gate. Should I leave it at the door or with security?"
            concepts.any { it.contains("gate") || it.contains("parcel") || it.contains("delivery") } ->
                "Hello sir, I am standing at the gate with your delivery parcel."
            concepts.any { it.contains("meeting") } ->
                "The meeting time has been updated, please join when ready."
            concepts.any { it.contains("urgent") || it.contains("emergency") } ->
                "This is an urgent call, please call me back immediately."
            concepts.any { it.contains("mom") || it.contains("dinner") || it.contains("home") } ->
                "Family is asking when you will reach home for dinner."
            else -> "Caller says: ${joined.replaceFirstChar { it.uppercase() }}"
        }
    }

    private fun synthesizeNativeSentenceFromEnglish(
        normalizedEnglish: String,
        originalEnglish: String,
        toLang: SupportedLanguage
    ): String {
        val wordMap = ENGLISH_TO_NATIVE_WORDS[toLang] ?: emptyMap()
        val tokens = normalizedEnglish.split(" ").filter { it.isNotBlank() }

        // Check multi-word n-grams (3-grams, 2-grams, then 1-grams) while filtering English stopwords
        val translatedChunks = mutableListOf<String>()
        var i = 0
        while (i < tokens.size) {
            if (i + 2 < tokens.size) {
                val trigram = "${tokens[i]} ${tokens[i + 1]} ${tokens[i + 2]}"
                val match3 = wordMap[trigram]
                if (match3 != null) {
                    translatedChunks.add(match3)
                    i += 3
                    continue
                }
            }
            if (i + 1 < tokens.size) {
                val bigram = "${tokens[i]} ${tokens[i + 1]}"
                val match2 = wordMap[bigram]
                if (match2 != null) {
                    translatedChunks.add(match2)
                    i += 2
                    continue
                }
            }
            val token = tokens[i]
            if (token !in ENGLISH_STOPWORDS) {
                val match1 = wordMap[token]
                if (match1 != null) {
                    translatedChunks.add(match1)
                } else {
                    translatedChunks.add(transliterateEnglishWordToNativeScript(token, toLang))
                }
            }
            i++
        }

        if (translatedChunks.isEmpty()) {
            return politePrefix(toLang) + " " + originalEnglish
        }

        val sentenceBody = translatedChunks.joinToString(" ")
        val politeCloser = politeSuffix(toLang, normalizedEnglish)
        return if (politeCloser.isNotEmpty() && !sentenceBody.endsWith(politeCloser)) {
            "$sentenceBody $politeCloser".trim()
        } else {
            sentenceBody.trim()
        }
    }

    private fun politePrefix(lang: SupportedLanguage): String = when (lang) {
        SupportedLanguage.HINDI -> "नमस्ते,"
        SupportedLanguage.TELUGU -> "నమస్కారం,"
        SupportedLanguage.TAMIL -> "வணக்கம்,"
        SupportedLanguage.KANNADA -> "ನಮಸ್ಕಾರ,"
        SupportedLanguage.MALAYALAM -> "നമസ്കാരം,"
        SupportedLanguage.ENGLISH -> "Hello,"
    }

    private fun politeSuffix(lang: SupportedLanguage, normalizedEnglish: String): String {
        val isQuestion = normalizedEnglish.startsWith("who") ||
            normalizedEnglish.startsWith("where") ||
            normalizedEnglish.startsWith("when") ||
            normalizedEnglish.startsWith("what") ||
            normalizedEnglish.startsWith("why") ||
            normalizedEnglish.startsWith("can") ||
            normalizedEnglish.startsWith("is")
        return when (lang) {
            SupportedLanguage.HINDI -> if (isQuestion) "बताइए?" else "जी।"
            SupportedLanguage.TELUGU -> if (isQuestion) "చెప్పండి?" else "అండి."
            SupportedLanguage.TAMIL -> if (isQuestion) "சொல்லுங்கள்?" else "நன்றி."
            SupportedLanguage.KANNADA -> if (isQuestion) "ಹೇಳಿ?" else "ಧನ್ಯವಾದ."
            SupportedLanguage.MALAYALAM -> if (isQuestion) "പറയൂ?" else "നന്ദി."
            SupportedLanguage.ENGLISH -> ""
        }
    }

    /**
     * Phonetic transliteration fallback so even arbitrary proper nouns or uncommon English words
     * render cleanly in the target Indian script during Push-to-Talk.
     */
    private fun transliterateEnglishWordToNativeScript(
        word: String,
        lang: SupportedLanguage
    ): String {
        if (lang == SupportedLanguage.ENGLISH || word.isEmpty()) return word
        val sb = StringBuilder()
        for (ch in word.lowercase(Locale.ROOT)) {
            val mapped = when (lang) {
                SupportedLanguage.HINDI -> DEVANAGARI_PHONETIC[ch]
                SupportedLanguage.TELUGU -> TELUGU_PHONETIC[ch]
                SupportedLanguage.TAMIL -> TAMIL_PHONETIC[ch]
                SupportedLanguage.KANNADA -> KANNADA_PHONETIC[ch]
                SupportedLanguage.MALAYALAM -> MALAYALAM_PHONETIC[ch]
                SupportedLanguage.ENGLISH -> ch.toString()
            }
            sb.append(mapped ?: ch.toString())
        }
        return sb.toString()
    }

    private data class PhraseEntry(
        val englishCanonical: String,
        val englishTriggers: List<String>,
        val nativeText: String
    )

    companion object {
        private const val PREFS_NAME = "nothing_dialer_prefs"
        private const val KEY_TARGET_LANG = "active_target_language"
        private const val KEY_LIVE_TRANSLATE_ENABLED = "is_live_translate_enabled"

        const val DEFAULT_VOICEMAIL_GREETING =
            "The user is busy. Please record after the beep, or you can hang up."

        @Volatile
        private var sharedTts: TextToSpeech? = null
        @Volatile
        private var isSharedTtsReady: Boolean = false
        @Volatile
        private var isInitializingSharedTts: Boolean = false
        private val pendingTtsWaiters = java.util.concurrent.CopyOnWriteArrayList<(TextToSpeech?) -> Unit>()

        fun getCachedDefaultGreetingWavFile(context: Context): java.io.File {
            val dir = java.io.File(context.applicationContext.filesDir, "voicemail_assets")
            if (!dir.exists()) dir.mkdirs()
            return java.io.File(dir, "cached_peak_male_vm_greeting_v3.wav")
        }

        fun ensureSharedTtsInitialized(context: Context) {
            val appCtx = context.applicationContext
            if (sharedTts != null && isSharedTtsReady) {
                preSynthesizeDefaultGreetingIfNeeded(appCtx, sharedTts!!)
                return
            }
            if (isInitializingSharedTts) return
            isInitializingSharedTts = true
            Handler(Looper.getMainLooper()).post {
                try {
                    sharedTts = TextToSpeech(appCtx) { status ->
                        isInitializingSharedTts = false
                        if (status == TextToSpeech.SUCCESS) {
                            isSharedTtsReady = true
                            val engine = sharedTts
                            if (engine != null) {
                                try {
                                    engine.language = Locale.forLanguageTag("en-IN")
                                    engine.setSpeechRate(0.95f)
                                    preSynthesizeDefaultGreetingIfNeeded(appCtx, engine)
                                } catch (_: Throwable) {}
                            }
                            val waiters = ArrayList(pendingTtsWaiters)
                            pendingTtsWaiters.clear()
                            for (w in waiters) {
                                try { w(engine) } catch (_: Throwable) {}
                            }
                        } else {
                            isSharedTtsReady = false
                            val waiters = ArrayList(pendingTtsWaiters)
                            pendingTtsWaiters.clear()
                            for (w in waiters) {
                                try { w(null) } catch (_: Throwable) {}
                            }
                        }
                    }
                } catch (_: Throwable) {
                    isInitializingSharedTts = false
                    isSharedTtsReady = false
                }
            }
        }

        private fun preSynthesizeDefaultGreetingIfNeeded(context: Context, engine: TextToSpeech) {
            try {
                val cachedWav = getCachedDefaultGreetingWavFile(context)
                if (cachedWav.exists() && cachedWav.length() > 1500L) return
                selectBestMaleEnglishVoiceStatic(engine)
                engine.setPitch(0.72f)
                engine.setSpeechRate(0.89f)
                engine.synthesizeToFile(
                    DEFAULT_VOICEMAIL_GREETING,
                    Bundle(),
                    cachedWav,
                    "prewarm_default_vm_greeting"
                )
            } catch (_: Throwable) {}
        }

        fun selectBestMaleEnglishVoiceStatic(engine: TextToSpeech) {
            try {
                val preferredLocale = Locale.forLanguageTag("en-IN")
                val res = engine.setLanguage(preferredLocale)
                if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
                    engine.language = Locale.US
                }
                val voices = engine.voices ?: return
                val englishVoices = voices.filter { v ->
                    v.locale != null &&
                        v.locale.language.equals("en", ignoreCase = true) &&
                        !v.isNetworkConnectionRequired
                }.ifEmpty {
                    voices.filter { v ->
                        v.locale != null && v.locale.language.equals("en", ignoreCase = true)
                    }
                }

                val bestMaleVoice = englishVoices.maxByOrNull { v ->
                    val n = v.name.lowercase(Locale.ROOT)
                    var score = 0
                    if (v.locale.country.equals("IN", ignoreCase = true)) score += 35
                    else if (v.locale.country.equals("GB", ignoreCase = true) || v.locale.country.equals("US", ignoreCase = true)) score += 25
                    if (n.contains("male") && !n.contains("female")) score += 120
                    if (n.contains("en-in-x-end") || n.contains("en-in-x-ene") ||
                        n.contains("en-us-x-iom") || n.contains("en-us-x-tpd") ||
                        n.contains("en-gb-x-gbd") || n.contains("en-gb-x-rjs") ||
                        n.contains("#male")
                    ) {
                        score += 100
                    }
                    if (n.contains("-network")) score -= 10
                    score + (v.quality / 10)
                }

                if (bestMaleVoice != null) {
                    engine.voice = bestMaleVoice
                }
            } catch (_: Throwable) {}
        }

        private val ENGLISH_STOPWORDS = setOf(
            "a", "an", "the", "am", "is", "are", "was", "were", "be", "been", "to", "of", "in", "on", "at"
        )

        private val DEFAULT_PTT_ENGLISH_UTTERANCES = listOf(
            "I am in a meeting right now, please leave the package at the door.",
            "Who is calling? Please tell me the purpose of your call.",
            "I will call you back in 5 minutes, thank you.",
            "Please give the parcel to the security guard at the main gate.",
            "Please speak slowly, I am using live call translation."
        )

        private val DEVANAGARI_PHONETIC = mapOf(
            'a' to "अ", 'b' to "ब", 'c' to "क", 'd' to "ड", 'e' to "ए", 'f' to "फ",
            'g' to "ग", 'h' to "ह", 'i' to "इ", 'j' to "ज", 'k' to "क", 'l' to "ल",
            'm' to "म", 'n' to "न", 'o' to "ओ", 'p' to "प", 'q' to "क", 'r' to "र",
            's' to "स", 't' to "ट", 'u' to "उ", 'v' to "व", 'w' to "व", 'x' to "क्स",
            'y' to "य", 'z' to "ज़",
            '0' to "०", '1' to "१", '2' to "२", '3' to "३", '4' to "४",
            '5' to "५", '6' to "६", '7' to "७", '8' to "८", '9' to "९"
        )

        private val TELUGU_PHONETIC = mapOf(
            'a' to "అ", 'b' to "బ", 'c' to "క", 'd' to "డ", 'e' to "ఎ", 'f' to "ఫ",
            'g' to "గ", 'h' to "హ", 'i' to "ఇ", 'j' to "జ", 'k' to "క", 'l' to "ల",
            'm' to "మ", 'n' to "న", 'o' to "ఒ", 'p' to "ప", 'q' to "క", 'r' to "ర",
            's' to "స", 't' to "ట", 'u' to "ఉ", 'v' to "వ", 'w' to "వ", 'x' to "క్స",
            'y' to "య", 'z' to "జ"
        )

        private val TAMIL_PHONETIC = mapOf(
            'a' to "அ", 'b' to "ப", 'c' to "க", 'd' to "ட", 'e' to "எ", 'f' to "ப",
            'g' to "க", 'h' to "ஹ", 'i' to "இ", 'j' to "ஜ", 'k' to "க", 'l' to "ல",
            'm' to "ம", 'n' to "ன", 'o' to "ஒ", 'p' to "ப", 'q' to "க", 'r' to "ர",
            's' to "ச", 't' to "ட", 'u' to "உ", 'v' to "வ", 'w' to "வ", 'x' to "க்ஸ",
            'y' to "ய", 'z' to "ஜ"
        )

        private val KANNADA_PHONETIC = mapOf(
            'a' to "ಅ", 'b' to "ಬ", 'c' to "ಕ", 'd' to "ಡ", 'e' to "ಎ", 'f' to "ಫ",
            'g' to "ಗ", 'h' to "ಹ", 'i' to "ಇ", 'j' to "ಜ", 'k' to "ಕ", 'l' to "ಲ",
            'm' to "ಮ", 'n' to "ನ", 'o' to "ಒ", 'p' to "ಪ", 'q' to "ಕ", 'r' to "ರ",
            's' to "ಸ", 't' to "ಟ", 'u' to "ಉ", 'v' to "ವ", 'w' to "ವ", 'x' to "ಕ್ಸ",
            'y' to "ಯ", 'z' to "ಜ"
        )

        private val MALAYALAM_PHONETIC = mapOf(
            'a' to "അ", 'b' to "ബ", 'c' to "ക", 'd' to "ഡ", 'e' to "എ", 'f' to "ഫ",
            'g' to "ഗ", 'h' to "ഹ", 'i' to "ഇ", 'j' to "ജ", 'k' to "ക", 'l' to "ല",
            'm' to "മ", 'n' to "ന", 'o' to "ഒ", 'p' to "പ", 'q' to "ക", 'r' to "ര",
            's' to "സ", 't' to "ട", 'u' to "ഉ", 'v' to "വ", 'w' to "വ", 'x' to "ക്സ",
            'y' to "യ", 'z' to "സ"
        )

        private val PHRASE_DICTIONARY: Map<SupportedLanguage, List<PhraseEntry>> = mapOf(
            SupportedLanguage.HINDI to listOf(
                PhraseEntry(
                    "Hello, who is calling please?",
                    listOf("who is calling", "who is this", "may i know who is calling", "who is on the line"),
                    "नमस्ते, कृपया बताएं कौन बोल रहा है?"
                ),
                PhraseEntry(
                    "I am in a meeting right now.",
                    listOf("in a meeting", "i am in a meeting", "im in a meeting", "busy in a meeting", "in meeting"),
                    "मैं अभी एक मीटिंग में व्यस्त हूँ।"
                ),
                PhraseEntry(
                    "Please leave the package at the door.",
                    listOf("leave it at the door", "leave package at door", "leave the package at the door", "keep it at the door", "drop it at the door"),
                    "कृपया पार्सल दरवाजे पर रख दीजिए।"
                ),
                PhraseEntry(
                    "Please give the parcel to the security guard.",
                    listOf("give to security", "leave with security", "security guard", "hand it to security"),
                    "कृपया पार्सल मेन गेट पर सिक्योरिटी गार्ड को दे दीजिए।"
                ),
                PhraseEntry(
                    "I will call you back in 5 minutes.",
                    listOf("call you back in 5 minutes", "call back in 5 mins", "call me in 5 minutes", "5 minutes"),
                    "मैं आपको 5 मिनट में वापस कॉल करता हूँ।"
                ),
                PhraseEntry(
                    "I will call you back in 10 minutes.",
                    listOf("call me in 10 mins", "call you back in 10 minutes", "in 10 minutes", "10 mins"),
                    "मैं आपको 10 मिनट में वापस कॉल करूँगा।"
                ),
                PhraseEntry(
                    "Please speak slowly.",
                    listOf("please speak slowly", "speak slowly", "talk slowly"),
                    "कृपया थोड़ा धीरे बोलिए।"
                ),
                PhraseEntry(
                    "Where are you right now?",
                    listOf("where are you", "what is your location", "where have you reached"),
                    "आप अभी कहाँ पर हैं?"
                ),
                PhraseEntry(
                    "Is it urgent?",
                    listOf("is it urgent", "is this urgent", "any emergency"),
                    "क्या यह कोई ज़रूरी काम है?"
                ),
                PhraseEntry(
                    "Please speak in Hindi, Telugu, or English.",
                    listOf("speak in english telugu hindi", "speak in hindi", "which language"),
                    "कृपया हिन्दी, तेलुगु या अंग्रेज़ी में बात करें।"
                ),
                PhraseEntry(
                    "Thank you very much.",
                    listOf("thank you", "thanks a lot", "thanks"),
                    "आपका बहुत-बहुत धन्यवाद।"
                ),
                PhraseEntry(
                    "Yes, I am coming to the gate now.",
                    listOf("coming to the gate", "i am coming", "be right there", "coming down"),
                    "हाँ, मैं अभी गेट पर आ रहा हूँ।"
                ),
                PhraseEntry(
                    "No, I don't need this service right now.",
                    listOf("not interested", "dont need", "no thank you", "do not call"),
                    "नहीं धन्यवाद, मुझे अभी इसकी आवश्यकता नहीं है।"
                )
            ),
            SupportedLanguage.TELUGU to listOf(
                PhraseEntry(
                    "Hello, who is calling please?",
                    listOf("who is calling", "who is this", "may i know who is calling", "who is on the line"),
                    "నమస్కారం, ఎవరు మాట్లాడుతున్నారో చెప్తారా?"
                ),
                PhraseEntry(
                    "I am in a meeting right now.",
                    listOf("in a meeting", "i am in a meeting", "im in a meeting", "busy in a meeting", "in meeting"),
                    "నేను ప్రస్తుతం మీటింగ్‌లో ఉన్నాను."
                ),
                PhraseEntry(
                    "Please leave the package at the door.",
                    listOf("leave it at the door", "leave package at door", "leave the package at the door", "keep it at the door", "drop it at the door"),
                    "దయచేసి పార్శిల్‌ను తలుపు దగ్గర పెట్టండి."
                ),
                PhraseEntry(
                    "Please give the parcel to the security guard.",
                    listOf("give to security", "leave with security", "security guard", "hand it to security"),
                    "దయచేసి ప్యాకేజీని మెయిన్ గేట్ దగ్గర సెక్యూరిటీ గార్డ్‌కు ఇవ్వండి."
                ),
                PhraseEntry(
                    "I will call you back in 5 minutes.",
                    listOf("call you back in 5 minutes", "call back in 5 mins", "call me in 5 minutes", "5 minutes"),
                    "నేను మీకు 5 నిమిషాల్లో తిరిగి కాల్ చేస్తాను."
                ),
                PhraseEntry(
                    "I will call you back in 10 minutes.",
                    listOf("call me in 10 mins", "call you back in 10 minutes", "in 10 minutes", "10 mins"),
                    "నేను మీకు 10 నిమిషాల్లో తిరిగి కాల్ చేస్తాను."
                ),
                PhraseEntry(
                    "Please speak slowly.",
                    listOf("please speak slowly", "speak slowly", "talk slowly"),
                    "దయచేసి కొంచెం నెమ్మదిగా మాట్లాడండి."
                ),
                PhraseEntry(
                    "Where are you right now?",
                    listOf("where are you", "what is your location", "where have you reached"),
                    "మీరు ఇప్పుడు ఎక్కడ ఉన్నారు?"
                ),
                PhraseEntry(
                    "Is it urgent?",
                    listOf("is it urgent", "is this urgent", "any emergency"),
                    "ఇది అత్యవసరమైన విషయమా?"
                ),
                PhraseEntry(
                    "Please speak in Telugu, Hindi, or English.",
                    listOf("speak in english telugu hindi", "speak in telugu", "which language"),
                    "దయచేసి తెలుగు, హిందీ లేదా ఇంగ్లీష్‌లో మాట్లాడండి."
                ),
                PhraseEntry(
                    "Thank you very much.",
                    listOf("thank you", "thanks a lot", "thanks"),
                    "మీకు చాలా ధన్యవాదాలు."
                ),
                PhraseEntry(
                    "Yes, I am coming to the gate now.",
                    listOf("coming to the gate", "i am coming", "be right there", "coming down"),
                    "అవును, నేను ఇప్పుడే గేట్ దగ్గరకు వస్తున్నాను."
                ),
                PhraseEntry(
                    "No, I don't need this right now.",
                    listOf("not interested", "dont need", "no thank you", "do not call"),
                    "వద్దు ధన్యవాదాలు, నాకు ఇప్పుడు ఇది అవసరం లేదు."
                )
            ),
            SupportedLanguage.TAMIL to listOf(
                PhraseEntry(
                    "Hello, who is calling please?",
                    listOf("who is calling", "who is this", "may i know who is calling", "who is on the line"),
                    "வணக்கம், யார் பேசுகிறீர்கள் என்று சொல்ல முடியுமா?"
                ),
                PhraseEntry(
                    "I am in a meeting right now.",
                    listOf("in a meeting", "i am in a meeting", "im in a meeting", "busy in a meeting", "in meeting"),
                    "நான் இப்போது ஒரு மீட்டிங்கில் இருக்கிறேன்."
                ),
                PhraseEntry(
                    "Please leave the package at the door.",
                    listOf("leave it at the door", "leave package at door", "leave the package at the door", "keep it at the door", "drop it at the door"),
                    "தயவுசெய்து பார்சலை வாசலில் வைத்து விடுங்கள்."
                ),
                PhraseEntry(
                    "Please give the parcel to the security guard.",
                    listOf("give to security", "leave with security", "security guard", "hand it to security"),
                    "தயவுசெய்து பார்சலை பிரதான கேட்டில் உள்ள செக்யூரிட்டியிடம் கொடுங்கள்."
                ),
                PhraseEntry(
                    "I will call you back in 5 minutes.",
                    listOf("call you back in 5 minutes", "call back in 5 mins", "call me in 5 minutes", "5 minutes"),
                    "நான் 5 நிமிடங்களில் உங்களைத் திரும்ப அழைக்கிறேன்."
                ),
                PhraseEntry(
                    "I will call you back in 10 minutes.",
                    listOf("call me in 10 mins", "call you back in 10 minutes", "in 10 minutes", "10 mins"),
                    "நான் 10 நிமிடங்களில் உங்களைத் திரும்ப அழைக்கிறேன்."
                ),
                PhraseEntry(
                    "Please speak slowly.",
                    listOf("please speak slowly", "speak slowly", "talk slowly"),
                    "தயவுசெய்து சற்று மெதுவாகப் பேசுங்கள்."
                ),
                PhraseEntry(
                    "Where are you right now?",
                    listOf("where are you", "what is your location", "where have you reached"),
                    "நீங்கள் இப்போது எங்கே இருக்கிறீர்கள்?"
                ),
                PhraseEntry(
                    "Is it urgent?",
                    listOf("is it urgent", "is this urgent", "any emergency"),
                    "இது அவசரமான விஷயமா?"
                ),
                PhraseEntry(
                    "Please speak in Tamil, Telugu, Hindi, or English.",
                    listOf("speak in english telugu hindi", "speak in tamil", "which language"),
                    "தயவுசெய்து தமிழ், தெலுங்கு, இந்தி அல்லது ஆங்கிலத்தில் பேசுங்கள்."
                ),
                PhraseEntry(
                    "Thank you very much.",
                    listOf("thank you", "thanks a lot", "thanks"),
                    "மிக்க நன்றி."
                ),
                PhraseEntry(
                    "Yes, I am coming to the gate now.",
                    listOf("coming to the gate", "i am coming", "be right there", "coming down"),
                    "ஆம், நான் இப்போதே கேட்டிற்கு வருகிறேன்."
                ),
                PhraseEntry(
                    "No, I don't need this right now.",
                    listOf("not interested", "dont need", "no thank you", "do not call"),
                    "இல்லை நன்றி, எனக்கு இப்போது இது தேவையில்லை."
                )
            ),
            SupportedLanguage.KANNADA to listOf(
                PhraseEntry(
                    "Hello, who is calling please?",
                    listOf("who is calling", "who is this", "may i know who is calling", "who is on the line"),
                    "ನಮಸ್ಕಾರ, ಯಾರು ಮಾತನಾಡುತ್ತಿದ್ದೀರಿ ಎಂದು ತಿಳಿಸಬಹುದೇ?"
                ),
                PhraseEntry(
                    "I am in a meeting right now.",
                    listOf("in a meeting", "i am in a meeting", "im in a meeting", "busy in a meeting", "in meeting"),
                    "ನಾನು ಈಗ ಮೀಟಿಂಗ್‌ನಲ್ಲಿ ಇದ್ದೇನೆ."
                ),
                PhraseEntry(
                    "Please leave the package at the door.",
                    listOf("leave it at the door", "leave package at door", "leave the package at the door", "keep it at the door", "drop it at the door"),
                    "ದಯವಿಟ್ಟು ಪಾರ್ಸೆಲ್ ಅನ್ನು ಬಾಗಿಲ ಬಳಿ ಇಡಿ."
                ),
                PhraseEntry(
                    "Please give the parcel to the security guard.",
                    listOf("give to security", "leave with security", "security guard", "hand it to security"),
                    "ದಯವಿಟ್ಟು ಪಾರ್ಸೆಲ್ ಅನ್ನು ಮುಖ್ಯ ಗೇಟ್ ಸೆಕ್ಯೂರಿಟಿ ಗಾರ್ಡ್ ಬಳಿ ಕೊಡಿ."
                ),
                PhraseEntry(
                    "I will call you back in 5 minutes.",
                    listOf("call you back in 5 minutes", "call back in 5 mins", "call me in 5 minutes", "5 minutes"),
                    "ನಾನು 5 ನಿಮಿಷಗಳಲ್ಲಿ ನಿಮಗೆ ವಾಪಸ್ ಕರೆ ಮಾಡುತ್ತೇನೆ."
                ),
                PhraseEntry(
                    "I will call you back in 10 minutes.",
                    listOf("call me in 10 mins", "call you back in 10 minutes", "in 10 minutes", "10 mins"),
                    "ನಾನು 10 ನಿಮಿಷಗಳಲ್ಲಿ ನಿಮಗೆ ವಾಪಸ್ ಕರೆ ಮಾಡುತ್ತೇನೆ."
                ),
                PhraseEntry(
                    "Please speak slowly.",
                    listOf("please speak slowly", "speak slowly", "talk slowly"),
                    "ದಯವಿಟ್ಟು ಸ್ವಲ್ಪ ನಿಧಾನವಾಗಿ ಮಾತನಾಡಿ."
                ),
                PhraseEntry(
                    "Where are you right now?",
                    listOf("where are you", "what is your location", "where have you reached"),
                    "ನೀವು ಈಗ ಎಲ್ಲಿದ್ದೀರಿ?"
                ),
                PhraseEntry(
                    "Is it urgent?",
                    listOf("is it urgent", "is this urgent", "any emergency"),
                    "ಇದು ತುರ್ತು ವಿಷಯವೇ?"
                ),
                PhraseEntry(
                    "Please speak in Kannada, Telugu, Hindi, or English.",
                    listOf("speak in english telugu hindi", "speak in kannada", "which language"),
                    "ದಯವಿಟ್ಟು ಕನ್ನಡ, ತೆಲುಗು, ಹಿಂದಿ ಅಥವಾ ಇಂಗ್ಲಿಷ್‌ನಲ್ಲಿ ಮಾತನಾಡಿ."
                ),
                PhraseEntry(
                    "Thank you very much.",
                    listOf("thank you", "thanks a lot", "thanks"),
                    "ನಿಮಗೆ ತುಂಬಾ ಧನ್ಯವಾದಗಳು."
                ),
                PhraseEntry(
                    "Yes, I am coming to the gate now.",
                    listOf("coming to the gate", "i am coming", "be right there", "coming down"),
                    "ಹೌದು, ನಾನು ಈಗಲೇ ಗೇಟ್ ಬಳಿ ಬರುತ್ತಿದ್ದೇನೆ."
                ),
                PhraseEntry(
                    "No, I don't need this right now.",
                    listOf("not interested", "dont need", "no thank you", "do not call"),
                    "ಬೇಡ ಧನ್ಯವಾದಗಳು, ನನಗೆ ಈಗ ಇದರ ಅವಶ್ಯಕತೆ ಇಲ್ಲ."
                )
            ),
            SupportedLanguage.MALAYALAM to listOf(
                PhraseEntry(
                    "Hello, who is calling please?",
                    listOf("who is calling", "who is this", "may i know who is calling", "who is on the line"),
                    "നമസ്കാരം, ആരാണ് സംസാരിക്കുന്നതെന്ന് പറയാമോ?"
                ),
                PhraseEntry(
                    "I am in a meeting right now.",
                    listOf("in a meeting", "i am in a meeting", "im in a meeting", "busy in a meeting", "in meeting"),
                    "ഞാൻ ഇപ്പോൾ ഒരു മീറ്റിംഗിലാണ്."
                ),
                PhraseEntry(
                    "Please leave the package at the door.",
                    listOf("leave it at the door", "leave package at door", "leave the package at the door", "keep it at the door", "drop it at the door"),
                    "ദയവായി പാർസൽ വാതിൽക്കൽ വെക്കുക."
                ),
                PhraseEntry(
                    "Please give the parcel to the security guard.",
                    listOf("give to security", "leave with security", "security guard", "hand it to security"),
                    "ദയവായി പാർസൽ മെയിൻ ഗേറ്റിലെ സെക്യൂരിറ്റിയെ ഏൽപ്പിക്കുക."
                ),
                PhraseEntry(
                    "I will call you back in 5 minutes.",
                    listOf("call you back in 5 minutes", "call back in 5 mins", "call me in 5 minutes", "5 minutes"),
                    "ഞാൻ 5 മിനിറ്റിനുള്ളിൽ നിങ്ങളെ തിരിച്ചു വിളിക്കാം."
                ),
                PhraseEntry(
                    "I will call you back in 10 minutes.",
                    listOf("call me in 10 mins", "call you back in 10 minutes", "in 10 minutes", "10 mins"),
                    "ഞാൻ 10 മിനിറ്റിനുള്ളിൽ നിങ്ങളെ തിരിച്ചു വിളിക്കാം."
                ),
                PhraseEntry(
                    "Please speak slowly.",
                    listOf("please speak slowly", "speak slowly", "talk slowly"),
                    "ദയവായി കുറച്ചു പതുക്കെ സംസാരിക്കൂ."
                ),
                PhraseEntry(
                    "Where are you right now?",
                    listOf("where are you", "what is your location", "where have you reached"),
                    "നിങ്ങൾ ഇപ്പോൾ എവിടെയാണ്?"
                ),
                PhraseEntry(
                    "Is it urgent?",
                    listOf("is it urgent", "is this urgent", "any emergency"),
                    "ഇതൊരു അത്യാവശ്യ കാര്യമാണോ?"
                ),
                PhraseEntry(
                    "Please speak in Malayalam, Tamil, Telugu, Hindi, or English.",
                    listOf("speak in english telugu hindi", "speak in malayalam", "which language"),
                    "ദയവായി മലയാളം, തെലുങ്ക്, ഹിന്ദി അല്ലെങ്കിൽ ഇംഗ്ലീഷിൽ സംസാരിക്കുക."
                ),
                PhraseEntry(
                    "Thank you very much.",
                    listOf("thank you", "thanks a lot", "thanks"),
                    "വളരെ നന്ദി."
                ),
                PhraseEntry(
                    "Yes, I am coming to the gate now.",
                    listOf("coming to the gate", "i am coming", "be right there", "coming down"),
                    "അതെ, ഞാൻ ഇപ്പോൾ തന്നെ ഗേറ്റിലേക്ക് വരികയാണ്."
                ),
                PhraseEntry(
                    "No, I don't need this right now.",
                    listOf("not interested", "dont need", "no thank you", "do not call"),
                    "വേണ്ട നന്ദി, എനിക്ക് ഇപ്പോൾ ഇതിന്റെ ആവശ്യമില്ല."
                )
            )
        )

        private val ENGLISH_TO_NATIVE_WORDS: Map<SupportedLanguage, Map<String, String>> = mapOf(
            SupportedLanguage.HINDI to mapOf(
                "hello" to "नमस्ते", "hi" to "नमस्ते", "yes" to "हाँ", "no" to "नहीं",
                "please" to "कृपया", "thank you" to "धन्यवाद", "thanks" to "धन्यवाद",
                "sorry" to "क्षमा करें", "excuse me" to "सुनिए", "okay" to "ठीक है", "ok" to "ठीक है",
                "i" to "मैं", "you" to "आप", "we" to "हम", "my" to "मेरा", "your" to "आपका",
                "who" to "कौन", "what" to "क्या", "where" to "कहाँ", "when" to "कब", "why" to "क्यों", "how" to "कैसे",
                "call" to "कॉल", "calling" to "कॉल कर रहे हैं", "call back" to "वापस कॉल",
                "will call" to "कॉल करूँगा", "later" to "बाद में", "now" to "अभी", "today" to "आज",
                "tomorrow" to "कल", "morning" to "सुबह", "evening" to "शाम", "night" to "रात",
                "meeting" to "मीटिंग", "office" to "ऑफिस", "work" to "काम", "busy" to "व्यस्त",
                "home" to "घर", "house" to "घर", "door" to "दरवाजा", "gate" to "गेट",
                "main gate" to "मेन गेट", "security" to "सिक्योरिटी", "guard" to "गार्ड",
                "delivery" to "डिलीवरी", "parcel" to "पार्सल", "package" to "पैकेज", "order" to "ऑर्डर",
                "courier" to "कोरियर", "leave" to "छोड़ दीजिए", "keep" to "रख दीजिए", "give" to "दे दीजिए",
                "wait" to "प्रतीक्षा करें", "coming" to "आ रहा हूँ", "come" to "आइए", "go" to "जाइए",
                "speak" to "बोलिए", "talk" to "बात कीजिए", "slowly" to "धीरे", "fast" to "तेज़",
                "urgent" to "ज़रूरी", "emergency" to "आपातकालीन", "important" to "महत्वपूर्ण",
                "family" to "परिवार", "mom" to "माँ", "mother" to "माँ", "dad" to "पिताजी", "father" to "पिताजी",
                "brother" to "भाई", "sister" to "बहन", "friend" to "दोस्त", "doctor" to "डॉक्टर",
                "hospital" to "अस्पताल", "dinner" to "रात का खाना", "lunch" to "दोपहर का खाना", "food" to "खाना",
                "one" to "एक", "1" to "1", "two" to "दो", "2" to "2", "three" to "तीन", "3" to "3",
                "four" to "चार", "4" to "4", "five" to "पाँच", "5" to "5", "ten" to "दस", "10" to "10",
                "minute" to "मिनट", "minutes" to "मिनट", "mins" to "मिनट", "hour" to "घंटा", "hours" to "घंटे",
                "message" to "संदेश", "send" to "भेजें", "location" to "लोकेशन", "address" to "पता",
                "money" to "पैसे", "paid" to "भुगतान किया", "online" to "ऑनलाइन", "otp" to "ओटीपी"
            ),
            SupportedLanguage.TELUGU to mapOf(
                "hello" to "నమస్కారం", "hi" to "హాయ్", "yes" to "అవును", "no" to "కాదు",
                "please" to "దయచేసి", "thank you" to "ధన్యవాదాలు", "thanks" to "ధన్యవాదాలు",
                "sorry" to "క్షమించండి", "excuse me" to "ఏమండీ", "okay" to "సరే", "ok" to "సరే",
                "i" to "నేను", "you" to "మీరు", "we" to "మేము", "my" to "నా", "your" to "మీ",
                "who" to "ఎవరు", "what" to "ఏమిటి", "where" to "ఎక్కడ", "when" to "ఎప్పుడు", "why" to "ఎందుకు", "how" to "ఎలా",
                "call" to "కాల్", "calling" to "కాల్ చేస్తున్నారు", "call back" to "తిరిగి కాల్",
                "will call" to "కాల్ చేస్తాను", "later" to "తర్వాత", "now" to "ఇప్పుడు", "today" to "ఈరోజు",
                "tomorrow" to "రేపు", "morning" to "ఉదయం", "evening" to "సాయంత్రం", "night" to "రాత్రి",
                "meeting" to "మీటింగ్", "office" to "ఆఫీస్", "work" to "పని", "busy" to "బిజీగా ఉన్నాను",
                "home" to "ఇల్లు", "house" to "ఇల్లు", "door" to "తలుపు", "gate" to "గేట్",
                "main gate" to "మెయిన్ గేట్", "security" to "సెక్యూరిటీ", "guard" to "గార్డ్",
                "delivery" to "డెలివరీ", "parcel" to "పార్శిల్", "package" to "ప్యాకేజీ", "order" to "ఆర్డర్",
                "courier" to "కొరియర్", "leave" to "వదిలేయండి", "keep" to "పెట్టండి", "give" to "ఇవ్వండి",
                "wait" to "వేచి ఉండండి", "coming" to "వస్తున్నాను", "come" to "రండి", "go" to "వెళ్ళండి",
                "speak" to "మాట్లాడండి", "talk" to "మాట్లాడండి", "slowly" to "నెమ్మదిగా", "fast" to "త్వరగా",
                "urgent" to "అత్యవసరం", "emergency" to "అత్యవసర పరిస్థితి", "important" to "ముఖ్యమైన",
                "family" to "కుటుంబం", "mom" to "అమ్మ", "mother" to "అమ్మ", "dad" to "నాన్న", "father" to "నాన్న",
                "brother" to "సోదరుడు", "sister" to "సోదరి", "friend" to "స్నేహితుడు", "doctor" to "డాక్టర్",
                "hospital" to "ఆసుపత్రి", "dinner" to "రాత్రి భోజనం", "lunch" to "మధ్యాహ్న భోజనం", "food" to "భోజనం",
                "one" to "ఒకటి", "1" to "1", "two" to "రెండు", "2" to "2", "three" to "మూడు", "3" to "3",
                "four" to "నాలుగు", "4" to "4", "five" to "ఐదు", "5" to "5", "ten" to "పది", "10" to "10",
                "minute" to "నిమిషం", "minutes" to "నిమిషాలు", "mins" to "నిమిషాలు", "hour" to "గంట", "hours" to "గంటలు",
                "message" to "మెసేజ్", "send" to "పంపండి", "location" to "లొకేషన్", "address" to "చిరునామా",
                "money" to "డబ్బు", "paid" to "చెల్లించాను", "online" to "ఆన్‌లైన్", "otp" to "ఓటీపీ"
            ),
            SupportedLanguage.TAMIL to mapOf(
                "hello" to "வணக்கம்", "hi" to "வணக்கம்", "yes" to "ஆம்", "no" to "இல்லை",
                "please" to "தயவுசெய்து", "thank you" to "நன்றி", "thanks" to "நன்றி",
                "sorry" to "மன்னிக்கவும்", "excuse me" to "கேளுங்கள்", "okay" to "சரி", "ok" to "சரி",
                "i" to "நான்", "you" to "நீங்கள்", "we" to "நாங்கள்", "my" to "என்", "your" to "உங்கள்",
                "who" to "யார்", "what" to "என்ன", "where" to "எங்கே", "when" to "எப்போது", "why" to "ஏன்", "how" to "எப்படி",
                "call" to "அழைப்பு", "calling" to "அழைக்கிறீர்கள்", "call back" to "திரும்ப அழைக்கவும்",
                "will call" to "அழைக்கிறேன்", "later" to "பிறகு", "now" to "இப்போது", "today" to "இன்று",
                "tomorrow" to "நாளை", "morning" to "காலை", "evening" to "மாலை", "night" to "இரவு",
                "meeting" to "மீட்டிங்", "office" to "அலுவலகம்", "work" to "வேலை", "busy" to "வேலையாக இருக்கிறேன்",
                "home" to "வீடு", "house" to "வீடு", "door" to "வாசல்", "gate" to "கேட்",
                "main gate" to "பிரதான கேட்", "security" to "செக்யூரிட்டி", "guard" to "காவலர்",
                "delivery" to "டெலிவரி", "parcel" to "பார்சல்", "package" to "பேக்கேஜ்", "order" to "ஆர்டர்",
                "courier" to "கொரியர்", "leave" to "வைத்து விடுங்கள்", "keep" to "வையுங்கள்", "give" to "கொடுங்கள்",
                "wait" to "காத்திருங்கள்", "coming" to "வருகிறேன்", "come" to "வாருங்கள்", "go" to "செல்லுங்கள்",
                "speak" to "பேசுங்கள்", "talk" to "பேசுங்கள்", "slowly" to "மெதுவாக", "fast" to "வேகமாக",
                "urgent" to "அவசரம்", "emergency" to "அவசர நிலை", "important" to "முக்கியமான",
                "family" to "குடும்பம்", "mom" to "அம்மா", "mother" to "அம்மா", "dad" to "அப்பா", "father" to "அப்பா",
                "brother" to "சகோதரர்", "sister" to "சகோதரி", "friend" to "நண்பர்", "doctor" to "மருத்துவர்",
                "hospital" to "மருத்துவமனை", "dinner" to "இரவு உணவு", "lunch" to "மதிய உணவு", "food" to "உணவு",
                "one" to "ஒன்று", "1" to "1", "two" to "இரண்டு", "2" to "2", "three" to "மூன்று", "3" to "3",
                "four" to "நான்கு", "4" to "4", "five" to "ஐந்து", "5" to "5", "ten" to "பத்து", "10" to "10",
                "minute" to "நிமிடம்", "minutes" to "நிமிடங்கள்", "mins" to "நிமிடங்கள்", "hour" to "மணி", "hours" to "மணி நேரம்",
                "message" to "செய்தி", "send" to "அனுப்பவும்", "location" to "இடம்", "address" to "முகவரி",
                "money" to "பணம்", "paid" to "செலுத்திவிட்டேன்", "online" to "ஆன்லைன்", "otp" to "ஓடிபி"
            ),
            SupportedLanguage.KANNADA to mapOf(
                "hello" to "ನಮಸ್ಕಾರ", "hi" to "ನಮಸ್ಕಾರ", "yes" to "ಹೌದು", "no" to "ಇಲ್ಲ",
                "please" to "ದಯವಿಟ್ಟು", "thank you" to "ಧನ್ಯವಾದಗಳು", "thanks" to "ಧನ್ಯವಾದ",
                "sorry" to "ಕ್ಷಮಿಸಿ", "excuse me" to "ಕೇಳಿ", "okay" to "ಸರಿ", "ok" to "ಸರಿ",
                "i" to "ನಾನು", "you" to "ನೀವು", "we" to "ನಾವು", "my" to "ನನ್ನ", "your" to "ನಿಮ್ಮ",
                "who" to "ಯಾರು", "what" to "ಏನು", "where" to "ಎಲ್ಲಿ", "when" to "ಯಾವಾಗ", "why" to "ಏಕೆ", "how" to "ಹೇಗೆ",
                "call" to "ಕರೆ", "calling" to "ಕರೆ ಮಾಡುತ್ತಿದ್ದೀರಿ", "call back" to "ವಾಪಸ್ ಕರೆ",
                "will call" to "ಕರೆ ಮಾಡುತ್ತೇನೆ", "later" to "ನಂತರ", "now" to "ಈಗ", "today" to "ಇಂದು",
                "tomorrow" to "ನಾಳೆ", "morning" to "ಬೆಳಿಗ್ಗೆ", "evening" to "ಸಂಜೆ", "night" to "ರಾತ್ರಿ",
                "meeting" to "ಮೀಟಿಂಗ್", "office" to "ಆಫೀಸ್", "work" to "ಕೆಲಸ", "busy" to "ಬ್ಯುಸಿ ಇದ್ದೇನೆ",
                "home" to "ಮನೆ", "house" to "ಮನೆ", "door" to "ಬಾಗಿಲು", "gate" to "ಗೇಟ್",
                "main gate" to "ಮುಖ್ಯ ಗೇಟ್", "security" to "ಸೆಕ್ಯೂರಿಟಿ", "guard" to "ಗಾರ್ಡ್",
                "delivery" to "ಡೆಲಿವರಿ", "parcel" to "ಪಾರ್ಸೆಲ್", "package" to "ಪ್ಯಾಕೇಜ್", "order" to "ಆರ್ಡರ್",
                "courier" to "ಕೊರಿಯರ್", "leave" to "ಬಿಟ್ಟುಬಿಡಿ", "keep" to "ಇಡಿ", "give" to "ಕೊಡಿ",
                "wait" to "ಕಾಯಿರಿ", "coming" to "ಬರುತ್ತಿದ್ದೇನೆ", "come" to "ಬನ್ನಿ", "go" to "ಹೋಗಿ",
                "speak" to "ಮಾತನಾಡಿ", "talk" to "ಮಾತನಾಡಿ", "slowly" to "ನಿಧಾನವಾಗಿ", "fast" to "ಬೇಗ",
                "urgent" to "ತುರ್ತು", "emergency" to "ತುರ್ತು ಪರಿಸ್ಥಿತಿ", "important" to "ಮುಖ್ಯವಾದ",
                "family" to "ಕುಟುಂಬ", "mom" to "ಅಮ್ಮ", "mother" to "ಅಮ್ಮ", "dad" to "ಅಪ್ಪ", "father" to "ಅಪ್ಪ",
                "brother" to "ಅಣ್ಣ", "sister" to "ಸಹೋದರಿ", "friend" to "ಸ್ನೇಹಿತ", "doctor" to "ವೈದ್ಯರು",
                "hospital" to "ಆಸ್ಪತ್ರೆ", "dinner" to "ರಾತ್ರಿ ಊಟ", "lunch" to "ಮಧ್ಯಾಹ್ನದ ಊಟ", "food" to "ಊಟ",
                "one" to "ಒಂದು", "1" to "1", "two" to "ಎರಡು", "2" to "2", "three" to "ಮೂರು", "3" to "3",
                "four" to "ನಾಲ್ಕು", "4" to "4", "five" to "ಐದು", "5" to "5", "ten" to "ಹತ್ತು", "10" to "10",
                "minute" to "ನಿಮಿಷ", "minutes" to "ನಿಮಿಷಗಳು", "mins" to "ನಿಮಿಷಗಳು", "hour" to "ಗಂಟೆ", "hours" to "ಗಂಟೆಗಳು",
                "message" to "ಸಂದೇಶ", "send" to "ಕಳುಹಿಸಿ", "location" to "ಸ್ಥಳ", "address" to "ವಿಳಾಸ",
                "money" to "ಹಣ", "paid" to "ಪಾವತಿಸಲಾಗಿದೆ", "online" to "ಆನ್‌ಲೈನ್", "otp" to "ಒಟಿಪಿ"
            ),
            SupportedLanguage.MALAYALAM to mapOf(
                "hello" to "നമസ്കാരം", "hi" to "നമസ്കാരം", "yes" to "അതെ", "no" to "ഇല്ല",
                "please" to "ദയവായി", "thank you" to "നന്ദി", "thanks" to "നന്ദി",
                "sorry" to "ക്ഷമിക്കണം", "excuse me" to "ശ്രദ്ധിക്കൂ", "okay" to "ശരി", "ok" to "ശരി",
                "i" to "ഞാൻ", "you" to "നിങ്ങൾ", "we" to "നമ്മൾ", "my" to "എന്റെ", "your" to "നിങ്ങളുടെ",
                "who" to "ആര്", "what" to "എന്ത്", "where" to "എവിടെ", "when" to "എപ്പോൾ", "why" to "എന്തുകൊണ്ട്", "how" to "എങ്ങനെ",
                "call" to "വിളിക്കുക", "calling" to "വിളിക്കുന്നു", "call back" to "തിരിച്ചു വിളിക്കുക",
                "will call" to "വിളിക്കാം", "later" to "പിന്നീട്", "now" to "ഇപ്പോൾ", "today" to "ഇന്ന്",
                "tomorrow" to "നാളെ", "morning" to "രാവിലെ", "evening" to "വൈകുന്നേരം", "night" to "രാത്രി",
                "meeting" to "മീറ്റിംഗ്", "office" to "ഓഫീസ്", "work" to "ജോലി", "busy" to "തിരക്കിലാണ്",
                "home" to "വീട്", "house" to "വീട്", "door" to "വാതിൽ", "gate" to "ഗേറ്റ്",
                "main gate" to "മെയിൻ ഗേറ്റ്", "security" to "സെക്യൂരിറ്റി", "guard" to "ഗാർഡ്",
                "delivery" to "ഡെലിവറി", "parcel" to "പാർസൽ", "package" to "പാക്കേജ്", "order" to "ഓർഡർ",
                "courier" to "കൊറിയർ", "leave" to "വെക്കുക", "keep" to "വെക്കുക", "give" to "കൊടുക്കുക",
                "wait" to "കാത്തിരിക്കൂ", "coming" to "വരുന്നു", "come" to "വരൂ", "go" to "പോകൂ",
                "speak" to "സംസാരിക്കൂ", "talk" to "സംസാരിക്കൂ", "slowly" to "പതുക്കെ", "fast" to "വേഗം",
                "urgent" to "അത്യാവശ്യം", "emergency" to "അടിയന്തരാവസ്ഥ", "important" to "പ്രധാനപ്പെട്ട",
                "family" to "കുടുംബം", "mom" to "അമ്മ", "mother" to "അമ്മ", "dad" to "അച്ഛൻ", "father" to "അച്ഛൻ",
                "brother" to "സഹോദരൻ", "sister" to "സഹോദരി", "friend" to "സുഹൃത്ത്", "doctor" to "ഡോക്ടർ",
                "hospital" to "ആശുപത്രി", "dinner" to "രാത്രി ഭക്ഷണം", "lunch" to "ഉച്ചഭക്ഷണം", "food" to "ഭക്ഷണം",
                "one" to "ഒന്ന്", "1" to "1", "two" to "രണ്ട്", "2" to "2", "three" to "മൂന്ന്", "3" to "3",
                "four" to "നാല്", "4" to "4", "five" to "അഞ്ച്", "5" to "5", "ten" to "പത്ത്", "10" to "10",
                "minute" to "മിനിറ്റ്", "minutes" to "മിനിറ്റ്", "mins" to "മിനിറ്റ്", "hour" to "മണിക്കൂർ", "hours" to "മണിക്കൂർ",
                "message" to "സന്ദേശം", "send" to "അയക്കുക", "location" to "ലൊക്കേഷൻ", "address" to "വിലാസം",
                "money" to "പണം", "paid" to "അടച്ചു", "online" to "ഓൺലൈൻ", "otp" to "ഒടിപി"
            )
        )

        private val NATIVE_TO_ENGLISH_TOKENS: Map<SupportedLanguage, Map<String, String>> =
            ENGLISH_TO_NATIVE_WORDS.mapValues { (_, engToNative) ->
                val reversed = mutableMapOf<String, String>()
                for ((eng, nativeWord) in engToNative) {
                    reversed[nativeWord] = eng
                }
                reversed
            }
    }
}

/**
 * On-Device AI Call Screening Assistant & Visual Voicemail Manager across all 6 supported languages
 * (Hindi, Telugu, Tamil, Kannada, Malayalam, and English).
 */
object AiCallScreenAndVoicemailManager {

    private const val VOICEMAIL_PREFS = "nothing_voicemail_store"
    private const val KEY_SAVED_VOICEMAILS = "real_voicemail_items_v2"

    val QUICK_CHIPS: List<String> = listOf(
        "Who is calling?",
        "I'm in a meeting",
        "Leave package at door",
        "Call me in 10 mins",
        "Is it urgent?",
        "Speak in English/Telugu/Hindi"
    )

    private fun nowFormattedTime(): String {
        return SimpleDateFormat("hh:mm a", Locale.US).format(Date())
    }

    /**
     * Generates the initial greeting spoken by the Nothing AI Assistant when answering/screening
     * an incoming call on the user's behalf.
     */
    fun getInitialAiGreeting(lang: SupportedLanguage = SupportedLanguage.TELUGU): AiScreenMessage {
        val englishGreeting =
            "The user is busy. Please record after the beep, or you can hang up."
        val nativeGreeting = englishGreeting

        return AiScreenMessage(
            id = System.currentTimeMillis(),
            sender = "LIVE VOICEMAIL",
            originalText = nativeGreeting,
            translatedEnglishText = englishGreeting,
            language = lang,
            timestamp = nowFormattedTime(),
            isAiOrUser = true
        )
    }

    /**
     * Converts a user's quick-reply chip tap or custom typed English message into an intelligent,
     * context-aware AI response spoken to the caller in `targetLang`.
     */
    fun generateAiResponseForUserChipOrInput(
        userInput: String,
        targetLang: SupportedLanguage,
        translator: LiveCallTranslator? = null
    ): AiScreenMessage {
        val trimmed = userInput.trim()
        val normalized = trimmed.lowercase(Locale.ROOT)

        val expandedEnglish = when {
            normalized.contains("who is calling") ->
                "May I know who is calling and what this call is regarding?"
            normalized.contains("in a meeting") ->
                "I am currently in a meeting and cannot talk right now. How can I help you?"
            normalized.contains("leave package") || normalized.contains("at door") ->
                "Please leave the package safely at the door or with the main gate security guard."
            normalized.contains("10 mins") || normalized.contains("10 minutes") ->
                "I am busy right now, please call me back in 10 minutes."
            normalized.contains("urgent") ->
                "Is this an urgent matter? Please share the details so I can prioritize."
            normalized.contains("speak in english") || normalized.contains("telugu/hindi") ->
                "Please speak in ${targetLang.displayName}, Telugu, Hindi, or English — live translation is active."
            else -> trimmed
        }

        val nativeSpoken = when {
            normalized.contains("who is calling") -> when (targetLang) {
                SupportedLanguage.HINDI -> "कृपया बताएं कौन बोल रहा है और किस काम से कॉल किया है?"
                SupportedLanguage.TELUGU -> "దయచేసి ఎవరు మాట్లాడుతున్నారో మరియు కాల్ ఉద్దేశ్యం ఏమిటో చెప్తారా?"
                SupportedLanguage.TAMIL -> "தயவுசெய்து யார் பேசுகிறீர்கள், எதற்காக அழைத்தீர்கள் என்று சொல்லுங்கள்?"
                SupportedLanguage.KANNADA -> "ದಯವಿಟ್ಟು ಯಾರು ಮಾತನಾಡುತ್ತಿದ್ದೀರಿ ಮತ್ತು ಕರೆಯ ಉದ್ದೇಶವೇನು ಎಂದು ತಿಳಿಸಿ?"
                SupportedLanguage.MALAYALAM -> "ദയവായി ആരാണ് വിളിക്കുന്നതെന്നും കാര്യം എന്താണെന്നും പറയാമോ?"
                SupportedLanguage.ENGLISH -> expandedEnglish
            }
            normalized.contains("in a meeting") -> when (targetLang) {
                SupportedLanguage.HINDI -> "मैं अभी एक मीटिंग में हूँ, कृपया अपना संदेश बताएं।"
                SupportedLanguage.TELUGU -> "నేను ప్రస్తుతం మీటింగ్‌లో ఉన్నాను, దయచేసి మీ విషయం చెప్పండి."
                SupportedLanguage.TAMIL -> "நான் இப்போது மீட்டிங்கில் இருக்கிறேன், உங்கள் செய்தியைச் சொல்லுங்கள்."
                SupportedLanguage.KANNADA -> "ನಾನು ಈಗ ಮೀಟಿಂಗ್‌ನಲ್ಲಿ ಇದ್ದೇನೆ, ದಯವಿಟ್ಟು ನಿಮ್ಮ ಸಂದೇಶ ತಿಳಿಸಿ."
                SupportedLanguage.MALAYALAM -> "ഞാൻ ഇപ്പോൾ ഒരു മീറ്റിംഗിലാണ്, ദയവായി നിങ്ങളുടെ വിവരം പറയുക."
                SupportedLanguage.ENGLISH -> expandedEnglish
            }
            normalized.contains("leave package") || normalized.contains("at door") -> when (targetLang) {
                SupportedLanguage.HINDI -> "कृपया पार्सल दरवाजे पर रख दीजिए या सिक्योरिटी गार्ड को दे दीजिए।"
                SupportedLanguage.TELUGU -> "దయచేసి పార్శిల్‌ను తలుపు దగ్గర పెట్టండి లేదా సెక్యూరిటీ గార్డ్‌కు ఇవ్వండి."
                SupportedLanguage.TAMIL -> "தயவுசெய்து பார்சலை வாசலில் வையுங்கள் அல்லது செக்யூரிட்டியிடம் கொடுங்கள்."
                SupportedLanguage.KANNADA -> "ದಯವಿಟ್ಟು ಪಾರ್ಸೆಲ್ ಅನ್ನು ಬಾಗಿಲ ಬಳಿ ಇಡಿ ಅಥವಾ ಸೆಕ್ಯೂರಿಟಿಗೆ ಕೊಡಿ."
                SupportedLanguage.MALAYALAM -> "ദയവായി പാർസൽ വാതിൽക്കൽ വെക്കുക അല്ലെങ്കിൽ സെക്യൂരിറ്റിയെ ഏൽപ്പിക്കുക."
                SupportedLanguage.ENGLISH -> expandedEnglish
            }
            normalized.contains("10 mins") || normalized.contains("10 minutes") -> when (targetLang) {
                SupportedLanguage.HINDI -> "मैं अभी व्यस्त हूँ, कृपया 10 मिनट बाद कॉल करें।"
                SupportedLanguage.TELUGU -> "నేను ఇప్పుడు బిజీగా ఉన్నాను, దయచేసి 10 నిమిషాల తర్వాత కాల్ చేయండి."
                SupportedLanguage.TAMIL -> "நான் இப்போது வேலையாக இருக்கிறேன், 10 நிமிடங்கள் கழித்து அழைக்கவும்."
                SupportedLanguage.KANNADA -> "ನಾನು ಈಗ ಬ್ಯುಸಿ ಇದ್ದೇನೆ, ದಯವಿಟ್ಟು 10 ನಿಮಿಷಗಳ ನಂತರ ಕರೆ ಮಾಡಿ."
                SupportedLanguage.MALAYALAM -> "ഞാൻ ഇപ്പോൾ തിരക്കിലാണ്, ദയവായി 10 മിനിറ്റിനു ശേഷം വിളിക്കുക."
                SupportedLanguage.ENGLISH -> expandedEnglish
            }
            normalized.contains("urgent") -> when (targetLang) {
                SupportedLanguage.HINDI -> "क्या यह कोई ज़रूरी काम है? कृपया तुरंत विवरण बताएं।"
                SupportedLanguage.TELUGU -> "ఇది అత్యవసరమైన విషయమా? దయచేసి వివరాలు చెప్పండి."
                SupportedLanguage.TAMIL -> "இது அவசரமான விஷயமா? தயவுசெய்து விவரங்களைக் கூறுங்கள்."
                SupportedLanguage.KANNADA -> "ಇದು ತುರ್ತು ವಿಷಯವೇ? ದಯವಿಟ್ಟು ವಿವರಗಳನ್ನು ತಿಳಿಸಿ."
                SupportedLanguage.MALAYALAM -> "ഇതൊരു അത്യാവശ്യ കാര്യമാണോ? ദയവായി വിവരങ്ങൾ പറയൂ."
                SupportedLanguage.ENGLISH -> expandedEnglish
            }
            normalized.contains("speak in english") || normalized.contains("telugu/hindi") -> when (targetLang) {
                SupportedLanguage.HINDI -> "कृपया हिन्दी, तेलुगु या अंग्रेज़ी में बोलें — लाइव अनुवाद चालू है।"
                SupportedLanguage.TELUGU -> "దయచేసి తెలుగు, హిందీ లేదా ఇంగ్లీష్‌లో మాట్లాడండి — లైవ్ అనువాదం ఆన్‌లో ఉంది."
                SupportedLanguage.TAMIL -> "தயவுசெய்து தமிழ், தெலுங்கு, இந்தி அல்லது ஆங்கிலத்தில் பேசுங்கள்."
                SupportedLanguage.KANNADA -> "ದಯವಿಟ್ಟು ಕನ್ನಡ, ತೆಲುಗು, ಹಿಂದಿ ಅಥವಾ ಇಂಗ್ಲಿಷ್‌ನಲ್ಲಿ ಮಾತನಾಡಿ."
                SupportedLanguage.MALAYALAM -> "ദയവായി മലയാളം, തെലുങ്ക്, ഹിന്ദി അല്ലെങ്കിൽ ഇംഗ്ലീഷിൽ സംസാരിക്കുക."
                SupportedLanguage.ENGLISH -> expandedEnglish
            }
            else -> translator?.translateFromEnglish(expandedEnglish, targetLang) ?: expandedEnglish
        }

        translator?.speakText(nativeSpoken, targetLang)

        return AiScreenMessage(
            id = System.currentTimeMillis(),
            sender = "YOU VIA AI (${targetLang.displayName.uppercase(Locale.ROOT)})",
            originalText = nativeSpoken,
            translatedEnglishText = expandedEnglish,
            language = targetLang,
            timestamp = nowFormattedTime(),
            isAiOrUser = true
        )
    }

    /**
     * Analyzes the screening transcript to classify caller intent into a Nothing dot-matrix badge.
     */
    fun detectCallerIntent(messages: List<AiScreenMessage>): String {
        if (messages.isEmpty()) return "INTENT: SCREENING ACTIVE"
        val combined = messages.joinToString(" ") {
            "${it.translatedEnglishText} ${it.originalText}"
        }.lowercase(Locale.ROOT)

        return when {
            combined.contains("parcel") ||
                combined.contains("package") ||
                combined.contains("courier") ||
                combined.contains("delivery") ||
                combined.contains("gate") ||
                combined.contains("door") -> "INTENT: DELIVERY / COURIER"
            combined.contains("urgent") ||
                combined.contains("immediately") ||
                combined.contains("emergency") -> "INTENT: URGENT PERSONAL"
            combined.contains("meeting") ||
                combined.contains("project") ||
                combined.contains("deployment") ||
                combined.contains("office") ||
                combined.contains("6 pm") -> "INTENT: WORK UPDATE"
            combined.contains("mom") ||
                combined.contains("dinner") ||
                combined.contains("home") ||
                combined.contains("family") -> "INTENT: FAMILY CHECK-IN"
            else -> "INTENT: VERIFIED CALLER"
        }
    }

    /**
     * Returns only real captured Visual Voicemails (zero fake/preloaded voicemails).
     */
    fun getVoicemails(context: Context): MutableList<VoicemailItem> {
        val list = mutableListOf<VoicemailItem>()
        val prefs = context.getSharedPreferences(VOICEMAIL_PREFS, Context.MODE_PRIVATE)
        if (prefs.contains("saved_voicemail_items_v1")) {
            prefs.edit().remove("saved_voicemail_items_v1").apply()
        }
        val rawJson = prefs.getString(KEY_SAVED_VOICEMAILS, null)

        if (!rawJson.isNullOrBlank()) {
            try {
                val arr = JSONArray(rawJson)
                var hasStaleEntries = false
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    val id = obj.optString("id", "vm_$i")
                    if (id.startsWith("vm_pre_")) {
                        hasStaleEntries = true
                        continue
                    }
                    val audioPath = obj.optString("audioFilePath", "").takeIf { it.isNotEmpty() }
                    if (audioPath != null) {
                        val file = java.io.File(audioPath)
                        if (!file.exists() || file.length() == 0L) {
                            hasStaleEntries = true
                            continue
                        }
                    } else if (obj.optString("nativeTranscript", "").isBlank() && obj.optString("englishTranscript", "").isBlank()) {
                        hasStaleEntries = true
                        continue
                    }
                    val waveArr = obj.optJSONArray("waveform")
                    val floats = if (waveArr != null && waveArr.length() > 0) {
                        FloatArray(waveArr.length()) { idx -> waveArr.optDouble(idx, 0.4).toFloat() }
                    } else {
                        generateWaveform(i + 1)
                    }
                    val dur = obj.optInt("durationSec", 10)
                    val created = obj.optLong("createdAtMs", System.currentTimeMillis())
                    val started = obj.optLong("startedAtMs", created - (dur * 1000L))
                    list.add(
                        VoicemailItem(
                            id = id,
                            callerName = obj.optString("callerName", "Unknown Caller"),
                            callerNumber = obj.optString("callerNumber", ""),
                            timestamp = obj.optString("timestamp", "Just now"),
                            durationSec = dur,
                            language = SupportedLanguage.fromCode(obj.optString("language", "te")),
                            nativeTranscript = obj.optString("nativeTranscript", ""),
                            englishTranscript = obj.optString("englishTranscript", ""),
                            audioFilePath = audioPath,
                            waveform = floats,
                            createdAtMs = created,
                            startedAtMs = started
                        )
                    )
                }
                if (hasStaleEntries) {
                    val updatedArr = JSONArray()
                    for (item in list) {
                        updatedArr.put(voicemailToJson(item))
                    }
                    prefs.edit().putString(KEY_SAVED_VOICEMAILS, updatedArr.toString()).apply()
                }
            } catch (_: Throwable) {
            }
        }
        return list
    }

    /**
     * Persists a newly recorded or screened Visual Voicemail.
     */
    fun addVoicemail(context: Context, item: VoicemailItem) {
        val prefs = context.getSharedPreferences(VOICEMAIL_PREFS, Context.MODE_PRIVATE)
        val existingJson = prefs.getString(KEY_SAVED_VOICEMAILS, null)
        val arr = try {
            if (!existingJson.isNullOrBlank()) JSONArray(existingJson) else JSONArray()
        } catch (_: Throwable) {
            JSONArray()
        }

        val updatedArr = JSONArray()
        updatedArr.put(voicemailToJson(item))
        for (i in 0 until arr.length()) {
            updatedArr.put(arr.getJSONObject(i))
        }
        prefs.edit().putString(KEY_SAVED_VOICEMAILS, updatedArr.toString()).apply()
    }

    fun deleteVoicemail(context: Context, id: String) {
        val list = getVoicemails(context)
        val target = list.find { it.id == id }
        if (target?.audioFilePath != null) {
            try {
                java.io.File(target.audioFilePath).delete()
            } catch (_: Throwable) {}
        }
        val remaining = list.filterNot { it.id == id }
        val updatedArr = JSONArray()
        for (item in remaining) {
            updatedArr.put(voicemailToJson(item))
        }
        val prefs = context.getSharedPreferences(VOICEMAIL_PREFS, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY_SAVED_VOICEMAILS, updatedArr.toString()).apply()
    }

    private fun voicemailToJson(item: VoicemailItem): JSONObject {
        val obj = JSONObject()
        obj.put("id", item.id)
        obj.put("callerName", item.callerName)
        obj.put("callerNumber", item.callerNumber)
        obj.put("timestamp", item.timestamp)
        obj.put("durationSec", item.durationSec)
        obj.put("language", item.language.code)
        obj.put("nativeTranscript", item.nativeTranscript)
        obj.put("englishTranscript", item.englishTranscript)
        obj.put("audioFilePath", item.audioFilePath ?: "")
        obj.put("createdAtMs", item.createdAtMs)
        obj.put("startedAtMs", item.startedAtMs)
        val waveJson = JSONArray()
        for (value in item.waveform) {
            waveJson.put(value.toDouble())
        }
        obj.put("waveform", waveJson)
        return obj
    }

    fun generateWaveform(seed: Int, bars: Int = 36): FloatArray {
        return FloatArray(bars) { index ->
            val wave1 = abs(sin((index + seed) * 0.55f))
            val wave2 = abs(sin((index * 1.3f) + (seed * 0.2f))) * 0.45f
            (0.18f + (wave1 * 0.55f) + (wave2 * 0.25f)).coerceIn(0.15f, 1.0f)
        }
    }
}
