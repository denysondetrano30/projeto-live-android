package live.projeto.camera

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.graphics.drawable.GradientDrawable
import android.os.BatteryManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.provider.Settings
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.TextureView
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions

/**
 * somun cam (Android), igual ao iPhone 0.13: **Entrar** (só quem está na equipe; sem conta a câmera nem
 * liga) → **Conectar** (QR do live) → **Câmera** com os controles Pro (ISO, obturador, branco, matiz,
 * foco, lente; zebra, realce, histograma, estabilizar). Borda vermelha grossa no ar, verde fina na
 * prévia (no ar vence). Avisos do diretor, intercom ("falar") e o cabo USB continuam iguais.
 */
class MainActivity : ComponentActivity() {
    private lateinit var ui: Ui
    private lateinit var account: Account
    private lateinit var camera: CameraController
    private lateinit var encoder: VideoEncoder
    private lateinit var link: PcLink
    private lateinit var usb: UsbLink
    private lateinit var audio: AudioCapture
    private lateinit var intercom: IntercomLink
    private lateinit var analyzer: FrameAnalyzer

    private lateinit var root: FrameLayout
    private lateinit var preview: TextureView
    private lateinit var overlay: ImageView
    private lateinit var grid: GridOverlay
    private lateinit var tallyBorder: View
    private lateinit var previewBorder: View
    private lateinit var stateText: TextView
    private lateinit var proBar: ProBar
    private lateinit var proPanel: ProPanel
    private lateinit var statusText: TextView
    private lateinit var titleChip: TextView
    private lateinit var noticeChip: TextView
    private lateinit var cameraMessage: TextView
    private lateinit var histogramView: HistogramView
    private lateinit var tools: LinearLayout
    private lateinit var zebraChip: TextView
    private lateinit var peakChip: TextView
    private lateinit var histogramChip: TextView
    private lateinit var stabilizeChip: TextView
    private lateinit var talkBox: LinearLayout
    private lateinit var talkButton: TextView
    private lateinit var talkHint: TextView
    private lateinit var speakingChip: TextView
    private lateinit var directorBox: LinearLayout
    private lateinit var directorText: TextView
    private lateinit var loginScreen: LinearLayout
    private lateinit var loginMessage: TextView
    private lateinit var connectScreen: FrameLayout
    private lateinit var connectWho: TextView
    private lateinit var settingsScreen: FrameLayout
    private lateinit var settingsBox: LinearLayout
    private lateinit var usbGuide: LinearLayout
    private val usbSteps = mutableListOf<TextView>()

    private val prefs by lazy { getSharedPreferences("somun.tela", MODE_PRIVATE) }
    private var pro: CameraController.ProState? = null
    private var openControl: ProControl? = null
    private var directorNumber: Long? = null
    private var directorFromUsb = false
    private var resumed = false
    private var sendingWifi = false
    private var sendingUsb = false
    private var tallyWifi = false
    private var tallyUsb = false
    private var previewWifi = false
    private var previewUsb = false
    private var connectSkipped = false
    private var lastLinkState: PcLink.State = PcLink.State.Starting
    private var usbGuideDismissed = false
    private var usbWasConnected = false
    private var talking = false
    private val ticker = Handler(Looper.getMainLooper())
    private val everySecond = object : Runnable {
        override fun run() {
            refreshUsbGuide()
            showStatus()
            ticker.postDelayed(this, 1000)
        }
    }

    private val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        openCameraIfReady()
        updateMicrophone()
    }

    private val scanner = registerForActivityResult(ScanContract()) { result ->
        val text = result.contents ?: return@registerForActivityResult
        val pairing = Pairing.parse(text)
        if (pairing == null) {
            showNotice("Este QR não é do somun live")
        } else {
            link.setPairing(pairing)
            connectSkipped = false
            showNotice("Conectado a ${pairing.sourceName}")
            showScreens()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        ui = Ui(this)
        account = Account(this)
        intent?.data?.let { account.finish(it) }
        account.onChange = { runOnUiThread { accountChanged() } }

        camera = CameraController(this)
        buildScreen()
        makeEncoder()
        link = PcLink(this)
        audio = AudioCapture(this)
        intercom = IntercomLink(this)
        usb = UsbLink(link.cameraName, intercom)
        analyzer = FrameAnalyzer(preview)

        audio.onAac = { adts, pts ->
            link.sendAudio(adts, pts)
            usb.sendAudio(adts, pts)
        }
        audio.onIntercom = { frame -> intercom.captured(frame) }
        link.onNeedKeyFrame = { encoder.requestKeyFrame() }
        link.onState = { state -> runOnUiThread { showLink(state) } }
        link.onSending = { value ->
            runOnUiThread {
                sendingWifi = value
                updateMicrophone()
            }
        }
        link.control.onTally = { value -> runOnUiThread { tallyWifi = value; showTally() } }
        link.control.onPreview = { value -> runOnUiThread { previewWifi = value; showTally() } }
        usb.onNeedKeyFrame = { encoder.requestKeyFrame() }
        usb.onSending = { value ->
            runOnUiThread {
                sendingUsb = value
                updateMicrophone()
                showLink(lastLinkState)
                showScreens()
            }
        }
        usb.onTally = { value -> runOnUiThread { tallyUsb = value; showTally() } }
        usb.onPreview = { value -> runOnUiThread { previewUsb = value; showTally() } }
        usb.onCommand = { number, text -> runOnUiThread { showDirector(number, text, fromUsb = true) } }
        link.control.onAudio = { route -> intercom.setWifiRoute(route) }
        link.control.onVoice = { text -> intercom.setVoice(text) }
        link.control.onQuality = { low ->
            encoder.setLow(low)
            link.control.confirmQuality(low)
        }
        link.control.onCommand = { number, text -> runOnUiThread { showDirector(number, text, fromUsb = false) } }
        intercom.onState = { state -> runOnUiThread { showIntercom(state) } }
        camera.onStatus = { status -> runOnUiThread { showCamera(status) } }
        camera.onPro = { state -> runOnUiThread { showPro(state) } }
        camera.onRestart = { newEncoder ->
            runOnUiThread {
                if (newEncoder) {
                    val old = encoder
                    makeEncoder()
                    old.output = null
                    old.release()
                    fitPreview()
                    fixTransform()
                }
                openCameraIfReady()
            }
        }
        analyzer.onResult = { bitmap, bars, mean ->
            if (overlay.drawable != null || bitmap != null) overlay.setImageBitmap(bitmap)
            histogramView.bars = bars
            camera.meanLuma = mean
        }
        applyTools()

        intercom.start()
        link.start()
        usb.start()
        showLink(PcLink.State.Starting)
        showIntercom(IntercomLink.State())
        showScreens()
        account.verify()

        val missing = listOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO).filter { !granted(it) }
        if (missing.isNotEmpty()) permissions.launch(missing.toTypedArray())
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        intent.data?.let { account.finish(it) }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        openCameraIfReady()
        analyzer.start()
        ticker.removeCallbacks(everySecond)
        ticker.post(everySecond)
    }

    override fun onPause() {
        super.onPause()
        resumed = false
        analyzer.stop()
        ticker.removeCallbacks(everySecond)
        camera.close()
    }

    override fun onDestroy() {
        super.onDestroy()
        audio.stop()
    }

    // ---------------------------------------------------------------------------------------------
    // Câmera, codificador e microfone

    private fun makeEncoder() {
        encoder = VideoEncoder(camera.videoSize.width, camera.videoSize.height, camera.fps)
        encoder.output = { unit, pts, key ->
            link.sendVideo(unit, pts, key)
            usb.sendVideo(unit, pts, key)
        }
    }

    private fun granted(permission: String) =
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED

    @Suppress("DEPRECATION")
    private fun openCameraIfReady() {
        if (!resumed || account.volunteer == null) return
        if (!granted(Manifest.permission.CAMERA)) {
            cameraMessage.text = "Sem acesso à câmera. Abra Configurações › Apps › somun cam › Permissões e ative a Câmera."
            cameraMessage.visibility = View.VISIBLE
            return
        }
        val texture = preview.surfaceTexture ?: return
        camera.open(texture, encoder.surface, windowManager.defaultDisplay.rotation)
    }

    /** O microfone fica ligado enquanto o somun live recebe a imagem. */
    private fun updateMicrophone() {
        if ((sendingWifi || sendingUsb) && granted(Manifest.permission.RECORD_AUDIO)) audio.start() else audio.stop()
    }

    // ---------------------------------------------------------------------------------------------
    // Conta e telas (Entrar → Conectar → Câmera)

    private fun accountChanged() {
        if (account.volunteer == null) {
            // Sair da conta desliga a câmera e esquece o live.
            camera.close()
            link.setPairing(null)
            settingsScreen.visibility = View.GONE
        } else {
            openCameraIfReady()
        }
        showScreens()
    }

    private fun showScreens() {
        if (!::loginScreen.isInitialized) return
        val signedIn = account.volunteer != null
        loginScreen.visibility = if (signedIn) View.GONE else View.VISIBLE
        loginMessage.text = account.message ?: ""
        loginMessage.visibility = if (account.message.isNullOrEmpty()) View.GONE else View.VISIBLE
        val needsLive = signedIn && ::link.isInitialized && link.pairing == null && !sendingUsb && !connectSkipped
        connectScreen.visibility = if (needsLive) View.VISIBLE else View.GONE
        connectWho.text = "Você vai aparecer como \"${account.firstName}\" na mesa."
        titleChip.text = cameraTitle()
        if (signedIn) loginScreen.visibility = View.GONE
    }

    private fun cameraTitle(): String {
        val source = if (::link.isInitialized) link.pairing?.sourceName ?: (if (sendingUsb) "Cabo USB" else "cam") else "cam"
        val name = account.firstName
        return if (name.isEmpty()) source else "$source · $name"
    }

    private fun scan() {
        val options = ScanOptions()
            .setDesiredBarcodeFormats(ScanOptions.QR_CODE)
            .setPrompt("Aponte para o QR do live")
            .setBeepEnabled(false)
            .setOrientationLocked(true)
        scanner.launch(options)
    }

    // ---------------------------------------------------------------------------------------------
    // Montagem da tela

    @SuppressLint("ClickableViewAccessibility")
    private fun buildScreen() {
        root = FrameLayout(this)
        root.setBackgroundColor(Color.BLACK)

        preview = TextureView(this)
        root.addView(preview, FrameLayout.LayoutParams(1, 1, Gravity.CENTER))
        preview.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                fixTransform()
                openCameraIfReady()
            }

            override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) = fixTransform()
            override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean = true
            override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {}
        }
        root.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> fitPreview() }

        // Zebra e realce de foco (só na tela).
        overlay = ImageView(this).apply { scaleType = ImageView.ScaleType.FIT_XY }
        root.addView(overlay, FrameLayout.LayoutParams(1, 1, Gravity.CENTER))

        grid = GridOverlay(this).apply {
            showThirds = prefs.getBoolean("grade", false)
            showVertical = prefs.getBoolean("vertical", false)
        }
        root.addView(grid, FrameLayout.LayoutParams(1, 1, Gravity.CENTER))

        // Pinça = zoom; toque = foco; toque longo = trava o foco ali.
        val pinch = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                camera.pinch(detector.scaleFactor)
                return true
            }
        })
        val taps = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapUp(e: MotionEvent): Boolean {
                if (openControl != null) {
                    openControl = null
                    pro?.let { showPro(it) }
                    return true
                }
                point(e)?.let { (x, y) -> camera.focusAt(x, y) }
                return true
            }

            override fun onLongPress(e: MotionEvent) {
                point(e)?.let { (x, y) ->
                    camera.lockFocusAt(x, y)
                    showNotice("foco travado")
                }
            }
        })
        root.setOnTouchListener { _, event ->
            pinch.onTouchEvent(event)
            if (!pinch.isInProgress) taps.onTouchEvent(event)
            true
        }

        // Borda vermelha grossa: no ar. Verde fina: na prévia (no ar vence).
        tallyBorder = border(8f, Theme.RED)
        previewBorder = border(3f, Theme.GREEN)
        root.addView(previewBorder, FrameLayout.LayoutParams(-1, -1))
        root.addView(tallyBorder, FrameLayout.LayoutParams(-1, -1))

        buildTopBar()

        proPanel = ProPanel(ui, camera).apply { visibility = View.GONE }
        root.addView(proPanel, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply {
            topMargin = ui.dp(66f)
        })

        noticeChip = ui.text(14f, Theme.Weight.SEMIBOLD).apply {
            background = ui.round(Theme.SHADE, 18f)
            setPadding(ui.dp(14f), ui.dp(8f), ui.dp(14f), ui.dp(8f))
            visibility = View.GONE
        }
        root.addView(noticeChip, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER_HORIZONTAL or Gravity.BOTTOM).apply {
            bottomMargin = ui.dp(76f)
        })

        cameraMessage = ui.text(16f, Theme.Weight.SEMIBOLD).apply {
            background = ui.round(Theme.SHADE, 12f)
            gravity = Gravity.CENTER
            setPadding(ui.dp(16f), ui.dp(12f), ui.dp(16f), ui.dp(12f))
            text = "Ligando a câmera…"
        }
        root.addView(cameraMessage, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER).apply {
            setMargins(ui.dp(40f), 0, ui.dp(40f), 0)
        })

        buildBottom()
        buildDirector()
        buildUsbGuide()
        buildConnect()
        buildSettings()
        buildLogin()
        setContentView(root)
    }

    private fun border(width: Float, color: Int) = View(this).apply {
        background = GradientDrawable().apply {
            setColor(Color.TRANSPARENT)
            setStroke(ui.dp(width), color)
        }
        visibility = View.GONE
    }

    /** Ponto do toque em 0–1 dentro da imagem (null = fora dela). */
    private fun point(e: MotionEvent): Pair<Float, Float>? {
        if (preview.width <= 1) return null
        val x = (e.x - preview.left) / preview.width
        val y = (e.y - preview.top) / preview.height
        if (x !in 0f..1f || y !in 0f..1f) return null
        return x to y
    }

    /** Em cima: "cam." + estado · controles Pro · formato e bateria · ajustes. */
    private fun buildTopBar() {
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val brand = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = ui.round(Theme.SHADE, 10f)
            setPadding(ui.dp(10f), ui.dp(5f), ui.dp(10f), ui.dp(5f))
            minimumHeight = ui.dp(46f)
            gravity = Gravity.CENTER_VERTICAL
        }
        brand.addView(ui.mark(16f))
        stateText = ui.text(12f, Theme.Weight.SEMIBOLD, Theme.GRAY2).apply {
            maxWidth = ui.dp(120f)
            maxLines = 1
        }
        brand.addView(stateText)
        bar.addView(brand)

        bar.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        proBar = ProBar(ui) { control ->
            openControl = if (openControl == control) null else control
            pro?.let { showPro(it) }
        }
        bar.addView(proBar, LinearLayout.LayoutParams(-2, ui.dp(46f)))
        bar.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))

        statusText = ui.text(12f, Theme.Weight.SEMIBOLD).apply {
            background = ui.round(Theme.SHADE, 10f)
            gravity = Gravity.CENTER
            setPadding(ui.dp(10f), 0, ui.dp(10f), 0)
        }
        bar.addView(statusText, LinearLayout.LayoutParams(-2, ui.dp(46f)))
        val gear = ui.text(20f, Theme.Weight.REGULAR).apply {
            text = "⚙︎"
            gravity = Gravity.CENTER
            background = ui.round(Theme.SHADE, 10f)
            setOnClickListener { openSettings() }
        }
        bar.addView(gear, LinearLayout.LayoutParams(ui.dp(46f), ui.dp(46f)).apply { leftMargin = ui.dp(6f) })
        root.addView(bar, FrameLayout.LayoutParams(-1, -2, Gravity.TOP).apply {
            setMargins(ui.dp(12f), ui.dp(10f), ui.dp(12f), 0)
        })

        titleChip = ui.text(12f, Theme.Weight.SEMIBOLD).apply {
            background = ui.round(Theme.SHADE, 8f)
            setPadding(ui.dp(8f), ui.dp(4f), ui.dp(8f), ui.dp(4f))
            maxLines = 1
        }
        root.addView(titleChip, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply {
            setMargins(ui.dp(12f), ui.dp(62f), 0, 0)
        })
    }

    /** Embaixo: histograma à esquerda; ferramentas e "falar" à direita. */
    private fun buildBottom() {
        histogramView = HistogramView(this).apply { visibility = View.GONE }
        root.addView(histogramView, FrameLayout.LayoutParams(ui.dp(150f), ui.dp(58f), Gravity.BOTTOM or Gravity.START).apply {
            setMargins(ui.dp(12f), 0, 0, ui.dp(12f))
        })

        val right = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
        }
        tools = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        zebraChip = ui.chip("zebra") { toggleTool("zebra") }
        peakChip = ui.chip("realce") { toggleTool("realce") }
        histogramChip = ui.chip("histograma") { toggleTool("histograma") }
        stabilizeChip = ui.chip("estabilizar") { pro?.let { camera.setStabilize(!it.stabilize) } }
        for (chip in listOf(zebraChip, peakChip, histogramChip, stabilizeChip)) {
            tools.addView(chip, LinearLayout.LayoutParams(-2, -2).apply { leftMargin = ui.dp(6f) })
        }
        right.addView(tools)

        talkBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            visibility = View.GONE
        }
        speakingChip = ui.text(12f, Theme.Weight.SEMIBOLD).apply {
            background = ui.round(Theme.SHADE, 8f)
            setPadding(ui.dp(8f), ui.dp(3f), ui.dp(8f), ui.dp(3f))
            visibility = View.GONE
        }
        talkHint = ui.text(11f, Theme.Weight.SEMIBOLD).apply {
            background = ui.round(Theme.SHADE, 8f)
            gravity = Gravity.CENTER
            setPadding(ui.dp(8f), ui.dp(3f), ui.dp(8f), ui.dp(3f))
            maxWidth = ui.dp(160f)
            visibility = View.GONE
        }
        talkButton = ui.text(17f, Theme.Weight.SEMIBOLD, Theme.BLACK).apply {
            text = "falar"
            gravity = Gravity.CENTER
            background = ui.round(Color.WHITE, 26f)
            setOnTouchListener { _, event ->
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> setTalking(true)
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> setTalking(false)
                }
                true
            }
        }
        talkBox.addView(speakingChip, LinearLayout.LayoutParams(-2, -2).apply { bottomMargin = ui.dp(4f) })
        talkBox.addView(talkHint, LinearLayout.LayoutParams(-2, -2).apply { bottomMargin = ui.dp(4f) })
        talkBox.addView(talkButton, LinearLayout.LayoutParams(ui.dp(96f), ui.dp(52f)))
        right.addView(talkBox, LinearLayout.LayoutParams(-2, -2).apply { leftMargin = ui.dp(10f) })
        root.addView(right, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END).apply {
            setMargins(0, 0, ui.dp(12f), ui.dp(12f))
        })
    }

    /** Aviso do diretor: cartão branco no meio, até tocar em "Entendi". */
    private fun buildDirector() {
        directorBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = ui.round(Color.WHITE, 18f)
            setPadding(ui.dp(28f), ui.dp(18f), ui.dp(28f), ui.dp(18f))
            visibility = View.GONE
            isClickable = true
            elevation = ui.dp(8f).toFloat()
        }
        directorBox.addView(ui.text(13f, Theme.Weight.SEMIBOLD, Theme.GRAY).apply { text = "diretor" })
        directorText = ui.text(38f, Theme.Weight.HEAVY, Theme.BLACK).apply { gravity = Gravity.CENTER }
        directorBox.addView(directorText, LinearLayout.LayoutParams(-2, -2).apply {
            setMargins(0, ui.dp(8f), 0, ui.dp(14f))
        })
        directorBox.addView(ui.text(16f, Theme.Weight.SEMIBOLD, Color.WHITE).apply {
            text = "Entendi"
            gravity = Gravity.CENTER
            background = ui.round(Theme.BLACK, 12f)
            setPadding(ui.dp(28f), 0, ui.dp(28f), 0)
            setOnClickListener { acknowledgeDirector() }
        }, LinearLayout.LayoutParams(-2, ui.dp(48f)))
        root.addView(directorBox, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER).apply {
            setMargins(ui.dp(40f), ui.dp(40f), ui.dp(40f), ui.dp(40f))
        })
    }

    /** Entrar: logo, "Entrar com Google". Sem conta a câmera nem liga. */
    private fun buildLogin() {
        loginScreen = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Theme.BLACK)
            isClickable = true
        }
        val name = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.BOTTOM
        }
        name.addView(ui.somun(34f))
        name.addView(ui.text(34f, Theme.Weight.REGULAR).apply { text = " cam" })
        loginScreen.addView(name)
        loginScreen.addView(ui.text(15f, Theme.Weight.REGULAR, Theme.GRAY2).apply {
            text = "para a equipe de câmeras"
        }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = ui.dp(6f) })
        loginScreen.addView(ui.primary("Entrar com Google") { startActivity(account.signIn()) },
            LinearLayout.LayoutParams(ui.dp(300f), -2).apply { topMargin = ui.dp(28f) })
        loginScreen.addView(ui.text(13f, Theme.Weight.REGULAR, Theme.GRAY).apply {
            text = "Só entra quem está na equipe da igreja."
        }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = ui.dp(12f) })
        loginMessage = ui.text(14f, Theme.Weight.SEMIBOLD, Theme.RED).apply { gravity = Gravity.CENTER }
        loginScreen.addView(loginMessage, LinearLayout.LayoutParams(-2, -2).apply { topMargin = ui.dp(12f) })
        root.addView(loginScreen, FrameLayout.LayoutParams(-1, -1))
    }

    /** Conectar: ler o QR do live (por cima da câmera). */
    private fun buildConnect() {
        connectScreen = FrameLayout(this).apply {
            setBackgroundColor(Color.argb(170, 0, 0, 0))
            isClickable = true
            visibility = View.GONE
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = ui.round(Theme.PANEL, 18f, 1, Theme.LINE2)
            setPadding(ui.dp(28f), ui.dp(22f), ui.dp(28f), ui.dp(22f))
        }
        card.addView(ui.mark(26f))
        card.addView(ui.text(20f, Theme.Weight.SEMIBOLD).apply { text = "Aponte para o QR do live" },
            LinearLayout.LayoutParams(-2, -2).apply { topMargin = ui.dp(12f) })
        card.addView(ui.text(14f, Theme.Weight.REGULAR, Theme.GRAY2).apply { text = "No somun live: + › Câmeras › cam." },
            LinearLayout.LayoutParams(-2, -2).apply { topMargin = ui.dp(6f) })
        connectWho = ui.text(14f, Theme.Weight.REGULAR, Theme.GRAY2)
        card.addView(connectWho, LinearLayout.LayoutParams(-2, -2).apply { topMargin = ui.dp(2f) })
        card.addView(ui.primary("Ler QR code") { scan() },
            LinearLayout.LayoutParams(ui.dp(260f), -2).apply { topMargin = ui.dp(18f) })
        card.addView(ui.secondary("Cancelar") {
            connectSkipped = true
            showScreens()
        }, LinearLayout.LayoutParams(ui.dp(260f), -2).apply { topMargin = ui.dp(8f) })
        connectScreen.addView(card, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER))
        root.addView(connectScreen, FrameLayout.LayoutParams(-1, -1))
    }

    // ---------------------------------------------------------------------------------------------
    // Ajustes

    private fun buildSettings() {
        settingsScreen = FrameLayout(this).apply {
            setBackgroundColor(Color.argb(120, 0, 0, 0))
            visibility = View.GONE
            setOnClickListener { visibility = View.GONE }
        }
        val scroll = ScrollView(this).apply {
            background = ui.round(Theme.PANEL, 18f, 1, Theme.LINE2)
            isClickable = true
        }
        settingsBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(ui.dp(20f), ui.dp(16f), ui.dp(20f), ui.dp(16f))
        }
        scroll.addView(settingsBox)
        settingsScreen.addView(scroll, FrameLayout.LayoutParams(ui.dp(380f), -1, Gravity.END).apply {
            setMargins(0, ui.dp(10f), ui.dp(10f), ui.dp(10f))
        })
        root.addView(settingsScreen, FrameLayout.LayoutParams(-1, -1))
    }

    private fun openSettings() {
        fillSettings()
        settingsScreen.visibility = View.VISIBLE
        settingsScreen.bringToFront()
    }

    private fun sectionTitle(text: String) = ui.text(12f, Theme.Weight.SEMIBOLD, Theme.GRAY).apply { this.text = text }

    private fun fillSettings() {
        val box = settingsBox
        box.removeAllViews()
        box.addView(ui.text(20f, Theme.Weight.SEMIBOLD).apply { text = "Ajustes" })

        // Conta.
        val person = account.volunteer
        box.addView(ui.text(16f, Theme.Weight.SEMIBOLD).apply { text = person?.name ?: "" },
            LinearLayout.LayoutParams(-2, -2).apply { topMargin = ui.dp(16f) })
        box.addView(ui.text(13f, Theme.Weight.REGULAR, Theme.GRAY2).apply { text = person?.email ?: "" })
        box.addView(ui.secondary("Sair da conta") {
            settingsScreen.visibility = View.GONE
            account.signOut()
        }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = ui.dp(8f) })

        // Resolução e quadros por segundo.
        val state = pro
        if (state != null) {
            box.addView(sectionTitle("Resolução"), LinearLayout.LayoutParams(-2, -2).apply { topMargin = ui.dp(18f) })
            box.addView(chipRow(state.heights.map { "${it}p" to (it == state.height) }) { index ->
                camera.setFormat(state.heights[index], state.fps)
                settingsScreen.postDelayed({ if (settingsScreen.visibility == View.VISIBLE) fillSettings() }, 600)
            })
            box.addView(sectionTitle("Quadros por segundo"), LinearLayout.LayoutParams(-2, -2).apply { topMargin = ui.dp(14f) })
            box.addView(chipRow(state.fpsOptions.map { "$it" to (it == state.fps) }) { index ->
                camera.setFormat(state.height, state.fpsOptions[index])
                settingsScreen.postDelayed({ if (settingsScreen.visibility == View.VISIBLE) fillSettings() }, 600)
            })
        }

        // Grade e guia vertical (começam desligadas).
        box.addView(switchRow("Grade", grid.showThirds) {
            grid.showThirds = it
            prefs.edit().putBoolean("grade", it).apply()
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ui.dp(18f) })
        box.addView(switchRow("Guia vertical 9:16", grid.showVertical) {
            grid.showVertical = it
            prefs.edit().putBoolean("vertical", it).apply()
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = ui.dp(6f) })

        // Live.
        box.addView(sectionTitle("Live"), LinearLayout.LayoutParams(-2, -2).apply { topMargin = ui.dp(18f) })
        box.addView(ui.text(15f, Theme.Weight.SEMIBOLD).apply {
            text = link.pairing?.sourceName ?: if (sendingUsb) "Cabo USB" else "não conectado"
        })
        box.addView(ui.secondary("Conectar a outro live") {
            settingsScreen.visibility = View.GONE
            scan()
        }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = ui.dp(8f) })
        box.addView(ui.secondary("Cabo USB") {
            settingsScreen.visibility = View.GONE
            showUsbGuide(true)
        }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = ui.dp(8f) })

        box.addView(ui.text(12f, Theme.Weight.REGULAR, Theme.GRAY).apply {
            text = "somun cam v${PcLink.APP_VERSION}"
        }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = ui.dp(20f) })
    }

    private fun chipRow(items: List<Pair<String, Boolean>>, onPick: (Int) -> Unit): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        items.forEachIndexed { index, (label, active) ->
            val chip = ui.chip(label) { onPick(index) }
            ui.setChip(chip, active)
            row.addView(chip, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = ui.dp(6f); topMargin = ui.dp(6f) })
        }
        return row
    }

    @Suppress("DEPRECATION")
    private fun switchRow(label: String, on: Boolean, changed: (Boolean) -> Unit): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        row.addView(ui.text(15f, Theme.Weight.REGULAR).apply { text = label }, LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(Switch(this).apply {
            isChecked = on
            setOnCheckedChangeListener { _, value -> changed(value) }
        })
        return row
    }

    // ---------------------------------------------------------------------------------------------
    // Controles Pro e ferramentas

    private fun showPro(state: CameraController.ProState) {
        pro = state
        proBar.update(state, openControl)
        proPanel.show(openControl, state)
        stabilizeChip.visibility = if (state.canStabilize) View.VISIBLE else View.GONE
        ui.setChip(stabilizeChip, state.stabilize)
        analyzer.meter = state.needsMeter
        showStatus()
    }

    private fun toggleTool(name: String) {
        prefs.edit().putBoolean(name, !prefs.getBoolean(name, false)).apply()
        applyTools()
    }

    private fun applyTools() {
        val zebra = prefs.getBoolean("zebra", false)
        val peak = prefs.getBoolean("realce", false)
        val histogram = prefs.getBoolean("histograma", false)
        analyzer.zebra = zebra
        analyzer.peaking = peak
        analyzer.histogram = histogram
        ui.setChip(zebraChip, zebra)
        ui.setChip(peakChip, peak)
        ui.setChip(histogramChip, histogram)
        histogramView.visibility = if (histogram) View.VISIBLE else View.GONE
        if (!zebra && !peak) overlay.setImageBitmap(null as Bitmap?)
    }

    // ---------------------------------------------------------------------------------------------
    // Estado

    private fun battery(): Int? {
        val status = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return null
        val level = status.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = status.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        return if (level < 0 || scale <= 0) null else level * 100 / scale
    }

    private fun showStatus() {
        if (!::statusText.isInitialized) return
        val parts = mutableListOf<String>()
        if (sendingUsb) parts.add("cabo")
        pro?.let { parts.add("${it.height}p${it.fps}") }
        battery()?.let { parts.add("$it%") }
        statusText.text = parts.joinToString(" · ")
    }

    private fun showLink(state: PcLink.State) {
        lastLinkState = state
        showTally()
        showScreens()
    }

    private fun linkText(): Pair<String, Boolean> {
        if (sendingUsb) return "pronta" to false
        return when (lastLinkState) {
            PcLink.State.Starting -> "preparando…" to false
            PcLink.State.NoWifi -> "sem Wi-Fi" to true
            is PcLink.State.Waiting -> "sem conexão" to true
            is PcLink.State.Connecting -> "procurando o live…" to false
            is PcLink.State.Sending -> "pronta" to false
        }
    }

    private fun showTally() {
        val onAir = tallyWifi || tallyUsb
        val inPreview = !onAir && (previewWifi || previewUsb)
        tallyBorder.visibility = if (onAir) View.VISIBLE else View.GONE
        previewBorder.visibility = if (inPreview) View.VISIBLE else View.GONE
        val (text, color) = when {
            onAir -> "● no ar" to Theme.RED
            inPreview -> "● na prévia" to Theme.GREEN
            else -> linkText().let { (t, problem) -> t to if (problem) Theme.RED else Theme.GRAY2 }
        }
        stateText.text = text
        stateText.setTextColor(color)
    }

    private fun showCamera(status: CameraController.Status) {
        when (status) {
            CameraController.Status.Starting -> {
                cameraMessage.text = "Ligando a câmera…"
                cameraMessage.visibility = View.VISIBLE
            }
            CameraController.Status.Running -> {
                cameraMessage.visibility = View.GONE
                fixTransform()
            }
            is CameraController.Status.Failed -> {
                cameraMessage.text = status.message
                cameraMessage.visibility = View.VISIBLE
            }
        }
    }

    private fun showIntercom(state: IntercomLink.State) {
        talkBox.visibility = if (state.available) View.VISIBLE else View.GONE
        speakingChip.text = "🔊 ${state.speaking ?: ""}"
        speakingChip.visibility = if (state.speaking != null) View.VISIBLE else View.GONE
        talkButton.background = ui.round(if (state.talking) Theme.RED else Color.WHITE, 26f)
        talkButton.setTextColor(if (state.talking) Color.WHITE else Theme.BLACK)
        talkButton.text = if (state.talking) "falando" else "falar"
        when {
            !granted(Manifest.permission.RECORD_AUDIO) -> {
                talkHint.text = "Microfone bloqueado: libere nas permissões do app"
                talkHint.visibility = View.VISIBLE
            }
            !state.hasHeadset -> {
                talkHint.text = "Ligue um fone para ouvir"
                talkHint.visibility = View.VISIBLE
            }
            else -> talkHint.visibility = View.GONE
        }
    }

    private fun setTalking(value: Boolean) {
        talking = value
        intercom.setTalking(value)
        // Enquanto fala no intercom, a câmera manda silêncio (a conversa não entra na live).
        audio.silent = intercom.isTalking
    }

    private fun showNotice(text: String) {
        noticeChip.text = text
        noticeChip.visibility = View.VISIBLE
        noticeChip.bringToFront()
        ticker.postDelayed({ if (noticeChip.text == text) noticeChip.visibility = View.GONE }, 4000)
    }

    private fun showDirector(number: Long, text: String, fromUsb: Boolean) {
        directorFromUsb = fromUsb
        directorNumber = number
        directorText.text = text
        directorBox.visibility = View.VISIBLE
        directorBox.bringToFront()
        try {
            val vibrator = getSystemService(VIBRATOR_SERVICE) as Vibrator
            vibrator.vibrate(VibrationEffect.createWaveform(longArrayOf(0, 200, 120, 200), -1))
        } catch (_: Exception) {
        }
    }

    private fun acknowledgeDirector() {
        directorNumber?.let { if (directorFromUsb) usb.acknowledge(it) else link.control.acknowledge(it) }
        directorNumber = null
        directorBox.visibility = View.GONE
    }

    /** A imagem ocupa o maior 16:9 que cabe na tela; zebra/realce e grade em cima, do mesmo tamanho. */
    private fun fitPreview() {
        if (!::camera.isInitialized) return
        val width = root.width
        val height = root.height
        if (width <= 0 || height <= 0) return
        val size = camera.videoSize
        var w = width
        var h = width * size.height / size.width
        if (h > height) {
            h = height
            w = height * size.width / size.height
        }
        for (view in listOf<View>(preview, overlay, grid)) {
            val params = view.layoutParams as FrameLayout.LayoutParams
            if (params.width != w || params.height != h) {
                params.width = w
                params.height = h
                view.post { view.layoutParams = params }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun fixTransform() {
        if (!::camera.isInitialized) return
        CameraController.configureTransform(preview, camera.videoSize, windowManager.defaultDisplay.rotation)
    }

    // ---------------------------------------------------------------------------------------------
    // Guia do cabo USB: o cabo precisa da Depuração USB, que só o próprio operador liga no Android
    // (nenhum app consegue ligar). O guia aparece sozinho quando o cabo está ligado e a depuração não,
    // e também pelo botão "Cabo USB" nos ajustes. Cada passo ganha ✓ quando o app percebe que deu certo.

    private fun buildUsbGuide() {
        usbGuide = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = ui.round(Theme.PANEL, 16f, 1, Theme.LINE2)
            setPadding(ui.dp(22f), ui.dp(18f), ui.dp(22f), ui.dp(18f))
            visibility = View.GONE
            isClickable = true
        }
        usbGuide.addView(ui.text(18f, Theme.Weight.SEMIBOLD).apply { text = "Cabo USB" },
            LinearLayout.LayoutParams(-2, -2).apply { bottomMargin = ui.dp(12f) })
        val steps = listOf(
            "Ligue o modo desenvolvedor: em Sobre o telefone, toque 7 vezes em \"Número da versão\"." to
                ("Sobre o telefone" to Settings.ACTION_DEVICE_INFO_SETTINGS),
            "Ative a Depuração USB em Opções do desenvolvedor." to
                ("Opções do desenvolvedor" to Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS),
            "Ligue o celular no computador com um cabo de dados." to null,
            "Toque em \"Permitir\" no celular e, no somun live, escolha Cabo USB na câmera." to null
        )
        steps.forEach { (text, action) ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val line = ui.text(14f, Theme.Weight.REGULAR).apply { this.text = text }
            usbSteps.add(line)
            row.addView(line, LinearLayout.LayoutParams(0, -2, 1f))
            if (action != null) {
                row.addView(ui.secondary(action.first) { openSystemSettings(action.second) },
                    LinearLayout.LayoutParams(-2, -2).apply { leftMargin = ui.dp(12f) })
            }
            usbGuide.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = ui.dp(10f) })
        }
        usbGuide.addView(ui.primary("Fechar") {
            usbGuideDismissed = true
            usbGuide.visibility = View.GONE
        }, LinearLayout.LayoutParams(-2, -2).apply { gravity = Gravity.END })
        root.addView(usbGuide, FrameLayout.LayoutParams(ui.dp(560f), -2, Gravity.CENTER))
    }

    private fun openSystemSettings(action: String) {
        try {
            startActivity(Intent(action))
        } catch (_: Exception) {
            startActivity(Intent(Settings.ACTION_SETTINGS))
        }
    }

    private fun showUsbGuide(manual: Boolean) {
        if (manual) usbGuideDismissed = false
        usbGuide.visibility = View.VISIBLE
        usbGuide.bringToFront()
        refreshUsbGuide()
    }

    private fun globalSetting(name: String) = try {
        Settings.Global.getInt(contentResolver, name, 0) == 1
    } catch (_: Exception) {
        false
    }

    /** O cabo ligado num computador (o aviso "USB_STATE" do sistema, que não pede permissão). */
    private fun usbConnected(): Boolean {
        val state = registerReceiver(null, IntentFilter("android.hardware.usb.action.USB_STATE"))
        return state?.getBooleanExtra("connected", false) == true
    }

    private fun refreshUsbGuide() {
        if (!::usbGuide.isInitialized || !::usb.isInitialized) return
        val developer = globalSetting(Settings.Global.DEVELOPMENT_SETTINGS_ENABLED)
        val debugging = globalSetting(Settings.Global.ADB_ENABLED)
        val connected = usbConnected()
        val done = listOf(developer, developer && debugging, connected, usb.isSending)
        usbSteps.forEachIndexed { index, line ->
            val text = line.text.toString().removePrefix("✓ ").removePrefix("• ")
            line.text = (if (done[index]) "✓ " else "• ") + text
            line.setTextColor(if (done[index]) Theme.GREEN else Theme.TEXT)
        }
        // Cabo ligado agora, sem depuração e sem enviar: o guia aparece sozinho (uma vez por ligação).
        if (connected && !usbWasConnected) usbGuideDismissed = false
        usbWasConnected = connected
        if (account.volunteer != null && connected && !debugging && !usb.isSending && !usbGuideDismissed &&
            usbGuide.visibility != View.VISIBLE
        ) showUsbGuide(false)
        if (usb.isSending && usbGuide.visibility == View.VISIBLE && !usbGuideDismissed) {
            // Deu certo: mostra o ✓ final por um instante e fecha.
            ticker.postDelayed({ usbGuide.visibility = View.GONE }, 2500)
            usbGuideDismissed = true
        }
    }
}
