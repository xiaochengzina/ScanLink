package com.lan.scanlink

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.google.zxing.ResultPoint
import com.journeyapps.barcodescanner.BarcodeCallback
import com.journeyapps.barcodescanner.BarcodeResult
import com.journeyapps.barcodescanner.DecoratedBarcodeView

class ScanActivity : AppCompatActivity() {
    private lateinit var scanner: DecoratedBarcodeView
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

    private val callback = object : BarcodeCallback {
        override fun barcodeResult(result: BarcodeResult) = deliver(result.text, "camera")
        override fun possibleResultPoints(points: MutableList<ResultPoint>) = Unit
    }

    private val requestCamera = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            scanner.resume()
        } else {
            toast(getString(R.string.need_camera))
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_scan)
        scanner = findViewById(R.id.barcode_view)
        scanner.decodeContinuous(callback)
        findViewById<View>(R.id.btn_close).setOnClickListener { finish() }
        findViewById<View>(R.id.btn_torch).setOnClickListener {
            torchOn = !torchOn
            if (torchOn) scanner.setTorchOn() else scanner.setTorchOff()
        }
        findViewById<View>(R.id.btn_gallery).setOnClickListener {
            pickImage.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
        }
    }

    private fun hasCamera(): Boolean =
        checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun deliver(code: String, src: String) {
        if (delivered) return
        delivered = true
        setResult(RESULT_OK, intent.putExtra("code", code).putExtra("src", src))
        finish()
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_SHORT).show()

    override fun onResume() {
        super.onResume()
        if (hasCamera()) scanner.resume() else requestCamera.launch(Manifest.permission.CAMERA)
    }

    override fun onPause() {
        scanner.pause()
        super.onPause()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean =
        scanner.onKeyDown(keyCode, event) || super.onKeyDown(keyCode, event)
}
