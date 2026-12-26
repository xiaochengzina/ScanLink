package com.lan.scanlink

import android.Manifest
import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.BitmapFactory
import android.graphics.Outline
import android.media.AudioManager
import android.media.ToneGenerator
import android.util.Log
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.view.animation.LinearInterpolator
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.ViewOutlineProvider
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.updatePadding
import com.google.zxing.ResultPoint
import com.journeyapps.barcodescanner.BarcodeCallback
import com.journeyapps.barcodescanner.BarcodeResult
import com.journeyapps.barcodescanner.DecoratedBarcodeView
import com.journeyapps.barcodescanner.camera.CameraSettings
import org.json.JSONObject
import java.net.URLDecoder
import java.util.concurrent.Executors

private const val HOLD_MS = 1000L
private const val AF_IDLE_MS = 3000L
private const val AF_TICK_MS = 1000L
private const val CONFIRM_WINDOW_MS = 700L
private const val MODEL_CONFIRMATIONS = 3
private const val PAIR_PREFIX = "scanlink://pair?"
private const val MODEL_EVERY_MS = 200L
// Gun-trigger hold bounds.
private const val GUN_HOLD_MIN_MS = 300
private const val GUN_HOLD_MAX_MS = 2000

class MainActivity : AppCompatActivity() {
    private lateinit var store: PairStore
    private lateinit var scanner: DecoratedBarcodeView
    private lateinit var pill: TextView
    private lateinit var statusText: TextView
    private lateinit var clearBtn: TextView
    private lateinit var brackets: FrameLayout
    private lateinit var modeChip: TextView
    private lateinit var tapArea: View
    private lateinit var focusRing: ImageView
    private lateinit var fieldsScroll: ScrollView
    private lateinit var fieldsList: LinearLayout
    private lateinit var holdRing: HoldRing
    private var holdAnimator: ValueAnimator? = null
    private val executor = Executors.newSingleThreadExecutor()
    private val ui = Handler(Looper.getMainLooper())
    private var endpoint: Endpoint? = null
    private var sid: String? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var heartbeat: Runnable? = null
    private var connecting = false
    private var pairingMode = false
    private var torchOn = false
    private var sending = false
    private var generation = 0
    private var lockedCode: String? = null
    private var chipHeld = false
    private var lastAimAt = 0L
    /** True only between a tap that locked the focus region and the watchdog handing it back. */
    private var manualFocus = false
    private var downX = 0f
    private var downY = 0f
    private var pendingCode: String? = null
    private var pendingHits = 0
    private var pendingAt = 0L
    private var rejectedByPc = false
    private var resumed = false
    private var tone: ToneGenerator? = null
    private var gunMode = false
    private var gunHoldMs = 750
    /** Set while a gun-mode long-press is in progress, so the release does not also focus. */
    private var scanHeld = false
    /** Armed by a completed long-press; the next camera read is the one that gets sent. */
    private var triggerArmed = false

    private val callback = object : BarcodeCallback {
        override fun barcodeResult(result: BarcodeResult) = handleCode(
            result.text,
            "camera",
            result.result?.resultMetadata?.get(com.google.zxing.ResultMetadataType.OTHER) == MlKitFallback.MODEL_TAG,
        )
        override fun possibleResultPoints(points: MutableList<ResultPoint>) = Unit
    }

    private val pickImage = registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri == null) return@registerForActivityResult
        decodeOffMain(uri.toString(), "stream")
    }

    private fun decodeOffMain(target: String, mode: String) {
        executor.execute {
            val bitmap = try {
                if (mode == "stream") {
                    contentResolver.openInputStream(android.net.Uri.parse(target))
                        ?.use { BitmapFactory.decodeStream(it) }
                } else {
                    BitmapFactory.decodeFile(target)
                }
            } catch (error: Exception) {
                Log.w("ScanLink", "image read failed: ${error.javaClass.simpleName}")
                null
            }
            val hit = bitmap?.let { NetClient.decodeBitmap(it, effectiveMode().formats()) }
            bitmap?.recycle()
            ui.post {
                if (hit == null) {
                    toast(getString(R.string.no_code_in_image))
                } else {
                    handleCode(
                        hit.text,
                        "image",
                        hit.resultMetadata?.get(com.google.zxing.ResultMetadataType.OTHER) == MlKitFallback.MODEL_TAG,
                    )
                }
            }
        }
    }

    private val requestCamera = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) maybeResumeScanner() else toast(getString(R.string.need_camera))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        androidx.core.view.WindowCompat.setDecorFitsSystemWindows(window, false)
        // Android 15 ignores these; setting them transparent keeps API 26-34 looking the same.
        window.statusBarColor = android.graphics.Color.TRANSPARENT
        window.navigationBarColor = android.graphics.Color.TRANSPARENT
        setContentView(R.layout.activity_main)
        store = PairStore(this)
        gunMode = store.gunMode
        gunHoldMs = store.gunHoldMs
        scanner = findViewById(R.id.barcode_view)
        pill = findViewById(R.id.tv_result)
        statusText = findViewById(R.id.tv_status)
        clearBtn = findViewById(R.id.btn_clear)
        brackets = findViewById(R.id.bracket_box)
        modeChip = findViewById(R.id.tv_mode)
        tapArea = findViewById(R.id.tap_focus)
        focusRing = findViewById(R.id.focus_ring)
        fieldsScroll = findViewById(R.id.fields_scroll)
        fieldsList = findViewById(R.id.fields_list)
        holdRing = findViewById(R.id.hold_ring)
        for (name in arrayOf("zxing_viewfinder_view", "zxing_status_view")) {
            val id = resources.getIdentifier(name, "id", packageName)
            if (id != 0) findViewById<View?>(id)?.visibility = View.GONE
        }
        // SurfaceView composites on its own layer and ignores clipToOutline, so the
        // preview must be a TextureView before it can be clipped to rounded corners.
        scanner.barcodeView.setUseTextureView(true)
        // Continuous autofocus is what makes a phone scanner feel responsive: the shipped default
        // is one-shot AUTO re-armed every two seconds, so between those runs the lens simply stops
        // following the subject. The library picks continuous-picture, then continuous-video, then
        // falls back to auto when a device supports neither, so this degrades on its own.
        // Must be set before the camera opens - CameraInstance ignores it afterwards.
        scanner.cameraSettings = CameraSettings().apply { isContinuousFocusEnabled = true }
        val radius = 8f * resources.displayMetrics.density
        scanner.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, radius)
            }
        }
        scanner.clipToOutline = true
        scanner.decodeContinuous(callback)
        applyScanMode()
        tapArea.setOnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    chipHeld = false
                    scanHeld = false
                    downX = event.x
                    downY = event.y
                    when {
                        // The chip keeps its own hold-to-switch; the gun trigger only listens
                        // elsewhere on the viewfinder so the two never compete for one press.
                        overChip(event.x, event.y) -> ui.postDelayed(chipHold, HOLD_MS)
                        gunMode -> {
                            ui.postDelayed(gunHold, gunHoldMs.toLong())
                            startHoldRing()
                        }
                    }
                }
                MotionEvent.ACTION_UP -> {
                    ui.removeCallbacks(chipHold)
                    ui.removeCallbacks(gunHold)
                    if (!chipHeld && !scanHeld) {
                        lastAimAt = android.os.SystemClock.uptimeMillis()
                        manualFocus = true
                        ui.removeCallbacks(afWatchdog)
                        ui.postDelayed(afWatchdog, AF_TICK_MS)
                        focusAt(downX, downY)
                        // A tap that never reached the trigger unwinds the lap instead of leaving
                        // it half-drawn around the viewfinder.
                        cancelHoldRing(reverse = true)
                    } else if (scanHeld) {
                        // The lap finished but no code went out: letting go cancels it. The ring
                        // unwinds and the armed trigger is dropped, so a late frame cannot fire a
                        // press the operator has already abandoned. If a code was already on its
                        // way, handleCode spent the trigger and hid the ring, so both are no-ops.
                        cancelHoldRing(reverse = true)
                        triggerArmed = false
                    }
                    chipHeld = false
                    scanHeld = false
                }
                MotionEvent.ACTION_CANCEL -> {
                    ui.removeCallbacks(chipHold)
                    ui.removeCallbacks(gunHold)
                    cancelHoldRing(reverse = false)
                    triggerArmed = false
                    chipHeld = false
                    scanHeld = false
                }
            }
            true
        }
        findViewById<View>(R.id.btn_start).setOnClickListener { pairingMode = true; render() }
        findViewById<View>(R.id.btn_gallery).setOnClickListener {
            pickImage.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        }
        findViewById<View>(R.id.btn_settings).setOnClickListener { openSettings() }
        findViewById<View>(R.id.btn_clear).setOnClickListener { clearResult() }
        findViewById<View>(R.id.btn_torch).setOnClickListener {
            torchOn = !torchOn
            if (torchOn) scanner.setTorchOn() else scanner.setTorchOff()
        }
        statusText.setOnClickListener { openStatusMenu() }
        renderClearButton()
        applyInsets(findViewById(R.id.screen_scan))
        applyInsets(findViewById(R.id.screen_welcome))
        handleCommandIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleCommandIntent(intent)
    }

    // adb-triggered entry points, kept alongside the on-screen buttons so a test can drive the
    // same paths without touching the UI.
    private fun handleCommandIntent(cmd: Intent?) {
        when (cmd?.getStringExtra("action")) {
            "pick" -> pickImage.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
            "inject" -> {
                val code = cmd.getStringExtra("code")
                if (code.isNullOrEmpty()) Log.w("ScanLink", "inject needs --es code <text>")
                else handleCode(code, "manual")
            }
            "decode" -> {
                val path = cmd.getStringExtra("path")
                if (path.isNullOrEmpty()) {
                    Log.w("ScanLink", "decode needs --es path <file>")
                } else {
                    decodeOffMain(path, "file")
                }
            }
        }
        cmd?.removeExtra("action")
    }

    // targetSdk 35 is edge-to-edge on Android 15+, so insets must be consumed by us.
    // Opting in explicitly keeps the emulator (API 34) laid out the same way.
    private fun applyInsets(view: View) {
        val baseTop = view.paddingTop
        val baseBottom = view.paddingBottom
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(view) { target, insets ->
            val bars = insets.getInsets(
                androidx.core.view.WindowInsetsCompat.Type.systemBars() or
                    androidx.core.view.WindowInsetsCompat.Type.displayCutout()
            )
            target.updatePadding(top = baseTop + bars.top, bottom = baseBottom + bars.bottom)
            insets
        }
    }

    private fun scannerShown(): Boolean = store.paired || pairingMode

    private fun render() {
        val showScan = scannerShown()
        findViewById<View>(R.id.screen_welcome).visibility = if (showScan) View.GONE else View.VISIBLE
        findViewById<View>(R.id.screen_scan).visibility = if (showScan) View.VISIBLE else View.GONE
        val connected = endpoint != null && sid != null
        findViewById<ImageView>(R.id.dot).imageTintList = ColorStateList.valueOf(
            getColor(if (connected) R.color.ok_green else R.color.gray)
        )
        statusText.text = when {
            rejectedByPc -> getString(R.string.status_unpaired_by_pc)
            !store.paired -> getString(R.string.status_aim_pair)
            connected -> getString(R.string.status_connected_short, store.pcName.ifEmpty { endpoint?.name ?: "" })
            else -> getString(R.string.status_disconnected)
        }
        androidx.core.view.WindowCompat.getInsetsController(window, window.decorView)
            .isAppearanceLightStatusBars = showScan
        if (showScan) maybeResumeScanner() else scanner.pause()
    }

    private fun hasCamera(): Boolean =
        checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun maybeResumeScanner() {
        if (!resumed || !scannerShown()) return
        if (hasCamera()) {
            scanner.resume()
            scheduleBracketFit()
        } else {
            requestCamera.launch(Manifest.permission.CAMERA)
        }
    }

    // The brackets must track the decoder's own framing rect, not a hardcoded box,
    // otherwise the guide lies about where a code actually registers.
    private fun scheduleBracketFit() {
        for (delay in longArrayOf(0L, 300L, 900L, 1800L)) {
            ui.postDelayed({ fitBrackets() }, delay)
        }
    }

    private fun fitBrackets() {
        val rect = try {
            scanner.barcodeView.framingRect
        } catch (error: Exception) {
            null
        } ?: return
        if (rect.width() <= 0 || rect.height() <= 0) return
        val inset = (12 * resources.displayMetrics.density).toInt()
        val lp = brackets.layoutParams as FrameLayout.LayoutParams
        lp.gravity = Gravity.TOP or Gravity.START
        lp.width = rect.width()
        lp.height = rect.height()
        lp.leftMargin = inset + rect.left
        lp.topMargin = inset + rect.top
        brackets.layoutParams = lp
        Log.i("ScanLink", "framing rect ${rect.width()}x${rect.height()} at ${rect.left},${rect.top}")
    }

    /**
     * Camera1 focus areas live in the sensor's preview buffer, which is landscape while the
     * view is portrait, so the axes have to swap.
     *
     * The library's own geometry cannot be used for this. Measured on a Honor AAK-AN00, the
     * transform it puts on the TextureView implies a fit (scaleY 1.121 = 2098/2351) while the
     * driver reports a 2360x1080 buffer that would need a centre-crop, and its two framing
     * rects are square, so no direction check can tell the two mappings apart - both score the
     * same error. Everything below comes from three numbers that do agree: the view size, the
     * driver's preview size, and Camera.getCameraInfo().orientation.
     */
    private fun focusAt(x: Float, y: Float) {
        showRing(x, y)
        val texture = textureView() ?: return
        val viewWidth = texture.width.toFloat()
        val viewHeight = texture.height.toFloat()
        if (viewWidth <= 0f || viewHeight <= 0f) return
        val rotation = displayRotation()
        val tapX = x - texture.left
        val tapY = y - texture.top
        var areasApplied = false
        scanner.changeCameraParameters { parameters ->
            // CameraPreview.getPreviewSize() reports null on a device with a live preview;
            // the driver always knows the buffer it is producing.
            val buffer = parameters.previewSize ?: return@changeCameraParameters parameters
            val width = buffer.width
            val height = buffer.height
            if (width <= 0 || height <= 0 || parameters.maxNumFocusAreas <= 0) return@changeCameraParameters parameters
            val swapped = rotation == 90 || rotation == 270
            val wide = if (swapped) height else width
            val tall = if (swapped) width else height
            // The buffer is centre-cropped to cover the view, so the visible window sits
            // inside it offset by half the overflow on each axis.
            val scale = maxOf(viewWidth / wide, viewHeight / tall)
            val originX = (tapX + (wide * scale - viewWidth) / 2f) / scale
            val originY = (tapY + (tall * scale - viewHeight) / 2f) / scale
            // A square in what the operator sees, not in what the sensor holds.
            val reach = (0.20f * minOf(viewWidth, viewHeight)) / scale
            fun toSensor(dx: Float, dy: Float): FloatArray = when (rotation) {
                90 -> floatArrayOf(dy, height - dx)
                180 -> floatArrayOf(width - dx, height - dy)
                270 -> floatArrayOf(width - dy, dx)
                else -> floatArrayOf(dx, dy)
            }
            fun normX(value: Float) = (value * 2000f / width - 1000f).toInt().coerceIn(-1000, 1000)
            fun normY(value: Float) = (value * 2000f / height - 1000f).toInt().coerceIn(-1000, 1000)
            val corner = toSensor(originX - reach, originY - reach)
            val opposite = toSensor(originX + reach, originY + reach)
            val area = android.graphics.Rect(
                minOf(normX(corner[0]), normX(opposite[0])), minOf(normY(corner[1]), normY(opposite[1])),
                maxOf(normX(corner[0]), normX(opposite[0])), maxOf(normY(corner[1]), normY(opposite[1])),
            )
            if (area.width() <= 0 || area.height() <= 0) return@changeCameraParameters parameters
            val areas = listOf(android.hardware.Camera.Area(area, 1000))
            parameters.focusAreas = areas
            if (parameters.maxNumMeteringAreas > 0) parameters.meteringAreas = areas
            Log.i("ScanLink", "tap focus $area buffer=${width}x$height rot=$rotation")
            areasApplied = true
            parameters
        }
        // A second enqueue on the same camera thread, so this runs only after the areas above
        // have actually been handed to the driver. Calling autoFocus inside the first callback
        // would fire it against the previous parameters, because the library applies what the
        // callback returns only after it returns.
        scanner.changeCameraParameters { parameters ->
            if (areasApplied) focusNow(parameters.focusMode)
            parameters
        }
    }

    /**
     * Two modes, and a tap always wins while it lasts. Aiming at the frame locks focus to that
     * spot and nothing interferes; once AF_IDLE_MS passes without a tap, the watchdog takes the
     * camera back to full-frame continuous focus by clearing the region and re-running. Owns
     * that loop rather than trusting the library's, which cannot be observed from here.
     *
     * Silent by design - the ring only follows a real tap.
     */
    private val afWatchdog = object : Runnable {
        override fun run() {
            if (!manualFocus) return
            if (resumed && scannerShown() && android.os.SystemClock.uptimeMillis() - lastAimAt >= AF_IDLE_MS) {
                // Handed back: the driver is on full-frame continuous focus again and there is
                // nothing left to watch, so the ticker stops rather than poking the camera forever.
                manualFocus = false
                handBackToAuto()
                return
            }
            ui.postDelayed(this, AF_TICK_MS)
        }
    }

    /**
     * The library hands over Parameters but never the Camera, so a focus run otherwise waits
     * for its AutoFocusManager, which only re-runs every two seconds. These two private hops
     * reach the handle the driver already holds. The library version is pinned in
     * build.gradle.kts; if the shape ever changes this returns quietly and the tap still
     * works, just on the slow path.
     */
    private fun focusNow(mode: String?) {
        // Under continuous autofocus the driver is already adjusting, and Camera1 throws if
        // autoFocus() is called in that mode. Setting the regions above is the whole request.
        if (mode != null && mode.startsWith("continuous")) {
            Log.i("ScanLink", "focus regions set for continuous mode")
            return
        }
        try {
            val instance = Class.forName("com.journeyapps.barcodescanner.CameraPreview")
                .getDeclaredField("cameraInstance")
                .also { it.isAccessible = true }
                .get(scanner.barcodeView) ?: return
            val manager = instance.javaClass.getDeclaredMethod("getCameraManager")
                .also { it.isAccessible = true }
                .invoke(instance) ?: return
            val camera = manager.javaClass.getMethod("getCamera").invoke(manager)
                as? android.hardware.Camera ?: return
            // Deliberately not calling cancelAutoFocus(): Android does not deliver the pending
            // callback when a run is cancelled, and the library re-arms its loop from that
            // callback, so cancelling once would kill continuous focus for the session.
            camera.autoFocus { _, _ -> }
        } catch (error: Exception) {
            // Thrown when the library's own run is still in flight; that run uses the areas just
            // applied, so this costs at most two seconds.
            Log.i("ScanLink", "immediate focus unavailable: ${error.javaClass.simpleName}")
        }
    }

    /**
     * Give the camera back to the driver's own full-frame behaviour: clear the region, then let
     * one automatic run settle. It must not re-aim at the centre afterwards - aiming sets a
     * region again, which would undo the clear and leave the lens permanently pinned to a small
     * box in the middle, so labels near the edge of the viewfinder would never focus.
     */
    private fun handBackToAuto() {
        Log.i("ScanLink", "focus handed back to automatic")
        releaseFocusAreas()
        scanner.changeCameraParameters { parameters ->
            focusNow(parameters.focusMode)
            parameters
        }
    }

    /**
     * Clears the region only. Calling it right after a deliberate tap is what made aimed focus
     * snap straight back: the next automatic run then focuses whatever dominates the centre.
     */
    private fun releaseFocusAreas() {
        scanner.changeCameraParameters { parameters ->
            parameters.focusAreas = null
            parameters.meteringAreas = null
            parameters
        }
    }

    /** Clockwise degrees from the sensor buffer to the way the preview is shown right now. */
    private fun displayRotation(): Int {
        val info = android.hardware.Camera.CameraInfo()
        var orientation = 90
        try {
            for (id in 0 until android.hardware.Camera.getNumberOfCameras()) {
                android.hardware.Camera.getCameraInfo(id, info)
                if (info.facing == android.hardware.Camera.CameraInfo.CAMERA_FACING_BACK) {
                    orientation = info.orientation
                    break
                }
            }
        } catch (error: Exception) {
            // A driver that will not describe its cameras should cost us the aim, not the app.
            Log.w("ScanLink", "camera info unavailable: ${error.javaClass.simpleName}")
        }
        val device = when (windowManager.defaultDisplay.rotation) {
            android.view.Surface.ROTATION_90 -> 90
            android.view.Surface.ROTATION_180 -> 180
            android.view.Surface.ROTATION_270 -> 270
            else -> 0
        }
        return (orientation - device + 360) % 360
    }

    private fun textureView(): android.view.TextureView? {
        val group = scanner.barcodeView
        for (index in 0 until group.childCount) {
            val child = group.getChildAt(index)
            if (child is android.view.TextureView) return child
        }
        return null
    }

    private fun showRing(x: Float, y: Float) {
        val size = (56 * resources.displayMetrics.density).toInt()
        val lp = focusRing.layoutParams as FrameLayout.LayoutParams
        lp.leftMargin = (tapArea.left + x - size / 2f).toInt()
        lp.topMargin = (tapArea.top + y - size / 2f).toInt()
        focusRing.layoutParams = lp
        focusRing.animate().cancel()
        focusRing.alpha = 1f
        focusRing.visibility = View.VISIBLE
        focusRing.animate()
            .alpha(0f)
            .setStartDelay(420L)
            .setDuration(260L)
            .withEndAction { focusRing.visibility = View.GONE }
            .start()
    }

    private fun applyScanMode() {
        val mode = effectiveMode()
        // RobustDecoder covers what the library cannot: a washed-out low-contrast label that
        // HybridBinarizer dissolves, and a light-on-dark engraved code that only the reversed
        // polarity reveals. When all four of those passes come up empty, the bundled ML Kit model
        // gets the same frame - it finds codes that no threshold strategy can produce.
        scanner.setDecoderFactory(
            RobustDecoderFactory(mode.formats(), MlKitFallback.forFormats(mode.formats()), MODEL_EVERY_MS),
        )
        // An unbound phone can only pair by scanning the PC's QR code, so 条形码 must not
        // lock the user out of the very code they need. Rather than show a mode that is not
        // the one they picked, the chip waits until there is a pairing to speak of.
        modeChip.visibility = if (store.paired) View.VISIBLE else View.GONE
        modeChip.text = getString(
            when (mode) {
                ScanMode.AUTO -> R.string.mode_auto
                ScanMode.BARCODE -> R.string.mode_barcode
                ScanMode.QRCODE -> R.string.mode_qrcode
            }
        )
    }

    private fun effectiveMode(): ScanMode = if (store.paired) ScanMode.of(store.scanMode) else ScanMode.AUTO

    private fun openSettings() {
        val density = resources.displayMetrics.density
        val choices = listOf(
            ScanMode.AUTO to R.string.mode_auto,
            ScanMode.BARCODE to R.string.mode_barcode,
            ScanMode.QRCODE to R.string.mode_qrcode,
        )
        val current = ScanMode.of(store.scanMode)
        val group = RadioGroup(this)
        val owner = HashMap<Int, ScanMode>()
        for ((mode, label) in choices) {
            val radio = RadioButton(this).apply {
                id = View.generateViewId()
                text = getString(label)
                setTextColor(getColor(R.color.ink))
                textSize = 16f
                // Material3 keeps its own purple here instead of following colorPrimary.
                buttonTintList = ColorStateList(
                    arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                    intArrayOf(getColor(R.color.brand), getColor(R.color.gray)),
                )
                setPadding(0, (9 * density).toInt(), 0, (9 * density).toInt())
            }
            owner[radio.id] = mode
            group.addView(radio)
            // Checked before the listener exists, otherwise building the dialog applies it.
            if (mode == current) group.check(radio.id)
        }
        group.setOnCheckedChangeListener { _, checked -> owner[checked]?.let { setScanMode(it) } }
        val modeLabel = TextView(this).apply {
            text = getString(R.string.scan_mode)
            setTextColor(getColor(R.color.muted))
            textSize = 13f
        }

        // Gun trigger: a switch, plus the hold duration it reads, shown only while it is on.
        val switchTint = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(getColor(R.color.brand), getColor(R.color.gray)),
        )
        val gunSwitch = Switch(this).apply {
            isChecked = store.gunMode
            text = getString(R.string.gun_mode)
            setTextColor(getColor(R.color.ink))
            textSize = 16f
            thumbTintList = switchTint
            trackTintList = switchTint
            setPadding(0, (9 * density).toInt(), 0, (9 * density).toInt())
        }
        val holdLabel = TextView(this).apply {
            text = getString(R.string.gun_hold)
            setTextColor(getColor(R.color.muted))
            textSize = 13f
        }
        val holdValue = TextView(this).apply {
            setTextColor(getColor(R.color.ink))
            textSize = 14f
        }
        val holdSlider = SeekBar(this).apply {
            max = GUN_HOLD_MAX_MS - GUN_HOLD_MIN_MS
            progress = (store.gunHoldMs - GUN_HOLD_MIN_MS).coerceIn(0, max)
        }
        fun refreshHoldValue() {
            holdValue.text = getString(R.string.gun_hold_value, (GUN_HOLD_MIN_MS + holdSlider.progress) / 1000.0)
        }
        refreshHoldValue()
        holdSlider.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                refreshHoldValue()
                if (fromUser) {
                    gunHoldMs = GUN_HOLD_MIN_MS + progress
                    store.gunHoldMs = gunHoldMs
                }
            }
            override fun onStartTrackingTouch(seekBar: SeekBar) = Unit
            override fun onStopTrackingTouch(seekBar: SeekBar) = Unit
        })
        val holdRow = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = if (store.gunMode) View.VISIBLE else View.GONE
            addView(holdLabel)
            addView(holdValue)
            addView(holdSlider)
        }
        gunSwitch.setOnCheckedChangeListener { _, checked ->
            gunMode = checked
            store.gunMode = checked
            // A half-used trigger must not survive the toggle that disarms the whole mode.
            triggerArmed = false
            holdRow.visibility = if (checked) View.VISIBLE else View.GONE
        }

        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((20 * density).toInt(), (8 * density).toInt(), (20 * density).toInt(), 0)
            addView(modeLabel)
            addView(group)
            addView(gunSwitch)
            addView(holdRow)
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.settings)
            .setView(body)
            .setNeutralButton(R.string.manual_entry) { _, _ -> askManual() }
            .setNegativeButton(R.string.close, null)
            .show()
    }

    private fun setScanMode(mode: ScanMode) {
        store.scanMode = mode.key()
        applyScanMode()
    }

    /**
     * A deliberate hold switches the mode; a tap never does. The chip sits inside the aiming
     * and tap-to-focus area, so any tap-based gesture would fire while the operator is lining
     * up a label - and it did, which is how "the mode changed on its own" happened.
     */
    private val chipHold = Runnable {
        chipHeld = true
        modeChip.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        setScanMode(
            when (effectiveMode()) {
                ScanMode.AUTO -> ScanMode.BARCODE
                ScanMode.BARCODE -> ScanMode.QRCODE
                ScanMode.QRCODE -> ScanMode.AUTO
            }
        )
    }

    /**
     * Gun trigger: the long-press completed, so one read is armed. The click confirms the trigger
     * was pulled even when nothing is in frame; a successful read adds its own beep and buzz.
     */
    private val gunHold = Runnable {
        scanHeld = true
        tapArea.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        armTrigger()
        // The lap is complete and the trigger is armed; the ring stays lit at full until a code
        // actually goes out or the finger is lifted, so the operator can see it is still waiting.
    }

    /**
     * Arms the trigger when the lap completes. There is no expiry timer: the trigger lives and
     * dies with the finger, so it can never fire for a press the operator has let go of, and the
     * full ring keeps saying "still waiting" for exactly as long as the trigger stays armed.
     */
    private fun armTrigger() {
        triggerArmed = true
    }

    /**
     * The orange lap starts tracing the moment the press begins and is exactly one full lap when
     * the trigger would fire, so the ring and the shot land together.
     */
    private fun startHoldRing() {
        holdAnimator?.cancel()
        holdRing.progress = 0f
        holdRing.visibility = View.VISIBLE
        holdRing.bringToFront()
        val animator = ValueAnimator.ofFloat(0f, 1f)
        animator.duration = gunHoldMs.toLong()
        // Linear in both directions: the sweep speed is the same growing and shrinking, and the
        // ring reads as a steady timer instead of easing in and out.
        animator.interpolator = LinearInterpolator()
        animator.addUpdateListener { holdRing.progress = it.animatedValue as Float }
        animator.addListener(object : AnimatorListenerAdapter() {
            private var cancelled = false
            override fun onAnimationCancel(animation: Animator) {
                cancelled = true
            }
            override fun onAnimationEnd(animation: Animator) {
                // Snap to a full lap when the fill finishes on its own; a fill that is cancelled
                // mid-draw is unwound by cancelHoldRing instead of snapping.
                if (!cancelled && holdAnimator === animator) holdRing.progress = 1f
            }
        })
        holdAnimator = animator
        animator.start()
    }

    /**
     * Stops the lap. [reverse] unwinds the trace at the same rate it was drawn - an abandoned press
     * backs out instead of snapping away; otherwise the ring is dropped at once (the shot landed,
     * or the gesture was cancelled from under the finger).
     */
    private fun cancelHoldRing(reverse: Boolean) {
        val animator = holdAnimator
        holdAnimator = null
        animator?.cancel()
        val from = holdRing.progress
        if (!reverse || from <= 0f) {
            hideHoldRing()
            return
        }
        val back = ValueAnimator.ofFloat(from, 0f)
        back.duration = (from * gunHoldMs).toLong().coerceAtLeast(1L)
        // Linear, not the default accelerate-decelerate: a steady unwinding reads as the arc
        // sweeping back counter-clockwise, instead of hanging full at the top then snapping away.
        back.interpolator = LinearInterpolator()
        back.addUpdateListener { holdRing.progress = it.animatedValue as Float }
        back.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                // Only unwind-and-hide if this is still the running animation; a fresh press
                // that replaced it has already restored the ring.
                if (holdAnimator === back) hideHoldRing()
            }
        })
        holdAnimator = back
        back.start()
    }

    private fun hideHoldRing() {
        holdRing.progress = 0f
        holdRing.visibility = View.GONE
    }

    /** The chip is not clickable, so taps fall through to the focus area; only its bounds are
     *  watched here, to decide whether this gesture should start the hold timer. While unbound
     *  the chip is hidden but keeps stale bounds, so a hold there must not rewrite the mode. */
    private fun overChip(x: Float, y: Float): Boolean {
        if (modeChip.visibility != View.VISIBLE) return false
        val left = modeChip.left - tapArea.left
        val top = modeChip.top - tapArea.top
        return x >= left && x <= left + modeChip.width && y >= top && y <= top + modeChip.height
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        // The camera restarts with the preview, so any focus region from before is gone and there
        // is nothing for the watchdog to hand back until the next tap.
        manualFocus = false
        ui.removeCallbacks(afWatchdog)
        render()
        if (store.paired && sid == null && !connecting) connectAsync()
        if (store.paired) startHeartbeat()
    }

    override fun onPause() {
        resumed = false
        ui.removeCallbacks(afWatchdog)
        // Otherwise a hold that started just before the screen went dark switches the mode while
        // nothing is visible to show the new one.
        ui.removeCallbacks(chipHold)
        ui.removeCallbacks(gunHold)
        triggerArmed = false
        scanHeld = false
        cancelHoldRing(reverse = false)
        scanner.pause()
        stopHeartbeat()
        releaseMulticast()
        super.onPause()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean =
        scanner.onKeyDown(keyCode, event) || super.onKeyDown(keyCode, event)

    private fun handleCode(code: String, src: String, fromModel: Boolean = false) {
        // A pairing URL is never business data, so honouring it while credentials are stored is
        // safe - and it is the only way out when the PC has rotated its secret: every other code is
        // refused there, yet the status line invites the user to "scan the pairing code".
        if (code.startsWith(PAIR_PREFIX) && (!store.paired || rejectedByPc)) {
            if (applyPairing(code)) {
                pairingMode = false
                toast(getString(R.string.paired_ok))
                notify(code, "ok")
                applyScanMode()
                render()
                connectAsync()
            } else {
                flashPill(getString(R.string.bad_pair_code), ok = false)
            }
            return
        }
        if (!store.paired) {
            flashPill(getString(R.string.bad_pair_code), ok = false)
            return
        }
        // Gun mode: a camera read is only honoured once a long-press has armed the trigger.
        // Pairing codes above are exempt - they are how an unbound phone gets bound at all.
        if (gunMode && src == "camera" && !triggerArmed) return
        if (code == lockedCode) {
            notify(code, "dup")
            return
        }
        // Same "redundant read" a real scanner gun applies: a camera frame can hallucinate a code
        // out of texture or motion blur, but it almost never hallucinates the identical string on
        // two consecutive frames. Typed and picked codes are deliberate, so they skip it.
        if (src == "camera") {
            val now = android.os.SystemClock.uptimeMillis()
            // A thresholding failure is "no answer"; a model failure can be a confident wrong
            // answer. So a model-derived read has to agree with itself one extra time.
            val needed = if (fromModel) MODEL_CONFIRMATIONS else 2
            if (pendingCode != code || now - pendingAt > CONFIRM_WINDOW_MS) {
                // Never log the content itself: scanned business data must not reach logcat.
                pendingCode = code
                pendingHits = 1
                pendingAt = now
                Log.i("ScanLink", "camera read pending 1/$needed (${code.length} chars)")
                return
            }
            pendingHits++
            if (pendingHits < needed) {
                pendingAt = now
                Log.i("ScanLink", "camera read pending $pendingHits/$needed (${code.length} chars)")
                return
            }
            if (sending) {
                // Hold the confirmed pair warm rather than letting it expire behind a slow send,
                // which would force the code to be seen twice again from scratch afterwards.
                pendingAt = now
                return
            }
            pendingCode = null
            pendingHits = 0
        } else if (sending) {
            return
        }
        // One long-press buys exactly one read; the trigger is spent here, and the ring's job is
        // done once a code is actually on its way out.
        if (gunMode) {
            triggerArmed = false
            cancelHoldRing(reverse = false)
        }
        sendCode(code, src, fromModel)
    }

    private fun sendCode(code: String, src: String, fromModel: Boolean = false) {
        if (sending) {
            notify(code, "dup")
            return
        }
        sending = true
        val gen = ++generation
        // The phone is the primary decoder: what leaves the device is the serial
        // number, not the ciphertext. Locking still uses the raw scanned code so
        // that the same physical label is never reported twice.
        val (payload, found) = Label.serialOf(code)
        val rows = found ?: emptyList()
        renderFields(rows)
        showPill(payload, ok = true, model = fromModel)
        executor.execute {
            var sent = false
            val ep = endpoint
            val current = sid
            var route = ""
            // One identity for the whole attempt, reused by the retry below. A laggy PC answers
            // after our 1.2s read timeout, we resend, and without this the code lands twice in
            // the operator's form - which in a WMS means double-counted stock.
            val mid = NetClient.token(8)
            if (ep != null && current != null) {
                route = NetClient.scanRoute(ep, current, payload, src, mid) ?: ""
                sent = route.isNotEmpty()
            }
            if (!sent) {
                val retry = ladder()
                if (retry != null) {
                    endpoint = retry.first
                    sid = retry.second
                    route = NetClient.scanRoute(retry.first, retry.second, payload, src, mid) ?: ""
                    sent = route.isNotEmpty()
                }
            }
            val blocked = route == "blocked"
            ui.post {
                sending = false
                // The operator may have hit 清除 while this was in flight; re-latching
                // would silently swallow the same code with no pill to clear.
                if (gen != generation) {
                    render()
                    return@post
                }
                if (blocked) {
                    // The PC has the code but could not type it; saying "已送达" here
                    // would be the exact lie this whole gate exists to prevent.
                    showPill(getString(R.string.send_blocked), ok = false)
                    notify(payload, "fail")
                } else if (sent) {
                    lockedCode = code
                    notify(payload, "ok")
                } else {
                    showPill(getString(R.string.send_failed_short) + "  " + payload, ok = false)
                    fieldsScroll.visibility = View.GONE
                    notify(code, "fail")
                }
                render()
            }
        }
    }

    private fun clearResult() {
        generation++
        lockedCode = null
        pendingCode = null
        pendingHits = 0
        pill.visibility = View.GONE
        fieldsScroll.visibility = View.GONE
        fieldsList.removeAllViews()
        renderClearButton()
    }

    private fun renderFields(rows: List<Label.Field>) {
        fieldsList.removeAllViews()
        if (rows.isEmpty()) {
            fieldsScroll.visibility = View.GONE
            return
        }
        val density = resources.displayMetrics.density
        for (row in rows.take(6)) {
            val line = LinearLayout(this)
            line.orientation = LinearLayout.HORIZONTAL
            val label = TextView(this).apply {
                text = row.label
                setTextColor(getColor(R.color.muted))
                textSize = 13f
                layoutParams = LinearLayout.LayoutParams((66 * density).toInt(), LinearLayout.LayoutParams.WRAP_CONTENT)
            }
            val value = TextView(this).apply {
                text = row.value.ifEmpty { "—" }
                setTextColor(getColor(R.color.ink))
                textSize = 14f
                isSingleLine = true
                maxWidth = (168 * density).toInt()
                ellipsize = android.text.TextUtils.TruncateAt.END
            }
            line.addView(label)
            line.addView(value)
            fieldsList.addView(line)
        }
        fieldsScroll.visibility = View.VISIBLE
    }

    private fun flashPill(text: String, ok: Boolean) {
        showPill(text, ok)
    }

    private fun renderClearButton() {
        val active = pill.visibility == View.VISIBLE
        clearBtn.setBackgroundResource(
            if (active) R.drawable.bg_pill_brand else R.drawable.bg_pill_white_stroke
        )
        clearBtn.setTextColor(getColor(if (active) R.color.white else R.color.brand))
    }

    private fun showPill(text: String, ok: Boolean, model: Boolean = false) {
        pill.text = text
        pill.setBackgroundResource(
            when {
                !ok -> R.drawable.bg_pill_red
                model -> R.drawable.bg_pill_amber
                else -> R.drawable.bg_pill_green
            },
        )
        when {
            !ok -> pill.setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, 0, 0)
            // Amber plus an exclamation: the content came from the model, so the operator is the
            // last check rather than the code itself.
            model -> pill.setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_alert_circle, 0, 0, 0)
            else -> pill.setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_check_circle, 0, 0, 0)
        }
        pill.visibility = View.VISIBLE
        renderClearButton()
    }

    private fun notify(code: String, kind: String) {
        when (kind) {
            "ok" -> { beep(ToneGenerator.TONE_PROP_ACK, 140); buzz(longArrayOf(0, 45), -1) }
            "fail" -> { beep(ToneGenerator.TONE_PROP_NACK, 220); buzz(longArrayOf(0, 90, 90, 90), -1) }
            "dup" -> buzz(longArrayOf(0, 22), -1)
        }
        Log.i("ScanLink", "feedback $kind")
    }

    private fun beep(toneId: Int, ms: Int) {
        try {
            if (tone == null) tone = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 90)
            tone?.startTone(toneId, ms)
        } catch (error: Exception) {
            Log.w("ScanLink", "tone unavailable: ${error.javaClass.simpleName}")
        }
    }

    private fun buzz(pattern: LongArray, repeat: Int) {
        try {
            val vibrator = getSystemService(VIBRATOR_SERVICE) as Vibrator
            if (!vibrator.hasVibrator()) {
                Log.w("ScanLink", "device has no vibrator")
                return
            }
            vibrator.vibrate(VibrationEffect.createWaveform(pattern, repeat))
        } catch (error: Exception) {
            Log.w("ScanLink", "vibrate unavailable: ${error.javaClass.simpleName}")
        }
    }

    override fun onDestroy() {
        tone?.release()
        tone = null
        ui.removeCallbacks(chipHold)
        ui.removeCallbacks(gunHold)
        ui.removeCallbacks(afWatchdog)
        holdAnimator?.cancel()
        holdAnimator = null
        stopHeartbeat()
        releaseMulticast()
        super.onDestroy()
    }

    private fun acquireMulticast() {
        if (multicastLock?.isHeld == true) return
        val wifi = applicationContext.getSystemService(WIFI_SERVICE) as WifiManager
        multicastLock = wifi.createMulticastLock("scanlink").apply { setReferenceCounted(false) }
        try {
            multicastLock?.acquire()
        } catch (ignored: Exception) {
        }
    }

    private fun releaseMulticast() {
        try {
            multicastLock?.release()
        } catch (ignored: Exception) {
        }
        multicastLock = null
    }

    private fun ladder(): Pair<Endpoint, String>? {
        if (!store.paired) return null
        val candidates = ArrayList<Endpoint>()
        if (store.lastIp.isNotEmpty()) candidates.add(Endpoint(store.lastIp, store.lastPort, store.pcName))
        acquireMulticast()
        for (found in NetClient.discover(NetClient.PORT)) {
            if (candidates.none { it.ip == found.ip }) candidates.add(found)
        }
        for (candidate in candidates) {
            val info = NetClient.info(candidate) ?: continue
            val token = store.deviceToken
            val key = token.ifEmpty { store.qrSecret }
            val auth = NetClient.auth(candidate, key, store.deviceId, deviceName(), token.isEmpty())
            if (auth == null) {
                // Reachable but refused: the PC dropped us, so no retry will help.
                if (store.deviceToken.isNotEmpty()) rejectedByPc = true
                continue
            }
            rejectedByPc = false
            store.deviceToken = auth.token
            store.lastIp = candidate.ip
            store.lastPort = candidate.port
            store.pcName = info.optString("name").ifEmpty { candidate.name }
            return Pair(candidate, auth.sid)
        }
        return null
    }

    private fun connectAsync() {
        if (connecting || !store.paired) return
        connecting = true
        executor.execute {
            val result = ladder()
            ui.post {
                connecting = false
                if (result == null) {
                    endpoint = null
                    sid = null
                } else {
                    endpoint = result.first
                    sid = result.second
                }
                render()
            }
        }
    }

    private fun startHeartbeat() {
        stopHeartbeat()
        val task = object : Runnable {
            override fun run() {
                val ep = endpoint
                val current = sid
                if (ep != null && current != null) {
                    executor.execute {
                        val alive = NetClient.heartbeat(ep, current)
                        ui.post {
                            if (!alive) {
                                endpoint = null
                                sid = null
                                render()
                                connectAsync()
                            }
                        }
                    }
                } else if (store.paired && !connecting) {
                    connectAsync()
                }
                ui.postDelayed(this, 5000)
            }
        }
        heartbeat = task
        ui.postDelayed(task, 5000)
    }

    private fun stopHeartbeat() {
        heartbeat?.let { ui.removeCallbacks(it) }
        heartbeat = null
    }

    private fun applyPairing(text: String): Boolean {
        val fields = text.substringAfter('?', "").split('&')
            .mapNotNull { it.split("=", limit = 2).takeIf { parts -> parts.size == 2 }?.let { it[0] to it[1] } }
            .toMap()
        val secret = fields["s"] ?: return false
        store.qrSecret = secret
        store.deviceToken = ""
        store.pcName = runCatching { URLDecoder.decode(fields["n"] ?: "", "UTF-8") }.getOrDefault("")
        store.lastIp = fields["i"] ?: ""
        store.lastPort = fields["p"]?.toIntOrNull() ?: NetClient.PORT
        return true
    }

    private fun openStatusMenu() {
        val options = if (store.paired) {
            arrayOf(getString(R.string.manual_title), getString(R.string.repair))
        } else {
            arrayOf(getString(R.string.manual_title))
        }
        AlertDialog.Builder(this)
            .setItems(options) { _, which ->
                if (options[which] == getString(R.string.manual_title)) askManualIp() else confirmUnpair()
            }
            .show()
    }

    private fun confirmUnpair() {
        AlertDialog.Builder(this)
            .setTitle(R.string.unpair_title)
            .setMessage(R.string.unpair_body)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.ok) { _, _ ->
                // Tell the PC, otherwise its device list keeps a row that can no longer
                // be removed from the PC side. Must run off the main thread.
                val ep = endpoint
                val current = sid
                store.clear()
                endpoint = null
                sid = null
                pairingMode = false
                lockedCode = null
                pendingCode = null
                pendingHits = 0
                // Without this, a send still in flight re-latches the pill and the dedupe key for
                // a device that has just unbound itself.
                generation++
                pill.visibility = View.GONE
                applyScanMode()
                render()
                if (ep != null && current != null) {
                    executor.execute { NetClient.unpair(ep, current) }
                }
            }
            .show()
    }

    private fun askManualIp() {
        val input = EditText(this)
        input.hint = getString(R.string.manual_hint)
        input.setText(store.lastIp)
        AlertDialog.Builder(this)
            .setTitle(R.string.manual_title)
            .setView(input)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.ok) { _, _ ->
                store.lastIp = input.text.toString().trim()
                connectAsync()
            }
            .show()
    }

    private fun askManual() {
        val input = EditText(this)
        input.hint = getString(R.string.manual_code_hint)
        input.isSingleLine = true
        AlertDialog.Builder(this)
            .setTitle(R.string.manual_entry)
            .setView(input)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.ok) { _, _ ->
                val code = input.text.toString().trim()
                if (code.isNotEmpty()) handleCode(code, "manual")
            }
            .show()
    }

    private fun deviceName(): String = Build.MODEL.takeIf { it.isNotEmpty() } ?: "Android"

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
}
