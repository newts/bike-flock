package local.bikeflock

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Color
import android.graphics.ImageFormat
import android.graphics.Rect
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
import android.view.Surface
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Focus calibration: with the camera/zoom from Settings, takes one shot with continuous AF (records the
 * distance AF *reports*), then one shot per manual LENS_FOCUS_DISTANCE value. Scores centre sharpness
 * of each, so we can see which manual value really focuses on a subject at a known distance.
 */
object FocusSweep {

    val VALUES = floatArrayOf(0f, 0.1f, 0.2f, 0.33f, 0.5f, 0.75f, 1f, 1.5f, 2f, 3f, 4f, 5f, 6f, 8f, 10f)

    @SuppressLint("MissingPermission")
    fun run(context: Context, log: (String) -> Unit) {
        val s = Settings(context)
        val mgr = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val id = s.cameraId
        val chars = mgr.getCameraCharacteristics(id)
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)!!
        // Mid-size JPEG: plenty for a centre crop, and fast.
        val size = map.getOutputSizes(ImageFormat.JPEG).filter { it.width <= 3264 }.maxBy { it.width * it.height }
        val dir = File(context.getExternalFilesDir(null), "focus-sweep").apply { deleteRecursively(); mkdirs() }
        val thread = HandlerThread("sweep").apply { start() }
        val h = Handler(thread.looper)
        val report = StringBuilder("focus sweep cam $id zoom ${s.zoom} ${size.width}x${size.height}\n")
        fun out(line: String) { report.appendLine(line); log(line) }

        val devRef = AtomicReference<CameraDevice?>()
        val opened = CountDownLatch(1)
        mgr.openCamera(id, object : CameraDevice.StateCallback() {
            override fun onOpened(d: CameraDevice) { devRef.set(d); opened.countDown() }
            override fun onDisconnected(d: CameraDevice) { d.close(); opened.countDown() }
            override fun onError(d: CameraDevice, e: Int) { d.close(); opened.countDown() }
        }, h)
        opened.await(5, TimeUnit.SECONDS)
        val dev = devRef.get() ?: run { out("could not open camera $id"); thread.quitSafely(); return }
        val tex = SurfaceTexture(0).apply { setDefaultBufferSize(1280, 960) }
        val preview = Surface(tex)
        val reader = ImageReader.newInstance(size.width, size.height, ImageFormat.JPEG, 3)
        try {
            val sesRef = AtomicReference<CameraCaptureSession?>()
            val conf = CountDownLatch(1)
            @Suppress("DEPRECATION")
            dev.createCaptureSession(listOf(preview, reader.surface), object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(cs: CameraCaptureSession) { sesRef.set(cs); conf.countDown() }
                override fun onConfigureFailed(cs: CameraCaptureSession) { conf.countDown() }
            }, h)
            conf.await(5, TimeUnit.SECONDS)
            val ses = sesRef.get() ?: run { out("session failed"); return }

            fun build(template: Int, focus: Float?, target: Surface) = dev.createCaptureRequest(template).apply {
                addTarget(target)
                if (Build.VERSION.SDK_INT >= 30) set(CaptureRequest.CONTROL_ZOOM_RATIO, s.zoom)
                if (focus == null) {
                    set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                } else {
                    set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                    set(CaptureRequest.LENS_FOCUS_DISTANCE, focus)
                }
            }.build()

            fun shot(name: String, focus: Float?): String {
                ses.setRepeatingRequest(build(CameraDevice.TEMPLATE_PREVIEW, focus, preview), null, h)
                Thread.sleep(if (focus == null) 2500 else 700)   // AF converge / lens settle
                val img = AtomicReference<ByteArray?>()
                val res = AtomicReference<TotalCaptureResult?>()
                val got = CountDownLatch(2)
                reader.setOnImageAvailableListener({ r ->
                    r.acquireNextImage()?.use { im ->
                        val b = im.planes[0].buffer; img.set(ByteArray(b.remaining()).also { b.get(it) })
                    }; got.countDown()
                }, h)
                ses.capture(build(CameraDevice.TEMPLATE_STILL_CAPTURE, focus, reader.surface),
                    object : CameraCaptureSession.CaptureCallback() {
                        override fun onCaptureCompleted(c: CameraCaptureSession, r: CaptureRequest, t: TotalCaptureResult) {
                            res.set(t); got.countDown()
                        }
                    }, h)
                if (!got.await(5, TimeUnit.SECONDS)) return "$name: timeout"
                val bytes = img.get()!!
                File(dir, "$name.jpg").writeBytes(bytes)
                val rep = res.get()?.get(CaptureResult.LENS_FOCUS_DISTANCE)
                return "%-8s reported %5.2f  sharpness %7.1f".format(name, rep ?: -1f, sharpness(bytes))
            }

            out(shot("af", null) + "   <- continuous AF")
            for (v in VALUES) out(shot("f%05.2f".format(v), v))
            ses.stopRepeating()
            out("highest sharpness = best manual value for whatever is in the centre of the frame")
        } catch (e: Exception) {
            out("sweep failed: $e")
        } finally {
            try { dev.close() } catch (_: Exception) {}
            reader.close(); preview.release(); tex.release()
            thread.quitSafely()
            File(dir, "sweep.txt").writeText(report.toString())
            log("saved in ${dir.absolutePath}")
        }
    }

    /** Mean squared Laplacian of the luminance of the central 1/4-width square. Higher = sharper. */
    private fun sharpness(jpeg: ByteArray): Double {
        @Suppress("DEPRECATION")
        val dec = BitmapRegionDecoder.newInstance(jpeg, 0, jpeg.size, false) ?: return 0.0
        val w = dec.width; val hh = dec.height
        val side = minOf(w, hh) / 4
        val bmp = dec.decodeRegion(Rect(w / 2 - side / 2, hh / 2 - side / 2, w / 2 + side / 2, hh / 2 + side / 2),
            BitmapFactory.Options())
        dec.recycle()
        val n = bmp.width
        val px = IntArray(n * bmp.height); bmp.getPixels(px, 0, n, 0, 0, n, bmp.height)
        val lum = DoubleArray(px.size) { val c = px[it]; 0.299 * Color.red(c) + 0.587 * Color.green(c) + 0.114 * Color.blue(c) }
        var sum = 0.0; var cnt = 0
        for (y in 1 until bmp.height - 1) for (x in 1 until n - 1) {
            val i = y * n + x
            val l = 4 * lum[i] - lum[i - 1] - lum[i + 1] - lum[i - n] - lum[i + n]
            sum += l * l; cnt++
        }
        bmp.recycle()
        return if (cnt > 0) sum / cnt else 0.0
    }
}
