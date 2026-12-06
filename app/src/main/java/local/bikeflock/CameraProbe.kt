package local.bikeflock

import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraCharacteristics.Key
import android.hardware.camera2.CameraExtensionCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.params.StreamConfigurationMap
import android.os.Build
import android.util.Range
import android.util.Size
import android.util.SizeF
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.atan
import kotlin.math.sqrt

/** Dumps everything Camera2 reports, as plain text. */
object CameraProbe {

    private val LEVELS = mapOf(
        0 to "LIMITED", 1 to "FULL", 2 to "LEGACY", 3 to "LEVEL_3", 4 to "EXTERNAL",
    )

    private val CAPS = mapOf(
        0 to "BACKWARD_COMPATIBLE", 1 to "MANUAL_SENSOR", 2 to "MANUAL_POST_PROCESSING",
        3 to "RAW", 4 to "PRIVATE_REPROCESSING", 5 to "READ_SENSOR_SETTINGS",
        6 to "BURST_CAPTURE", 7 to "YUV_REPROCESSING", 8 to "DEPTH_OUTPUT",
        9 to "CONSTRAINED_HIGH_SPEED_VIDEO", 10 to "MOTION_TRACKING",
        11 to "LOGICAL_MULTI_CAMERA", 12 to "MONOCHROME", 13 to "SECURE_IMAGE_DATA",
        14 to "SYSTEM_CAMERA", 15 to "OFFLINE_PROCESSING",
        16 to "ULTRA_HIGH_RESOLUTION_SENSOR", 17 to "REMOSAIC_REPROCESSING",
        18 to "DYNAMIC_RANGE_TEN_BIT", 19 to "STREAM_USE_CASE", 20 to "COLOR_SPACE_PROFILES",
    )

    private val AF_MODES = mapOf(
        0 to "OFF", 1 to "AUTO", 2 to "MACRO", 3 to "CONTINUOUS_VIDEO",
        4 to "CONTINUOUS_PICTURE", 5 to "EDOF",
    )

    private val EXTENSIONS = mapOf(
        0 to "AUTOMATIC", 1 to "FACE_RETOUCH", 2 to "BOKEH", 3 to "HDR", 4 to "NIGHT",
    )

    fun run(context: Context): String {
        val mgr = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val sb = StringBuilder()
        sb.appendLine("bike-flock camera probe")
        sb.appendLine("time: " + SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", Locale.US).format(Date()))
        sb.appendLine("device: ${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE}), hw=${Build.HARDWARE}")
        if (Build.VERSION.SDK_INT >= 31) sb.appendLine("soc: ${Build.SOC_MANUFACTURER} ${Build.SOC_MODEL}")
        sb.appendLine("android: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), build ${Build.DISPLAY}")
        sb.appendLine()

        val listed = try { mgr.cameraIdList.toList() } catch (e: Exception) {
            sb.appendLine("cameraIdList failed: $e"); emptyList()
        }
        sb.appendLine("cameraIdList: $listed")
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                sb.appendLine("concurrent camera id sets: ${mgr.concurrentCameraIds}")
            } catch (_: Exception) {}
        }

        // Collect physical ids behind logical cameras, and also poke at unlisted ids:
        // some vendors hide cameras from the list but still open them by id.
        val physical = linkedSetOf<String>()
        for (id in listed) {
            try {
                if (Build.VERSION.SDK_INT >= 28)
                    physical += mgr.getCameraCharacteristics(id).physicalCameraIds
            } catch (_: Exception) {}
        }
        val hidden = mutableListOf<String>()
        for (i in 0..31) {
            val id = i.toString()
            if (id in listed || id in physical) continue
            try { mgr.getCameraCharacteristics(id); hidden += id } catch (_: Exception) {}
        }
        sb.appendLine("physical ids behind logical cameras: ${physical.toList()}")
        sb.appendLine("unlisted ids that still return characteristics: $hidden")
        sb.appendLine()

        val all = listed + physical.filter { it !in listed } + hidden
        for (id in all) {
            val tag = when (id) {
                in listed -> "listed"
                in physical -> "physical"
                else -> "UNLISTED"
            }
            try {
                describe(sb, mgr, id, tag)
            } catch (e: Exception) {
                sb.appendLine("=== camera $id ($tag): FAILED: $e")
            }
            sb.appendLine()
        }

        sb.appendLine("################ RAW KEY DUMP ################")
        for (id in all) {
            try {
                val c = mgr.getCameraCharacteristics(id)
                sb.appendLine("=== camera $id: all ${c.keys.size} keys")
                for (k in c.keys.sortedBy { it.name }) {
                    val v = try { fmt(c.get(k)) } catch (e: Exception) { "<$e>" }
                    sb.appendLine("  ${k.name} = $v")
                }
                val needPerm = c.keysNeedingPermission
                if (needPerm.isNotEmpty())
                    sb.appendLine("  (keys needing CAMERA permission: ${needPerm.map { it.name }})")
            } catch (e: Exception) {
                sb.appendLine("=== camera $id: $e")
            }
            sb.appendLine()
        }
        return sb.toString()
    }

    private fun describe(sb: StringBuilder, mgr: CameraManager, id: String, tag: String) {
        val c = mgr.getCameraCharacteristics(id)
        fun <T> g(k: Key<T>): T? = try { c.get(k) } catch (_: Exception) { null }

        val facing = when (g(CameraCharacteristics.LENS_FACING)) {
            CameraMetadata.LENS_FACING_BACK -> "BACK"
            CameraMetadata.LENS_FACING_FRONT -> "FRONT"
            CameraMetadata.LENS_FACING_EXTERNAL -> "EXTERNAL"
            else -> "?"
        }
        val caps = g(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.toList() ?: emptyList()
        val level = g(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)

        sb.appendLine("=== camera $id ($tag) facing=$facing level=${LEVELS[level] ?: level}")
        sb.appendLine("capabilities: ${caps.joinToString { CAPS[it] ?: "cap$it" }}")
        sb.appendLine("  MANUAL_SENSOR=${1 in caps}  BURST_CAPTURE=${6 in caps}  RAW=${3 in caps}  " +
            "ULTRA_HIGH_RES=${16 in caps}  REMOSAIC=${17 in caps}  LOGICAL_MULTI=${11 in caps}")
        if (Build.VERSION.SDK_INT >= 28 && 11 in caps)
            sb.appendLine("physical cameras: ${c.physicalCameraIds}")

        val focal = g(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
        val phys: SizeF? = g(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
        val pix: Size? = g(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
        val active = g(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
        sb.appendLine("focal lengths mm: ${fmt(focal)}  apertures: ${fmt(g(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES))}")
        if (phys != null) {
            val diag = sqrt(phys.width * phys.width + phys.height * phys.height)
            sb.appendLine("sensor physical size: ${phys.width} x ${phys.height} mm (diag %.2f mm)".format(diag))
            focal?.firstOrNull()?.let { f ->
                val eq = f * 43.27f / diag
                val hfov = Math.toDegrees(2 * atan(phys.width / (2.0 * f)))
                sb.appendLine("  35mm-equiv focal ≈ %.1f mm, horizontal FOV ≈ %.1f°".format(eq, hfov))
                if (pix != null)
                    sb.appendLine("  focal length in px (full array width) ≈ %.0f".format(f / phys.width * pix.width))
            }
        }
        sb.appendLine("pixel array: ${fmt(pix)} (${mp(pix)})  active array: $active")
        if (Build.VERSION.SDK_INT >= 31) {
            val maxPix = g(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE_MAXIMUM_RESOLUTION)
            val maxAct = g(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE_MAXIMUM_RESOLUTION)
            val bin = g(CameraCharacteristics.SENSOR_INFO_BINNING_FACTOR)
            sb.appendLine("max-resolution pixel array: ${fmt(maxPix)} (${mp(maxPix)})  active: $maxAct  binning factor: ${fmt(bin)}")
        }
        sb.appendLine("sensor orientation: ${g(CameraCharacteristics.SENSOR_ORIENTATION)}°")

        val exp = g(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
        sb.appendLine("exposure time range: ${exp?.let { "${ns(it.lower)} .. ${ns(it.upper)}" }}")
        sb.appendLine("ISO range: ${g(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)}  " +
            "max analog ISO: ${g(CameraCharacteristics.SENSOR_MAX_ANALOG_SENSITIVITY)}")
        sb.appendLine("max frame duration: ${g(CameraCharacteristics.SENSOR_INFO_MAX_FRAME_DURATION)?.let { ns(it) }}")
        sb.appendLine("AE fps ranges: ${fmt(g(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES))}")
        sb.appendLine("AE compensation: ${g(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)} step ${g(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)}")

        if (Build.VERSION.SDK_INT >= 30)
            sb.appendLine("CONTROL_ZOOM_RATIO_RANGE: ${g(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)}")
        sb.appendLine("max digital zoom (crop): ${g(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM)}")

        val af = g(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)?.joinToString { AF_MODES[it] ?: "$it" }
        sb.appendLine("AF modes: $af")
        sb.appendLine("min focus distance: ${g(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE)} diopters  " +
            "hyperfocal: ${g(CameraCharacteristics.LENS_INFO_HYPERFOCAL_DISTANCE)}  " +
            "calibration: ${when (g(CameraCharacteristics.LENS_INFO_FOCUS_DISTANCE_CALIBRATION)) { 0 -> "UNCALIBRATED"; 1 -> "APPROXIMATE"; 2 -> "CALIBRATED"; else -> "?" }}")
        sb.appendLine("OIS modes: ${fmt(g(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION))}  " +
            "video stab modes: ${fmt(g(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES))}")
        sb.appendLine("flash: ${g(CameraCharacteristics.FLASH_INFO_AVAILABLE)}")

        val map = g(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        if (map != null) {
            sb.appendLine("-- default stream map")
            sizes(sb, map, ImageFormat.JPEG, "JPEG")
            sizes(sb, map, ImageFormat.YUV_420_888, "YUV")
            sizes(sb, map, ImageFormat.RAW_SENSOR, "RAW_SENSOR")
            sizes(sb, map, ImageFormat.PRIVATE, "PRIVATE")
        }
        if (Build.VERSION.SDK_INT >= 31) {
            val maxMap = g(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP_MAXIMUM_RESOLUTION)
            if (maxMap != null) {
                sb.appendLine("-- MAXIMUM_RESOLUTION stream map (needs SENSOR_PIXEL_MODE=MAXIMUM_RESOLUTION)")
                sizes(sb, maxMap, ImageFormat.JPEG, "JPEG")
                sizes(sb, maxMap, ImageFormat.YUV_420_888, "YUV")
                sizes(sb, maxMap, ImageFormat.RAW_SENSOR, "RAW_SENSOR")
            } else {
                sb.appendLine("-- no MAXIMUM_RESOLUTION stream map")
            }
        }

        if (Build.VERSION.SDK_INT >= 31) {
            try {
                val ext: CameraExtensionCharacteristics = mgr.getCameraExtensionCharacteristics(id)
                sb.appendLine("camera extensions: ${ext.supportedExtensions.joinToString { EXTENSIONS[it] ?: "$it" }.ifEmpty { "none" }}")
            } catch (e: Exception) {
                sb.appendLine("camera extensions: <$e>")
            }
        }
    }

    private fun sizes(sb: StringBuilder, map: StreamConfigurationMap, fmtId: Int, name: String) {
        val normal = (map.getOutputSizes(fmtId) ?: emptyArray()).sortedByDescending { it.width.toLong() * it.height }
        val hi = if (Build.VERSION.SDK_INT >= 23)
            (map.getHighResolutionOutputSizes(fmtId) ?: emptyArray()).sortedByDescending { it.width.toLong() * it.height }
        else emptyList()
        if (normal.isEmpty() && hi.isEmpty()) { sb.appendLine("  $name: none"); return }
        fun line(s: Size): String {
            val fd = try { map.getOutputMinFrameDuration(fmtId, s) } catch (_: Exception) { 0L }
            val st = try { map.getOutputStallDuration(fmtId, s) } catch (_: Exception) { 0L }
            val fps = if (fd > 0) "%.1f fps".format(1e9 / fd) else "?"
            return "${s.width}x${s.height} (${mp(s)}, $fps, stall ${st / 1_000_000} ms)"
        }
        sb.appendLine("  $name largest: ${normal.take(4).joinToString { line(it) }}  [${normal.size} sizes]")
        if (hi.isNotEmpty())
            sb.appendLine("  $name HIGH-RES (slow, BURST-excluded): ${hi.joinToString { line(it) }}")
    }

    private fun mp(s: Size?): String =
        if (s == null) "?" else "%.1f MP".format(s.width.toLong() * s.height / 1e6)

    private fun ns(v: Long): String =
        if (v >= 1_000_000_000L) "%.2f s".format(v / 1e9)
        else "1/%.0f s (%d µs)".format(1e9 / v, v / 1000)

    fun fmt(v: Any?): String = when (v) {
        null -> "null"
        is IntArray -> v.contentToString()
        is LongArray -> v.contentToString()
        is FloatArray -> v.contentToString()
        is DoubleArray -> v.contentToString()
        is BooleanArray -> v.contentToString()
        is ByteArray -> v.contentToString()
        is Array<*> -> v.joinToString(", ", "[", "]") { fmt(it) }
        is Range<*> -> "[${v.lower}, ${v.upper}]"
        is StreamConfigurationMap -> "<StreamConfigurationMap, see summary>"
        else -> v.toString()
    }
}
