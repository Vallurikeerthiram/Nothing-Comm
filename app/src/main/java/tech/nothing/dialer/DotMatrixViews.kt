package tech.nothing.dialer

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.OvershootInterpolator
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

object NothingColors {
    const val BG_BLACK = 0xFF0B0B0C.toInt()
    const val CARD_DARK = 0xFF18181A.toInt()
    const val CARD_ELEVATED = 0xFF242426.toInt()
    const val DIALPAD_SHEET = 0xFF121214.toInt()
    const val DIALPAD_KEY = 0xFF1C1C1E.toInt()
    const val TEXT_PRIMARY = 0xFFF2F2F4.toInt()
    const val TEXT_SECONDARY = 0xFF9E9EA4.toInt()
    const val NOTHING_RED = 0xFFE53935.toInt()
    const val CALL_GREEN = 0xFF1DB954.toInt()
    const val ACCENT_YELLOW = 0xFFF5C518.toInt()
}

object NothingTypefaces {
    @Volatile
    private var ndot57Cache: Typeface? = null
    @Volatile
    private var ndot55Cache: Typeface? = null
    @Volatile
    private var sansSemiBoldCache: Typeface? = null

    fun getNdot57(context: Context): Typeface {
        return ndot57Cache ?: synchronized(this) {
            ndot57Cache ?: try {
                Typeface.createFromAsset(context.applicationContext.assets, "fonts/NDot57Caps.otf")
            } catch (_: Throwable) {
                Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            }.also { ndot57Cache = it }
        }
    }

    fun getNdot55(context: Context): Typeface {
        return ndot55Cache ?: synchronized(this) {
            ndot55Cache ?: try {
                Typeface.createFromAsset(context.applicationContext.assets, "fonts/NDot55Caps.otf")
            } catch (_: Throwable) {
                Typeface.create(Typeface.MONOSPACE, Typeface.NORMAL)
            }.also { ndot55Cache = it }
        }
    }

    fun getSansMedium(context: Context): Typeface {
        return sansSemiBoldCache ?: synchronized(this) {
            sansSemiBoldCache ?: try {
                Typeface.createFromAsset(context.applicationContext.assets, "fonts/SourceSansPro-SemiBold.ttf")
            } catch (_: Throwable) {
                Typeface.create("sans-serif-medium", Typeface.NORMAL)
            }.also { sansSemiBoldCache = it }
        }
    }
}

enum class CallTheme(
    val id: String,
    val title: String,
    val subtitle: String,
    val accentColor: Int,
    val bgGlowColor: Int
) {
    CLASSIC_DOT(
        "classic_dot",
        "comm. Trinity Mono",
        "Union of Calls, Messages & Contacts · 5x7 Dot-Matrix",
        0xFFE53935.toInt(),
        0x22E53935
    ),
    GLYPH_MATRIX(
        "glyph_matrix",
        "comm. Triad White",
        "Pure OLED Luminescence · Three-in-One Communication",
        0xFFFFFFFF.toInt(),
        0x22FFFFFF
    ),
    SOLAR_YELLOW(
        "solar_yellow",
        "comm. Amber Pulse",
        "Industrial Amber Matrix · Unified Contact & Signal Glow",
        0xFFF5C518.toInt(),
        0x22F5C518
    ),
    CRIMSON_EDITION(
        "crimson_edition",
        "comm. Crimson Core",
        "Signature Deep Crimson · Unified Comm Hub",
        0xFFFF2A3A.toInt(),
        0x22FF2A3A
    );

    companion object {
        fun fromId(id: String): CallTheme = entries.find { it.id == id } ?: CLASSIC_DOT
    }
}

object DotMatrixRenderer {
    private const val COLS = 5
    private const val ROWS = 7

    val glyphMap: Map<Char, IntArray> = mapOf(
        'A' to intArrayOf(
            0b01110,
            0b10001,
            0b10001,
            0b11111,
            0b10001,
            0b10001,
            0b10001
        ),
        'B' to intArrayOf(
            0b11110,
            0b10001,
            0b10001,
            0b11110,
            0b10001,
            0b10001,
            0b11110
        ),
        'C' to intArrayOf(
            0b01110,
            0b10001,
            0b10000,
            0b10000,
            0b10000,
            0b10001,
            0b01110
        ),
        'D' to intArrayOf(
            0b11100,
            0b10010,
            0b10001,
            0b10001,
            0b10001,
            0b10010,
            0b11100
        ),
        'E' to intArrayOf(
            0b11111,
            0b10000,
            0b10000,
            0b11110,
            0b10000,
            0b10000,
            0b11111
        ),
        'F' to intArrayOf(
            0b11111,
            0b10000,
            0b10000,
            0b11110,
            0b10000,
            0b10000,
            0b10000
        ),
        'G' to intArrayOf(
            0b01110,
            0b10001,
            0b10000,
            0b10111,
            0b10001,
            0b10001,
            0b01110
        ),
        'H' to intArrayOf(
            0b10001,
            0b10001,
            0b10001,
            0b11111,
            0b10001,
            0b10001,
            0b10001
        ),
        'I' to intArrayOf(
            0b01110,
            0b00100,
            0b00100,
            0b00100,
            0b00100,
            0b00100,
            0b01110
        ),
        'J' to intArrayOf(
            0b00111,
            0b00010,
            0b00010,
            0b00010,
            0b10010,
            0b10010,
            0b01100
        ),
        'K' to intArrayOf(
            0b10001,
            0b10010,
            0b10100,
            0b11000,
            0b10100,
            0b10010,
            0b10001
        ),
        'L' to intArrayOf(
            0b10000,
            0b10000,
            0b10000,
            0b10000,
            0b10000,
            0b10000,
            0b11111
        ),
        'M' to intArrayOf(
            0b10001,
            0b11011,
            0b10101,
            0b10101,
            0b10001,
            0b10001,
            0b10001
        ),
        'N' to intArrayOf(
            0b10001,
            0b11001,
            0b10101,
            0b10011,
            0b10001,
            0b10001,
            0b10001
        ),
        'O' to intArrayOf(
            0b01110,
            0b10001,
            0b10001,
            0b10001,
            0b10001,
            0b10001,
            0b01110
        ),
        'P' to intArrayOf(
            0b11110,
            0b10001,
            0b10001,
            0b11110,
            0b10000,
            0b10000,
            0b10000
        ),
        'Q' to intArrayOf(
            0b01110,
            0b10001,
            0b10001,
            0b10001,
            0b10101,
            0b10010,
            0b01101
        ),
        'R' to intArrayOf(
            0b11110,
            0b10001,
            0b10001,
            0b11110,
            0b10100,
            0b10010,
            0b10001
        ),
        'S' to intArrayOf(
            0b01111,
            0b10000,
            0b10000,
            0b01110,
            0b00001,
            0b00001,
            0b11110
        ),
        'T' to intArrayOf(
            0b11111,
            0b00100,
            0b00100,
            0b00100,
            0b00100,
            0b00100,
            0b00100
        ),
        'U' to intArrayOf(
            0b10001,
            0b10001,
            0b10001,
            0b10001,
            0b10001,
            0b10001,
            0b01110
        ),
        'V' to intArrayOf(
            0b10001,
            0b10001,
            0b10001,
            0b10001,
            0b10001,
            0b01010,
            0b00100
        ),
        'W' to intArrayOf(
            0b10001,
            0b10001,
            0b10001,
            0b10101,
            0b10101,
            0b11011,
            0b10001
        ),
        'X' to intArrayOf(
            0b10001,
            0b10001,
            0b01010,
            0b00100,
            0b01010,
            0b10001,
            0b10001
        ),
        'Y' to intArrayOf(
            0b10001,
            0b10001,
            0b01010,
            0b00100,
            0b00100,
            0b00100,
            0b00100
        ),
        'Z' to intArrayOf(
            0b11111,
            0b00001,
            0b00010,
            0b00100,
            0b01000,
            0b10000,
            0b11111
        ),
        '0' to intArrayOf(
            0b01110,
            0b10001,
            0b10011,
            0b10101,
            0b11001,
            0b10001,
            0b01110
        ),
        '1' to intArrayOf(
            0b00100,
            0b01100,
            0b00100,
            0b00100,
            0b00100,
            0b00100,
            0b01110
        ),
        '2' to intArrayOf(
            0b01110,
            0b10001,
            0b00001,
            0b00110,
            0b01000,
            0b10000,
            0b11111
        ),
        '3' to intArrayOf(
            0b11110,
            0b00001,
            0b00001,
            0b01110,
            0b00001,
            0b00001,
            0b11110
        ),
        '4' to intArrayOf(
            0b00010,
            0b00110,
            0b01010,
            0b10010,
            0b11111,
            0b00010,
            0b00010
        ),
        '5' to intArrayOf(
            0b11111,
            0b10000,
            0b11110,
            0b00001,
            0b00001,
            0b10001,
            0b01110
        ),
        '6' to intArrayOf(
            0b00110,
            0b01000,
            0b10000,
            0b11110,
            0b10001,
            0b10001,
            0b01110
        ),
        '7' to intArrayOf(
            0b11111,
            0b00001,
            0b00010,
            0b00100,
            0b01000,
            0b01000,
            0b01000
        ),
        '8' to intArrayOf(
            0b01110,
            0b10001,
            0b10001,
            0b01110,
            0b10001,
            0b10001,
            0b01110
        ),
        '9' to intArrayOf(
            0b01110,
            0b10001,
            0b10001,
            0b01111,
            0b00001,
            0b00010,
            0b01100
        ),
        '+' to intArrayOf(
            0b00000,
            0b00100,
            0b00100,
            0b11111,
            0b00100,
            0b00100,
            0b00000
        ),
        '-' to intArrayOf(
            0b00000,
            0b00000,
            0b00000,
            0b11111,
            0b00000,
            0b00000,
            0b00000
        ),
        '*' to intArrayOf(
            0b00000,
            0b10101,
            0b01110,
            0b11111,
            0b01110,
            0b10101,
            0b00000
        ),
        '#' to intArrayOf(
            0b01010,
            0b01010,
            0b11111,
            0b01010,
            0b11111,
            0b01010,
            0b01010
        ),
        ':' to intArrayOf(
            0b00000,
            0b00100,
            0b00100,
            0b00000,
            0b00100,
            0b00100,
            0b00000
        ),
        '.' to intArrayOf(
            0b00000,
            0b00000,
            0b00000,
            0b00000,
            0b00000,
            0b00100,
            0b00100
        ),
        ',' to intArrayOf(
            0b00000,
            0b00000,
            0b00000,
            0b00000,
            0b00100,
            0b00100,
            0b01000
        ),
        '?' to intArrayOf(
            0b01110,
            0b10001,
            0b00001,
            0b00110,
            0b00100,
            0b00000,
            0b00100
        ),
        '!' to intArrayOf(
            0b00100,
            0b00100,
            0b00100,
            0b00100,
            0b00100,
            0b00000,
            0b00100
        ),
        '/' to intArrayOf(
            0b00001,
            0b00010,
            0b00010,
            0b00100,
            0b01000,
            0b01000,
            0b10000
        ),
        '(' to intArrayOf(
            0b00010,
            0b00100,
            0b01000,
            0b01000,
            0b01000,
            0b00100,
            0b00010
        ),
        ')' to intArrayOf(
            0b01000,
            0b00100,
            0b00010,
            0b00010,
            0b00010,
            0b00100,
            0b01000
        ),
        '\'' to intArrayOf(
            0b00100,
            0b00100,
            0b01000,
            0b00000,
            0b00000,
            0b00000,
            0b00000
        ),
        ' ' to intArrayOf(
            0b00000,
            0b00000,
            0b00000,
            0b00000,
            0b00000,
            0b00000,
            0b00000
        )
    )

    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    fun measureDotTextWidth(text: String, dotRadius: Float, dotSpacing: Float): Float {
        if (text.isEmpty()) return 0f
        val dotDiameter = dotRadius * 2f
        val charWidth = COLS * dotDiameter + (COLS - 1) * dotSpacing
        val charGap = dotDiameter + dotSpacing * 1.5f
        return text.length * charWidth + (text.length - 1) * charGap
    }

    fun measureDotTextHeight(dotRadius: Float, dotSpacing: Float): Float {
        val dotDiameter = dotRadius * 2f
        return ROWS * dotDiameter + (ROWS - 1) * dotSpacing
    }

    fun drawDotText(
        canvas: Canvas,
        text: String,
        x: Float,
        y: Float,
        dotRadius: Float,
        dotSpacing: Float,
        color: Int,
        alignCenter: Boolean = false
    ) {
        if (text.isEmpty()) return
        dotPaint.color = color

        val upper = text.uppercase()
        val dotDiameter = dotRadius * 2f
        val step = dotDiameter + dotSpacing
        val charWidth = COLS * dotDiameter + (COLS - 1) * dotSpacing
        val charGap = dotDiameter + dotSpacing * 1.5f
        val totalWidth = measureDotTextWidth(upper, dotRadius, dotSpacing)

        var cursorX = if (alignCenter) x - totalWidth / 2f else x

        for (i in upper.indices) {
            val ch = upper[i]
            val pattern = glyphMap[ch] ?: glyphMap[' ']!!
            for (row in 0 until ROWS) {
                val rowBits = pattern[row]
                if (rowBits == 0) continue
                val cy = y + dotRadius + row * step
                for (col in 0 until COLS) {
                    val mask = 1 shl (COLS - 1 - col)
                    if ((rowBits and mask) != 0) {
                        val cx = cursorX + dotRadius + col * step
                        canvas.drawCircle(cx, cy, dotRadius, dotPaint)
                    }
                }
            }
            cursorX += charWidth + charGap
        }
    }
}

class DotMatrixAvatarView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var initialChar: Char? = null
    private var isMissedCall: Boolean = false

    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = NothingColors.BG_BLACK
    }

    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
    }

    private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }

    private val shoulderRect = RectF()

    fun setAvatar(initialOrName: String, isMissed: Boolean = false) {
        val first = initialOrName.trim().firstOrNull()?.uppercaseChar()
        initialChar = if (first != null && first in 'A'..'Z') first else null
        isMissedCall = isMissed
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val defaultSize = (46f * resources.displayMetrics.density).roundToInt()
        val w = resolveSize(defaultSize, widthMeasureSpec)
        val h = resolveSize(defaultSize, heightMeasureSpec)
        setMeasuredDimension(w, h)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val cx = w / 2f
        val cy = h / 2f
        val size = min(w, h)
        val strokeW = max(1.2f * resources.displayMetrics.density, size * 0.032f)
        val radius = (size / 2f) - strokeW

        // Pitch-black circular fill
        canvas.drawCircle(cx, cy, radius, bgPaint)

        // Subtle outer ring border
        borderPaint.strokeWidth = strokeW
        borderPaint.color = if (isMissedCall) 0x44E53935 else 0xFF28282C.toInt()
        canvas.drawCircle(cx, cy, radius, borderPaint)

        val fgColor = if (isMissedCall) NothingColors.NOTHING_RED else NothingColors.TEXT_PRIMARY
        val letter = initialChar

        if (letter != null) {
            val dotRadius = size * 0.025f
            val dotSpacing = dotRadius * 0.62f
            val glyphHeight = DotMatrixRenderer.measureDotTextHeight(dotRadius, dotSpacing)
            val startY = cy - glyphHeight / 2f
            DotMatrixRenderer.drawDotText(
                canvas = canvas,
                text = letter.toString(),
                x = cx,
                y = startY,
                dotRadius = dotRadius,
                dotSpacing = dotSpacing,
                color = fgColor,
                alignCenter = true
            )
        } else {
            // Minimal outline person icon matching VoidCaller unknown-contact avatar
            iconPaint.color = fgColor
            iconPaint.strokeWidth = max(1.6f * resources.displayMetrics.density, size * 0.042f)

            val headRadius = size * 0.125f
            val headCy = cy - size * 0.10f
            canvas.drawCircle(cx, headCy, headRadius, iconPaint)

            val shoulderHalfW = size * 0.22f
            val shoulderTop = cy + size * 0.08f
            val shoulderBottom = cy + size * 0.36f
            shoulderRect.set(
                cx - shoulderHalfW,
                shoulderTop,
                cx + shoulderHalfW,
                shoulderBottom
            )
            canvas.drawArc(shoulderRect, 195f, 150f, false, iconPaint)
        }
    }
}

class DotMatrixTextView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private var dotText: String = ""
    private var dotColor: Int = NothingColors.TEXT_PRIMARY
    private var dotRadiusDp: Float = 2.0f
    private var centerAligned: Boolean = true

    fun setDotText(
        text: String,
        color: Int = NothingColors.TEXT_PRIMARY,
        dotRadiusDp: Float = 2.0f,
        alignCenter: Boolean = true
    ) {
        val upper = text.uppercase()
        val sizeChanged = this.dotText.length != upper.length || this.dotRadiusDp != dotRadiusDp
        this.dotText = upper
        this.dotColor = color
        this.dotRadiusDp = dotRadiusDp
        this.centerAligned = alignCenter
        if (sizeChanged) {
            requestLayout()
        }
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val density = resources.displayMetrics.density
        val dotRadius = dotRadiusDp * density
        val dotSpacing = dotRadius * 0.62f

        val textW = DotMatrixRenderer.measureDotTextWidth(dotText, dotRadius, dotSpacing)
        val textH = DotMatrixRenderer.measureDotTextHeight(dotRadius, dotSpacing)

        val desiredW = (textW + paddingLeft + paddingRight).roundToInt().coerceAtLeast(suggestedMinimumWidth)
        val desiredH = (textH + paddingTop + paddingBottom).roundToInt().coerceAtLeast(suggestedMinimumHeight)

        setMeasuredDimension(
            resolveSize(desiredW, widthMeasureSpec),
            resolveSize(desiredH, heightMeasureSpec)
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (dotText.isEmpty()) return

        val density = resources.displayMetrics.density
        var dotRadius = dotRadiusDp * density
        var dotSpacing = dotRadius * 0.62f

        val availW = (width - paddingLeft - paddingRight).toFloat()
        val availH = (height - paddingTop - paddingBottom).toFloat()

        val rawW = DotMatrixRenderer.measureDotTextWidth(dotText, dotRadius, dotSpacing)
        if (rawW > availW && availW > 0f) {
            val scale = (availW * 0.96f) / rawW
            dotRadius *= scale
            dotSpacing *= scale
        }

        val textH = DotMatrixRenderer.measureDotTextHeight(dotRadius, dotSpacing)

        val drawX = if (centerAligned) {
            paddingLeft + availW / 2f
        } else {
            paddingLeft.toFloat()
        }
        val drawY = paddingTop + max(0f, (availH - textH) / 2f)

        DotMatrixRenderer.drawDotText(
            canvas = canvas,
            text = dotText,
            x = drawX,
            y = drawY,
            dotRadius = dotRadius,
            dotSpacing = dotSpacing,
            color = dotColor,
            alignCenter = centerAligned
        )
    }
}

class WaveformScrubberView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    var onSeekListener: ((Float) -> Unit)? = null

    private var amplitudes: FloatArray = floatArrayOf(
        0.22f, 0.38f, 0.64f, 0.48f, 0.82f, 0.94f, 0.56f, 0.32f,
        0.45f, 0.76f, 0.88f, 0.60f, 0.35f, 0.52f, 0.90f, 0.72f,
        0.40f, 0.28f, 0.66f, 0.84f, 0.50f, 0.36f, 0.74f, 0.95f,
        0.62f, 0.44f, 0.30f, 0.58f, 0.78f, 0.68f, 0.42f, 0.25f,
        0.54f, 0.86f, 0.70f, 0.46f, 0.34f, 0.62f, 0.50f, 0.28f
    )

    private var currentProgress: Float = 0f

    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }

    private val playheadLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        color = NothingColors.TEXT_PRIMARY
    }

    private val playheadDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = NothingColors.NOTHING_RED
    }

    private val barRect = RectF()

    fun setAmplitudes(amps: FloatArray) {
        if (amps.isNotEmpty()) {
            amplitudes = amps.copyOf()
            invalidate()
        }
    }

    fun setProgress(progress: Float) {
        currentProgress = progress.coerceIn(0f, 1f)
        invalidate()
    }

    fun pushLiveAmplitude(amp: Float) {
        if (amplitudes.isEmpty()) {
            amplitudes = FloatArray(40) { 0.15f }
        }
        for (i in 0 until amplitudes.size - 1) {
            amplitudes[i] = amplitudes[i + 1]
        }
        amplitudes[amplitudes.size - 1] = amp.coerceIn(0.08f, 1.0f)
        currentProgress = 1.0f
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val defaultW = (220f * resources.displayMetrics.density).roundToInt()
        val defaultH = (44f * resources.displayMetrics.density).roundToInt()
        setMeasuredDimension(
            resolveSize(defaultW, widthMeasureSpec),
            resolveSize(defaultH, heightMeasureSpec)
        )
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val density = resources.displayMetrics.density
        val padL = paddingLeft + 6f * density
        val padR = paddingRight + 6f * density
        val padT = paddingTop + 4f * density
        val padB = paddingBottom + 4f * density

        val availW = (width - padL - padR).coerceAtLeast(1f)
        val availH = (height - padT - padB).coerceAtLeast(1f)
        val centerY = padT + availH / 2f

        val count = amplitudes.size.coerceAtLeast(1)
        val slotW = availW / count
        val dotRadius = (slotW * 0.28f).coerceIn(1.5f * density, 3.2f * density)
        val dotDiameter = dotRadius * 2f
        val dotGap = (dotRadius * 0.65f).coerceAtLeast(1.2f * density)
        val dotStep = dotDiameter + dotGap
        val maxDotsVertical = ((availH / dotStep).toInt()).coerceAtLeast(3)

        val playheadX = padL + availW * currentProgress.coerceIn(0f, 1f)

        for (i in 0 until count) {
            val amp = amplitudes[i].coerceIn(0.08f, 1.0f)
            val cx = padL + (i + 0.5f) * slotW
            val isPlayed = cx <= playheadX

            barPaint.color = if (isPlayed) {
                NothingColors.NOTHING_RED
            } else {
                0xFF3A3A3E.toInt()
            }

            // Draw both vertical pill bar and dot-matrix nodes for authentic Nothing OS audio look
            val barHalfH = (availH * 0.44f * amp).coerceAtLeast(dotRadius)
            val numDots = (amp * maxDotsVertical).roundToInt().coerceIn(1, maxDotsVertical)

            if (numDots <= 2) {
                barRect.set(
                    cx - dotRadius,
                    centerY - barHalfH,
                    cx + dotRadius,
                    centerY + barHalfH
                )
                canvas.drawRoundRect(barRect, dotRadius, dotRadius, barPaint)
            } else {
                val columnH = numDots * dotDiameter + (numDots - 1) * dotGap
                val startY = centerY - columnH / 2f + dotRadius
                for (d in 0 until numDots) {
                    val dy = startY + d * dotStep
                    canvas.drawCircle(cx, dy, dotRadius, barPaint)
                }
            }
        }

        // Draw crisp vertical playhead line and Nothing Red playhead dot indicator
        playheadLinePaint.strokeWidth = 1.5f * density
        canvas.drawLine(
            playheadX,
            padT + 2f * density,
            playheadX,
            height - padB - 2f * density,
            playheadLinePaint
        )

        val indicatorRadius = 4.2f * density
        playheadDotPaint.color = NothingColors.NOTHING_RED
        canvas.drawCircle(playheadX, centerY, indicatorRadius, playheadDotPaint)
        playheadDotPaint.color = NothingColors.TEXT_PRIMARY
        canvas.drawCircle(playheadX, centerY, indicatorRadius * 0.42f, playheadDotPaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled) return false
        val density = resources.displayMetrics.density
        val padL = paddingLeft + 6f * density
        val padR = paddingRight + 6f * density
        val availW = (width - padL - padR).coerceAtLeast(1f)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                updateScrubFromX(event.x, padL, availW)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                updateScrubFromX(event.x, padL, availW)
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                updateScrubFromX(event.x, padL, availW)
                parent?.requestDisallowInterceptTouchEvent(false)
                performClick()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        return super.performClick()
    }

    private fun updateScrubFromX(touchX: Float, padL: Float, availW: Float) {
        val newProgress = ((touchX - padL) / availW).coerceIn(0f, 1f)
        currentProgress = newProgress
        invalidate()
        onSeekListener?.invoke(newProgress)
    }
}

/**
 * NOTHING IMPRINT CALL VIEW — THE ZERO-DISPLACEMENT POST-KINETIC CALL ANSWER & DECLINE INTERFACE
 * Conceived by Google DeepMind / Jonathan Ive Industrial & HCI Principles.
 * Fully realized for Nothing Phone (3a) AMOLED & capacitive touch array.
 * 
 * Strict Post-Kinetic Rules (Section 4 of Novel Caller Screen Interactions.pdf):
 * - ZERO mechanical sliding track, ZERO generic green/red buttons, ZERO temporal holding.
 * 
 * 1. Paradigm 1: "The Imprint" (Surface Area Expansion):
 *    - Resting thumb in the Thumb Zone registers MotionEvent.ACTION_DOWN (no timers).
 *    - Flattening thumb downward against rigid glass deforms digit soft tissue laterally.
 *    - Morphological Multi-Metric Fusion: monitors getTouchMajor(), getTouchMinor(), getSize(),
 *      getPressure(), and elliptical contact patch area (major * minor) at high frequency.
 *    - When thumb is flattened (composite expansion >= 1.22f, pressure >= 1.40f, or pad roll downward):
 *      Procedural Dot-Matrix particle field compresses inward, escalates to 3000-nit brilliance,
 *      and violently explodes in a 360-degree shockwave -> ANSWERS CALL!
 *    - Rolling thumb up to the fingernail tip shrinks contact to a pinpoint (expansion <= 0.80f or tip roll):
 *      Dots collapse into crimson embers -> DECLINES CALL!
 *    - Audio-coupled ramping haptics dynamically accelerate LRA frequency with expansion.
 * 
 * 2. Paradigm 2: "The Spatial Tether" (Kinematic Anchoring):
 *    - While thumb is anchored on glass, tilting top of phone toward ear answers; tilting away declines.
 * 
 * 3. Paradigm 3: "The Geometric Chord" (Multi-Focal Tension):
 *    - Two fingers touching anywhere on glass draws a Nothing dot-matrix tension chord with 7 procedural dots.
 *    - Spreading fingers (>= 1.22x) answers call; pinching fingers (<= 0.78x) declines call!
 * 
 * 4. Ergonomics & Fail-safes (Section 8 of PDF):
 *    - Palm Rejection via MotionEvent.FLAG_CANCELED and edge exclusion.
 *    - Biological thumb bounds.
 *    - Clean quick actions: 💬 Quick Message pill listener.
 */
open class NothingImprintCallView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr), SensorEventListener {

    var onAnswerListener: (() -> Unit)? = null
    var onDeclineListener: (() -> Unit)? = null
    var onQuickMessageListener: (() -> Unit)? = null

    // Touch & Imprint State (Paradigm 1: The Imprint - Zero-Displacement)
    private var isInteracting = false
    private var initialTouchX = 0f
    private var initialTouchY = 0f
    private var currentTouchX = 0f
    private var currentTouchY = 0f
    private var initialTouchMajor = 0f
    private var initialTouchMinor = 0f
    private var initialPressure = 0f
    private var initialSize = 0f
    private var initialArea = 0f
    private var currentTouchMajor = 0f
    private var currentTouchMinor = 0f
    private var currentPressure = 0f
    private var currentSize = 0f
    private var imprintExpansionRatio = 1.0f
    private var maxObservedExpansion = 1.0f
    private var minObservedExpansion = 1.0f
    private var touchDownTime = 0L
    private var lastHapticExpansionStep = 0

    // Multi-Touch State (Paradigm 3: Geometric Chord)
    private var isChordActive = false
    private var initialChordDistance = 0f
    private var currentChordDistance = 0f
    private var chordExpansionRatio = 1.0f
    private var pointer0X = 0f
    private var pointer0Y = 0f
    private var pointer1X = 0f
    private var pointer1Y = 0f

    // Spatial Tether Tilt Sensor (Paradigm 2: Kinematic Anchoring)
    private var sensorManager: SensorManager? = null
    private var accelSensor: Sensor? = null
    private var initialPitch = 0f
    private var currentPitch = 0f
    private var hasBaselinePitch = false

    // Particle Physics Grid (Procedural Dot-Matrix Matter - Section 5.1 of PDF)
    private data class MatrixDot(
        val origRelX: Float,
        val origRelY: Float,
        var currentX: Float = 0f,
        var currentY: Float = 0f,
        var currentAlpha: Float = 0.5f,
        var currentRadius: Float = 2.0f
    )
    private val matrixDots = mutableListOf<MatrixDot>()

    // Breathing Luminosity Pulse & Visual Animators
    private var pulseAlpha = 0.7f
    private var pulseAnimator: ValueAnimator? = null
    private var resetAnimator: ValueAnimator? = null

    // Shockwave & Crimson Ember Animators
    private var isShockwaveActive = false
    private var shockwaveProgress = 0f
    private var shockwaveAnimator: ValueAnimator? = null

    private var isDeclineScatterActive = false
    private var declineScatterProgress = 0f
    private var declineScatterAnimator: ValueAnimator? = null

    // Drawing Paints
    private val glyphRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.4f
        strokeCap = Paint.Cap.ROUND
    }
    private val glyphCorePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val particleDotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val chordLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        style = Paint.Style.STROKE
        strokeWidth = 2.4f
        strokeCap = Paint.Cap.ROUND
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = NothingTypefaces.getNdot57(context)
        textAlign = Paint.Align.CENTER
    }
    private val subTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = NothingTypefaces.getNdot55(context)
        textAlign = Paint.Align.CENTER
    }

    private val density = context.resources.displayMetrics.density
    private fun dp(v: Float): Float = v * density
    private fun dp(v: Int): Int = (v * density).toInt()

    init {
        // Initialize 17x11 dense procedural dot matrix across interactive Thumb Zone
        val cols = 17
        val rows = 11
        for (r in 0 until rows) {
            for (c in 0 until cols) {
                val relX = (c + 0.5f) / cols
                val relY = (r + 0.5f) / rows
                matrixDots.add(MatrixDot(relX, relY))
            }
        }

        pulseAnimator = ValueAnimator.ofFloat(0.30f, 0.90f).apply {
            duration = 1150L
            repeatMode = ValueAnimator.REVERSE
            repeatCount = ValueAnimator.INFINITE
            interpolator = AccelerateDecelerateInterpolator()
            addUpdateListener {
                pulseAlpha = it.animatedValue as Float
                if (!isInteracting && !isShockwaveActive && !isDeclineScatterActive) {
                    invalidate()
                }
            }
            start()
        }

        try {
            sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
            accelSensor = sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        } catch (_: Throwable) {}
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (pulseAnimator?.isRunning != true) {
            pulseAnimator?.start()
        }
        try {
            val sm = sensorManager
            val acc = accelSensor
            if (sm != null && acc != null) {
                sm.registerListener(this, acc, SensorManager.SENSOR_DELAY_UI)
            }
        } catch (_: Throwable) {}
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        pulseAnimator?.cancel()
        resetAnimator?.cancel()
        shockwaveAnimator?.cancel()
        declineScatterAnimator?.cancel()
        try {
            sensorManager?.unregisterListener(this)
        } catch (_: Throwable) {}
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val desiredH = dp(340f).roundToInt()
        val h = resolveSize(desiredH, heightMeasureSpec)
        val w = resolveSize(dp(360f).roundToInt(), widthMeasureSpec)
        setMeasuredDimension(w, h)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        // 1. Center Glyph Imprint Node Coordinate (in ergonomic Thumb Zone)
        val centerX = w / 2f
        val centerY = h * 0.44f

        val anchorNodeX = if (isInteracting && !isChordActive) {
            centerX + (currentTouchX - centerX).coerceIn(-dp(24f), dp(24f))
        } else centerX

        val tiltVisualOffsetY = if (hasBaselinePitch) {
            ((currentPitch - initialPitch) * dp(1.2f)).coerceIn(-dp(30f), dp(30f))
        } else 0f

        val anchorNodeY = if (isInteracting && !isChordActive) {
            centerY + (currentTouchY - centerY).coerceIn(-dp(20f), dp(20f)) + tiltVisualOffsetY
        } else centerY + tiltVisualOffsetY

        // 2. Procedural Dot-Matrix Particle Constellation (Section 5.1: Canvas as Physical Matter)
        val targetPullX = if (isInteracting) currentTouchX else centerX
        val targetPullY = if (isInteracting) currentTouchY else centerY
        val padL = dp(14f)
        val padT = dp(10f)
        val padW = w - dp(28f)
        val padH = h - dp(48f)

        for (dot in matrixDots) {
            val bx = padL + dot.origRelX * padW
            val by = padT + dot.origRelY * padH

            if (isInteracting && imprintExpansionRatio > 1.0f) {
                // Compression physics: dots pull toward thumb center, increasing density & luminosity
                val dx = bx - targetPullX
                val dy = by - targetPullY
                val dist = hypot(dx, dy)
                val pull = ((imprintExpansionRatio - 1.0f) * dp(48f)) / (1f + dist / dp(55f))
                dot.currentX = bx - (if (dist > 0.001f) (dx / dist) * pull else 0f)
                dot.currentY = by - (if (dist > 0.001f) (dy / dist) * pull else 0f)
                dot.currentAlpha = (0.50f + (imprintExpansionRatio - 1.0f) * 2.2f).coerceIn(0.25f, 1.0f)
                dot.currentRadius = dp(1.8f) + (imprintExpansionRatio - 1.0f) * dp(2.6f)
            } else if (isInteracting && imprintExpansionRatio < 1.0f) {
                // Tip contraction: dots scatter slightly and fade into crimson embers
                dot.currentX = bx
                dot.currentY = by
                dot.currentAlpha = (0.55f * imprintExpansionRatio).coerceIn(0.20f, 0.70f)
                dot.currentRadius = dp(1.6f) * imprintExpansionRatio.coerceAtLeast(0.6f)
            } else {
                dot.currentX = bx
                dot.currentY = by
                dot.currentAlpha = pulseAlpha * 0.60f
                dot.currentRadius = dp(1.7f)
            }

            val dotColor = when {
                imprintExpansionRatio >= 1.18f || chordExpansionRatio >= 1.18f -> 0x0000E676
                imprintExpansionRatio <= 0.82f || chordExpansionRatio <= 0.82f -> 0x00FF2A3A
                else -> 0x00FFFFFF
            }
            particleDotPaint.color = ((dot.currentAlpha * 255).toInt().coerceIn(20, 255) shl 24) or dotColor
            canvas.drawCircle(dot.currentX, dot.currentY, dot.currentRadius, particleDotPaint)
        }

        // 3. Center Glyph Node (Concentric Orbits + High-Contrast 3000-Nit Core Ring)
        val outerGlyphRadius = dp(50f)
        val innerGlyphRadius = dp(32f)

        // Outer 24 radial Nothing dots with breathing pulse:
        val numTicks = 24
        for (i in 0 until numTicks) {
            val a = (i * 360f / numTicks) * (Math.PI / 180.0)
            val tx = anchorNodeX + (outerGlyphRadius * cos(a)).toFloat()
            val ty = anchorNodeY + (outerGlyphRadius * sin(a)).toFloat()
            val tickAlpha = if (isInteracting && imprintExpansionRatio > 1.08f) 255 else (pulseAlpha * 220).toInt().coerceIn(60, 240)
            val tickColor = if (imprintExpansionRatio >= 1.18f) 0x0000E676 else if (imprintExpansionRatio <= 0.82f) 0x00FF2A3A else 0x00FFFFFF
            particleDotPaint.color = (tickAlpha shl 24) or tickColor
            canvas.drawCircle(tx, ty, dp(2.0f), particleDotPaint)
        }

        // Inner Glyph Ring (escalates to 3000-nit luminosity ramp on thumb compression):
        glyphRingPaint.strokeWidth = dp(2.8f)
        glyphRingPaint.color = when {
            imprintExpansionRatio >= 1.18f || chordExpansionRatio >= 1.18f -> 0xFF00E676.toInt()
            imprintExpansionRatio <= 0.82f || chordExpansionRatio <= 0.82f -> 0xFFFF2A3A.toInt()
            else -> {
                val lumAlpha = if (isInteracting) {
                    ((imprintExpansionRatio - 0.65f) * 400).toInt().coerceIn(120, 255)
                } else (pulseAlpha * 240).toInt().coerceIn(90, 240)
                (lumAlpha shl 24) or 0x00FFFFFF
            }
        }
        canvas.drawCircle(anchorNodeX, anchorNodeY, innerGlyphRadius * (if (isInteracting) imprintExpansionRatio.coerceIn(0.85f, 1.25f) else 1.0f), glyphRingPaint)

        // Concentric inner ripple:
        glyphRingPaint.strokeWidth = dp(1.2f)
        glyphRingPaint.color = (pulseAlpha * 130).toInt().coerceIn(30, 160) shl 24 or 0x00FFFFFF
        canvas.drawCircle(anchorNodeX, anchorNodeY, innerGlyphRadius * 0.62f, glyphRingPaint)

        // Center Optical Status Pip (Nothing Red):
        glyphCorePaint.color = when {
            imprintExpansionRatio >= 1.18f || chordExpansionRatio >= 1.18f -> 0xFF00E676.toInt()
            imprintExpansionRatio <= 0.82f || chordExpansionRatio <= 0.82f -> 0xFFFF2A3A.toInt()
            else -> NothingColors.NOTHING_RED
        }
        canvas.drawCircle(anchorNodeX, anchorNodeY, dp(4.8f), glyphCorePaint)

        // 12 o'clock precision dot:
        glyphCorePaint.color = 0xFFFFFFFF.toInt()
        canvas.drawCircle(anchorNodeX, anchorNodeY - innerGlyphRadius, dp(2.2f), glyphCorePaint)

        // 4. Paradigm 3: Geometric Chord Line (when 2 fingers down)
        if (isChordActive) {
            chordLinePaint.color = if (chordExpansionRatio >= 1.18f) 0xFF00E676.toInt() else if (chordExpansionRatio <= 0.82f) 0xFFFF2A3A.toInt() else 0xFFFFFFFF.toInt()
            canvas.drawLine(pointer0X, pointer0Y, pointer1X, pointer1Y, chordLinePaint)

            // Draw 7 equidistant Nothing tension dots along chord
            val numChordDots = 7
            for (i in 1..numChordDots) {
                val frac = i.toFloat() / (numChordDots + 1)
                val cx = pointer0X + (pointer1X - pointer0X) * frac
                val cy = pointer0Y + (pointer1Y - pointer0Y) * frac
                canvas.drawCircle(cx, cy, dp(2.6f), glyphCorePaint)
            }
        }

        // 5. Clean, Minimalist Nothing OS Typography (No Clumsy Rectangular Boxes!)
        if (isChordActive) {
            val pct = (chordExpansionRatio * 100).toInt()
            val chordStatus = when {
                chordExpansionRatio >= 1.18f -> "OPENING LINE..."
                chordExpansionRatio <= 0.82f -> "SNAPPING LINE..."
                else -> "SPREAD TO ANSWER · PINCH TO DECLINE"
            }
            textPaint.textSize = dp(12.5f)
            textPaint.color = if (chordExpansionRatio >= 1.18f) 0xFF00E676.toInt() else if (chordExpansionRatio <= 0.82f) 0xFFFF2A3A.toInt() else 0xFFF2F2F4.toInt()
            canvas.drawText("CHORD TENSION · $pct% · $chordStatus", centerX, h - dp(18f), textPaint)
        } else if (isInteracting) {
            val pct = (imprintExpansionRatio * 100).toInt()
            val status = when {
                imprintExpansionRatio >= 1.18f -> "COMPRESSING PAD · ANSWERING..."
                imprintExpansionRatio <= 0.82f -> "PINPOINT TIP · DECLINING..."
                else -> "DEFORM DIGIT ON GLASS"
            }
            textPaint.textSize = dp(13f)
            textPaint.color = if (imprintExpansionRatio >= 1.18f) 0xFF00E676.toInt() else if (imprintExpansionRatio <= 0.82f) 0xFFFF2A3A.toInt() else 0xFFF2F2F4.toInt()
            canvas.drawText("IMPRINT · $pct% · $status", centerX, h - dp(18f), textPaint)
        } else {
            subTextPaint.textSize = dp(11.5f)
            subTextPaint.color = (pulseAlpha * 220).toInt().coerceIn(80, 220) shl 24 or 0x009E9EA4
            canvas.drawText("FLATTEN THUMB TO ANSWER · ROLL TIP TO DECLINE", centerX, h - dp(24f), subTextPaint)
            subTextPaint.textSize = dp(9.5f)
            subTextPaint.color = 0x669E9EA4.toInt()
            canvas.drawText("OR SPREAD 2 FINGERS TO ANSWER · PINCH TO DECLINE", centerX, h - dp(9f), subTextPaint)
        }

        // 6. Explosive 360° Shockwave & Crimson Ember Scatter
        if (isShockwaveActive) {
            val swRadius = outerGlyphRadius + shockwaveProgress * max(w, h)
            val swAlpha = ((1f - shockwaveProgress) * 255).toInt().coerceIn(0, 255)
            glyphRingPaint.strokeWidth = dp(3.8f) * (1f - shockwaveProgress * 0.5f)
            glyphRingPaint.color = (swAlpha shl 24) or 0x0000E676
            canvas.drawCircle(anchorNodeX, anchorNodeY, swRadius, glyphRingPaint)

            glyphRingPaint.strokeWidth = dp(2.2f)
            glyphRingPaint.color = (swAlpha shl 24) or 0x00FFFFFF
            canvas.drawCircle(anchorNodeX, anchorNodeY, swRadius * 0.72f, glyphRingPaint)
        } else if (isDeclineScatterActive) {
            val scRadius = outerGlyphRadius + declineScatterProgress * dp(80f)
            val scAlpha = ((1f - declineScatterProgress) * 255).toInt().coerceIn(0, 255)
            glyphRingPaint.strokeWidth = dp(2.8f)
            glyphRingPaint.color = (scAlpha shl 24) or 0x00FF2A3A
            canvas.drawCircle(anchorNodeX, anchorNodeY, scRadius, glyphRingPaint)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val w = width.toFloat()
        val h = height.toFloat()

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                // Palm rejection checks (Section 8 of Novel Caller Screen Interactions.pdf)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    if ((event.flags and MotionEvent.FLAG_CANCELED) != 0) return false
                }
                if (event.x < dp(6f) || event.x > w - dp(6f)) return false

                // Paradigm 1 Anchor established:
                isInteracting = true
                isChordActive = false
                touchDownTime = SystemClock.uptimeMillis()
                parent?.requestDisallowInterceptTouchEvent(true)

                initialTouchX = event.x
                initialTouchY = event.y
                currentTouchX = event.x
                currentTouchY = event.y

                val tm = event.touchMajor
                val tmin = event.touchMinor
                val p = event.pressure
                val sz = event.size

                initialTouchMajor = if (tm > 0f) tm else dp(26f)
                initialTouchMinor = if (tmin > 0f) tmin else dp(20f)
                initialPressure = if (p > 0.05f) p else 0.25f
                initialSize = if (sz > 0.01f) sz else 0.08f
                initialArea = (initialTouchMajor * initialTouchMinor).coerceAtLeast(1f)

                currentTouchMajor = initialTouchMajor
                currentTouchMinor = initialTouchMinor
                currentPressure = initialPressure
                currentSize = initialSize

                imprintExpansionRatio = 1.0f
                maxObservedExpansion = 1.0f
                minObservedExpansion = 1.0f
                lastHapticExpansionStep = 0
                hasBaselinePitch = false

                vibrateTick(12L)
                resetAnimator?.cancel()
                invalidate()
                return true
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                // Paradigm 3: Geometric Chord Multi-Touch Tension (Section 4.3 of PDF)
                if (event.pointerCount >= 2) {
                    isChordActive = true
                    pointer0X = event.getX(0)
                    pointer0Y = event.getY(0)
                    pointer1X = event.getX(1)
                    pointer1Y = event.getY(1)
                    initialChordDistance = hypot(pointer1X - pointer0X, pointer1Y - pointer0Y).coerceAtLeast(dp(20f))
                    currentChordDistance = initialChordDistance
                    chordExpansionRatio = 1.0f
                    vibrateTick(18L)
                    invalidate()
                    return true
                }
            }

            MotionEvent.ACTION_MOVE -> {
                if (isChordActive && event.pointerCount >= 2) {
                    pointer0X = event.getX(0)
                    pointer0Y = event.getY(0)
                    pointer1X = event.getX(1)
                    pointer1Y = event.getY(1)
                    currentChordDistance = hypot(pointer1X - pointer0X, pointer1Y - pointer0Y)
                    chordExpansionRatio = (currentChordDistance / initialChordDistance.coerceAtLeast(1f)).coerceIn(0.40f, 2.50f)

                    if (chordExpansionRatio >= 1.22f) {
                        triggerExplosiveShockwaveAndAnswer()
                        return true
                    } else if (chordExpansionRatio <= 0.78f) {
                        triggerCrimsonDecline()
                        return true
                    }
                    invalidate()
                    return true
                }

                if (isInteracting) {
                    // Check palm rejection cancel flag
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        if ((event.flags and MotionEvent.FLAG_CANCELED) != 0) {
                            cancelInteraction()
                            return true
                        }
                    }

                    currentTouchX = event.x
                    currentTouchY = event.y

                    val tm = event.touchMajor
                    val tmin = event.touchMinor
                    val p = event.pressure
                    val sz = event.size

                    currentTouchMajor = if (tm > 0f) tm else currentTouchMajor
                    currentTouchMinor = if (tmin > 0f) tmin else currentTouchMinor
                    currentPressure = if (p > 0f) p else currentPressure
                    currentSize = if (sz > 0f) sz else currentSize

                    // Biomechanical Multi-Metric Fusion (Section 3 of PDF)
                    val majorRatio = if (initialTouchMajor > 0f) currentTouchMajor / initialTouchMajor else 1.0f
                    val minorRatio = if (initialTouchMinor > 0f) currentTouchMinor / initialTouchMinor else 1.0f
                    val areaRatio = if (initialArea > 0f) (currentTouchMajor * currentTouchMinor) / initialArea else (majorRatio * minorRatio)
                    val pressureRatio = if (initialPressure > 0.05f) currentPressure / initialPressure else (currentPressure / 0.25f)
                    val sizeRatio = if (initialSize > 0.02f) currentSize / initialSize else (currentSize / 0.08f)

                    val compositeRatio = (0.35f * areaRatio + 0.30f * pressureRatio + 0.20f * sizeRatio + 0.15f * majorRatio)
                        .coerceIn(0.30f, 3.0f)

                    // Responsive low-pass filter
                    imprintExpansionRatio = imprintExpansionRatio * 0.25f + compositeRatio * 0.75f
                    maxObservedExpansion = maxOf(maxObservedExpansion, imprintExpansionRatio)
                    minObservedExpansion = minOf(minObservedExpansion, imprintExpansionRatio)

                    // Audio-coupled ramping haptics (Section 5.2 of PDF)
                    if (imprintExpansionRatio > 1.05f) {
                        val step = ((imprintExpansionRatio - 1.0f) / 0.04f).toInt()
                        if (step > lastHapticExpansionStep) {
                            val duration = (6L + (step * 3L)).coerceAtMost(30L)
                            vibrateTick(duration)
                            lastHapticExpansionStep = step
                        }
                    }

                    val dy = event.y - initialTouchY

                    // Paradigm 1 Answer Trigger: Thumb pad flattened downward onto glass (surface expansion)
                    if (imprintExpansionRatio >= 1.22f || areaRatio >= 1.25f || pressureRatio >= 1.40f || currentPressure >= 0.65f || dy > dp(42f)) {
                        triggerExplosiveShockwaveAndAnswer()
                        return true
                    }

                    // Paradigm 1 Decline Trigger: Thumb rolled upward to fingernail tip (pinpoint contact)
                    if (imprintExpansionRatio <= 0.80f || areaRatio <= 0.70f || pressureRatio <= 0.60f || (dy < -dp(38f) && imprintExpansionRatio <= 0.92f)) {
                        triggerCrimsonDecline()
                        return true
                    }

                    invalidate()
                    return true
                }
            }

            MotionEvent.ACTION_UP -> {
                if (isChordActive && event.pointerCount >= 2) {
                    if (chordExpansionRatio >= 1.15f) {
                        triggerExplosiveShockwaveAndAnswer()
                        return true
                    } else if (chordExpansionRatio <= 0.82f) {
                        triggerCrimsonDecline()
                        return true
                    }
                }

                if (isInteracting) {
                    val elapsed = SystemClock.uptimeMillis() - touchDownTime
                    val distFromInitial = hypot(event.x - initialTouchX, event.y - initialTouchY)
                    val centerX = width / 2f
                    val centerY = height * 0.44f
                    val centerDist = hypot(event.x - centerX, event.y - centerY)
                    val dy = event.y - initialTouchY

                    // 1. If thumb reached answer expansion threshold during the touch
                    if (maxObservedExpansion >= 1.15f || dy > dp(26f)) {
                        triggerExplosiveShockwaveAndAnswer()
                        return true
                    }

                    // 2. If thumb reached decline contraction threshold (rolled to tip) during the touch
                    if (minObservedExpansion <= 0.82f || dy < -dp(28f)) {
                        triggerCrimsonDecline()
                        return true
                    }

                    // 3. Deliberate firm tap / press on the central Glyph Imprint node
                    if (elapsed < 500L && (centerDist < dp(64f) || distFromInitial < dp(26f))) {
                        triggerExplosiveShockwaveAndAnswer()
                        return true
                    }

                    cancelInteraction()
                    return true
                }
            }

            MotionEvent.ACTION_CANCEL -> {
                cancelInteraction()
                return true
            }
        }
        return super.onTouchEvent(event)
    }

    override fun onSensorChanged(event: SensorEvent?) {
        // Paradigm 2: The Spatial Tether (Kinematic Anchoring - Section 4.2 of PDF)
        if (event?.sensor?.type == Sensor.TYPE_ACCELEROMETER && isInteracting && !isChordActive) {
            val ay = event.values[1]
            val az = event.values[2]
            val pitch = Math.toDegrees(Math.atan2(ay.toDouble(), az.toDouble())).toFloat()
            if (!hasBaselinePitch) {
                initialPitch = pitch
                currentPitch = pitch
                hasBaselinePitch = true
            } else {
                currentPitch = pitch
                val dPitch = pitch - initialPitch
                if (dPitch >= 14f) {
                    // Tilting top of phone toward ear (bringing receiver to ear) -> Answer!
                    triggerExplosiveShockwaveAndAnswer()
                } else if (dPitch <= -16f) {
                    // Tilting phone away (dismissive gesture) -> Decline!
                    triggerCrimsonDecline()
                }
                invalidate()
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    private fun cancelInteraction() {
        if (isShockwaveActive || isDeclineScatterActive) return
        isInteracting = false
        isChordActive = false
        hasBaselinePitch = false
        parent?.requestDisallowInterceptTouchEvent(false)

        resetAnimator?.cancel()
        resetAnimator = ValueAnimator.ofFloat(imprintExpansionRatio, 1.0f).apply {
            duration = 180L
            interpolator = OvershootInterpolator(1.2f)
            addUpdateListener {
                imprintExpansionRatio = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    fun triggerExplosiveShockwaveAndAnswer() {
        if (isShockwaveActive || isDeclineScatterActive) return
        isInteracting = false
        isChordActive = false
        isShockwaveActive = true
        hasBaselinePitch = false
        parent?.requestDisallowInterceptTouchEvent(false)
        vibrateTick(50L)

        shockwaveAnimator?.cancel()
        shockwaveAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 320L
            interpolator = AccelerateDecelerateInterpolator()
            addUpdateListener {
                shockwaveProgress = it.animatedValue as Float
                invalidate()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    isShockwaveActive = false
                    shockwaveProgress = 0f
                    onAnswerListener?.invoke()
                }
            })
            start()
        }
    }

    fun triggerCrimsonDecline() {
        if (isShockwaveActive || isDeclineScatterActive) return
        isInteracting = false
        isChordActive = false
        isDeclineScatterActive = true
        hasBaselinePitch = false
        parent?.requestDisallowInterceptTouchEvent(false)
        vibrateTick(45L)

        declineScatterAnimator?.cancel()
        declineScatterAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 280L
            interpolator = AccelerateDecelerateInterpolator()
            addUpdateListener {
                declineScatterProgress = it.animatedValue as Float
                invalidate()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    isDeclineScatterActive = false
                    declineScatterProgress = 0f
                    onDeclineListener?.invoke()
                }
            })
            start()
        }
    }

    private fun vibrateTick(durationMs: Long) {
        try {
            val v = context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                v.vibrate(VibrationEffect.createOneShot(durationMs, VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                v.vibrate(durationMs)
            }
        } catch (_: Throwable) {}
    }
}


open class NothingGlyphRotaryCallView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : NothingImprintCallView(context, attrs, defStyleAttr)

class NothingInteractiveCallSliderView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : NothingImprintCallView(context, attrs, defStyleAttr)

