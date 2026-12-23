package com.lan.scanlink

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.BitmapFactory
import android.graphics.Matrix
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
import android.view.Gravity
import android.view.GestureDetector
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
import com.journeyapps.barcodescanner.DefaultDecoderFactory
import org.json.JSONObject
import java.net.URLDecoder
import java.util.concurrent.Executors
import kotlin.math.abs

private const val DOUBLE_TAP_MS = 300L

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
    private var chipTapAt = 0L
    private var rejectedByPc = false
    private var resumed = false
    private var tone: ToneGenerator? = null

    private val callback = object : BarcodeCallback {
        override fun barcodeResult(result: BarcodeResult) = handleCode(result.text, "camera")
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
            val code = bitmap?.let { NetClient.decodeBitmap(it) }
            bitmap?.recycle()
            ui.post {
                if (code != null) handleCode(code, "image") else toast(getString(R.string.no_code_in_image))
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
        for (name in arrayOf("zxing_viewfinder_view", "zxing_status_view")) {
            val id = resources.getIdentifier(name, "id", packageName)
            if (id != 0) findViewById<View?>(id)?.visibility = View.GONE
        }
        // SurfaceView composites on its own layer and ignores clipToOutline, so the
        // preview must be a TextureView before it can be clipped to rounded corners.
        scanner.barcodeView.setUseTextureView(true)
        val radius = 8f * resources.displayMetrics.density
        scanner.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                outline.setRoundRect(0, 0, view.width, view.height, radius)
            }
        }
        scanner.clipToOutline = true
        scanner.decodeContinuous(callback)
        applyScanMode()
        val tap = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapUp(event: MotionEvent): Boolean { focusAt(event.x, event.y); return true }
        })
        tapArea.setOnTouchListener { _, event -> tap.onTouchEvent(event); true }
        findViewById<View>(R.id.btn_start).setOnClickListener { pairingMode = true; render() }
        findViewById<View>(R.id.btn_gallery).setOnClickListener {
            pickImage.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        }
        findViewById<View>(R.id.btn_settings).setOnClickListener { openSettings() }
        modeChip.setOnClickListener { onChipTap() }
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

    // adb-triggered entry points; the picker button itself is hidden from the UI.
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
     * Camera1 focus areas are expressed in the un-rotated preview buffer, so the tap is
     * mapped back through the transform the library already applied to the TextureView.
     * Re-deriving rotation and centre-crop here would be a second implementation to get wrong.
     */
    private fun focusAt(x: Float, y: Float) {
        showRing(x, y)
        val preview = scanner.barcodeView.previewSize
        val texture = textureView()
        if (preview == null || texture == null || preview.width <= 0 || preview.height <= 0) {
            Log.i("ScanLink", "tap focus skipped: preview=$preview texture=${texture != null}")
            return
        }
        val forward = Matrix()
        texture.getTransform(forward)
        val values = FloatArray(9)
        forward.getValues(values)
        val backward = Matrix(forward)
        if (!backward.invert(backward)) {
            Log.w("ScanLink", "tap focus: texture transform is not invertible")
            return
        }
        // The library already reports the same physical region in both spaces, so whichever
        // direction reproduces previewFramingRect from framingRect is the direction that maps
        // a tap into preview pixels. Guessing the sign of getTransform would be a silent bug.
        val viewRect = scanner.barcodeView.framingRect ?: return
        val prevRect = scanner.barcodeView.previewFramingRect ?: return
        val viaForward = floatArrayOf(viewRect.left.toFloat(), viewRect.top.toFloat(), viewRect.right.toFloat(), viewRect.bottom.toFloat())
        forward.mapPoints(viaForward)
        val viaBackward = floatArrayOf(viewRect.left.toFloat(), viewRect.top.toFloat(), viewRect.right.toFloat(), viewRect.bottom.toFloat())
        backward.mapPoints(viaBackward)
        val want = floatArrayOf(prevRect.left.toFloat(), prevRect.top.toFloat(), prevRect.right.toFloat(), prevRect.bottom.toFloat())
        fun errorOf(mapped: FloatArray): Float {
            var total = 0f
            for (index in 0..3) total += abs(mapped[index] - want[index])
            return total / 4f
        }
        val forwardError = errorOf(viaForward)
        val backwardError = errorOf(viaBackward)
        val useForward = forwardError <= backwardError
        val best = minOf(forwardError, backwardError)
        Log.i(
            "ScanLink",
            "tap focus probe view=$viewRect prev=$prevRect fwd=${viaForward.joinToString(",")} " +
                "inv=${viaBackward.joinToString(",")} m=${values.joinToString(",")} " +
                "pick=${if (useForward) "getTransform" else "inverse"} err=${best.toInt()}",
        )
        if (best > prevRect.width() * 0.2f) {
            // Neither direction lines up: this device's transform cannot be trusted, and
            // focusing a wrong point is worse than not reacting to the tap.
            Log.w("ScanLink", "tap focus skipped: mapping does not match the preview framing rect")
            return
        }
        val mapper = if (useForward) forward else backward
        val point = floatArrayOf(x - texture.left, y - texture.top)
        mapper.mapPoints(point)
        val px = point[0].coerceIn(1f, preview.width - 2f)
        val py = point[1].coerceIn(1f, preview.height - 2f)
        val half = (minOf(preview.width, preview.height) * 0.12f).toInt().coerceAtLeast(2)
        val left = (px - half).toInt().coerceIn(0, preview.width - 2)
        val top = (py - half).toInt().coerceIn(0, preview.height - 2)
        val right = (px + half).toInt().coerceIn(left + 2, preview.width)
        val bottom = (py + half).toInt().coerceIn(top + 2, preview.height)
        fun edge(value: Int, span: Int): Int = value * 2000 / span - 1000
        val area = android.graphics.Rect(
            edge(left, preview.width), edge(top, preview.height),
            edge(right, preview.width), edge(bottom, preview.height),
        )
        scanner.changeCameraParameters { parameters ->
            val slots = parameters.maxNumFocusAreas
            val meterSlots = parameters.maxNumMeteringAreas
            Log.i(
                "ScanLink",
                "tap focus tap=$x,$y px=${px.toInt()},${py.toInt()} area=$area preview=${preview.width}x${preview.height} " +
                    "focusSlots=$slots meterSlots=$meterSlots mode=${parameters.focusMode}",
            )
            if (slots <= 0) return@changeCameraParameters parameters
            val areas = listOf(android.hardware.Camera.Area(area, 1000))
            parameters.focusAreas = areas
            if (meterSlots > 0) parameters.meteringAreas = areas
            parameters
        }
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
        val formats = mode.formats()
        // Null means "no hint", which is what the reader did before this option existed.
        scanner.setDecoderFactory(if (formats == null) DefaultDecoderFactory() else DefaultDecoderFactory(formats))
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
        val label = TextView(this).apply {
            text = getString(R.string.scan_mode)
            setTextColor(getColor(R.color.muted))
            textSize = 13f
        }
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((20 * density).toInt(), (8 * density).toInt(), (20 * density).toInt(), 0)
            addView(label)
            addView(group)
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
     * Two taps, not one. The chip sits inside the aiming area, so a single stray brush
     * while the phone is being lined up on a label must not change what gets decoded.
     * 300 ms is the platform's own double-tap window; ViewConfiguration's getter is newer
     * than minSdk 26, so the number is spelled out.
     */
    private fun onChipTap() {
        val now = android.os.SystemClock.uptimeMillis()
        if (now - chipTapAt > DOUBLE_TAP_MS) {
            chipTapAt = now
            return
        }
        chipTapAt = 0L
        setScanMode(
            when (ScanMode.of(store.scanMode)) {
                ScanMode.AUTO -> ScanMode.BARCODE
                ScanMode.BARCODE -> ScanMode.QRCODE
                ScanMode.QRCODE -> ScanMode.AUTO
            }
        )
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        render()
        if (store.paired && sid == null && !connecting) connectAsync()
        if (store.paired) startHeartbeat()
    }

    override fun onPause() {
        resumed = false
        scanner.pause()
        stopHeartbeat()
        releaseMulticast()
        super.onPause()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean =
        scanner.onKeyDown(keyCode, event) || super.onKeyDown(keyCode, event)

    private fun handleCode(code: String, src: String) {
        if (!store.paired) {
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
        if (code == lockedCode) {
            notify(code, "dup")
            return
        }
        if (sending) return
        sendCode(code, src)
    }

    private fun sendCode(code: String, src: String) {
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
        showPill(payload, ok = true)
        executor.execute {
            var sent = false
            val ep = endpoint
            val current = sid
            var route = ""
            if (ep != null && current != null) {
                route = NetClient.scanRoute(ep, current, payload, src) ?: ""
                sent = route.isNotEmpty()
            }
            if (!sent) {
                val retry = ladder()
                if (retry != null) {
                    endpoint = retry.first
                    sid = retry.second
                    route = NetClient.scanRoute(retry.first, retry.second, payload, src) ?: ""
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

    private fun showPill(text: String, ok: Boolean) {
        pill.text = text
        pill.setBackgroundResource(if (ok) R.drawable.bg_pill_green else R.drawable.bg_pill_red)
        if (ok) {
            pill.setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_check_circle, 0, 0, 0)
        } else {
            pill.setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, 0, 0)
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
