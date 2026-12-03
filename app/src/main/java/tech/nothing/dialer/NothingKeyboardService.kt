package tech.nothing.dialer

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.inputmethodservice.InputMethodService
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Telephony
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import java.util.Locale
import kotlin.math.abs

/**
 * Nothing OEM Keyboard Service (InputMethodService).
 * Replicates the clean layout, dimensions, and interactions of Google Keyboard (Gboard):
 *  1. Completely stripped of "Share Gboard" prompts, promotions, and third-party bloat.
 *  2. Full Nothing OS styling: OLED Pitch Black (#000000), elevated dark keycaps (#18181C),
 *     Nothing Red accents (#E53935), crisp Nothing typography & optional 5x7 Dot-Matrix font on keys!
 *  3. Tightly coupled with Comm Messages: Auto-detects incoming SMS verification OTPs and surfaces
 *     a glowing one-tap [ 🔑 123456 · Fill OTP ] chip in the candidate bar for instant auto-filling!
 *  4. Full QWERTY, ?123 Symbols, =\\< Extended Symbols, and dedicated 3x4 Numpad/PIN layout.
 *  5. Haptic feedback, spacebar cursor trackpad gliding, voice dictation, and clipboard suggestions.
 */
class NothingKeyboardService : InputMethodService() {

    companion object {
        const val MODE_QWERTY = 0
        const val MODE_SYMBOLS = 1
        const val MODE_MORE_SYMBOLS = 2
        const val MODE_NUMPAD = 3

        const val SHIFT_OFF = 0
        const val SHIFT_ON = 1
        const val SHIFT_LOCKED = 2
    }

    private var currentMode = MODE_QWERTY
    private var shiftState = SHIFT_OFF
    private var lastShiftPressMs = 0L

    private var isDotMatrixFontOnKeys = false
    private var isVoiceListening = false

    private val mainHandler = Handler(Looper.getMainLooper())
    private val smsCacheListener: () -> Unit = {
        mainHandler.post {
            updateCandidateBar()
        }
    }
    private var vibrator: Vibrator? = null
    private var speechRecognizer: SpeechRecognizer? = null

    // Root UI container
    private var rootKeyboardContainer: LinearLayout? = null
    private var candidateBarLayout: LinearLayout? = null
    private var candidateChipsContainer: LinearLayout? = null
    private var keyboardKeysLayout: LinearLayout? = null

    // Active OTP chip state
    private var displayedOtpCode: String? = null
    private var consumedOtpCode: String? = null

    // Spacebar glide cursor tracking
    private var spacebarStartX = 0f
    private var isSpaceGliding = false

    // Backspace auto-repeat runnable
    private var isBackspaceHeld = false
    private val backspaceRepeatRunnable = object : Runnable {
        override fun run() {
            if (isBackspaceHeld) {
                performBackspace()
                vibrateTick(false)
                mainHandler.postDelayed(this, 50L)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
            vm?.defaultVibrator ?: (getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator)
        } else {
            @Suppress("DEPRECATION")
            getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }

        // Listen for new incoming SMS / OTP arrivals from Comm Messages
        CommSmsCache.addListener(smsCacheListener)
    }

    override fun onDestroy() {
        super.onDestroy()
        CommSmsCache.removeListener(smsCacheListener)
        try { speechRecognizer?.destroy() } catch (_: Throwable) {}
        speechRecognizer = null
    }

    override fun onCreateInputView(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(NothingColors.BG_BLACK)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        rootKeyboardContainer = root

        // 1. Build Top Candidate & Suggestion Bar (44dp)
        buildCandidateBar(root)

        // 2. Build Keyboard Keys Container (~230dp)
        val keysBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(NothingColors.BG_BLACK)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            setPadding(dp(3), dp(2), dp(3), dp(6))
        }
        keyboardKeysLayout = keysBox
        root.addView(keysBox)

        rebuildKeys()
        updateCandidateBar()

        return root
    }

    override fun onStartInputView(info: EditorInfo?, restarting: Boolean) {
        super.onStartInputView(info, restarting)

        // Check if field specifically requests numeric / phone input
        if (info != null) {
            val inputType = info.inputType
            val klass = inputType and InputType.TYPE_MASK_CLASS
            if (klass == InputType.TYPE_CLASS_NUMBER || klass == InputType.TYPE_CLASS_PHONE) {
                currentMode = MODE_NUMPAD
            } else if (currentMode == MODE_NUMPAD) {
                currentMode = MODE_QWERTY
            }

            // Auto-capitalization detection for initial sentence start
            val flags = inputType and InputType.TYPE_MASK_FLAGS
            if ((flags and InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS) != 0) {
                shiftState = SHIFT_LOCKED
            } else if ((flags and (InputType.TYPE_TEXT_FLAG_CAP_WORDS or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES)) != 0) {
                shiftState = SHIFT_ON
            } else {
                shiftState = SHIFT_OFF
            }
        }

        // Refresh OTPs from CommSmsCache or recent SMS query
        checkAndHydrateLatestOtp()

        rebuildKeys()
        updateCandidateBar()
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        super.onFinishInputView(finishingInput)
        stopVoiceDictation()
        isBackspaceHeld = false
        mainHandler.removeCallbacks(backspaceRepeatRunnable)
    }

    // ========================================================================
    // CANDIDATE & SUGGESTION BAR (OTP CHIPS, CLIPBOARD & VOICE DICTATION)
    // ========================================================================

    private fun buildCandidateBar(parent: ViewGroup) {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(0xFF0A0A0C.toInt())
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(44)
            )
            setPadding(dp(8), 0, dp(8), 0)
        }
        candidateBarLayout = bar

        // Left: Dot-Matrix Font Toggle / Quick Tools Pill
        val btnTools = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(32), dp(32)).apply {
                marginEnd = dp(6)
            }
            background = createPillDrawable(0xFF1E1E22.toInt(), 0xFF303036.toInt(), dp(16))
            val label = TextView(this@NothingKeyboardService).apply {
                text = if (isDotMatrixFontOnKeys) "::" else "Aa"
                setTextColor(NothingColors.TEXT_PRIMARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = Typeface.MONOSPACE
                gravity = Gravity.CENTER
            }
            addView(label, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
            setOnClickListener {
                vibrateTick(true)
                isDotMatrixFontOnKeys = !isDotMatrixFontOnKeys
                label.text = if (isDotMatrixFontOnKeys) "::" else "Aa"
                rebuildKeys()
            }
        }
        bar.addView(btnTools)

        // Middle: Horizontal Scrollable Chips Bar
        val chipScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
        }
        val chipsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        candidateChipsContainer = chipsRow
        chipScroll.addView(chipsRow)
        bar.addView(chipScroll)

        // Right: Voice Dictation Button (Microphone)
        val btnVoice = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(34), dp(34)).apply {
                marginStart = dp(6)
            }
            background = createPillDrawable(0xFF1E1E22.toInt(), 0xFF303036.toInt(), dp(17))
            val micTv = TextView(this@NothingKeyboardService).apply {
                text = "🎤"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                gravity = Gravity.CENTER
            }
            addView(micTv, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
            setOnClickListener {
                vibrateTick(true)
                toggleVoiceDictation()
            }
        }
        bar.addView(btnVoice)

        parent.addView(bar)
    }

    private fun updateCandidateBar() {
        val container = candidateChipsContainer ?: return
        container.removeAllViews()

        // 1. TIGHT COUPLING WITH MESSAGES: Active OTP Chip
        val latestOtp = getEffectiveRecentOtp()
        if (!latestOtp.isNullOrBlank() && latestOtp != consumedOtpCode) {
            displayedOtpCode = latestOtp
            val otpPill = createChipView(
                icon = "🔑",
                text = "$latestOtp · Tap to fill OTP",
                bgColor = 0xFF2A1214.toInt(),
                borderColor = NothingColors.NOTHING_RED,
                textColor = 0xFFFFFFFF.toInt()
            ) {
                vibrateTick(true)
                commitOtpText(latestOtp)
                consumedOtpCode = latestOtp
                updateCandidateBar()
            }
            container.addView(otpPill)
        }

        // 2. Clipboard Paste Chip
        val clipText = getRecentClipboardSnippet()
        if (!clipText.isNullOrBlank() && clipText != latestOtp) {
            val preview = if (clipText.length > 18) clipText.take(16) + "…" else clipText
            val clipPill = createChipView(
                icon = "📋",
                text = "Paste \"$preview\"",
                bgColor = 0xFF18181C.toInt(),
                borderColor = 0xFF2E2E36.toInt(),
                textColor = NothingColors.TEXT_PRIMARY
            ) {
                vibrateTick(true)
                currentInputConnection?.commitText(clipText, 1)
            }
            container.addView(clipPill)
        }

        // 3. Quick Punctuation & Predictive Chips
        val sampleWords = listOf("the", "I", "to", "you", "and", "is", "for", "in", "it")
        for (w in sampleWords) {
            val wordPill = createChipView(
                icon = null,
                text = w,
                bgColor = 0xFF141418.toInt(),
                borderColor = 0xFF24242A.toInt(),
                textColor = NothingColors.TEXT_SECONDARY
            ) {
                vibrateTick(false)
                currentInputConnection?.commitText("$w ", 1)
            }
            container.addView(wordPill)
        }
    }

    private fun createChipView(
        icon: String?,
        text: String,
        bgColor: Int,
        borderColor: Int,
        textColor: Int,
        onClick: () -> Unit
    ): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = createPillDrawable(bgColor, borderColor, dp(14))
            setPadding(dp(10), dp(4), dp(10), dp(4))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                dp(28)
            ).apply {
                marginEnd = dp(8)
            }

            if (icon != null) {
                val iconTv = TextView(this@NothingKeyboardService).apply {
                    this.text = icon
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { marginEnd = dp(5) }
                }
                addView(iconTv)
            }

            val labelTv = TextView(this@NothingKeyboardService).apply {
                this.text = text
                setTextColor(textColor)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = Typeface.DEFAULT_BOLD
                includeFontPadding = false
            }
            addView(labelTv)

            setOnClickListener { onClick() }
        }
    }

    private fun commitOtpText(otp: String) {
        val ic = currentInputConnection ?: return
        ic.commitText(otp, 1)
    }

    private fun getEffectiveRecentOtp(): String? {
        val cacheOtp = CommSmsCache.getRecentOtpForAutofill()
        if (!cacheOtp.isNullOrBlank()) return cacheOtp

        // Offload fallback query to background thread so keyboard opening NEVER hitches or drops frames
        java.util.concurrent.Executors.newSingleThreadExecutor().execute {
            try {
                val cutoff = System.currentTimeMillis() - (15 * 60 * 1000L)
                contentResolver.query(
                    Telephony.Sms.CONTENT_URI,
                    arrayOf(Telephony.Sms.BODY, Telephony.Sms.DATE),
                    "${Telephony.Sms.DATE} >= ?",
                    arrayOf(cutoff.toString()),
                    "${Telephony.Sms.DATE} DESC LIMIT 5"
                )?.use { cursor ->
                    val bodyIdx = cursor.getColumnIndex(Telephony.Sms.BODY)
                    while (cursor.moveToNext()) {
                        val body = cursor.getString(bodyIdx).orEmpty()
                        val code = OtpDetector.extractOtp(body)
                        if (code != null) {
                            CommSmsCache.recordIncomingOtp(applicationContext, code)
                            mainHandler.post { updateCandidateBar() }
                            return@use
                        }
                    }
                }
            } catch (_: Throwable) {}
        }
        return null
    }

    private fun checkAndHydrateLatestOtp() {
        val otp = getEffectiveRecentOtp()
        if (!otp.isNullOrBlank() && otp != consumedOtpCode) {
            displayedOtpCode = otp
        }
    }

    private fun getRecentClipboardSnippet(): String? {
        return try {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return null
            val clip = cm.primaryClip
            if (clip != null && clip.itemCount > 0) {
                val text = clip.getItemAt(0)?.coerceToText(this)?.toString()?.trim()
                if (!text.isNullOrBlank() && text.length <= 120 && !text.contains("\n")) {
                    text
                } else null
            } else null
        } catch (_: Throwable) {
            null
        }
    }

    // ========================================================================
    // VOICE DICTATION ENGINE (ON-DEVICE SPEECHRECOGNIZER)
    // ========================================================================

    private fun toggleVoiceDictation() {
        if (isVoiceListening) {
            stopVoiceDictation()
        } else {
            startVoiceDictation()
        }
    }

    private fun startVoiceDictation() {
        if (!SpeechRecognizer.isRecognitionAvailable(this)) return
        if (androidx.core.content.ContextCompat.checkSelfPermission(
                this,
                android.Manifest.permission.RECORD_AUDIO
            ) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            return
        }
        stopVoiceDictation()
        try {
            val recognizer = SpeechRecognizer.createSpeechRecognizer(this)
            speechRecognizer = recognizer
            isVoiceListening = true
            recognizer.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {}
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() { isVoiceListening = false }
                override fun onError(error: Int) { isVoiceListening = false }
                override fun onResults(results: Bundle?) {
                    isVoiceListening = false
                    val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
                    if (!text.isNullOrBlank()) {
                        currentInputConnection?.commitText("$text ", 1)
                        vibrateTick(true)
                    }
                }
                override fun onPartialResults(partialResults: Bundle?) {}
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })

            val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-IN")
            }
            recognizer.startListening(intent)
        } catch (_: Throwable) {
            isVoiceListening = false
        }
    }

    private fun stopVoiceDictation() {
        isVoiceListening = false
        try { speechRecognizer?.stopListening() } catch (_: Throwable) {}
        try { speechRecognizer?.destroy() } catch (_: Throwable) {}
        speechRecognizer = null
    }

    // ========================================================================
    // KEYBOARD KEYS LAYOUT & RENDERING (REVERSED GBOARD WITH NOTHING THEME)
    // ========================================================================

    private fun rebuildKeys() {
        val keysBox = keyboardKeysLayout ?: return
        keysBox.removeAllViews()

        when (currentMode) {
            MODE_QWERTY -> buildQwertyKeys(keysBox)
            MODE_SYMBOLS -> buildSymbolsKeys(keysBox, isMore = false)
            MODE_MORE_SYMBOLS -> buildSymbolsKeys(keysBox, isMore = true)
            MODE_NUMPAD -> buildNumpadKeys(keysBox)
        }
    }

    /**
     * Builds the standard 4-row QWERTY keyboard matching Gboard's geometry.
     */
    private fun buildQwertyKeys(parent: LinearLayout) {
        val isCaps = shiftState != SHIFT_OFF

        // Row 1: q w e r t y u i o p (with numbers 1-0 secondary badges)
        val row1Letters = listOf("q", "w", "e", "r", "t", "y", "u", "i", "o", "p")
        val row1Digits = listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "0")
        val r1 = createRowLayout()
        for (i in row1Letters.indices) {
            val char = if (isCaps) row1Letters[i].uppercase(Locale.ROOT) else row1Letters[i]
            r1.addView(createStandardKey(char, row1Digits[i], weight = 1.0f))
        }
        parent.addView(r1)

        // Row 2: a s d f g h j k l (with 5% horizontal margin indentation)
        val row2Letters = listOf("a", "s", "d", "f", "g", "h", "j", "k", "l")
        val row2Symbols = listOf("@", "#", "$", "%", "&", "-", "+", "(", ")")
        val r2 = createRowLayout().apply {
            setPadding(dp(16), 0, dp(16), 0)
        }
        for (i in row2Letters.indices) {
            val char = if (isCaps) row2Letters[i].uppercase(Locale.ROOT) else row2Letters[i]
            r2.addView(createStandardKey(char, row2Symbols[i], weight = 1.0f))
        }
        parent.addView(r2)

        // Row 3: Shift (⇧), z x c v b n m, Backspace (⌫)
        val row3Letters = listOf("z", "x", "c", "v", "b", "n", "m")
        val r3 = createRowLayout()

        // Shift Key (1.5x width)
        val shiftKey = createShiftKey(weight = 1.45f)
        r3.addView(shiftKey)

        for (ch in row3Letters) {
            val char = if (isCaps) ch.uppercase(Locale.ROOT) else ch
            r3.addView(createStandardKey(char, null, weight = 1.0f))
        }

        // Backspace Key (1.5x width)
        val backspaceKey = createBackspaceKey(weight = 1.45f)
        r3.addView(backspaceKey)
        parent.addView(r3)

        // Row 4: ?123, comma, Spacebar, period, Enter
        val r4 = createRowLayout()

        // ?123 Switch key
        val btnSymbols = createSpecialFunctionKey("?123", weight = 1.45f) {
            currentMode = MODE_SYMBOLS
            rebuildKeys()
        }
        r4.addView(btnSymbols)

        // Comma key
        r4.addView(createStandardKey(",", null, weight = 1.0f))

        // Spacebar key (~4.6x width with "English" label and glide cursor movement)
        r4.addView(createSpacebarKey(weight = 4.6f))

        // Period key
        r4.addView(createStandardKey(".", null, weight = 1.0f))

        // Enter Action key
        r4.addView(createEnterKey(weight = 1.45f))
        parent.addView(r4)
    }

    /**
     * Builds the Numbers & Symbols (?123) and More Symbols (=\<) keyboard.
     */
    private fun buildSymbolsKeys(parent: LinearLayout, isMore: Boolean) {
        if (!isMore) {
            // Mode 1: Standard Symbols (?123)
            val r1 = createRowLayout()
            val row1 = listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "0")
            for (ch in row1) r1.addView(createStandardKey(ch, null, 1.0f))
            parent.addView(r1)

            val r2 = createRowLayout()
            val row2 = listOf("@", "#", "₹", "$", "%", "&", "-", "+", "(", ")")
            for (ch in row2) r2.addView(createStandardKey(ch, null, 1.0f))
            parent.addView(r2)

            val r3 = createRowLayout()
            r3.addView(createSpecialFunctionKey("=\\<", 1.45f) {
                currentMode = MODE_MORE_SYMBOLS
                rebuildKeys()
            })
            val row3 = listOf("*", "\"", "'", ":", ";", "!", "?")
            for (ch in row3) r3.addView(createStandardKey(ch, null, 1.0f))
            r3.addView(createBackspaceKey(1.45f))
            parent.addView(r3)
        } else {
            // Mode 2: More Symbols (=\<)
            val r1 = createRowLayout()
            val row1 = listOf("~", "`", "|", "^", "=", "_", "<", ">", "{", "}")
            for (ch in row1) r1.addView(createStandardKey(ch, null, 1.0f))
            parent.addView(r1)

            val r2 = createRowLayout()
            val row2 = listOf("[", "]", "€", "£", "¥", "¢", "°", "§", "©", "®")
            for (ch in row2) r2.addView(createStandardKey(ch, null, 1.0f))
            parent.addView(r2)

            val r3 = createRowLayout()
            r3.addView(createSpecialFunctionKey("?123", 1.45f) {
                currentMode = MODE_SYMBOLS
                rebuildKeys()
            })
            val row3 = listOf("·", "¿", "¡", "«", "»", "/", "\\")
            for (ch in row3) r3.addView(createStandardKey(ch, null, 1.0f))
            r3.addView(createBackspaceKey(1.45f))
            parent.addView(r3)
        }

        // Bottom Row: ABC, comma, Space, period, Enter
        val r4 = createRowLayout()
        r4.addView(createSpecialFunctionKey("ABC", 1.45f) {
            currentMode = MODE_QWERTY
            rebuildKeys()
        })
        r4.addView(createStandardKey(",", null, 1.0f))
        r4.addView(createSpacebarKey(4.6f))
        r4.addView(createStandardKey(".", null, 1.0f))
        r4.addView(createEnterKey(1.45f))
        parent.addView(r4)
    }

    /**
     * Builds the dedicated Numpad / PIN / Phone keypad.
     */
    private fun buildNumpadKeys(parent: LinearLayout) {
        val rows = listOf(
            listOf("1", "2", "3"),
            listOf("4", "5", "6"),
            listOf("7", "8", "9"),
            listOf("-", "0", ".")
        )

        for (row in rows) {
            val r = createRowLayout()
            for (digit in row) {
                r.addView(createStandardKey(digit, null, weight = 1.0f, isNumpad = true))
            }
            parent.addView(r)
        }

        // Bottom Numpad Row: ABC switch, Spacebar, Backspace, Enter
        val rBottom = createRowLayout()
        rBottom.addView(createSpecialFunctionKey("ABC", 1.0f) {
            currentMode = MODE_QWERTY
            rebuildKeys()
        })
        rBottom.addView(createSpacebarKey(1.5f))
        rBottom.addView(createBackspaceKey(1.0f))
        rBottom.addView(createEnterKey(1.0f))
        parent.addView(rBottom)
    }

    // ========================================================================
    // KEY VIEW BUILDERS & TOUCH EVENT HANDLERS
    // ========================================================================

    private fun createRowLayout(): LinearLayout {
        return LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(48)
            ).apply {
                bottomMargin = dp(6)
            }
        }
    }

    private fun createStandardKey(
        primaryText: String,
        secondaryText: String?,
        weight: Float,
        isNumpad: Boolean = false
    ): View {
        return KeyboardKeyView(
            context = this,
            primaryLabel = primaryText,
            secondaryLabel = secondaryText,
            isDotMatrix = isDotMatrixFontOnKeys,
            isNumpad = isNumpad
        ).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, weight).apply {
                leftMargin = dp(2)
                rightMargin = dp(2)
            }
            setOnKeyInteractionListener(
                onClick = {
                    vibrateTick(false)
                    currentInputConnection?.commitText(primaryText, 1)

                    // If Shift was on (single letter capitalization), auto-reset to lowercase
                    if (shiftState == SHIFT_ON) {
                        shiftState = SHIFT_OFF
                        rebuildKeys()
                    }
                },
                onLongClick = {
                    if (!secondaryText.isNullOrBlank()) {
                        vibrateTick(true)
                        currentInputConnection?.commitText(secondaryText, 1)
                    }
                }
            )
        }
    }

    private fun createShiftKey(weight: Float): View {
        return ShiftKeyView(
            context = this,
            state = shiftState
        ).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, weight).apply {
                leftMargin = dp(2)
                rightMargin = dp(2)
            }
            setOnClickListener {
                vibrateTick(false)
                val now = System.currentTimeMillis()
                shiftState = when {
                    // Double-tap Shift toggles CAPS LOCK
                    now - lastShiftPressMs < 350L && shiftState != SHIFT_LOCKED -> SHIFT_LOCKED
                    shiftState == SHIFT_OFF -> SHIFT_ON
                    shiftState == SHIFT_ON -> SHIFT_OFF
                    else -> SHIFT_OFF // unlock from caps lock
                }
                lastShiftPressMs = now
                rebuildKeys()
            }
        }
    }

    private fun createBackspaceKey(weight: Float): View {
        return BackspaceKeyView(context = this).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, weight).apply {
                leftMargin = dp(2)
                rightMargin = dp(2)
            }
            setOnTouchListener { _, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        vibrateTick(false)
                        performBackspace()
                        isBackspaceHeld = true
                        mainHandler.postDelayed(backspaceRepeatRunnable, 380L)
                        isPressed = true
                        invalidate()
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        isBackspaceHeld = false
                        mainHandler.removeCallbacks(backspaceRepeatRunnable)
                        isPressed = false
                        invalidate()
                        true
                    }
                    else -> false
                }
            }
        }
    }

    private fun performBackspace() {
        val ic = currentInputConnection ?: return
        val selected = ic.getSelectedText(0)
        if (!selected.isNullOrEmpty()) {
            ic.commitText("", 1)
        } else {
            ic.deleteSurroundingText(1, 0)
        }
    }

    private fun createSpacebarKey(weight: Float): View {
        return SpacebarKeyView(
            context = this,
            isDotMatrix = isDotMatrixFontOnKeys
        ).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, weight).apply {
                leftMargin = dp(3)
                rightMargin = dp(3)
            }
            setOnTouchListener { _, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        spacebarStartX = event.x
                        isSpaceGliding = false
                        isPressed = true
                        invalidate()
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = event.x - spacebarStartX
                        // Spacebar glide trackpad gesture to slide cursor left/right
                        if (abs(dx) > dp(14)) {
                            isSpaceGliding = true
                            spacebarStartX = event.x
                            val ic = currentInputConnection
                            if (ic != null) {
                                if (dx > 0) {
                                    // Move cursor forward
                                    val after = ic.getTextAfterCursor(1, 0)
                                    if (!after.isNullOrEmpty()) {
                                        sendDownUpKeyEvents(android.view.KeyEvent.KEYCODE_DPAD_RIGHT)
                                    }
                                } else {
                                    // Move cursor backward
                                    val before = ic.getTextBeforeCursor(1, 0)
                                    if (!before.isNullOrEmpty()) {
                                        sendDownUpKeyEvents(android.view.KeyEvent.KEYCODE_DPAD_LEFT)
                                    }
                                }
                            }
                        }
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        isPressed = false
                        invalidate()
                        if (!isSpaceGliding) {
                            vibrateTick(false)
                            currentInputConnection?.commitText(" ", 1)
                        }
                        isSpaceGliding = false
                        true
                    }
                    MotionEvent.ACTION_CANCEL -> {
                        isPressed = false
                        isSpaceGliding = false
                        invalidate()
                        true
                    }
                    else -> false
                }
            }
        }
    }

    private fun createEnterKey(weight: Float): View {
        return EnterKeyView(
            context = this,
            action = currentInputEditorInfo?.imeOptions ?: EditorInfo.IME_ACTION_NONE
        ).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, weight).apply {
                leftMargin = dp(2)
                rightMargin = dp(2)
            }
            setOnClickListener {
                vibrateTick(true)
                val ic = currentInputConnection ?: return@setOnClickListener
                val info = currentInputEditorInfo
                val actionId = (info?.imeOptions ?: 0) and EditorInfo.IME_MASK_ACTION
                if (actionId != EditorInfo.IME_ACTION_NONE && actionId != EditorInfo.IME_ACTION_UNSPECIFIED) {
                    ic.performEditorAction(actionId)
                } else {
                    ic.commitText("\n", 1)
                }
            }
        }
    }

    private fun createSpecialFunctionKey(
        label: String,
        weight: Float,
        onClick: () -> Unit
    ): View {
        return FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, weight).apply {
                leftMargin = dp(2)
                rightMargin = dp(2)
            }
            background = createPillDrawable(0xFF222228.toInt(), 0xFF32323A.toInt(), dp(8))
            val tv = TextView(this@NothingKeyboardService).apply {
                text = label
                setTextColor(NothingColors.TEXT_PRIMARY)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                typeface = Typeface.DEFAULT_BOLD
                gravity = Gravity.CENTER
            }
            addView(tv, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
            setOnClickListener {
                vibrateTick(false)
                onClick()
            }
        }
    }

    private fun vibrateTick(isStrong: Boolean) {
        val v = vibrator ?: return
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val effect = if (isStrong) {
                    VibrationEffect.createPredefined(VibrationEffect.EFFECT_CLICK)
                } else {
                    VibrationEffect.createPredefined(VibrationEffect.EFFECT_TICK)
                }
                v.vibrate(effect)
            } else {
                @Suppress("DEPRECATION")
                v.vibrate(if (isStrong) 25L else 12L)
            }
        } catch (_: Throwable) {}
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun createPillDrawable(bgColor: Int, borderColor: Int, cornerRadius: Int): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            this.cornerRadius = cornerRadius.toFloat()
            setColor(bgColor)
            setStroke(dp(1), borderColor)
        }
    }
}

// ============================================================================
// CUSTOM KEYBOARD CANVAS VIEWS (NOTHING OS ELEVATED CAPS & VECTOR ICONS)
// ============================================================================

/**
 * Standard keyboard letter/digit key view with optional secondary symbol in corner.
 */
class KeyboardKeyView(
    context: Context,
    val primaryLabel: String,
    val secondaryLabel: String?,
    val isDotMatrix: Boolean,
    val isNumpad: Boolean
) : View(context) {

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * resources.displayMetrics.density
        color = 0xFF2A2A30.toInt()
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = NothingColors.TEXT_PRIMARY
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
    }
    private val secondaryTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF7E7E84.toInt()
        textAlign = Paint.Align.RIGHT
        typeface = Typeface.MONOSPACE
    }

    private val roundRect = RectF()
    private val cornerRadius = 8f * resources.displayMetrics.density

    private var clickListener: (() -> Unit)? = null
    private var longClickListener: (() -> Unit)? = null
    private var isLongTriggered = false
    private val longPressRunnable = Runnable {
        isLongTriggered = true
        longClickListener?.invoke()
    }

    fun setOnKeyInteractionListener(onClick: () -> Unit, onLongClick: () -> Unit) {
        clickListener = onClick
        longClickListener = onLongClick
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                isPressed = true
                isLongTriggered = false
                postDelayed(longPressRunnable, 350L)
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP -> {
                removeCallbacks(longPressRunnable)
                isPressed = false
                invalidate()
                if (!isLongTriggered) {
                    clickListener?.invoke()
                }
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(longPressRunnable)
                isPressed = false
                invalidate()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()

        roundRect.set(1f, 1f, w - 1f, h - 1f)

        // Keycap background (elevated dark charcoal or bright press highlight)
        bgPaint.color = if (isPressed) 0xFF34343C.toInt() else 0xFF18181C.toInt()
        canvas.drawRoundRect(roundRect, cornerRadius, cornerRadius, bgPaint)
        canvas.drawRoundRect(roundRect, cornerRadius, cornerRadius, strokePaint)

        // Draw Secondary Label in top-right corner if present
        if (!secondaryLabel.isNullOrBlank()) {
            secondaryTextPaint.textSize = h * 0.22f
            canvas.drawText(secondaryLabel, w - (6f * resources.displayMetrics.density), h * 0.32f, secondaryTextPaint)
        }

        // Draw Primary Key Label
        if (isDotMatrix && primaryLabel.length == 1) {
            val char = primaryLabel[0]
            val dotRadius = 1.6f * resources.displayMetrics.density
            val dotSpacing = dotRadius * 2.3f
            DotMatrixRenderer.drawDotText(
                canvas = canvas,
                text = char.toString(),
                x = w / 2f,
                y = h / 2f,
                dotRadius = dotRadius,
                dotSpacing = dotSpacing,
                color = NothingColors.TEXT_PRIMARY,
                alignCenter = true
            )
        } else {
            textPaint.textSize = if (isNumpad) h * 0.44f else h * 0.42f
            val yPos = (h / 2f) - ((textPaint.descent() + textPaint.ascent()) / 2f)
            canvas.drawText(primaryLabel, w / 2f, yPos, textPaint)
        }
    }
}

/**
 * Shift key view with 3 states (Off, Shift-On, Caps-Locked).
 */
class ShiftKeyView(context: Context, val state: Int) : View(context) {
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * resources.displayMetrics.density
        color = 0xFF32323A.toInt()
    }
    private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL_AND_STROKE
        strokeWidth = 2.2f * resources.displayMetrics.density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val path = Path()
    private val roundRect = RectF()
    private val cornerRadius = 8f * resources.displayMetrics.density

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()

        roundRect.set(1f, 1f, w - 1f, h - 1f)
        bgPaint.color = if (state == NothingKeyboardService.SHIFT_LOCKED) 0xFF2A2A32.toInt()
            else if (state == NothingKeyboardService.SHIFT_ON) 0xFF26262E.toInt()
            else 0xFF1C1C20.toInt()

        canvas.drawRoundRect(roundRect, cornerRadius, cornerRadius, bgPaint)
        canvas.drawRoundRect(roundRect, cornerRadius, cornerRadius, strokePaint)

        // Draw Shift Arrow Path (⇧)
        iconPaint.color = if (state != NothingKeyboardService.SHIFT_OFF) NothingColors.TEXT_PRIMARY else 0xFF9E9EA4.toInt()
        val cx = w / 2f
        val cy = h / 2f
        val aw = w * 0.22f
        val ah = h * 0.26f

        path.reset()
        path.moveTo(cx, cy - ah)
        path.lineTo(cx - aw, cy)
        path.lineTo(cx - (aw * 0.45f), cy)
        path.lineTo(cx - (aw * 0.45f), cy + ah)
        path.lineTo(cx + (aw * 0.45f), cy + ah)
        path.lineTo(cx + (aw * 0.45f), cy)
        path.lineTo(cx + aw, cy)
        path.close()
        canvas.drawPath(path, iconPaint)

        // Caps-Lock Red Dot indicator
        if (state == NothingKeyboardService.SHIFT_LOCKED) {
            val redDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = NothingColors.NOTHING_RED
                style = Paint.Style.FILL
            }
            canvas.drawCircle(cx, cy + ah + (4f * resources.displayMetrics.density), 2.5f * resources.displayMetrics.density, redDotPaint)
        }
    }
}

/**
 * Backspace key view with iconic arrow-tag outline and internal cross.
 */
class BackspaceKeyView(context: Context) : View(context) {
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * resources.displayMetrics.density
        color = 0xFF32323A.toInt()
    }
    private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.0f * resources.displayMetrics.density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = NothingColors.TEXT_PRIMARY
    }
    private val path = Path()
    private val roundRect = RectF()
    private val cornerRadius = 8f * resources.displayMetrics.density

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()

        roundRect.set(1f, 1f, w - 1f, h - 1f)
        bgPaint.color = if (isPressed) 0xFF34343C.toInt() else 0xFF1C1C20.toInt()
        canvas.drawRoundRect(roundRect, cornerRadius, cornerRadius, bgPaint)
        canvas.drawRoundRect(roundRect, cornerRadius, cornerRadius, strokePaint)

        // Draw Backspace Tag glyph (⌫)
        val cx = w / 2f
        val cy = h / 2f
        val bw = w * 0.28f
        val bh = h * 0.24f

        path.reset()
        path.moveTo(cx - bw, cy)
        path.lineTo(cx - (bw * 0.45f), cy - bh)
        path.lineTo(cx + bw, cy - bh)
        path.lineTo(cx + bw, cy + bh)
        path.lineTo(cx - (bw * 0.45f), cy + bh)
        path.close()
        canvas.drawPath(path, iconPaint)

        // Inner '✕'
        val xSize = bh * 0.45f
        val xCenter = cx + (bw * 0.25f)
        canvas.drawLine(xCenter - xSize, cy - xSize, xCenter + xSize, cy + xSize, iconPaint)
        canvas.drawLine(xCenter + xSize, cy - xSize, xCenter - xSize, cy + xSize, iconPaint)
    }
}

/**
 * Spacebar key view with "English" label.
 */
class SpacebarKeyView(context: Context, val isDotMatrix: Boolean) : View(context) {
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * resources.displayMetrics.density
        color = 0xFF28282E.toInt()
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF7E7E84.toInt()
        textAlign = Paint.Align.CENTER
        textSize = 12f * resources.displayMetrics.density
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
    }
    private val roundRect = RectF()
    private val cornerRadius = 8f * resources.displayMetrics.density

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()

        roundRect.set(1f, 1f, w - 1f, h - 1f)
        bgPaint.color = if (isPressed) 0xFF2A2A32.toInt() else 0xFF18181C.toInt()
        canvas.drawRoundRect(roundRect, cornerRadius, cornerRadius, bgPaint)
        canvas.drawRoundRect(roundRect, cornerRadius, cornerRadius, strokePaint)

        // Centered "English" caption
        val yPos = (h / 2f) - ((textPaint.descent() + textPaint.ascent()) / 2f)
        canvas.drawText("English", w / 2f, yPos, textPaint)
    }
}

/**
 * Enter / Action key view with iconic Nothing Red tint (#E53935).
 */
class EnterKeyView(context: Context, val action: Int) : View(context) {
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = NothingColors.NOTHING_RED
    }
    private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 2.2f * resources.displayMetrics.density
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val path = Path()
    private val roundRect = RectF()
    private val cornerRadius = 8f * resources.displayMetrics.density

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()

        roundRect.set(1f, 1f, w - 1f, h - 1f)
        bgPaint.color = if (isPressed) 0xFFC62828.toInt() else NothingColors.NOTHING_RED
        canvas.drawRoundRect(roundRect, cornerRadius, cornerRadius, bgPaint)

        val cx = w / 2f
        val cy = h / 2f
        val dp = resources.displayMetrics.density

        val actionMasked = action and EditorInfo.IME_MASK_ACTION
        when (actionMasked) {
            EditorInfo.IME_ACTION_SEARCH -> {
                // Magnifying glass icon
                val r = 5.5f * dp
                canvas.drawCircle(cx - 1.5f * dp, cy - 1.5f * dp, r, iconPaint)
                canvas.drawLine(cx + 2.5f * dp, cy + 2.5f * dp, cx + 7.5f * dp, cy + 7.5f * dp, iconPaint)
            }
            EditorInfo.IME_ACTION_GO, EditorInfo.IME_ACTION_SEND -> {
                // Send / Go arrow (➔)
                path.reset()
                path.moveTo(cx - 6f * dp, cy)
                path.lineTo(cx + 6f * dp, cy)
                path.lineTo(cx + 2f * dp, cy - 4.5f * dp)
                path.moveTo(cx + 6f * dp, cy)
                path.lineTo(cx + 2f * dp, cy + 4.5f * dp)
                canvas.drawPath(path, iconPaint)
            }
            EditorInfo.IME_ACTION_DONE -> {
                // Checkmark (✓)
                path.reset()
                path.moveTo(cx - 6f * dp, cy)
                path.lineTo(cx - 1.5f * dp, cy + 4.5f * dp)
                path.lineTo(cx + 6.5f * dp, cy - 4.5f * dp)
                canvas.drawPath(path, iconPaint)
            }
            else -> {
                // Standard Return Arrow (⏎)
                path.reset()
                path.moveTo(cx + 5.5f * dp, cy - 4.5f * dp)
                path.lineTo(cx + 5.5f * dp, cy + 2.5f * dp)
                path.lineTo(cx - 5.5f * dp, cy + 2.5f * dp)
                path.moveTo(cx - 2.5f * dp, cy - 1.5f * dp)
                path.lineTo(cx - 6.0f * dp, cy + 2.5f * dp)
                path.lineTo(cx - 2.5f * dp, cy + 6.5f * dp)
                canvas.drawPath(path, iconPaint)
            }
        }
    }
}
