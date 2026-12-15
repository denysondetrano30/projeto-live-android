package live.projeto.camera

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.util.TypedValue
import android.view.TextureView
import android.view.View
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Lê a imagem da tela algumas vezes por segundo (pequena, 480x270) e faz as ferramentas Pro
 * (igual ao FrameAnalyzer.swift): zebra (partes estouradas, acima de 95%), realce de foco (bordas
 * nítidas em amarelo), histograma e o brilho médio (para acertar a luz quando um controle está no A).
 * Nada disso vai para a imagem enviada ao somun live.
 */
class FrameAnalyzer(private val view: TextureView) {
    @Volatile var zebra = false
    @Volatile var peaking = false
    @Volatile var histogram = false
    @Volatile var meter = false

    /** Resultado (na thread da tela): desenho por cima da imagem (ou null), barras do histograma e brilho médio. */
    var onResult: ((Bitmap?, FloatArray?, Float) -> Unit)? = null

    private val ui = Handler(Looper.getMainLooper())
    private val thread = HandlerThread("somun-analise").also { it.start() }
    private val worker = Handler(thread.looper)
    private val small = Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
    private val overlays = arrayOf(
        Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888),
        Bitmap.createBitmap(W, H, Bitmap.Config.ARGB_8888)
    )
    private var next = 0
    private val pixels = IntArray(W * H)
    private val luma = IntArray(W * H)
    private val marks = IntArray(W * H)
    private var busy = false
    private var running = false

    private val loop = object : Runnable {
        override fun run() {
            if (!running) return
            grab()
            ui.postDelayed(this, INTERVAL_MS)
        }
    }

    fun start() {
        if (running) return
        running = true
        ui.post(loop)
    }

    fun stop() {
        running = false
        ui.removeCallbacks(loop)
    }

    private val active: Boolean
        get() = zebra || peaking || histogram || meter

    private fun grab() {
        if (!active) {
            onResult?.invoke(null, null, -1f)
            return
        }
        if (busy || !view.isAvailable) return
        try {
            view.getBitmap(small)
            small.getPixels(pixels, 0, W, 0, 0, W, H)
        } catch (_: Exception) {
            return
        }
        busy = true
        val wantZebra = zebra
        val wantPeaking = peaking
        val wantHistogram = histogram
        worker.post {
            val result = analyze(wantZebra, wantPeaking, wantHistogram)
            ui.post {
                busy = false
                onResult?.invoke(result.first, result.second, result.third)
            }
        }
    }

    private fun analyze(wantZebra: Boolean, wantPeaking: Boolean, wantHistogram: Boolean): Triple<Bitmap?, FloatArray?, Float> {
        val bins = IntArray(BINS)
        var sum = 0L
        for (i in 0 until W * H) {
            val p = pixels[i]
            val y = (54 * ((p shr 16) and 0xFF) + 183 * ((p shr 8) and 0xFF) + 19 * (p and 0xFF)) shr 8
            luma[i] = y
            sum += y
            bins[(y * BINS) shr 8]++
        }
        val mean = sum.toFloat() / (W * H) / 255f

        var overlay: Bitmap? = null
        if (wantZebra || wantPeaking) {
            for (yy in 0 until H) {
                val row = yy * W
                for (x in 0 until W) {
                    val i = row + x
                    val y = luma[i]
                    var color = 0
                    if (wantPeaking && x < W - 1 && yy < H - 1) {
                        val g = abs(luma[i + 1] - y) + abs(luma[i + W] - y)
                        if (g >= PEAK_THRESHOLD) color = PEAK_COLOR
                    }
                    if (color == 0 && wantZebra && y >= ZEBRA_LEVEL) {
                        color = if (((x + yy) / 4) % 2 == 0) ZEBRA_LIGHT else ZEBRA_DARK
                    }
                    marks[i] = color
                }
            }
            val bitmap = overlays[next]
            next = 1 - next
            bitmap.setPixels(marks, 0, W, 0, 0, W, H)
            overlay = bitmap
        }

        var bars: FloatArray? = null
        if (wantHistogram) {
            val top = sqrt((bins.maxOrNull() ?: 1).toFloat().coerceAtLeast(1f))
            bars = FloatArray(BINS) { sqrt(bins[it].toFloat()) / top }
        }
        return Triple(overlay, bars, mean)
    }

    companion object {
        private const val W = 480
        private const val H = 270
        private const val BINS = 64
        private const val INTERVAL_MS = 120L
        private const val ZEBRA_LEVEL = 242 // 95%
        private const val PEAK_THRESHOLD = 40
        private val PEAK_COLOR = Color.rgb(255, 214, 10)
        private val ZEBRA_LIGHT = Color.argb(210, 255, 255, 255)
        private val ZEBRA_DARK = Color.argb(210, 0, 0, 0)
    }
}

/** O histograma (embaixo, à esquerda). */
class HistogramView(context: Context) : View(context) {
    var bars: FloatArray? = null
        set(value) {
            field = value
            invalidate()
        }

    private fun dp(value: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value, resources.displayMetrics)

    private val back = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(153, 20, 20, 20) }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(190, 255, 255, 255) }
    private val path = Path()

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val radius = dp(8f)
        canvas.drawRoundRect(RectF(0f, 0f, w, h), radius, radius, back)
        val values = bars ?: return
        if (values.size < 2) return
        val pad = dp(6f)
        val iw = w - 2 * pad
        val ih = h - 2 * pad
        path.reset()
        path.moveTo(pad, pad + ih)
        values.forEachIndexed { index, bar ->
            path.lineTo(pad + iw * index / (values.size - 1), pad + ih - ih * bar.coerceIn(0f, 1f))
        }
        path.lineTo(pad + iw, pad + ih)
        path.close()
        canvas.drawPath(path, fill)
    }
}
