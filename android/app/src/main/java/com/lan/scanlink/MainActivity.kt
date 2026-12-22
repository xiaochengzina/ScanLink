package com.lan.scanlink

import android.content.Context
import android.content.res.ColorStateList
import android.media.AudioManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.view.View
import android.widget.EditText
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONObject
import java.net.URLDecoder
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {
    private lateinit var store: PairStore
    private val executor = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private var endpoint: Endpoint? = null
    private var sid: String? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var heartbeat: Runnable? = null
    private var connecting = false

    private val scanLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val data = result.data ?: return@registerForActivityResult
        val code = data.getStringExtra("code") ?: return@registerForActivityResult
        if (code.startsWith(PAIR_PREFIX)) {
            if (applyPairing(code)) {
                toast(getString(R.string.paired_ok))
                refresh()
                connectAsync()
            } else {
                toast(getString(R.string.bad_pair_code))
            }
        } else {
            sendCode(code, data.getStringExtra("src") ?: "camera")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        store = PairStore(this)
        findViewById<View>(R.id.btn_start).setOnClickListener { scanLauncher.launch(android.content.Intent(this, ScanActivity::class.java)) }
        findViewById<View>(R.id.btn_scan).setOnClickListener { scanLauncher.launch(android.content.Intent(this, ScanActivity::class.java)) }
        findViewById<View>(R.id.btn_repair).setOnClickListener { confirmUnpair() }
        findViewById<View>(R.id.btn_manual).setOnClickListener { askManualIp() }
    }

    override fun onResume() {
        super.onResume()
        refresh()
        if (store.paired && sid == null) connectAsync()
        startHeartbeat()
    }

    override fun onPause() {
        stopHeartbeat()
        releaseMulticast()
        super.onPause()
    }

    private fun refresh() {
        val paired = store.paired
        findViewById<View>(R.id.screen_welcome).visibility = if (paired) View.GONE else View.VISIBLE
        findViewById<View>(R.id.screen_home).visibility = if (paired) View.VISIBLE else View.GONE
        findViewById<TextView>(R.id.tv_pc).text = store.pcName.ifEmpty { getString(R.string.app_name) }
        if (!paired) return
        val ep = endpoint
        val connected = ep != null && sid != null
        findViewById<TextView>(R.id.tv_status).text = when {
            !connected -> getString(R.string.status_disconnected)
            else -> getString(R.string.status_connected, ep!!.name, ep.ip)
        }
        findViewById<ImageView>(R.id.dot).imageTintList = ColorStateList.valueOf(
            getColor(if (connected) R.color.ok_green else R.color.gray)
        )
    }

    private fun acquireMulticast() {
        if (multicastLock?.isHeld == true) return
        val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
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
            val key = store.deviceToken.ifEmpty { store.qrSecret }
            val auth = NetClient.auth(candidate, key, store.deviceId, deviceName()) ?: continue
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
        findViewById<TextView>(R.id.tv_status).text = getString(R.string.status_connecting)
        executor.execute {
            val result = ladder()
            main.post {
                connecting = false
                if (result == null) {
                    endpoint = null
                    sid = null
                } else {
                    endpoint = result.first
                    sid = result.second
                }
                refresh()
            }
        }
    }

    private fun sendCode(code: String, src: String) {
        findViewById<TextView>(R.id.tv_last).text = getString(R.string.sending, code)
        executor.execute {
            var sent = false
            val ep = endpoint
            val current = sid
            if (ep != null && current != null) {
                sent = NetClient.scan(ep, current, code, src) != null
            }
            if (!sent) {
                val retry = ladder()
                if (retry != null) {
                    endpoint = retry.first
                    sid = retry.second
                    sent = NetClient.scan(retry.first, retry.second, code, src) != null
                }
            }
            main.post {
                if (sent) {
                    findViewById<TextView>(R.id.tv_last).text = getString(R.string.sent, code)
                    feedback()
                } else {
                    findViewById<TextView>(R.id.tv_last).text = getString(R.string.send_failed, code)
                    toast(getString(R.string.send_failed_short))
                }
                refresh()
            }
        }
    }

    private fun feedback() {
        try {
            (getSystemService(Context.AUDIO_SERVICE) as AudioManager)
                .playSoundEffect(AudioManager.FX_KEYPRESS_STANDARD)
        } catch (ignored: Exception) {
        }
        try {
            val vibrator = getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            vibrator.vibrate(VibrationEffect.createOneShot(60, VibrationEffect.DEFAULT_AMPLITUDE))
        } catch (ignored: Exception) {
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
                        main.post {
                            if (!alive) {
                                sid = null
                                endpoint = null
                                connectAsync()
                            }
                        }
                    }
                } else if (store.paired && !connecting) {
                    connectAsync()
                }
                main.postDelayed(this, 5000)
            }
        }
        heartbeat = task
        main.postDelayed(task, 5000)
    }

    private fun stopHeartbeat() {
        heartbeat?.let { main.removeCallbacks(it) }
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

    private fun confirmUnpair() {
        AlertDialog.Builder(this)
            .setTitle(R.string.unpair_title)
            .setMessage(R.string.unpair_body)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.ok) { _, _ ->
                endpoint?.let { ep -> sid?.let { NetClient.bye(ep, it) } }
                store.clear()
                endpoint = null
                sid = null
                refresh()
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

    private fun deviceName(): String = Build.MODEL.takeIf { it.isNotEmpty() } ?: "Android"

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_SHORT).show()

    companion object {
        private const val PAIR_PREFIX = "scanlink://pair?"
    }
}
