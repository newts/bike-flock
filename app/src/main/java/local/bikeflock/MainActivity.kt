package local.bikeflock

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.location.Location
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.OrientationEventListener
import android.view.TextureView
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

/** Main capture screen: preview, slide-to-fire, status. */
class MainActivity : Activity(), CameraController.Listener {

    private lateinit var settings: Settings
    private lateinit var camera: CameraController
    private lateinit var location: LocationTracker
    private lateinit var orientation: OrientationEventListener

    private lateinit var preview: TextureView
    private lateinit var cameraText: TextView
    private lateinit var gpsText: TextView
    private lateinit var storageText: TextView
    private lateinit var lastText: TextView
    private lateinit var otherText: TextView
    private lateinit var syncText: TextView
    private lateinit var slider: SlideToFire
    private lateinit var repeatSwitch: Switch

    private val main = Handler(Looper.getMainLooper())
    private var resumed = false

    private val repeatTick = object : Runnable {
        override fun run() {
            if (!repeatSwitch.isChecked || !resumed) return
            fire("repeat")
            main.postDelayed(this, (settings.repeatS * 1000).toLong().coerceAtLeast(1000))
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        settings = Settings(this)
        camera = CameraController(this, settings, this)
        location = LocationTracker(this) { updateGps(it) }
        orientation = object : OrientationEventListener(this) {
            override fun onOrientationChanged(deg: Int) {
                if (deg != ORIENTATION_UNKNOWN) camera.deviceOrientation = deg
            }
        }
        buildUi()
    }

    private fun mono(size: Float = 12f) = TextView(this).apply {
        typeface = Typeface.MONOSPACE; textSize = size; setTextColor(Color.rgb(220, 220, 220))
        setPadding(24, 6, 24, 6)
    }

    private fun buildUi() {
        preview = TextureView(this)
        cameraText = mono()
        gpsText = mono()
        storageText = mono()
        lastText = mono()
        syncText = mono()
        otherText = mono().apply { setTextColor(Color.GRAY); text = "radar: not yet (Phase 3)" }
        slider = SlideToFire(this).apply { onFire = { fire("slider") } }
        repeatSwitch = Switch(this).apply {
            setTextColor(Color.LTGRAY)
            setOnCheckedChangeListener { _, on ->
                text = "repeat every ${settings.repeatS.toInt()} s"
                main.removeCallbacks(repeatTick)
                if (on) main.post(repeatTick)
            }
        }

        val previewBox = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            addView(preview, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT, Gravity.CENTER))
        }
        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(16, 0, 16, 0)
            addView(repeatSwitch, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(Button(context).apply {
                text = "Sync"
                setOnClickListener { syncText.text = "sync: starting…"; Thread { Syncer.syncNow(context, "button") }.start() }
            })
            addView(Button(context).apply {
                text = "Settings"
                setOnClickListener { startActivity(Intent(context, SettingsActivity::class.java)) }
            })
            addView(Button(context).apply {
                text = "Probe"
                setOnClickListener { startActivity(Intent(context, ProbeActivity::class.java)) }
            })
        }
        val info = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(cameraText); addView(gpsText); addView(storageText); addView(lastText); addView(syncText); addView(otherText)
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            fitsSystemWindows = true
            setBackgroundColor(Color.rgb(18, 18, 20))
            addView(previewBox, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1.25f))
            addView(ScrollView(context).apply { addView(info) }, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
            addView(slider, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { setMargins(32, 12, 32, 12) })
            addView(buttons, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        }
        setContentView(root)

        preview.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) { maybeOpen() }
            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) { fitPreview() }
            override fun onSurfaceTextureDestroyed(st: SurfaceTexture) = true
            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
        }
    }

    /** Keep the preview at the stream's aspect ratio (portrait: sensor is rotated 90°). */
    private fun fitPreview() {
        val ps = camera.previewSize
        if (ps.width == 0) return
        val box = preview.parent as FrameLayout
        val bw = box.width; val bh = box.height
        if (bw == 0 || bh == 0) return
        val aspect = ps.height.toFloat() / ps.width   // portrait width/height
        val (w, h) = if (bw / aspect <= bh) bw to (bw / aspect).toInt() else (bh * aspect).toInt() to bh
        preview.layoutParams = FrameLayout.LayoutParams(w, h, Gravity.CENTER)
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        // The phone's DuraSpeed/background saver force-stops the app when idle, which cancels WorkManager
        // jobs; opening the app is then the only reliable trigger, so always try a sync here.
        SyncWorker.kick(this, "app opened")
        repeatSwitch.text = "repeat every ${settings.repeatS.toInt()} s"
        val need = listOf(Manifest.permission.CAMERA, Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION)
            .filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (need.isNotEmpty()) {
            requestPermissions(need.toTypedArray(), 1)
            return
        }
        location.start()
        orientation.enable()
        updateGps(location.last)
        updateStorage()
        Syncer.onStatus = { runOnUiThread { showSync(it); updateStorage() } }
        NetState.onChange = { runOnUiThread { showSync(Syncer.status) } }
        showSync(Syncer.status)
        maybeOpen()
        if (repeatSwitch.isChecked) { main.removeCallbacks(repeatTick); main.postDelayed(repeatTick, 1000) }
    }

    override fun onPause() {
        super.onPause()
        Syncer.onStatus = null; NetState.onChange = null
        resumed = false
        main.removeCallbacks(repeatTick)
        camera.close()
        location.stop()
        orientation.disable()
    }

    override fun onDestroy() {
        super.onDestroy()
        camera.shutdown()
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, perms, results)
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            cameraText.text = "Camera permission is required."
            return
        }
        if (resumed) onResume()
    }

    private fun maybeOpen() {
        if (!resumed || !preview.isAvailable) return
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return
        cameraText.text = "opening camera ${settings.cameraId}…"
        camera.open(preview.surfaceTexture!!)
        main.postDelayed({ fitPreview() }, 300)
    }

    private fun fire(trigger: String) {
        val why = camera.fireBurst(trigger, location.last)
        if (why != null) {
            lastText.text = "not fired ($trigger): $why"
        }
    }

    // ---- CameraController.Listener ----

    override fun onCameraStatus(text: String) { cameraText.text = text; fitPreview() }

    override fun onBurstStarted(trigger: String) {
        lastText.text = "capturing burst ($trigger)…"
        slider.isEnabled = false
    }

    override fun onBurstSaved(info: BurstWriter.Saved) {
        slider.isEnabled = true
        val fps = if (info.spanMs > 0) (info.frames - 1) * 1000.0 / info.spanMs else 0.0
        lastText.text = "last: ${info.dir.name}\n  ${info.frames} frames in %.0f ms (%.1f fps), %.1f MB\n  %s ISO %s%s".format(
            info.spanMs, fps, info.bytes / 1e6,
            info.exposureNs?.let { CameraController.shutter(it) } ?: "?", info.iso?.toString() ?: "?",
            info.problems?.let { "\n  ⚠ $it" } ?: "")
        updateStorage()
        SyncWorker.kick(this, "new burst")
    }

    override fun onCameraError(text: String) {
        slider.isEnabled = true
        lastText.text = "camera: $text"
        Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
    }

    private fun showSync(st: Syncer.Status) {
        val t = if (st.time > 0) java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date(st.time)) else "--"
        syncText.text = "net: ${NetState.describe()}\n" +
            "sync $t ${if (Syncer.running) "…" else if (st.ok) "✓" else "✗"} ${st.message}" +
            (st.path?.let { "\n  via $it" } ?: "")
    }

    private fun updateGps(l: Location?) {
        gpsText.text = when {
            !location.gpsEnabled() -> "GPS: location is switched off"
            l == null -> "GPS: waiting for fix…"
            else -> "GPS: %.5f, %.5f ±%.0f m  %.0f km/h  (%s, %d s old)".format(
                l.latitude, l.longitude, l.accuracy, if (l.hasSpeed()) l.speed * 3.6 else 0.0,
                l.provider, LocationTracker.ageMs(l) / 1000)
        }
    }

    private fun updateStorage() {
        Thread {
            val (n, b) = BurstWriter.usage(this)
            runOnUiThread { storageText.text = "stored: $n bursts, %.1f MB".format(b / 1e6) }
        }.start()
    }
}
