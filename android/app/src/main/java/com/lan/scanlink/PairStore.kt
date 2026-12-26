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

    /** "auto", "barcode" or "qrcode"; the view is restricted to matching code types. */
    var scanMode: String
        get() = prefs.getString("scan_mode", ScanMode.AUTO.key()) ?: ScanMode.AUTO.key()
        set(value) = prefs.edit().putString("scan_mode", value).apply()

    /**
     * Scanner-gun trigger: a completed long-press on the viewfinder fires exactly one read, and
     * nothing is sent without one. Off by default - the always-on continuous read is the baseline.
     */
    var gunMode: Boolean
        get() = prefs.getBoolean("gun_mode", false)
        set(value) = prefs.edit().putBoolean("gun_mode", value).apply()

    /** How long the finger must stay down before the gun trigger fires, in milliseconds. */
    var gunHoldMs: Int
        get() = prefs.getInt("gun_hold_ms", 750)
        set(value) = prefs.edit().putInt("gun_hold_ms", value).apply()

    val paired: Boolean
        get() = qrSecret.isNotEmpty()

    /**
     * Keeps the device id so that re-pairing after an unbind that happened while the PC
     * was offline replaces its row instead of adding a second one. The scan mode is a
     * property of this phone, not of the pairing, so it survives too.
     */
    fun clear() {
        val keep = prefs.getString("device_id", null)
        val mode = prefs.getString("scan_mode", null)
        val gun = prefs.getBoolean("gun_mode", false)
        val hold = prefs.getInt("gun_hold_ms", 750)
        val edit = prefs.edit().clear()
        if (!keep.isNullOrEmpty()) edit.putString("device_id", keep)
        if (!mode.isNullOrEmpty()) edit.putString("scan_mode", mode)
        edit.putBoolean("gun_mode", gun)
        edit.putInt("gun_hold_ms", hold)
        edit.apply()
    }
}
