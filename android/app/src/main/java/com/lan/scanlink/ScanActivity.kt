package com.lan.scanlink

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import com.google.zxing.ResultPoint
import com.journeyapps.barcodescanner.BarcodeCallback
import com.journeyapps.barcodescanner.BarcodeResult
import com.journeyapps.barcodescanner.DecoratedBarcodeView

class ScanActivity : AppCompatActivity() {
    private lateinit var scanner: DecoratedBarcodeView
    private lateinit var pill: TextView
    private val ui = Handler(Looper.getMainLooper())
    private var torchOn = false
    private var delivered = false

    private val pickImage = registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri == null) return@registerForActivityResult
        val bitmap = try {
            contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) }
        } catch (error: Exception) {
            null
        }
        val code = bitmap?.let { NetClient.decodeBitmap(it) }
        bitmap?.recycle()
        if (code != null) deliver(code, "image") else toast(getString(R.string.no_code_in_image))
    }

    private val requestCamera = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) scanner.resume() else toast(getString(R.string.need_camera))
    }

    private val callback = object : BarcodeCallback {
        override fun barcodeResult(result: BarcodeResult) = deliver(result.text, "camera")
        override fun possibleResultPoints(points: MutableList<ResultPoint>) = Unit
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.statusBarColor = getColor(R.color.white)
        androidx.core.view.WindowCompat.getInsetsController(window, window.decorView)
            .isAppearanceLightStatusBars = true
        setContentView(R.layout.activity_scan)
        scanner = findViewById(R.id.barcode_view)
        pill = findViewById(R.id.tv_result)
        for (name in arrayOf("zxing_viewfinder_view", "zxing_status_view")) {
            val id = resources.getIdentifier(name, "id", packageName)
            if (id != 0) findViewById<View?>(id)?.visibility = View.GONE
        }
        scanner.decodeContinuous(callback)
        findViewById<View>(R.id.btn_close).setOnClickListener { finish() }
        findViewById<View>(R.id.btn_exit).setOnClickListener { finish() }
        findViewById<View>(R.id.btn_gallery).setOnClickListener {
            pickImage.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        }
        findViewById<View>(R.id.btn_keyboard).setOnClickListener { askManual() }
        findViewById<View>(R.id.btn_torch).setOnClickListener {
            torchOn = !torchOn
            if (torchOn) scanner.setTorchOn() else scanner.setTorchOff()
        }
    }

    private fun hasCamera(): Boolean =
        checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    override fun onResume() {
        super.onResume()
        if (hasCamera()) scanner.resume() else requestCamera.launch(Manifest.permission.CAMERA)
    }

    override fun onPause() {
        scanner.pause()
        super.onPause()
    }

    private fun deliver(code: String, src: String) {
        if (delivered) return
        delivered = true
        pill.text = code
        pill.visibility = View.VISIBLE
        try {
            scanner.pause()
        } catch (ignored: Exception) {
        }
        ui.postDelayed({
            setResult(RESULT_OK, intent.putExtra("code", code).putExtra("src", src))
            finish()
        }, 420)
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
                if (code.isNotEmpty()) deliver(code, "manual")
            }
            .show()
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_SHORT).show()

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean =
        scanner.onKeyDown(keyCode, event) || super.onKeyDown(keyCode, event)
}
