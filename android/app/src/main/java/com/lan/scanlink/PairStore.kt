package com.lan.scanlink

import android.content.Context

class PairStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("scanlink", Context.MODE_PRIVATE)

    var qrSecret: String
        get() = prefs.getString("qr_secret", "") ?: ""
        set(value) = prefs.edit().putString("qr_secret", value).apply()

    var deviceToken: String
        get() = prefs.getString("device_token", "") ?: ""
        set(value) = prefs.edit().putString("device_token", value).apply()

    val deviceId: String
        get() {
            var value = prefs.getString("device_id", "") ?: ""
            if (value.isEmpty()) {
                value = "and-" + NetClient.token(8)
                prefs.edit().putString("device_id", value).apply()
            }
            return value
        }

    var pcName: String
        get() = prefs.getString("pc_name", "") ?: ""
        set(value) = prefs.edit().putString("pc_name", value).apply()

    var lastIp: String
        get() = prefs.getString("last_ip", "") ?: ""
        set(value) = prefs.edit().putString("last_ip", value).apply()

    var lastPort: Int
        get() = prefs.getInt("last_port", NetClient.PORT)
        set(value) = prefs.edit().putInt("last_port", value).apply()

    var deviceName: String
        get() = prefs.getString("device_name", "") ?: ""
        set(value) = prefs.edit().putString("device_name", value).apply()

    val paired: Boolean
        get() = qrSecret.isNotEmpty()

    /**
     * Keeps the device id so that re-pairing after an unbind that happened while the PC
     * was offline replaces its row instead of adding a second one.
     */
    fun clear() {
        val keep = prefs.getString("device_id", null)
        val edit = prefs.edit().clear()
        if (!keep.isNullOrEmpty()) edit.putString("device_id", keep)
        edit.apply()
    }
}
