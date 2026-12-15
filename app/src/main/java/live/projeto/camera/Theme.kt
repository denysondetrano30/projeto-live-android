package live.projeto.camera

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.util.TypedValue
import android.view.Gravity
import android.widget.TextView

/** Cores e letras do somun (igual ao Theme.swift do iPhone). */
object Theme {
    val BLACK = Color.rgb(0x14, 0x14, 0x14)
    val PANEL = Color.rgb(0x1C, 0x1C, 0x1C)
    val PANEL2 = Color.rgb(0x23, 0x23, 0x23)
    val LINE = Color.rgb(0x2A, 0x2A, 0x2A)
    val LINE2 = Color.rgb(0x3A, 0x3A, 0x3A)
    val TEXT = Color.rgb(0xF2, 0xF2, 0xF2)
    val GRAY = Color.rgb(0x8C, 0x8C, 0x8C)
    val GRAY2 = Color.rgb(0xA8, 0xA8, 0xA8)
    val RED = Color.rgb(0xE5, 0x48, 0x3B)
    val GREEN = Color.rgb(0x2F, 0xBF, 0x71)

    /** Preto meio transparente, para o que fica por cima da imagem. */
    val SHADE = Color.argb(153, 0x14, 0x14, 0x14)

    enum class Weight { LIGHT, REGULAR, SEMIBOLD, HEAVY }

    private val cache = HashMap<Weight, Typeface>()

    fun font(context: Context, weight: Weight): Typeface = cache.getOrPut(weight) {
        val id = when (weight) {
            Weight.LIGHT -> R.font.outfit_extralight
            Weight.REGULAR -> R.font.outfit_regular
            Weight.SEMIBOLD -> R.font.outfit_semibold
            Weight.HEAVY -> R.font.outfit_extrabold
        }
        try {
            context.resources.getFont(id)
        } catch (_: Exception) {
            if (weight == Weight.HEAVY || weight == Weight.SEMIBOLD) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        }
    }
}

/** Atalhos para montar as telas em código. */
class Ui(val context: Context) {
    fun dp(value: Float): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, context.resources.displayMetrics).toInt()

    fun round(color: Int, radius: Float, stroke: Int = 0, strokeColor: Int = 0) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
        if (stroke > 0) setStroke(dp(stroke.toFloat()), strokeColor)
    }

    fun text(size: Float, weight: Theme.Weight = Theme.Weight.REGULAR, color: Int = Theme.TEXT): TextView =
        TextView(context).apply {
            setTextColor(color)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
            typeface = Theme.font(context, weight)
            includeFontPadding = false
        }

    /** "cam." (palavra grossa e o ponto vermelho), como no ícone. */
    fun mark(size: Float, word: String = "cam"): TextView = text(size, Theme.Weight.HEAVY).apply {
        val s = SpannableStringBuilder("$word.")
        s.setSpan(ForegroundColorSpan(Theme.RED), word.length, word.length + 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        text = s
    }

    /** "somun" ("som" fino + "un" grosso). */
    fun somun(size: Float): TextView = text(size, Theme.Weight.LIGHT).apply {
        val s = SpannableStringBuilder("somun")
        s.setSpan(TypefaceSpanCompat(Theme.font(context, Theme.Weight.HEAVY)), 3, 5, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        text = s
    }

    /** Botão principal: branco com letra preta. */
    fun primary(label: String, onClick: () -> Unit): TextView = text(17f, Theme.Weight.SEMIBOLD, Theme.BLACK).apply {
        text = label
        gravity = Gravity.CENTER
        background = round(Color.WHITE, 12f)
        setPadding(dp(22f), 0, dp(22f), 0)
        minHeight = dp(48f)
        setOnClickListener { onClick() }
    }

    /** Botão secundário: contorno claro. */
    fun secondary(label: String, onClick: () -> Unit): TextView = text(15f, Theme.Weight.SEMIBOLD).apply {
        text = label
        gravity = Gravity.CENTER
        background = round(Theme.PANEL2, 12f, 1, Theme.LINE2)
        setPadding(dp(18f), 0, dp(18f), 0)
        minHeight = dp(44f)
        setOnClickListener { onClick() }
    }

    /** Cápsula que acende (branca) quando ativa. */
    fun chip(label: String, onClick: () -> Unit): TextView = text(15f, Theme.Weight.SEMIBOLD).apply {
        text = label
        gravity = Gravity.CENTER
        setPadding(dp(12f), 0, dp(12f), 0)
        minWidth = dp(44f)
        minHeight = dp(40f)
        setChip(this, false)
        setOnClickListener { onClick() }
    }

    fun setChip(view: TextView, active: Boolean) {
        view.background = if (active) round(Color.WHITE, 20f) else round(Theme.SHADE, 20f, 1, Color.argb(38, 255, 255, 255))
        view.setTextColor(if (active) Theme.BLACK else Color.WHITE)
    }
}

/** Troca só a letra de um trecho do texto (TypefaceSpan(Typeface) é só do Android 9 em diante). */
class TypefaceSpanCompat(private val face: Typeface) : android.text.style.MetricAffectingSpan() {
    override fun updateDrawState(paint: android.text.TextPaint) {
        paint.typeface = face
    }

    override fun updateMeasureState(paint: android.text.TextPaint) {
        paint.typeface = face
    }
}
