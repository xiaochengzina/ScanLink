package com.lan.scanlink

import android.graphics.Bitmap
import android.util.Log
import android.util.Base64
import com.google.zxing.BarcodeFormat
import com.google.zxing.DecodeHintType
import com.google.zxing.RGBLuminanceSource
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.URL
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

class Endpoint(val ip: String, val port: Int, val name: String)

class AuthResult(val sid: String, val token: String, val paired: Boolean)

object NetClient {
    const val SVC = "scanlink"
    const val PORT = 49217
    private const val B64_FLAGS = Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP

    fun b64(raw: ByteArray): String = Base64.encodeToString(raw, B64_FLAGS)

    /** A malformed stored value must not kill the executor thread. */
    fun unb64(text: String): ByteArray = try {
        Base64.decode(text, B64_FLAGS)
    } catch (error: IllegalArgumentException) {
        Log.w("ScanLink", "value is not base64url")
        ByteArray(0)
    }

    fun token(size: Int): String {
        val buf = ByteArray(size)
        SecureRandom().nextBytes(buf)
        return b64(buf)
    }

    private fun joined(parts: List<String>): ByteArray {
        val out = ByteArrayOutputStream()
        parts.forEachIndexed { index, part ->
            if (index > 0) out.write(0)
            out.write(part.toByteArray(Charsets.UTF_8))
        }
        return out.toByteArray()
    }

    fun mac(key: ByteArray, vararg parts: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return b64(mac.doFinal(joined(parts.toList())))
    }

    private fun http(ep: Endpoint, method: String, path: String, body: String?, sid: String?, timeoutMs: Int): JSONObject? {
        return try {
            val conn = URL("http://${ep.ip}:${ep.port}$path").openConnection() as HttpURLConnection
            conn.connectTimeout = timeoutMs
            conn.readTimeout = timeoutMs
            conn.requestMethod = method
            conn.instanceFollowRedirects = false
            sid?.let { conn.setRequestProperty("X-Sid", it) }
            if (body != null) {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() }
            conn.disconnect()
            if (code in 200..299 && text != null) JSONObject(text)
            else {
                android.util.Log.w("ScanLink", "HTTP $code from $path")
                null
            }
        } catch (error: Exception) {
            // Never swallow silently: a wrong-thread or blocked call used to look
            // exactly like "the PC is offline".
            android.util.Log.w("ScanLink", "http $method $path failed: ${error.javaClass.simpleName}")
            null
        }
    }

    fun info(ep: Endpoint): JSONObject? = http(ep, "GET", "/info", null, null, 450)

    fun auth(ep: Endpoint, keyB64: String, deviceId: String, deviceName: String, fresh: Boolean): AuthResult? {
        val key = unb64(keyB64)
        if (key.isEmpty()) return null
        val nonce = http(ep, "GET", "/nonce", null, null, 600)?.optString("nonce") ?: return null
        if (nonce.isEmpty()) return null
        val body = JSONObject()
            .put("device_id", deviceId)
            .put("name", deviceName)
            .put("nonce", nonce)
            .put("fresh", fresh)
            .put("mac", mac(key, nonce, deviceId, deviceName))
            .toString()
        val result = http(ep, "POST", "/auth", body, null, 900) ?: return null
        val sid = result.optString("sid")
        if (sid.isEmpty()) return null
        val issued = result.optString("token")
        return AuthResult(sid, if (issued.isEmpty()) keyB64 else issued, result.optBoolean("paired"))
    }

    /** Non-null route only when the PC accepted the code; "blocked" means the focused
     * window refused the keystrokes (usually an elevated target). `mid` lets the PC recognise
     * our own retry after a slow reply and answer it without typing the code a second time. */
    fun scanRoute(ep: Endpoint, sid: String, code: String, src: String, mid: String): String? =
        scan(ep, sid, code, src, mid)?.optString("route", "")?.ifEmpty { null }

    fun scan(ep: Endpoint, sid: String, code: String, src: String, mid: String): JSONObject? {
        val body = JSONObject().put("code", code).put("src", src).put("mid", mid).toString()
        return http(ep, "POST", "/scan", body, sid, 1200)
    }

    fun heartbeat(ep: Endpoint, sid: String): Boolean = http(ep, "GET", "/hb", null, sid, 700) != null

    fun bye(ep: Endpoint, sid: String) {
        http(ep, "POST", "/bye", "{}", sid, 600)
    }

    /** Asks the PC to forget this device; unbinding is initiated from the phone only. */
    fun unpair(ep: Endpoint, sid: String): Boolean = http(ep, "POST", "/unpair", "{}", sid, 900) != null

    fun discover(port: Int, timeoutMs: Int = 700): List<Endpoint> {
        val found = LinkedHashMap<String, Endpoint>()
        val payload = JSONObject().put("svc", SVC).put("q", "discover").put("v", 1).toString().toByteArray()
        val targets = ArrayList<InetAddress>()
        try {
            targets.add(InetAddress.getByAddress(byteArrayOf(-1, -1, -1, -1)))
        } catch (ignored: Exception) {
        }
        try {
            for (iface in NetworkInterface.getNetworkInterfaces()) {
                if (!iface.isUp || iface.isLoopback) continue
                for (address in iface.interfaceAddresses) {
                    address.broadcast?.let { targets.add(it) }
                }
            }
        } catch (ignored: Exception) {
        }

        val sock = try {
            DatagramSocket()
        } catch (error: Exception) {
            return emptyList()
        }
        sock.broadcast = true
        sock.soTimeout = 300
        for (target in targets) {
            try {
                sock.send(DatagramPacket(payload, payload.size, target, port))
            } catch (ignored: Exception) {
            }
        }
        val deadline = System.currentTimeMillis() + timeoutMs
        val buffer = ByteArray(2048)
        while (System.currentTimeMillis() < deadline) {
            val packet = DatagramPacket(buffer, buffer.size)
            try {
                sock.receive(packet)
                val reply = JSONObject(String(packet.data, 0, packet.length))
                if (reply.optString("svc") == SVC) {
                    val ip = reply.optString("ip").ifEmpty { packet.address.hostAddress ?: "" }
                    if (ip.isNotEmpty()) {
                        found[ip] = Endpoint(ip, reply.optInt("port", port), reply.optString("name"))
                    }
                }
            } catch (error: Exception) {
                break
            }
        }
        sock.close()
        return found.values.toList()
    }

    /**
     * Still-image entry point (gallery pick and the adb decode hook). It deliberately shares the
     * live view's decoder: keeping a second, simpler implementation is how the two paths drifted
     * apart, and a label that scanned from the camera refused to scan from a screenshot.
     */
    fun decodeBitmap(bitmap: Bitmap, formats: Collection<BarcodeFormat>): com.google.zxing.Result? {
        val longest = maxOf(bitmap.width, bitmap.height)
        val scaled = if (longest <= 1400) bitmap else {
            val ratio = 1400.0 / longest
            Bitmap.createScaledBitmap(bitmap, (bitmap.width * ratio).toInt(), (bitmap.height * ratio).toInt(), true)
        }
        val pixels = IntArray(scaled.width * scaled.height)
        scaled.getPixels(pixels, 0, scaled.width, 0, 0, scaled.width, scaled.height)
        if (scaled !== bitmap) scaled.recycle()
        val decoder = RobustDecoderFactory(formats, MlKitFallback.forFormats(formats))
            .createDecoder(mapOf(DecodeHintType.TRY_HARDER to true))
        val source = RGBLuminanceSource(scaled.width, scaled.height, pixels)
        decoder.decode(source)?.let { return it }
        // A still gets both polarities outright; the live view only has to alternate because it
        // would otherwise double the work on every frame.
        return decoder.decode(inverted(pixels, scaled.width, scaled.height))
    }

    private fun inverted(pixels: IntArray, width: Int, height: Int): RGBLuminanceSource {
        val data = IntArray(pixels.size)
        for (index in pixels.indices) {
            val grey = 255 - (pixels[index] and 0xFF)
            data[index] = -0x1000000 or (grey shl 16) or (grey shl 8) or grey
        }
        return RGBLuminanceSource(width, height, data)
    }
}
