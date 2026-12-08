package local.bikeflock

import android.app.Activity
import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Bundle
import android.text.InputType
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast

/** Plain form for the capture settings. Sync and radar settings get added in later phases. */
class SettingsActivity : Activity() {

    private lateinit var s: Settings
    private val saves = mutableListOf<() -> Unit>()

    // Ids include the cameras Android doesn't list (2 = IR mono, 3 = macro on the X31 Pro).
    private val cameras = listOf(
        "0" to "0: main (IMX682, colour)",
        "2" to "2: night vision (IR, mono)",
        "3" to "3: macro (fixed focus)",
        "1" to "1: front",
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        s = Settings(this)
        val form = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(32, 32, 32, 32) }

        fun label(t: String) = form.addView(TextView(this).apply { text = t; setPadding(0, 24, 0, 0) })
        fun num(t: String, get: () -> String, decimal: Boolean, set: (String) -> Unit) {
            label(t)
            val e = EditText(this).apply {
                setText(get())
                inputType = InputType.TYPE_CLASS_NUMBER or (if (decimal) InputType.TYPE_NUMBER_FLAG_DECIMAL else 0)
            }
            form.addView(e)
            saves += { e.text.toString().trim().takeIf { it.isNotEmpty() }?.let(set) }
        }
        fun spinner(t: String, items: List<Pair<String, String>>, current: String, set: (String) -> Unit): Spinner {
            label(t)
            val sp = Spinner(this).apply {
                adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, items.map { it.second })
                setSelection(items.indexOfFirst { it.first == current }.coerceAtLeast(0))
            }
            form.addView(sp)
            saves += { set(items[sp.selectedItemPosition].first) }
            return sp
        }

        spinner("Camera", cameras, s.cameraId) { v ->
            if (v != s.cameraId) s.jpegSize = ""   // sizes differ per camera
            s.cameraId = v
        }
        spinner("JPEG size (sizes for the camera currently saved)", jpegSizes(s.cameraId), s.jpegSize) { s.jpegSize = it }
        num("Zoom ratio (1.0–4.0; 2.0 = in-sensor crop on cam 0)", { s.zoom.toString() }, true) { s.zoom = it.toFloat().coerceIn(1f, 4f) }
        num("Burst size (frames)", { s.burstSize.toString() }, false) { s.burstSize = it.toInt().coerceIn(1, 30) }

        label("Exposure")
        val manual = CheckBox(this).apply { text = "Manual exposure (fixed shutter, ISO from metering)"; isChecked = s.manualExposure }
        form.addView(manual)
        saves += { s.manualExposure = manual.isChecked }
        num("Shutter 1/x s (x = 1000 → 1/1000 s)", { s.shutterDenom.toString() }, false) { s.shutterDenom = it.toInt().coerceIn(1, 10000) }
        num("ISO cap", { s.isoCap.toString() }, false) { s.isoCap = it.toInt().coerceIn(100, 16000) }

        spinner("Focus during burst", listOf(
            "lock" to "AF lock (recommended)",
            "fixed" to "fixed value (below; see focus sweep)",
            "freeze" to "AF off at reported distance (broken here)",
        ), s.focusMode) { s.focusMode = it }
        num("Fixed focus value (nominally diopters, but uncalibrated on this phone)", { s.fixedFocusDpt.toString() }, true) { s.fixedFocusDpt = it.toFloat().coerceIn(0f, 20f) }

        num("JPEG quality (50–100)", { s.jpegQuality.toString() }, false) { s.jpegQuality = it.toInt().coerceIn(50, 100) }
        num("Cooldown between bursts, s", { s.cooldownS.toString() }, true) { s.cooldownS = it.toFloat().coerceIn(0f, 120f) }
        num("Repeat interval, s (walk-by testing)", { s.repeatS.toString() }, true) { s.repeatS = it.toFloat().coerceIn(1f, 3600f) }

        fun text(t: String, get: () -> String, set: (String) -> Unit) {
            label(t)
            val e = EditText(this).apply { setText(get()); inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI }
            form.addView(e)
            saves += { set(e.text.toString()) }
        }

        form.addView(TextView(this).apply { text = "\n── Sync to server ──"; textSize = 18f })
        val syncOn = CheckBox(this).apply { text = "Sync enabled"; isChecked = s.syncEnabled }
        form.addView(syncOn); saves += { s.syncEnabled = syncOn.isChecked }
        val del = CheckBox(this).apply { text = "Delete from phone after verified upload"; isChecked = s.deleteAfterUpload }
        form.addView(del); saves += { s.deleteAfterUpload = del.isChecked }
        text("Home Wi-Fi SSID", { s.homeSsid }) { s.homeSsid = it }
        text("Server LAN address", { s.lanHost }) { s.lanHost = it }
        text("Server WireGuard address (empty = same as LAN)", { s.wgHost }) { s.wgHost = it }
        num("SSH port", { s.sshPort.toString() }, false) { s.sshPort = it.toInt().coerceIn(1, 65535) }
        text("SSH user", { s.sshUser }) { s.sshUser = it }
        text("Remote folder (inside the chroot)", { s.remoteDir }) { s.remoteDir = it }

        val keyInfo = TextView(this).apply { setTextIsSelectable(true); setPadding(0, 24, 0, 0) }
        form.addView(keyInfo)
        Thread {
            val line = try { SshKeys.publicKeyLine(this) + "\nfingerprint " + SshKeys.publicKeyFingerprint(this) } catch (e: Exception) { "key error: $e" }
            runOnUiThread {
                keyInfo.text = "This phone's public key (also at files/platecam.pub):\n$line\n\n" +
                    "Pinned server host key: ${s.pinnedHostKey.ifEmpty { "none yet (pinned on first connect)" }}"
            }
        }.start()
        val keyButtons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        keyButtons.addView(Button(this).apply {
            text = "Share public key"
            setOnClickListener {
                val send = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                    type = "text/plain"; putExtra(android.content.Intent.EXTRA_TEXT, SshKeys.publicKeyLine(context))
                }
                startActivity(android.content.Intent.createChooser(send, "Public key"))
            }
        })
        keyButtons.addView(Button(this).apply {
            text = "Forget host key"
            setOnClickListener {
                android.app.AlertDialog.Builder(context)
                    .setMessage("Forget the pinned server host key? The next connection will trust whatever key it sees.")
                    .setPositiveButton("Forget") { _, _ -> s.pinnedHostKey = ""; recreate() }
                    .setNegativeButton("Cancel", null).show()
            }
        })
        form.addView(keyButtons)
        form.addView(TextView(this).apply { text = "\nRadar trigger rules arrive with Phase 3." })
        form.addView(Button(this).apply {
            text = "Save"
            setOnClickListener { save(); finish() }
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        setContentView(ScrollView(this).apply { fitsSystemWindows = true; addView(form) })
    }

    private fun save() {
        try {
            saves.forEach { it() }
            Toast.makeText(this, "saved", Toast.LENGTH_SHORT).show()
        } catch (e: Exception) {
            Toast.makeText(this, "bad value: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun jpegSizes(id: String): List<Pair<String, String>> {
        val list = mutableListOf("" to "largest")
        try {
            val c = (getSystemService(Context.CAMERA_SERVICE) as CameraManager).getCameraCharacteristics(id)
            val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
            val sizes = ((map.getHighResolutionOutputSizes(ImageFormat.JPEG) ?: emptyArray()) +
                (map.getOutputSizes(ImageFormat.JPEG) ?: emptyArray())).distinct()
                .sortedByDescending { it.width.toLong() * it.height }.take(12)
            for (sz in sizes) {
                val fps = 1e9 / map.getOutputMinFrameDuration(ImageFormat.JPEG, sz)
                list += "${sz.width}x${sz.height}" to "%dx%d (%.1f MP, %.0f fps)".format(sz.width, sz.height, sz.width * sz.height / 1e6, fps)
            }
        } catch (_: Exception) {}
        return list
    }
}
