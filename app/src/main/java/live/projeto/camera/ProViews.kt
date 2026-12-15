package live.projeto.camera

import android.annotation.SuppressLint
import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.exp
import kotlin.math.roundToInt

/** Os controles Pro (igual ao ProControls.swift): ISO · Obturador · Branco · Matiz · Foco · Lente. */
enum class ProControl { ISO, SHUTTER, WHITE, TINT, FOCUS, LENS }

object ProText {
    private fun comma(text: String) = text.replace(".", ",")

    fun iso(value: Int) = value.toString()

    fun shutter(ns: Long): String {
        if (ns <= 0) return "–"
        val seconds = ns / 1e9
        if (seconds >= 0.5) return comma(String.format(Locale.US, "%.1f\"", seconds))
        return "1/" + (1.0 / seconds).roundToInt()
    }

    fun kelvin(value: Int) = "${(value / 100.0).roundToInt() * 100}K"

    fun tint(value: Int) = when {
        value > 0 -> "+$value"
        value < 0 -> "−${-value}"
        else -> "0"
    }

    fun focus(value: Float) = (value * 100).roundToInt().toString()

    fun zoom(value: Float) = comma(String.format(Locale.US, "%.1f×", value))

    fun aperture(value: Float) = if (value > 0f) comma(String.format(Locale.US, "f/%.1f", value)) else ""
}

/** A barra de cima com os seis valores; um toque abre o controle. */
@SuppressLint("ViewConstructor")
class ProBar(private val ui: Ui, private val onTap: (ProControl) -> Unit) : LinearLayout(ui.context) {
    private class Cell(val box: LinearLayout, val value: TextView, val auto: TextView)

    private val cells = HashMap<ProControl, Cell>()

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = ui.round(Theme.SHADE, 10f)
        setPadding(ui.dp(4f), 0, ui.dp(4f), 0)
        add(ProControl.ISO, "ISO")
        add(ProControl.SHUTTER, "Obturador")
        add(ProControl.WHITE, "Branco")
        add(ProControl.TINT, "Matiz")
        add(ProControl.FOCUS, "Foco")
        add(ProControl.LENS, "Lente")
    }

    private fun add(control: ProControl, caption: String) {
        val box = LinearLayout(context).apply {
            orientation = VERTICAL
            gravity = Gravity.CENTER
            minimumWidth = ui.dp(44f)
            minimumHeight = ui.dp(40f)
            setPadding(ui.dp(6f), ui.dp(3f), ui.dp(6f), ui.dp(3f))
            setOnClickListener { onTap(control) }
        }
        box.addView(ui.text(10f, Theme.Weight.SEMIBOLD, Theme.GRAY).apply {
            text = caption
            maxLines = 1
        })
        val row = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val value = ui.text(14f, Theme.Weight.SEMIBOLD, Color.WHITE).apply { maxLines = 1 }
        val auto = ui.text(10f, Theme.Weight.HEAVY, Theme.GRAY2).apply { text = "A" }
        row.addView(value)
        row.addView(auto, LayoutParams(-2, -2).apply { leftMargin = ui.dp(3f) })
        box.addView(row, LayoutParams(-2, -2).apply { topMargin = ui.dp(2f) })
        addView(box, LayoutParams(-2, -1))
        cells[control] = Cell(box, value, auto)
    }

    fun update(state: CameraController.ProState, open: ProControl?) {
        set(ProControl.ISO, ProText.iso(state.iso), state.isoAuto, open)
        set(ProControl.SHUTTER, ProText.shutter(state.shutterNs), state.shutterAuto, open)
        set(ProControl.WHITE, ProText.kelvin(state.kelvin), state.whiteAuto, open)
        set(ProControl.TINT, ProText.tint(state.tint), state.whiteAuto, open)
        set(ProControl.FOCUS, ProText.focus(state.focus), state.focusAuto, open)
        set(ProControl.LENS, ProText.zoom(state.zoom), false, open)
    }

    private fun set(control: ProControl, value: String, auto: Boolean, open: ProControl?) {
        val cell = cells[control] ?: return
        if (cell.value.text.toString() != value) cell.value.text = value
        cell.auto.visibility = if (auto) View.VISIBLE else View.GONE
        cell.box.background = if (open == control) ui.round(Theme.PANEL2, 8f) else null
    }
}

/** A janelinha de um controle: "A | manual" e o deslizante. */
@SuppressLint("ViewConstructor")
class ProPanel(private val ui: Ui, private val camera: CameraController) : LinearLayout(ui.context) {
    private var control: ProControl? = null
    private var lastKey = ""
    private var dragging = false
    private var autoChip: TextView? = null
    private var manualChip: TextView? = null
    private var slider: SeekBar? = null
    private var valueText: TextView? = null
    private var apertureText: TextView? = null
    private val lensChips = mutableListOf<Pair<String, TextView>>()
    private var state: CameraController.ProState? = null

    init {
        orientation = VERTICAL
        background = ui.round(Color.argb(235, 0x1C, 0x1C, 0x1C), 14f, 1, Theme.LINE2)
        setPadding(ui.dp(14f), ui.dp(12f), ui.dp(14f), ui.dp(12f))
        isClickable = true
    }

    fun show(open: ProControl?, s: CameraController.ProState) {
        state = s
        if (open == null) {
            visibility = GONE
            control = null
            return
        }
        visibility = VISIBLE
        // Remonta só quando muda o controle ou as opções; senão só atualiza os valores.
        val key = "$open|${s.canExposure}|${s.canWhite}|${s.canFocus}|${s.isoStops}|${s.shutterStops}|${s.lenses}"
        if (open != control || key != lastKey) {
            control = open
            lastKey = key
            build(open, s)
        }
        refresh(open, s)
    }

    private fun build(open: ProControl, s: CameraController.ProState) {
        removeAllViews()
        autoChip = null
        manualChip = null
        slider = null
        valueText = null
        apertureText = null
        lensChips.clear()
        when (open) {
            ProControl.ISO -> {
                modeRow(s.canExposure, { camera.setIso(true) }, { camera.setIso(false) })
                sliderRow(s.isoStops.size - 1, null, null, s.canExposure) { camera.setIso(false, state?.isoStops?.getOrNull(it)) }
            }
            ProControl.SHUTTER -> {
                modeRow(s.canExposure, { camera.setShutter(true) }, { camera.setShutter(false) })
                sliderRow(s.shutterStops.size - 1, null, null, s.canExposure) {
                    camera.setShutter(false, state?.shutterStops?.getOrNull(it))
                }
            }
            ProControl.WHITE -> {
                modeRow(s.canWhite, { camera.setWhite(true) }, { camera.setWhite(false) })
                val steps = (CameraController.KELVIN_MAX - CameraController.KELVIN_MIN) / 100
                sliderRow(steps, null, null, s.canWhite) { camera.setWhite(false, kelvin = CameraController.KELVIN_MIN + it * 100) }
            }
            ProControl.TINT -> {
                modeRow(s.canWhite, { camera.setWhite(true) }, { camera.setWhite(false) })
                sliderRow(CameraController.TINT_MAX * 2, "verde", "rosa", s.canWhite) {
                    camera.setWhite(false, tint = it - CameraController.TINT_MAX)
                }
            }
            ProControl.FOCUS -> {
                modeRow(s.canFocus, { camera.setFocus(true) }, { camera.setFocus(false) })
                sliderRow(100, "perto", "longe", s.canFocus) { camera.setFocus(false, it / 100f) }
            }
            ProControl.LENS -> {
                val row = LinearLayout(context).apply {
                    orientation = HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                }
                for (lens in s.lenses) {
                    val chip = ui.chip(lens.label) { camera.selectLens(lens) }
                    lensChips.add(lens.label to chip)
                    row.addView(chip, LayoutParams(-2, -2).apply { rightMargin = ui.dp(6f) })
                }
                apertureText = ui.text(13f, Theme.Weight.SEMIBOLD, Theme.GRAY2)
                row.addView(apertureText, LayoutParams(-2, -2).apply { leftMargin = ui.dp(6f) })
                addView(row)
                sliderRow(ZOOM_STEPS, null, null, true) { index ->
                    val st = state ?: return@sliderRow
                    camera.setZoom(zoomAt(index, st))
                }
            }
        }
    }

    private fun zoomAt(index: Int, s: CameraController.ProState): Float {
        val low = ln(s.minZoom.coerceAtLeast(0.1f))
        val high = ln(s.maxZoom.coerceAtLeast(s.minZoom + 0.01f))
        return exp(low + (high - low) * index / ZOOM_STEPS)
    }

    private fun zoomIndex(s: CameraController.ProState): Int {
        val low = ln(s.minZoom.coerceAtLeast(0.1f))
        val high = ln(s.maxZoom.coerceAtLeast(s.minZoom + 0.01f))
        if (high - low < 1e-4f) return 0
        return (((ln(s.zoom.coerceAtLeast(0.1f)) - low) / (high - low)) * ZOOM_STEPS).roundToInt().coerceIn(0, ZOOM_STEPS)
    }

    private fun refresh(open: ProControl, s: CameraController.ProState) {
        val auto = when (open) {
            ProControl.ISO -> s.isoAuto
            ProControl.SHUTTER -> s.shutterAuto
            ProControl.WHITE, ProControl.TINT -> s.whiteAuto
            ProControl.FOCUS -> s.focusAuto
            ProControl.LENS -> false
        }
        autoChip?.let { ui.setChip(it, auto) }
        manualChip?.let { ui.setChip(it, !auto) }
        val (index, text) = when (open) {
            ProControl.ISO -> nearest(s.isoStops.map { it.toFloat() }, s.iso.toFloat()) to ProText.iso(s.iso)
            ProControl.SHUTTER -> nearest(s.shutterStops.map { it.toFloat() }, s.shutterNs.toFloat()) to ProText.shutter(s.shutterNs)
            ProControl.WHITE -> (s.kelvin - CameraController.KELVIN_MIN) / 100 to ProText.kelvin(s.kelvin)
            ProControl.TINT -> (s.tint + CameraController.TINT_MAX) to ProText.tint(s.tint)
            ProControl.FOCUS -> (s.focus * 100).roundToInt() to ProText.focus(s.focus)
            ProControl.LENS -> zoomIndex(s) to ProText.zoom(s.zoom)
        }
        if (!dragging) {
            slider?.progress = index
            valueText?.text = text
        }
        apertureText?.text = ProText.aperture(s.aperture)
        for ((label, chip) in lensChips) ui.setChip(chip, label == s.currentLens)
    }

    private fun nearest(list: List<Float>, value: Float): Int {
        if (list.isEmpty()) return 0
        return list.indices.minByOrNull { abs(ln(list[it].coerceAtLeast(1f)) - ln(value.coerceAtLeast(1f))) } ?: 0
    }

    private fun modeRow(can: Boolean, setAuto: () -> Unit, setManual: () -> Unit) {
        val row = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        autoChip = ui.chip("A") { setAuto() }
        manualChip = ui.chip("manual") { if (can) setManual() }.apply {
            if (!can) alpha = 0.35f
        }
        row.addView(autoChip)
        row.addView(manualChip, LayoutParams(-2, -2).apply { leftMargin = ui.dp(6f) })
        addView(row)
    }

    private fun sliderRow(max: Int, left: String?, right: String?, enabled: Boolean, onValue: (Int) -> Unit) {
        val row = LinearLayout(context).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        if (left != null) row.addView(ui.text(12f, Theme.Weight.REGULAR, Theme.GRAY2).apply { text = left })
        val bar = SeekBar(context).apply {
            this.max = max.coerceAtLeast(1)
            isEnabled = enabled && max > 0
            alpha = if (isEnabled) 1f else 0.35f
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    onValue(progress)
                    valueText?.text = previewText(progress)
                }

                override fun onStartTrackingTouch(seekBar: SeekBar) {
                    dragging = true
                }

                override fun onStopTrackingTouch(seekBar: SeekBar) {
                    dragging = false
                }
            })
        }
        slider = bar
        row.addView(bar, LayoutParams(ui.dp(260f), -2))
        if (right != null) row.addView(ui.text(12f, Theme.Weight.REGULAR, Theme.GRAY2).apply { text = right })
        valueText = ui.text(15f, Theme.Weight.SEMIBOLD, Color.WHITE).apply {
            minWidth = ui.dp(64f)
            gravity = Gravity.END
        }
        row.addView(valueText, LayoutParams(-2, -2).apply { leftMargin = ui.dp(10f) })
        addView(row, LayoutParams(-2, -2).apply { topMargin = ui.dp(10f) })
    }

    /** O valor enquanto o dedo arrasta (antes de a câmera responder). */
    private fun previewText(index: Int): String {
        val s = state ?: return ""
        return when (control) {
            ProControl.ISO -> s.isoStops.getOrNull(index)?.let { ProText.iso(it) } ?: ""
            ProControl.SHUTTER -> s.shutterStops.getOrNull(index)?.let { ProText.shutter(it) } ?: ""
            ProControl.WHITE -> ProText.kelvin(CameraController.KELVIN_MIN + index * 100)
            ProControl.TINT -> ProText.tint(index - CameraController.TINT_MAX)
            ProControl.FOCUS -> ProText.focus(index / 100f)
            ProControl.LENS -> ProText.zoom(zoomAt(index, s))
            null -> ""
        }
    }

    companion object {
        private const val ZOOM_STEPS = 200
    }
}
