package local.bikeflock

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.location.Location
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.Surface
import org.json.JSONObject
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Owns the camera: a preview stream (auto exposure, continuous AF, used for framing and metering)
 * plus a JPEG ImageReader that only burst requests target.
 */
class CameraController(
    private val context: Context,
    private val settings: Settings,
    private val listener: Listener,
) {
    interface Listener {
        fun onCameraStatus(text: String)
        fun onBurstStarted(trigger: String)
        fun onBurstSaved(info: BurstWriter.Saved)
        fun onCameraError(text: String)
    }

    /** What the preview's auto-exposure / AF is currently doing. Read on trigger to set up the burst. */
    data class Metering(val exposureNs: Long, val iso: Int, val focusDpt: Float, val afState: Int?)

    class Frame(val result: TotalCaptureResult?, var jpeg: ByteArray? = null)

    private val mgr = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val thread = HandlerThread("camera").apply { start() }
    private val handler = Handler(thread.looper)
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()

    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var previewSurface: Surface? = null
    lateinit var chars: CameraCharacteristics; private set
    var cameraId: String = ""; private set
    var jpegSize: Size = Size(0, 0); private set
    var previewSize: Size = Size(0, 0); private set

    @Volatile var metering: Metering? = null; private set
    @Volatile var deviceOrientation: Int = 0   // degrees, from OrientationEventListener
    @Volatile var busy = false; private set
    @Volatile var lastBurstEndMs = 0L; private set
    private var lastStatusMs = 0L

    // ---- open / close ----

    fun choosePreviewSize(id: String): Size {
        val c = mgr.getCameraCharacteristics(id)
        val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
        val js = chooseJpegSize(c)
        val aspect = js.width.toFloat() / js.height
        val opts = map.getOutputSizes(SurfaceTexture::class.java)
        return opts.filter { abs(it.width.toFloat() / it.height - aspect) < 0.02f && it.width <= 1920 }
            .maxByOrNull { it.width * it.height }
            ?: opts.filter { it.width <= 1920 }.maxBy { it.width * it.height }
    }

    fun chooseJpegSize(c: CameraCharacteristics): Size {
        val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
        val all = ((map.getHighResolutionOutputSizes(ImageFormat.JPEG) ?: emptyArray()) +
            (map.getOutputSizes(ImageFormat.JPEG) ?: emptyArray())).distinct()
        val want = settings.jpegSize
        all.firstOrNull { "${it.width}x${it.height}" == want }?.let { return it }
        return all.maxBy { it.width.toLong() * it.height }
    }

    @SuppressLint("MissingPermission")
    fun open(texture: SurfaceTexture) {
        handler.post {
            try {
                closeInternal()
                cameraId = settings.cameraId
                chars = mgr.getCameraCharacteristics(cameraId)
                jpegSize = chooseJpegSize(chars)
                previewSize = choosePreviewSize(cameraId)
                texture.setDefaultBufferSize(previewSize.width, previewSize.height)
                previewSurface = Surface(texture)
                // One buffer per burst frame (+2): with only 6 the HAL stalled after ~4 frames.
                val buffers = (settings.burstSize + 2).coerceIn(4, 32)
                reader = ImageReader.newInstance(jpegSize.width, jpegSize.height, ImageFormat.JPEG, buffers).apply {
                    setOnImageAvailableListener({ onJpeg(it) }, handler)
                }
                mgr.openCamera(cameraId, object : CameraDevice.StateCallback() {
                    override fun onOpened(d: CameraDevice) { device = d; createSession() }
                    override fun onDisconnected(d: CameraDevice) { d.close(); device = null; error("camera disconnected") }
                    override fun onError(d: CameraDevice, e: Int) { d.close(); device = null; error("camera error $e") }
                }, handler)
            } catch (e: Exception) {
                error("open failed: $e")
            }
        }
    }

    fun close() {
        handler.post { closeInternal() }
    }

    fun shutdown() {
        handler.post { closeInternal(); thread.quitSafely() }
        io.shutdown()
    }

    private fun closeInternal() {
        try { session?.close() } catch (_: Exception) {}
        try { device?.close() } catch (_: Exception) {}
        try { reader?.close() } catch (_: Exception) {}
        try { previewSurface?.release() } catch (_: Exception) {}
        session = null; device = null; reader = null; previewSurface = null
        busy = false; pending = null
    }

    private fun createSession() {
        val d = device ?: return
        @Suppress("DEPRECATION")
        d.createCaptureSession(listOf(previewSurface!!, reader!!.surface), object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(s: CameraCaptureSession) { session = s; startPreview() }
            override fun onConfigureFailed(s: CameraCaptureSession) { error("session config failed for ${jpegSize.width}x${jpegSize.height}") }
        }, handler)
    }

    private fun fastestFpsRange(): Range<Int>? =
        chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            ?.maxWithOrNull(compareBy<Range<Int>> { it.upper }.thenBy { it.lower })

    private var previewRequest: CaptureRequest? = null

    /** One-off capture on the preview stream with an AF trigger (START = lock, CANCEL = resume continuous). */
    private fun sendAfTrigger(trigger: Int) {
        val d = device ?: return; val s = session ?: return; val base = previewRequest ?: return
        try {
            val b = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            for (k in base.keys) @Suppress("UNCHECKED_CAST") b.set(k as CaptureRequest.Key<Any>, base.get(k))
            b.addTarget(previewSurface!!)
            b.set(CaptureRequest.CONTROL_AF_TRIGGER, trigger)
            s.capture(b.build(), null, handler)
        } catch (e: Exception) { Log.w(TAG, "AF trigger failed: $e") }
    }

    private fun startPreview() {
        val d = device ?: return
        val s = session ?: return
        val rq = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
            addTarget(previewSurface!!)
            if (Build.VERSION.SDK_INT >= 30) set(CaptureRequest.CONTROL_ZOOM_RATIO, settings.zoom)
            set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            fastestFpsRange()?.let { set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }
        }.build()
        previewRequest = rq
        s.setRepeatingRequest(rq, object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(cs: CameraCaptureSession, r: CaptureRequest, res: TotalCaptureResult) {
                val exp = res.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: return
                val iso = res.get(CaptureResult.SENSOR_SENSITIVITY) ?: return
                val fd = res.get(CaptureResult.LENS_FOCUS_DISTANCE) ?: 0f
                val m = Metering(exp, iso, fd, res.get(CaptureResult.CONTROL_AF_STATE))
                metering = m
                val now = SystemClock.uptimeMillis()
                if (now - lastStatusMs > 500) {
                    lastStatusMs = now
                    val plan = planExposure(m)
                    status("cam $cameraId ${jpegSize.width}x${jpegSize.height} zoom ${settings.zoom}x\n" +
                        "preview AE: ${shutter(exp)} ISO $iso  focus %.2f dpt (%s)\n".format(fd, distStr(fd)) +
                        "burst will use: ${shutter(plan.first)} ISO ${plan.second}" +
                        if (plan.third) "  (ISO capped: darker)" else "")
                }
            }
        }, handler)
    }

    // ---- exposure planning ----

    /** (exposureNs, iso, capped?) for the burst, given current preview metering. */
    fun planExposure(m: Metering): Triple<Long, Int, Boolean> {
        if (!settings.manualExposure) return Triple(m.exposureNs, m.iso, false)
        val expRange = chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)!!
        val isoRange = chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)!!
        val t = (1_000_000_000L / settings.shutterDenom).coerceIn(expRange.lower, expRange.upper)
        val wanted = (m.iso.toDouble() * m.exposureNs / t).roundToInt()
        val cap = minOf(settings.isoCap, isoRange.upper)
        val iso = wanted.coerceIn(isoRange.lower, cap)
        return Triple(t, iso, wanted > cap)
    }

    private fun jpegOrientation(): Int {
        val sensor = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
        val front = chars.get(CameraCharacteristics.LENS_FACING) == CameraMetadata.LENS_FACING_FRONT
        val dev = ((deviceOrientation + 45) / 90 * 90) % 360
        return if (front) (sensor - dev + 360) % 360 else (sensor + dev) % 360
    }

    // ---- burst ----

    private class Pending(
        val trigger: String, val n: Int, val wallMs: Long, val elapsedNs: Long,
        val location: Location?, val extra: JSONObject?, val metering: Metering?,
        val plan: Triple<Long, Int, Boolean>?, val focusDpt: Float?, val orientation: Int,
    ) {
        val frames = linkedMapOf<Long, Frame>()      // by sensor timestamp
        val orphanJpegs = linkedMapOf<Long, ByteArray>()
        var failures = 0
        var completed = 0
        var done = false
    }
    private var pending: Pending? = null

    /** Returns null if a burst was started, otherwise the reason it wasn't. */
    fun fireBurst(trigger: String, location: Location?, extra: JSONObject? = null): String? {
        if (busy) return "busy"
        val cool = (settings.cooldownS * 1000).toLong() - (SystemClock.elapsedRealtime() - lastBurstEndMs)
        if (lastBurstEndMs > 0 && cool > 0) return "cooldown %.1f s".format(cool / 1000.0)
        if (session == null) return "camera not ready"
        busy = true
        handler.post { startBurst(trigger, location, extra) }
        return null
    }

    private fun startBurst(trigger: String, location: Location?, extra: JSONObject?) {
        val d = device; val s = session; val r = reader
        if (d == null || s == null || r == null) { busy = false; return }
        val m = metering
        val plan = m?.let { planExposure(it) }
        // "lock" (default): AF trigger locks the lens where continuous AF has it; no distance numbers involved.
        // "freeze": AF off at the distance preview AF reports. Broken on this phone: the reported values
        //           aren't real diopters (~4 for subjects 3-10 m) and the lens lands out of focus.
        // "fixed": AF off at settings.fixedFocusDpt (needs a calibrated value; see focus sweep).
        val focus = when (settings.focusMode) {
            "fixed" -> settings.fixedFocusDpt
            "freeze" -> m?.focusDpt
            else -> null
        }
        val afLock = focus == null
        if (afLock) sendAfTrigger(CaptureRequest.CONTROL_AF_TRIGGER_START)
        val n = settings.burstSize.coerceIn(1, 30)
        val p = Pending(trigger, n, System.currentTimeMillis(), SystemClock.elapsedRealtimeNanos(),
            location, extra, m, plan, focus, jpegOrientation())
        pending = p
        main.post { listener.onBurstStarted(trigger) }

        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
        val minFrame = try { map.getOutputMinFrameDuration(ImageFormat.JPEG, jpegSize) } catch (_: Exception) { 0L }

        val requests = (0 until n).map {
            d.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(r.surface)
                if (Build.VERSION.SDK_INT >= 30) set(CaptureRequest.CONTROL_ZOOM_RATIO, settings.zoom)
                set(CaptureRequest.CONTROL_AWB_LOCK, true)
                if (settings.manualExposure && plan != null) {
                    set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                    set(CaptureRequest.SENSOR_EXPOSURE_TIME, plan.first)
                    set(CaptureRequest.SENSOR_SENSITIVITY, plan.second)
                    set(CaptureRequest.SENSOR_FRAME_DURATION, maxOf(minFrame, plan.first))
                } else {
                    set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                    set(CaptureRequest.CONTROL_AE_LOCK, true)
                    fastestFpsRange()?.let { set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }
                }
                if (focus != null) {
                    set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                    set(CaptureRequest.LENS_FOCUS_DISTANCE, focus)
                } else {
                    // Same mode as preview, no trigger: AF stays in the locked state set above.
                    set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                }
                // FAST processing keeps the frame rate up; the HQ path can halve it.
                set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_FAST)
                set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_FAST)
                set(CaptureRequest.JPEG_QUALITY, settings.jpegQuality.coerceIn(50, 100).toByte())
                set(CaptureRequest.JPEG_ORIENTATION, p.orientation)
            }.build()
        }
        try {
            s.captureBurst(requests, object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(cs: CameraCaptureSession, rq: CaptureRequest, res: TotalCaptureResult) {
                    val ts = res.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
                    val f = Frame(res)
                    p.orphanJpegs.remove(ts)?.let { f.jpeg = it }
                    p.frames[ts] = f
                    p.completed++
                    checkDone(p)
                }
                override fun onCaptureFailed(cs: CameraCaptureSession, rq: CaptureRequest, fail: CaptureFailure) {
                    p.failures++
                    checkDone(p)
                }
            }, handler)
            handler.postDelayed({ finishBurst(p, timedOut = true) }, 4000L + n * 500L)
        } catch (e: Exception) {
            busy = false; pending = null
            error("burst failed: $e")
        }
    }

    private fun onJpeg(r: ImageReader) {
        val img = r.acquireNextImage() ?: return
        val bytes: ByteArray
        val ts: Long
        img.use {
            val buf = it.planes[0].buffer
            bytes = ByteArray(buf.remaining()).also { b -> buf.get(b) }
            ts = it.timestamp
        }
        val p = pending ?: return
        val f = p.frames[ts]
        if (f != null) f.jpeg = bytes else p.orphanJpegs[ts] = bytes
        checkDone(p)
    }

    private fun checkDone(p: Pending) {
        if (p.done) return
        if (p.completed + p.failures < p.n) return
        if (p.frames.values.any { it.jpeg == null } && p.orphanJpegs.isEmpty()) return
        finishBurst(p, timedOut = false)
    }

    private fun finishBurst(p: Pending, timedOut: Boolean) {
        if (p.done) return
        p.done = true
        if (pending === p) pending = null
        lastBurstEndMs = SystemClock.elapsedRealtime()
        busy = false
        if (p.focusDpt == null) sendAfTrigger(CaptureRequest.CONTROL_AF_TRIGGER_CANCEL)
        // JPEGs whose result never arrived still get saved, without per-frame metadata.
        for ((ts, j) in p.orphanJpegs) p.frames[ts] = Frame(null, j)
        val frames = p.frames.toSortedMap().values.toList()
        val job = BurstWriter.Job(
            trigger = p.trigger, wallMs = p.wallMs, elapsedNs = p.elapsedNs, location = p.location,
            extra = p.extra, cameraId = cameraId, jpegSize = jpegSize, zoom = settings.zoom,
            settings = settings.snapshot(), metering = p.metering, plannedExposureNs = p.plan?.first,
            plannedIso = p.plan?.second, isoCapped = p.plan?.third ?: false, focusDpt = p.focusDpt,
            orientation = p.orientation, requested = p.n, failures = p.failures, timedOut = timedOut,
            frames = frames, timestampSource = chars.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE),
        )
        io.execute {
            try {
                val saved = BurstWriter.write(context, job)
                main.post { listener.onBurstSaved(saved) }
            } catch (e: Exception) {
                Log.e(TAG, "write failed", e)
                error("saving burst failed: $e")
            }
        }
    }

    private fun status(s: String) = main.post { listener.onCameraStatus(s) }
    private fun error(s: String) { Log.e(TAG, s); main.post { listener.onCameraError(s) } }

    companion object {
        const val TAG = "bikeflock"
        fun shutter(ns: Long): String =
            if (ns >= 500_000_000L) "%.1f s".format(ns / 1e9) else "1/%d s".format((1e9 / ns).roundToInt())
        fun distStr(dpt: Float): String = if (dpt <= 0.01f) "∞" else "%.1f m".format(1f / dpt)
    }
}
