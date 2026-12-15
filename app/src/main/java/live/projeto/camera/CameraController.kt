package live.projeto.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.ColorSpaceTransform
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.RggbChannelVector
import android.media.MediaCodec
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Range
import android.util.Size
import android.view.Surface
import android.view.TextureView
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * Cuida da câmera traseira (Camera2): mostra a imagem na tela e desenha cada quadro no codificador
 * ([VideoEncoder]). Tem o zoom, as lentes e os controles Pro (igual ao somun cam 0.13 do iPhone):
 * ISO, obturador, branco (Kelvin e matiz), foco, resolução, quadros por segundo e estabilizar.
 *
 * Os controles manuais dependem do aparelho: sem "MANUAL_SENSOR" (comum nos mais simples) ISO,
 * obturador e foco ficam só no A; sem "MANUAL_POST_PROCESSING" o branco fica só no A.
 */
class CameraController(private val context: Context) {
    sealed class Status {
        object Starting : Status()
        object Running : Status()
        class Failed(val message: String) : Status()
    }

    /** Uma lente (ou um zoom pronto): [ratio] é o zoom em relação à lente principal (1×). */
    data class Lens(val label: String, val cameraId: String, val ratio: Float)

    /** O que a tela mostra dos controles Pro. */
    data class ProState(
        val iso: Int,
        val isoAuto: Boolean,
        val shutterNs: Long,
        val shutterAuto: Boolean,
        val kelvin: Int,
        val tint: Int,
        val whiteAuto: Boolean,
        val focus: Float,
        val focusAuto: Boolean,
        val canExposure: Boolean,
        val canWhite: Boolean,
        val canFocus: Boolean,
        val canStabilize: Boolean,
        val isoStops: List<Int>,
        val shutterStops: List<Long>,
        val zoom: Float,
        val minZoom: Float,
        val maxZoom: Float,
        val lenses: List<Lens>,
        val currentLens: String,
        val aperture: Float,
        val height: Int,
        val fps: Int,
        val heights: List<Int>,
        val fpsOptions: List<Int>,
        val stabilize: Boolean
    ) {
        /** Um no A e o outro manual: o app acerta a luz pela imagem. */
        val needsMeter: Boolean
            get() = canExposure && (isoAuto != shutterAuto)
    }

    /** O que a pessoa escolheu (guardado no aparelho). */
    private class Wanted {
        var isoAuto = true
        var iso = 400
        var shutterAuto = true
        var shutterNs = 1_000_000_000L / 50
        var whiteAuto = true
        var kelvin = 5600
        var tint = 0
        var focusAuto = true
        var focus = 1f
        var height = 1080
        var fps = 30
        var stabilize = true
        var lensLabel = "1×"

        fun toJson(): String = JSONObject()
            .put("isoAuto", isoAuto).put("iso", iso)
            .put("shutterAuto", shutterAuto).put("shutterNs", shutterNs)
            .put("whiteAuto", whiteAuto).put("kelvin", kelvin).put("tint", tint)
            .put("focusAuto", focusAuto).put("focus", focus.toDouble())
            .put("height", height).put("fps", fps).put("stabilize", stabilize)
            .put("lensLabel", lensLabel)
            .toString()

        companion object {
            fun from(text: String?): Wanted {
                val w = Wanted()
                if (text == null) return w
                try {
                    val j = JSONObject(text)
                    w.isoAuto = j.optBoolean("isoAuto", w.isoAuto)
                    w.iso = j.optInt("iso", w.iso)
                    w.shutterAuto = j.optBoolean("shutterAuto", w.shutterAuto)
                    w.shutterNs = j.optLong("shutterNs", w.shutterNs)
                    w.whiteAuto = j.optBoolean("whiteAuto", w.whiteAuto)
                    w.kelvin = j.optInt("kelvin", w.kelvin)
                    w.tint = j.optInt("tint", w.tint)
                    w.focusAuto = j.optBoolean("focusAuto", w.focusAuto)
                    w.focus = j.optDouble("focus", w.focus.toDouble()).toFloat()
                    w.height = j.optInt("height", w.height)
                    w.fps = j.optInt("fps", w.fps)
                    w.stabilize = j.optBoolean("stabilize", w.stabilize)
                    w.lensLabel = j.optString("lensLabel", w.lensLabel)
                } catch (_: Exception) {
                }
                return w
            }
        }
    }

    @Volatile var onStatus: ((Status) -> Unit)? = null
    /** Os valores Pro mudaram (chamado na thread da câmera). */
    @Volatile var onPro: ((ProState) -> Unit)? = null
    /** É preciso religar a câmera; true = com um codificador novo (tamanho ou quadros mudaram). */
    @Volatile var onRestart: ((Boolean) -> Unit)? = null
    /** Brilho médio da imagem (0–1), medido na tela; -1 = sem medida. */
    @Volatile var meanLuma = -1f

    private val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val prefs = context.getSharedPreferences("somun.pro", Context.MODE_PRIVATE)
    private val thread = HandlerThread("somun-camera").also { it.start() }
    private val handler = Handler(thread.looper)
    private val wanted = Wanted.from(prefs.getString("wanted", null))

    private val mainId: String?
    private var cameraId: String?
    private var chars: CameraCharacteristics?
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var request: CaptureRequest.Builder? = null
    private var previewSurface: Surface? = null
    private var encoderSurface: Surface? = null
    private var zoom = 1f
    private var displayRotation = Surface.ROTATION_90
    private val lenses = mutableListOf<Lens>()
    private var white: WhiteModel? = null

    // Últimos valores que a câmera usou (de cada quadro).
    private var lastIso = 400
    private var lastExposure = 1_000_000_000L / 60
    private var lastGains: RggbChannelVector? = null
    private var autoGains: RggbChannelVector? = null
    private var autoTransform: ColorSpaceTransform? = null
    private var lastFocusDistance = 0f
    private var lastAperture = 0f
    // Luz em uso quando um dos dois está no A (o app acerta pela imagem).
    private var useIso = 400
    private var useShutter = 1_000_000_000L / 50
    private var lastPublished: ProState? = null

    /** Tamanho da imagem enviada (1080p ou 720p, conforme a escolha e o aparelho). */
    @Volatile var videoSize: Size = Size(1920, 1080)
        private set
    @Volatile var fps: Int = 30
        private set

    init {
        val backs = manager.cameraIdList.filter {
            manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) ==
                CameraCharacteristics.LENS_FACING_BACK
        }
        mainId = backs.firstOrNull() ?: manager.cameraIdList.firstOrNull()
        findLenses(backs)
        val start = lenses.firstOrNull { it.label == wanted.lensLabel } ?: lenses.firstOrNull { it.ratio == 1f }
        cameraId = start?.cameraId ?: mainId
        chars = cameraId?.let { manager.getCameraCharacteristics(it) }
        zoom = start?.ratio ?: 1f
        chars?.let { c ->
            // A hora dos quadros: tempo real (com tela desligada) ou monotônico. O PTS segue o mesmo.
            PhoneClock.useRealtime = c.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE) ==
                CameraMetadata.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME
        }
        chooseFormat()
        white = chars?.let { WhiteModel(it) }
        useIso = wanted.iso
        useShutter = wanted.shutterNs
        handler.post { handler.postDelayed(tick, TICK_MS) }
    }

    // ---------------------------------------------------------------------------------------------
    // Ligar e desligar

    /** Liga a câmera com a tela ([texture]) e o codificador ([encoder]). */
    @SuppressLint("MissingPermission")
    fun open(texture: SurfaceTexture, encoder: Surface, rotation: Int) {
        handler.post {
            displayRotation = rotation
            if (device != null) return@post
            val id = cameraId ?: run {
                onStatus?.invoke(Status.Failed("Câmera não encontrada"))
                return@post
            }
            texture.setDefaultBufferSize(videoSize.width, videoSize.height)
            previewSurface = Surface(texture)
            encoderSurface = encoder
            onStatus?.invoke(Status.Starting)
            try {
                manager.openCamera(id, object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        device = camera
                        startSession(camera)
                    }

                    override fun onDisconnected(camera: CameraDevice) {
                        camera.close()
                        if (device === camera) device = null
                    }

                    override fun onError(camera: CameraDevice, error: Int) {
                        camera.close()
                        if (device === camera) device = null
                        onStatus?.invoke(Status.Failed("Erro da câmera ($error)"))
                    }
                }, handler)
            } catch (e: Exception) {
                onStatus?.invoke(Status.Failed(e.message ?: "Erro ao abrir a câmera"))
            }
        }
    }

    /** Desliga; [then] roda depois (na thread da câmera), com a câmera já solta. */
    fun close(then: (() -> Unit)? = null) {
        handler.post {
            closeNow()
            then?.invoke()
        }
    }

    private fun closeNow() {
        try {
            session?.close()
        } catch (_: Exception) {
        }
        session = null
        request = null
        device?.close()
        device = null
        previewSurface?.release()
        previewSurface = null
    }

    @Suppress("DEPRECATION")
    private fun startSession(camera: CameraDevice) {
        val preview = previewSurface ?: return
        val encoder = encoderSurface ?: return
        try {
            camera.createCaptureSession(listOf(preview, encoder), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(newSession: CameraCaptureSession) {
                    if (device !== camera) {
                        newSession.close()
                        return
                    }
                    session = newSession
                    val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
                    builder.addTarget(preview)
                    builder.addTarget(encoder)
                    builder.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
                    request = builder
                    applyAll()
                    onStatus?.invoke(Status.Running)
                    publish(force = true)
                }

                override fun onConfigureFailed(failedSession: CameraCaptureSession) {
                    onStatus?.invoke(Status.Failed("A câmera não aceitou a configuração"))
                }
            }, handler)
        } catch (e: Exception) {
            onStatus?.invoke(Status.Failed(e.message ?: "Erro ao ligar a câmera"))
        }
    }

    private val captureCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, result: TotalCaptureResult) {
            result.get(CaptureResult.SENSOR_SENSITIVITY)?.let { lastIso = it }
            result.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.let { lastExposure = it }
            result.get(CaptureResult.COLOR_CORRECTION_GAINS)?.let {
                lastGains = it
                if (wanted.whiteAuto) autoGains = it
            }
            if (wanted.whiteAuto) result.get(CaptureResult.COLOR_CORRECTION_TRANSFORM)?.let { autoTransform = it }
            result.get(CaptureResult.LENS_FOCUS_DISTANCE)?.let { lastFocusDistance = it }
            result.get(CaptureResult.LENS_APERTURE)?.let { lastAperture = it }
        }
    }

    private fun repeatRequest() {
        val builder = request ?: return
        try {
            session?.setRepeatingRequest(builder.build(), captureCallback, handler)
        } catch (_: Exception) {
        }
    }

    // ---------------------------------------------------------------------------------------------
    // O que o aparelho permite

    private fun capabilities(): IntArray =
        chars?.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)

    private val canManualSensor: Boolean
        get() = capabilities().contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR)

    private val canExposure: Boolean
        get() = canManualSensor &&
            chars?.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_MODES)?.contains(CameraMetadata.CONTROL_AE_MODE_OFF) == true

    private val minFocus: Float
        get() = chars?.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f

    private val canFocus: Boolean
        get() = canManualSensor && minFocus > 0f

    private val canWhite: Boolean
        get() = capabilities().contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_POST_PROCESSING) &&
            chars?.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES)?.contains(CameraMetadata.CONTROL_AWB_MODE_OFF) == true

    private val canStabilize: Boolean
        get() = chars?.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES)
            ?.contains(CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON) == true

    private fun isoStops(): List<Int> {
        val range = chars?.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE) ?: return emptyList()
        val list = ISO_LIST.filter { it in range.lower..range.upper }
        return list.ifEmpty { listOf(range.lower, range.upper) }
    }

    private fun shutterStops(): List<Long> {
        val range = chars?.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE) ?: return emptyList()
        val longest = 1_000_000_000L / fps
        return SHUTTER_LIST.map { 1_000_000_000L / it }
            .filter { it <= longest + longest / 100 && it in range.lower..range.upper }
    }

    private fun clampIso(value: Int): Int {
        val range = chars?.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE) ?: return value
        return value.coerceIn(range.lower, range.upper)
    }

    private fun clampShutter(value: Long): Long {
        val range = chars?.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE) ?: return value
        val longest = 1_000_000_000L / fps
        return value.coerceIn(range.lower, min(range.upper, longest))
    }

    // ---------------------------------------------------------------------------------------------
    // Lentes e zoom

    private fun zoomRatioRange(c: CameraCharacteristics?): Range<Float>? =
        if (Build.VERSION.SDK_INT >= 30 && c != null) c.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) else null

    private fun maxDigital(c: CameraCharacteristics?): Float =
        c?.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f

    /** Ângulo de visão relativo: maior = mais fechado. */
    private fun reach(c: CameraCharacteristics): Float? {
        val focal = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: return null
        val sensor = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE) ?: return null
        if (sensor.width <= 0f) return null
        return focal / sensor.width
    }

    private fun findLenses(backs: List<String>) {
        val main = mainId ?: return
        val mainChars = manager.getCameraCharacteristics(main)
        val ratios = zoomRatioRange(mainChars)
        val mainMax = min(ratios?.upper ?: maxDigital(mainChars), ZOOM_LIMIT)
        if (ratios != null && ratios.lower < 0.95f) {
            // Android 11+: a câmera principal já troca para a grande-angular pelo zoom.
            lenses.add(Lens(zoomLabel(ratios.lower), main, ratios.lower))
        } else {
            // Grande-angular separada (outro número de câmera), se o aparelho mostrar.
            val mainReach = reach(mainChars)
            if (mainReach != null) {
                backs.filter { it != main }.mapNotNull { id ->
                    val c = manager.getCameraCharacteristics(id)
                    val r = reach(c) ?: return@mapNotNull null
                    val ratio = r / mainReach
                    if (ratio < 0.8f && sizeFor(c, 720) != null) Lens(zoomLabel(ratio), id, ratio) else null
                }.minByOrNull { it.ratio }?.let { lenses.add(it) }
            }
        }
        lenses.add(Lens("1×", main, 1f))
        for (step in listOf(2f, 3f)) if (step <= mainMax + 0.01f) lenses.add(Lens(zoomLabel(step), main, step))
    }

    private fun usesRatio(): Boolean = cameraId == mainId && zoomRatioRange(chars) != null

    /** Menor e maior zoom (em relação à lente 1×) da câmera aberta agora. */
    private fun zoomLimits(): Pair<Float, Float> {
        val c = chars
        if (usesRatio()) {
            val r = zoomRatioRange(c)!!
            return r.lower to min(r.upper, ZOOM_LIMIT)
        }
        val base = baseRatio()
        return base to min(base * maxDigital(c), ZOOM_LIMIT)
    }

    private fun baseRatio(): Float =
        if (cameraId == mainId) 1f else lenses.firstOrNull { it.cameraId == cameraId }?.ratio ?: 1f

    /** Botões das lentes. */
    fun selectLens(lens: Lens) {
        handler.post {
            wanted.lensLabel = lens.label
            save()
            if (lens.cameraId == cameraId) {
                zoom = lens.ratio
                applyAll()
                publish(force = true)
                return@post
            }
            // Outra câmera do aparelho: religa.
            val oldSize = videoSize
            val oldFps = fps
            cameraId = lens.cameraId
            chars = manager.getCameraCharacteristics(lens.cameraId)
            white = chars?.let { WhiteModel(it) }
            zoom = lens.ratio
            chooseFormat()
            autoGains = null
            autoTransform = null
            closeNow()
            onRestart?.invoke(videoSize != oldSize || fps != oldFps)
        }
    }

    fun setZoom(target: Float) {
        handler.post {
            val (low, high) = zoomLimits()
            zoom = target.coerceIn(low, high)
            applyAll()
            publish(force = true)
        }
    }

    /** Pinça: [factor] > 1 aproxima. */
    fun pinch(factor: Float) {
        handler.post {
            val (low, high) = zoomLimits()
            zoom = (zoom * factor).coerceIn(low, high)
            applyAll()
            publish(force = true)
        }
    }

    private fun applyZoom(builder: CaptureRequest.Builder) {
        if (usesRatio() && Build.VERSION.SDK_INT >= 30) {
            builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, zoom)
            return
        }
        builder.set(CaptureRequest.SCALER_CROP_REGION, cropRect())
    }

    private fun cropRect(): Rect {
        val active = chars?.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return Rect(0, 0, 1, 1)
        val crop = (zoom / baseRatio()).coerceIn(1f, maxDigital(chars))
        val w = (active.width() / crop).toInt()
        val h = (active.height() / crop).toInt()
        val left = (active.width() - w) / 2
        val top = (active.height() - h) / 2
        return Rect(left, top, left + w, top + h)
    }

    // ---------------------------------------------------------------------------------------------
    // Resolução e quadros por segundo

    private fun sizeFor(c: CameraCharacteristics?, height: Int): Size? {
        val map = c?.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return null
        val sizes = map.getOutputSizes(MediaCodec::class.java) ?: return null
        val width = height * 16 / 9
        return sizes.firstOrNull { it.width == width && it.height == height }
    }

    private fun heights(): List<Int> = listOf(1080, 720).filter { sizeFor(chars, it) != null }

    private fun fpsRange(f: Int): Range<Int>? {
        val ranges = chars?.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES) ?: return null
        return ranges.firstOrNull { it.lower == f && it.upper == f } ?: ranges.filter { it.upper == f }.maxByOrNull { it.lower }
    }

    private fun fpsOptions(size: Size): List<Int> {
        val map = chars?.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        return FPS_LIST.filter { f ->
            if (fpsRange(f) == null) return@filter false
            val minDuration = try {
                map?.getOutputMinFrameDuration(MediaCodec::class.java, size) ?: 0L
            } catch (_: Exception) {
                0L
            }
            minDuration <= 1_000_000_000L / f + 1_000_000L
        }
    }

    private fun chooseFormat() {
        val c = chars
        val size = sizeFor(c, wanted.height) ?: sizeFor(c, 1080) ?: sizeFor(c, 720) ?: fallbackSize(c)
        videoSize = size
        val options = fpsOptions(size)
        fps = when {
            wanted.fps in options -> wanted.fps
            30 in options -> 30
            else -> options.lastOrNull { it <= 30 } ?: 30
        }
    }

    private fun fallbackSize(c: CameraCharacteristics?): Size {
        val sizes = c?.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)?.getOutputSizes(MediaCodec::class.java)
            ?: return Size(1280, 720)
        return sizes.filter { it.width * 9 == it.height * 16 && it.width <= 1920 }.maxByOrNull { it.width } ?: Size(1280, 720)
    }

    fun setFormat(height: Int, newFps: Int) {
        handler.post {
            wanted.height = height
            wanted.fps = newFps
            save()
            val oldSize = videoSize
            val oldFps = fps
            chooseFormat()
            if (videoSize != oldSize || fps != oldFps) {
                useShutter = clampShutter(useShutter)
                wanted.shutterNs = clampShutter(wanted.shutterNs)
                closeNow()
                onRestart?.invoke(true)
            } else {
                publish(force = true)
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Controles Pro

    fun setIso(auto: Boolean, value: Int? = null) {
        handler.post {
            if (!canExposure) return@post
            seedExposure()
            wanted.isoAuto = auto
            if (!auto) {
                wanted.iso = clampIso(value ?: wanted.iso)
                useIso = wanted.iso
            }
            save()
            applyAll()
            publish(force = true)
        }
    }

    fun setShutter(auto: Boolean, value: Long? = null) {
        handler.post {
            if (!canExposure) return@post
            seedExposure()
            wanted.shutterAuto = auto
            if (!auto) {
                wanted.shutterNs = clampShutter(value ?: wanted.shutterNs)
                useShutter = wanted.shutterNs
            }
            save()
            applyAll()
            publish(force = true)
        }
    }

    /** Saindo do tudo-automático: começa da luz que a câmera estava usando. */
    private fun seedExposure() {
        if (wanted.isoAuto && wanted.shutterAuto) {
            useIso = clampIso(lastIso)
            useShutter = clampShutter(lastExposure)
            wanted.iso = useIso
            wanted.shutterNs = useShutter
        }
    }

    /** Branco e matiz andam juntos (A ou manual). */
    fun setWhite(auto: Boolean, kelvin: Int? = null, tint: Int? = null) {
        handler.post {
            if (!canWhite) return@post
            if (!auto && wanted.whiteAuto && kelvin == null) {
                // Saindo do A: começa do branco que a câmera estava usando.
                estimatedKelvin()?.let { wanted.kelvin = it }
                wanted.tint = 0
            }
            wanted.whiteAuto = auto
            kelvin?.let { wanted.kelvin = it.coerceIn(KELVIN_MIN, KELVIN_MAX) }
            tint?.let { wanted.tint = it.coerceIn(-TINT_MAX, TINT_MAX) }
            save()
            applyAll()
            publish(force = true)
        }
    }

    fun setFocus(auto: Boolean, value: Float? = null) {
        handler.post {
            if (!canFocus) return@post
            if (!auto && wanted.focusAuto && value == null) wanted.focus = focusFromDistance(lastFocusDistance)
            wanted.focusAuto = auto
            value?.let { wanted.focus = it.coerceIn(0f, 1f) }
            save()
            applyAll()
            publish(force = true)
        }
    }

    fun setStabilize(on: Boolean) {
        handler.post {
            wanted.stabilize = on
            save()
            applyAll()
            publish(force = true)
        }
    }

    /** Toque: foco automático naquele ponto ([x], [y] de 0 a 1 na imagem). */
    fun focusAt(x: Float, y: Float) {
        handler.post {
            wanted.focusAuto = true
            save()
            val builder = request ?: return@post
            builder.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(region(x, y)))
            applyAll()
            publish(force = true)
        }
    }

    /** Toque longo: foca naquele ponto e trava o foco ali. */
    fun lockFocusAt(x: Float, y: Float) {
        handler.post {
            val builder = request ?: return@post
            wanted.focusAuto = true
            builder.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(region(x, y)))
            applyAll()
            if (!canFocus) return@post
            handler.postDelayed({
                wanted.focusAuto = false
                wanted.focus = focusFromDistance(lastFocusDistance)
                save()
                applyAll()
                publish(force = true)
            }, 900)
        }
    }

    private fun focusFromDistance(distance: Float): Float =
        if (minFocus <= 0f) 1f else (1f - distance / minFocus).coerceIn(0f, 1f)

    private fun region(x: Float, y: Float): MeteringRectangle {
        var nx = x.coerceIn(0f, 1f)
        var ny = y.coerceIn(0f, 1f)
        val sensor = chars?.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        val display = when (displayRotation) {
            Surface.ROTATION_0 -> 0
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            else -> 270
        }
        if ((sensor - display + 360) % 360 == 180) {
            nx = 1f - nx
            ny = 1f - ny
        }
        val area = if (usesRatio()) {
            chars?.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)?.let { Rect(0, 0, it.width(), it.height()) }
                ?: Rect(0, 0, 1, 1)
        } else cropRect()
        val half = max(area.width(), area.height()) / 20
        val cx = area.left + (nx * area.width()).toInt()
        val cy = area.top + (ny * area.height()).toInt()
        val left = (cx - half).coerceIn(area.left, area.right - 1)
        val top = (cy - half).coerceIn(area.top, area.bottom - 1)
        val right = (cx + half).coerceIn(left + 1, area.right)
        val bottom = (cy + half).coerceIn(top + 1, area.bottom)
        return MeteringRectangle(left, top, right - left, bottom - top, MeteringRectangle.METERING_WEIGHT_MAX - 1)
    }

    /** Monta o pedido com tudo que foi escolhido e manda para a câmera. */
    private fun applyAll() {
        val builder = request ?: return
        applyZoom(builder)
        // Luz.
        if (canExposure && !(wanted.isoAuto && wanted.shutterAuto)) {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
            builder.set(CaptureRequest.SENSOR_SENSITIVITY, if (wanted.isoAuto) useIso else wanted.iso)
            builder.set(CaptureRequest.SENSOR_EXPOSURE_TIME, if (wanted.shutterAuto) useShutter else wanted.shutterNs)
            builder.set(CaptureRequest.SENSOR_FRAME_DURATION, 1_000_000_000L / fps)
        } else {
            builder.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
            fpsRange(fps)?.let { builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }
        }
        // Branco.
        val gains = if (canWhite && !wanted.whiteAuto) white?.gains(wanted.kelvin, wanted.tint, autoGains) else null
        if (gains != null) {
            builder.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_OFF)
            val transform = autoTransform
            if (transform != null) {
                builder.set(CaptureRequest.COLOR_CORRECTION_MODE, CameraMetadata.COLOR_CORRECTION_MODE_TRANSFORM_MATRIX)
                builder.set(CaptureRequest.COLOR_CORRECTION_TRANSFORM, transform)
            } else {
                builder.set(CaptureRequest.COLOR_CORRECTION_MODE, CameraMetadata.COLOR_CORRECTION_MODE_HIGH_QUALITY)
            }
            builder.set(CaptureRequest.COLOR_CORRECTION_GAINS, gains)
        } else {
            builder.set(CaptureRequest.CONTROL_AWB_MODE, CameraMetadata.CONTROL_AWB_MODE_AUTO)
            builder.set(CaptureRequest.COLOR_CORRECTION_MODE, CameraMetadata.COLOR_CORRECTION_MODE_FAST)
        }
        // Foco.
        if (canFocus && !wanted.focusAuto) {
            builder.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
            builder.set(CaptureRequest.LENS_FOCUS_DISTANCE, (1f - wanted.focus) * minFocus)
        } else {
            builder.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
        }
        // Estabilizar.
        if (canStabilize) {
            builder.set(
                CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE,
                if (wanted.stabilize) CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON
                else CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF
            )
        }
        repeatRequest()
    }

    private fun estimatedKelvin(): Int? = lastGains?.let { white?.kelvinOf(it) }

    private val tick = object : Runnable {
        override fun run() {
            meter()
            publish(force = false)
            handler.postDelayed(this, TICK_MS)
        }
    }

    /** Um no A e o outro manual: acerta o que está no A pelo brilho da imagem. */
    private fun meter() {
        if (request == null || !canExposure || wanted.isoAuto == wanted.shutterAuto) return
        val mean = meanLuma
        if (mean <= 0f) return
        val error = ln(TARGET_LUMA / mean.coerceAtLeast(0.01f))
        if (abs(error) < 0.06f) return
        val step = Math.exp((error * 0.6f).toDouble()).toFloat().coerceIn(0.7f, 1.45f)
        if (wanted.isoAuto) {
            val next = clampIso((useIso * step).toInt())
            if (next == useIso) return
            useIso = next
        } else {
            val next = clampShutter((useShutter * step).toLong())
            if (next == useShutter) return
            useShutter = next
        }
        applyAll()
    }

    private fun publish(force: Boolean) {
        val (low, high) = zoomLimits()
        val manualExposure = canExposure && !(wanted.isoAuto && wanted.shutterAuto)
        val state = ProState(
            iso = if (manualExposure) (if (wanted.isoAuto) useIso else wanted.iso) else lastIso,
            isoAuto = wanted.isoAuto || !canExposure,
            shutterNs = if (manualExposure) (if (wanted.shutterAuto) useShutter else wanted.shutterNs) else lastExposure,
            shutterAuto = wanted.shutterAuto || !canExposure,
            kelvin = if (wanted.whiteAuto || !canWhite) (estimatedKelvin() ?: wanted.kelvin) else wanted.kelvin,
            tint = if (wanted.whiteAuto || !canWhite) 0 else wanted.tint,
            whiteAuto = wanted.whiteAuto || !canWhite,
            focus = if (wanted.focusAuto || !canFocus) focusFromDistance(lastFocusDistance) else wanted.focus,
            focusAuto = wanted.focusAuto || !canFocus,
            canExposure = canExposure,
            canWhite = canWhite,
            canFocus = canFocus,
            canStabilize = canStabilize,
            isoStops = isoStops(),
            shutterStops = shutterStops(),
            zoom = zoom,
            minZoom = low,
            maxZoom = high,
            lenses = lenses.toList(),
            currentLens = lenses.firstOrNull { it.cameraId == cameraId && abs(it.ratio - zoom) < 0.05f }?.label ?: "",
            aperture = lastAperture,
            height = videoSize.height,
            fps = fps,
            heights = heights(),
            fpsOptions = fpsOptions(videoSize),
            stabilize = wanted.stabilize && canStabilize
        )
        if (!force && state == lastPublished) return
        lastPublished = state
        onPro?.invoke(state)
    }

    private fun save() {
        prefs.edit().putString("wanted", wanted.toJson()).apply()
    }

    companion object {
        private const val ZOOM_LIMIT = 10f
        private const val TICK_MS = 250L
        private const val TARGET_LUMA = 0.45f
        const val KELVIN_MIN = 2500
        const val KELVIN_MAX = 10000
        const val TINT_MAX = 60
        private val ISO_LIST = listOf(
            25, 32, 40, 50, 64, 80, 100, 125, 160, 200, 250, 320, 400, 500, 640, 800, 1000, 1250, 1600,
            2000, 2500, 3200, 4000, 5000, 6400, 8000, 10000, 12800
        )
        private val SHUTTER_LIST = listOf(
            24, 25, 30, 40, 48, 50, 60, 80, 100, 120, 125, 160, 200, 250, 320, 400, 500, 640, 800,
            1000, 1250, 1600, 2000, 2500, 3200, 4000, 5000, 6400, 8000
        )
        val FPS_LIST = listOf(24, 25, 30, 50, 60)

        fun zoomLabel(value: Float): String {
            val rounded = (value * 10).toInt() / 10f
            val text = if (abs(rounded - rounded.toInt()) < 0.05f) "${rounded.toInt()}" else "%.1f".format(rounded)
            return text.replace(".", ",") + "×"
        }

        /**
         * A imagem da câmera chega "de lado" na tela: gira e ajusta para preencher a [view]
         * (que já tem o formato 16:9 da imagem). Com a tela deitada, é girar 90° ou 270°.
         */
        fun configureTransform(view: TextureView, size: Size, rotation: Int) {
            val viewWidth = view.width.toFloat()
            val viewHeight = view.height.toFloat()
            if (viewWidth <= 0 || viewHeight <= 0) return
            val matrix = Matrix()
            val viewRect = RectF(0f, 0f, viewWidth, viewHeight)
            val bufferRect = RectF(0f, 0f, size.height.toFloat(), size.width.toFloat())
            val centerX = viewRect.centerX()
            val centerY = viewRect.centerY()
            if (rotation == Surface.ROTATION_90 || rotation == Surface.ROTATION_270) {
                bufferRect.offset(centerX - bufferRect.centerX(), centerY - bufferRect.centerY())
                matrix.setRectToRect(viewRect, bufferRect, Matrix.ScaleToFit.FILL)
                val scale = maxOf(viewHeight / size.height, viewWidth / size.width)
                matrix.postScale(scale, scale, centerX, centerY)
                matrix.postRotate(90f * (rotation - 2), centerX, centerY)
            } else if (rotation == Surface.ROTATION_180) {
                matrix.postRotate(180f, centerX, centerY)
            }
            view.setTransform(matrix)
        }
    }
}

/**
 * Branco em Kelvin para os ganhos de cor do sensor. Com as matrizes de calibração do aparelho (as
 * mesmas do DNG) o Kelvin é de verdade; sem elas, é relativo ao branco que o automático achou.
 */
private class WhiteModel(chars: CameraCharacteristics) {
    private val matrix1: FloatArray?
    private val matrix2: FloatArray?
    private val kelvin1: Float
    private val kelvin2: Float

    init {
        matrix1 = combined(
            chars.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM1),
            chars.get(CameraCharacteristics.SENSOR_CALIBRATION_TRANSFORM1)
        )
        matrix2 = combined(
            chars.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM2),
            chars.get(CameraCharacteristics.SENSOR_CALIBRATION_TRANSFORM2)
        ) ?: matrix1
        kelvin1 = illuminantKelvin(chars.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT1)) ?: 6504f
        kelvin2 = illuminantKelvin(chars.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT2)?.toInt()) ?: 2856f
    }

    fun gains(kelvin: Int, tint: Int, auto: RggbChannelVector?): RggbChannelVector? {
        val green = 2.0.pow(-tint / 120.0).toFloat()
        val base = neutralGains(kelvin.toFloat())
        val (r, b) = when {
            base != null -> base
            auto != null -> {
                val now = helland(kelvin.toFloat())
                val ref = helland(5600f)
                (auto.red * ref[0] / now[0]) to (auto.blue * ref[2] / now[2])
            }
            else -> return null
        }
        val low = minOf(r, green, b)
        return RggbChannelVector(r / low, green / low, green / low, b / low)
    }

    /** Kelvin que dá esses ganhos (para mostrar o número no A). */
    fun kelvinOf(gains: RggbChannelVector): Int? {
        if (matrix1 == null || gains.blue <= 0f || gains.red <= 0f) return null
        val target = ln(gains.red / gains.blue)
        var best: Int? = null
        var bestError = Float.MAX_VALUE
        var k = 2000
        while (k <= 12000) {
            val g = neutralGains(k.toFloat())
            if (g != null) {
                val error = abs(ln(g.first / g.second) - target)
                if (error < bestError) {
                    bestError = error
                    best = k
                }
            }
            k += 50
        }
        return best
    }

    /** Ganhos de vermelho e azul (verde = 1) que deixam branco a luz de [kelvin]. */
    private fun neutralGains(kelvin: Float): Pair<Float, Float>? {
        val m1 = matrix1 ?: return null
        val m2 = matrix2 ?: m1
        val inv = 1f / kelvin
        val inv1 = 1f / kelvin1
        val inv2 = 1f / kelvin2
        val weight = if (abs(inv1 - inv2) < 1e-9f) 1f else ((inv - inv2) / (inv1 - inv2)).coerceIn(0f, 1f)
        val m = FloatArray(9) { weight * m1[it] + (1 - weight) * m2[it] }
        val (x, y) = planckXy(kelvin)
        val xyz = floatArrayOf(x / y, 1f, (1 - x - y) / y)
        val n = FloatArray(3) { row -> m[row * 3] * xyz[0] + m[row * 3 + 1] * xyz[1] + m[row * 3 + 2] * xyz[2] }
        if (n[0] <= 0f || n[1] <= 0f || n[2] <= 0f) return null
        return (n[1] / n[0]) to (n[1] / n[2])
    }

    private fun combined(color: ColorSpaceTransform?, calibration: ColorSpaceTransform?): FloatArray? {
        val c = color?.let { toArray(it) } ?: return null
        val cal = calibration?.let { toArray(it) } ?: return c
        return FloatArray(9) { i ->
            val row = i / 3
            val col = i % 3
            (0 until 3).sumOf { k -> (cal[row * 3 + k] * c[k * 3 + col]).toDouble() }.toFloat()
        }
    }

    private fun toArray(t: ColorSpaceTransform) = FloatArray(9) { i -> t.getElement(i % 3, i / 3).toFloat() }

    private fun illuminantKelvin(value: Int?): Float? = when (value) {
        CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_DAYLIGHT -> 5500f
        CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_FLUORESCENT -> 4200f
        CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_TUNGSTEN -> 2850f
        CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_FLASH -> 5500f
        CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_FINE_WEATHER -> 5500f
        CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_CLOUDY_WEATHER -> 6500f
        CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_SHADE -> 7500f
        CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_DAYLIGHT_FLUORESCENT -> 6430f
        CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_DAY_WHITE_FLUORESCENT -> 5000f
        CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_COOL_WHITE_FLUORESCENT -> 4150f
        CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_WHITE_FLUORESCENT -> 3450f
        CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_STANDARD_A -> 2856f
        CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_STANDARD_B -> 4874f
        CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_STANDARD_C -> 6774f
        CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_D55 -> 5503f
        CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_D65 -> 6504f
        CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_D75 -> 7504f
        CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_D50 -> 5003f
        CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_ISO_STUDIO_TUNGSTEN -> 3200f
        else -> null
    }

    /** Cor da luz de um corpo negro em [kelvin] (curva de Kim et al.). */
    private fun planckXy(kelvin: Float): Pair<Float, Float> {
        val t = kelvin.toDouble().coerceIn(1667.0, 25000.0)
        val x = if (t <= 4000) {
            -0.2661239e9 / (t * t * t) - 0.2343589e6 / (t * t) + 0.8776956e3 / t + 0.179910
        } else {
            -3.0258469e9 / (t * t * t) + 2.1070379e6 / (t * t) + 0.2226347e3 / t + 0.240390
        }
        val y = when {
            t <= 2222 -> -1.1063814 * x * x * x - 1.34811020 * x * x + 2.18555832 * x - 0.20219683
            t <= 4000 -> -0.9549476 * x * x * x - 1.37418593 * x * x + 2.09137015 * x - 0.16748867
            else -> 3.0817580 * x * x * x - 5.87338670 * x * x + 3.75112997 * x - 0.37001483
        }
        return x.toFloat() to y.toFloat()
    }

    /** Cor aproximada (RGB) da luz de [kelvin], para quando o aparelho não tem as matrizes. */
    private fun helland(kelvin: Float): FloatArray {
        val t = kelvin / 100.0
        val r = if (t <= 66) 255.0 else 329.698727446 * (t - 60).pow(-0.1332047592)
        val g = if (t <= 66) 99.4708025861 * ln(t) - 161.1195681661 else 288.1221695283 * (t - 60).pow(-0.0755148492)
        val b = when {
            t >= 66 -> 255.0
            t <= 19 -> 0.0
            else -> 138.5177312231 * ln(t - 10) - 305.0447927307
        }
        return floatArrayOf(r.coerceIn(1.0, 255.0).toFloat(), g.coerceIn(1.0, 255.0).toFloat(), b.coerceIn(1.0, 255.0).toFloat())
    }
}
