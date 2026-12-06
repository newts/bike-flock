package local.bikeflock

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Size
import android.view.Surface
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Opens each camera (including unlisted ids), runs a short auto-exposure preview into a
 * dummy surface, then takes one JPEG at the largest size. Answers "can apps open it?"
 * and "what does it actually see?".
 */
object TestShots {

    data class Shot(val cameraId: String, val zoom: Float, val label: String)

    val SHOTS = listOf(
        Shot("0", 1f, "cam0-main-1x"),
        Shot("0", 2f, "cam0-main-2x"),
        Shot("2", 1f, "cam2-hidden-1x"),
        Shot("2", 2f, "cam2-hidden-2x"),
        Shot("3", 1f, "cam3-hidden"),
        Shot("1", 1f, "cam1-front"),
    )

    fun runAll(context: Context, log: (String) -> Unit) {
        val dir = File(context.getExternalFilesDir(null), "testshots").apply { mkdirs() }
        val thread = HandlerThread("testshots").apply { start() }
        val handler = Handler(thread.looper)
        val summary = StringBuilder()
        try {
            for (s in SHOTS) {
                val line = try { shoot(context, s, dir, handler) } catch (e: Throwable) { "${s.label}: FAILED: $e" }
                log(line)
                summary.appendLine(line)
                Thread.sleep(500)   // let the HAL settle between cameras
            }
        } finally {
            thread.quitSafely()
        }
        File(dir, "testshots.txt").writeText(summary.toString())
        log("saved in ${dir.absolutePath}")
    }

    @SuppressLint("MissingPermission")
    private fun shoot(context: Context, s: Shot, dir: File, handler: Handler): String {
        val mgr = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val chars = mgr.getCameraCharacteristics(s.cameraId)
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
        val candidates = ((map.getHighResolutionOutputSizes(ImageFormat.JPEG) ?: emptyArray()) +
            (map.getOutputSizes(ImageFormat.JPEG) ?: emptyArray()))
            .sortedByDescending { it.width.toLong() * it.height }

        // 1. open
        val devRef = AtomicReference<CameraDevice?>()
        val errRef = AtomicReference<String?>()
        val opened = CountDownLatch(1)
        mgr.openCamera(s.cameraId, object : CameraDevice.StateCallback() {
            override fun onOpened(d: CameraDevice) { devRef.set(d); opened.countDown() }
            override fun onDisconnected(d: CameraDevice) { errRef.set("disconnected"); d.close(); opened.countDown() }
            override fun onError(d: CameraDevice, e: Int) { errRef.set("open error $e"); d.close(); opened.countDown() }
        }, handler)
        if (!opened.await(5, TimeUnit.SECONDS)) return "${s.label}: open timed out"
        val dev = devRef.get() ?: return "${s.label}: ${errRef.get()}"

        try {
            // 2. session: dummy preview + JPEG. Fall back to smaller JPEG sizes if refused.
            val tex = SurfaceTexture(0).apply { setDefaultBufferSize(1280, 960) }
            val preview = Surface(tex)
            var session: CameraCaptureSession? = null
            var reader: ImageReader? = null
            var size: Size? = null
            for (cand in candidates.take(4)) {
                val r = ImageReader.newInstance(cand.width, cand.height, ImageFormat.JPEG, 2)
                val ref = AtomicReference<CameraCaptureSession?>()
                val done = CountDownLatch(1)
                @Suppress("DEPRECATION")
                dev.createCaptureSession(listOf(preview, r.surface), object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(cs: CameraCaptureSession) { ref.set(cs); done.countDown() }
                    override fun onConfigureFailed(cs: CameraCaptureSession) { done.countDown() }
                }, handler)
                done.await(5, TimeUnit.SECONDS)
                if (ref.get() != null) { session = ref.get(); reader = r; size = cand; break }
                r.close()
            }
            if (session == null || reader == null || size == null) return "${s.label}: no session config worked"

            // 3. converge AE/AF for ~1.5 s
            val pv = dev.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(preview)
                if (Build.VERSION.SDK_INT >= 30) set(CaptureRequest.CONTROL_ZOOM_RATIO, s.zoom)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            }.build()
            session.setRepeatingRequest(pv, null, handler)
            Thread.sleep(1500)

            // 4. capture one JPEG
            val img = AtomicReference<ByteArray?>()
            val res = AtomicReference<TotalCaptureResult?>()
            val got = CountDownLatch(2)
            reader.setOnImageAvailableListener({ rd ->
                rd.acquireNextImage()?.use { im ->
                    val buf = im.planes[0].buffer
                    img.set(ByteArray(buf.remaining()).also { buf.get(it) })
                }
                got.countDown()
            }, handler)
            val still = dev.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(reader.surface)
                if (Build.VERSION.SDK_INT >= 30) set(CaptureRequest.CONTROL_ZOOM_RATIO, s.zoom)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                set(CaptureRequest.JPEG_QUALITY, 95.toByte())
            }.build()
            session.capture(still, object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(cs: CameraCaptureSession, rq: CaptureRequest, r: TotalCaptureResult) {
                    res.set(r); got.countDown()
                }
            }, handler)
            val ok = got.await(8, TimeUnit.SECONDS)
            try { session.stopRepeating(); session.close() } catch (_: Exception) {}
            reader.close()
            preview.release(); tex.release()
            if (!ok) return "${s.label}: capture timed out (${size.width}x${size.height})"

            val bytes = img.get() ?: return "${s.label}: no image"
            File(dir, "${s.label}.jpg").writeBytes(bytes)
            val r = res.get()!!
            val exp = r.get(CaptureResult.SENSOR_EXPOSURE_TIME)
            val iso = r.get(CaptureResult.SENSOR_SENSITIVITY)
            val fd = r.get(CaptureResult.LENS_FOCUS_DISTANCE)
            val zr = if (Build.VERSION.SDK_INT >= 30) r.get(CaptureResult.CONTROL_ZOOM_RATIO) else null
            val crop = r.get(CaptureResult.SCALER_CROP_REGION)
            return "${s.label}: OK ${size.width}x${size.height} ${bytes.size / 1024} KB  " +
                "exp=${exp?.let { "1/%.0f".format(1e9 / it) }} ISO=$iso focus=${fd}dpt zoom=$zr crop=$crop"
        } finally {
            dev.close()
        }
    }
}
