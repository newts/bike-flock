package local.bikeflock

import android.content.Context
import android.content.SharedPreferences

/** All user-tunable values, stored in SharedPreferences. Host addresses etc. live here, never in source. */
class Settings(context: Context) {
    private val p: SharedPreferences = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    var cameraId: String
        get() = p.getString("cameraId", "0")!!
        set(v) = p.edit().putString("cameraId", v).apply()

    /** "WxH", or "" for the largest available. */
    var jpegSize: String
        get() = p.getString("jpegSize", "")!!
        set(v) = p.edit().putString("jpegSize", v).apply()

    var zoom: Float
        get() = p.getFloat("zoom", 2.0f)
        set(v) = p.edit().putFloat("zoom", v).apply()

    var burstSize: Int
        get() = p.getInt("burstSize", 8)
        set(v) = p.edit().putInt("burstSize", v).apply()

    /** Manual exposure on/off. Off = auto-exposure, highest fps range, AE locked for the burst. */
    var manualExposure: Boolean
        get() = p.getBoolean("manualExposure", true)
        set(v) = p.edit().putBoolean("manualExposure", v).apply()

    /** Shutter as the denominator: 1000 means 1/1000 s. */
    var shutterDenom: Int
        get() = p.getInt("shutterDenom", 1000)
        set(v) = p.edit().putInt("shutterDenom", v).apply()

    var isoCap: Int
        get() = p.getInt("isoCap", 3200)
        set(v) = p.edit().putInt("isoCap", v).apply()

    /** Focus: "lock" = AF-trigger lock where continuous AF is; "freeze" = AF off at preview's reported distance
     *  (unreliable on the X31); "fixed" = AF off at fixedFocusDpt. */
    var focusMode: String
        get() = p.getString("focusMode2", "lock")!!
        set(v) = p.edit().putString("focusMode2", v).apply()

    /** Diopters (1/m). 0 = infinity, 0.33 ≈ hyperfocal (3 m). Uncalibrated on this phone: approximate. */
    var fixedFocusDpt: Float
        get() = p.getFloat("fixedFocusDpt", 0.2f)
        set(v) = p.edit().putFloat("fixedFocusDpt", v).apply()

    var jpegQuality: Int
        get() = p.getInt("jpegQuality", 95)
        set(v) = p.edit().putInt("jpegQuality", v).apply()

    var cooldownS: Float
        get() = p.getFloat("cooldownS", 3f)
        set(v) = p.edit().putFloat("cooldownS", v).apply()

    var repeatS: Float
        get() = p.getFloat("repeatS", 5f)
        set(v) = p.edit().putFloat("repeatS", v).apply()

    // ---- sync (Phase 2). Host addresses are set on the phone, never in source. ----

    /** server on the home LAN, e.g. <lan-address> */
    var lanHost: String
        get() = p.getString("lanHost", "")!!
        set(v) = p.edit().putString("lanHost", v.trim()).apply()

    /** server as reached over WireGuard. Empty = same as lanHost (if the WG server routes the LAN). */
    var wgHost: String
        get() = p.getString("wgHost", "")!!
        set(v) = p.edit().putString("wgHost", v.trim()).apply()

    var sshPort: Int
        get() = p.getInt("sshPort", 22)
        set(v) = p.edit().putInt("sshPort", v).apply()

    var sshUser: String
        get() = p.getString("sshUser", "platecam")!!
        set(v) = p.edit().putString("sshUser", v.trim()).apply()

    var homeSsid: String
        get() = p.getString("homeSsid", "")!!
        set(v) = p.edit().putString("homeSsid", v.trim()).apply()

    /** Path inside the sftp chroot. */
    var remoteDir: String
        get() = p.getString("remoteDir", "/incoming")!!
        set(v) = p.edit().putString("remoteDir", v.trim()).apply()

    var syncEnabled: Boolean
        get() = p.getBoolean("syncEnabled", true)
        set(v) = p.edit().putBoolean("syncEnabled", v).apply()

    var deleteAfterUpload: Boolean
        get() = p.getBoolean("deleteAfterUpload", true)
        set(v) = p.edit().putBoolean("deleteAfterUpload", v).apply()

    /** Pinned server host key (trust on first use): "type base64", plus its SHA256 fingerprint. */
    var pinnedHostKey: String
        get() = p.getString("pinnedHostKey", "")!!
        set(v) = p.edit().putString("pinnedHostKey", v).apply()

    fun snapshot(): Map<String, Any> = mapOf(
        "cameraId" to cameraId, "jpegSize" to jpegSize, "zoom" to zoom, "burstSize" to burstSize,
        "manualExposure" to manualExposure, "shutterDenom" to shutterDenom, "isoCap" to isoCap,
        "focusMode" to focusMode, "fixedFocusDpt" to fixedFocusDpt, "jpegQuality" to jpegQuality,
        "cooldownS" to cooldownS,
    )
}
