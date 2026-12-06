package local.bikeflock

import android.content.Context
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureResult
import android.location.Location
import android.os.SystemClock
import android.util.Size
import androidx.exifinterface.media.ExifInterface
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Writes one burst folder: bursts/YYYYMMDD-HHMMSS-<trigger>/000.jpg … and burst.json LAST
 * (its presence means the burst is complete; the sync step relies on that).
 */
object BurstWriter {

    class Job(
        val trigger: String, val wallMs: Long, val elapsedNs: Long, val location: Location?,
        val extra: JSONObject?, val cameraId: String, val jpegSize: Size, val zoom: Float,
        val settings: Map<String, Any>, val metering: CameraController.Metering?,
        val plannedExposureNs: Long?, val plannedIso: Int?, val isoCapped: Boolean, val focusDpt: Float?,
        val orientation: Int, val requested: Int, val failures: Int, val timedOut: Boolean,
        val frames: List<CameraController.Frame>, val timestampSource: Int?,
    )

    class Saved(val dir: File, val frames: Int, val bytes: Long, val spanMs: Double,
                val exposureNs: Long?, val iso: Int?, val problems: String?)

    fun burstsDir(context: Context): File =
        File(context.getExternalFilesDir(null), "bursts").apply { mkdirs() }

    fun write(context: Context, job: Job): Saved {
        val root = burstsDir(context)
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date(job.wallMs))
        val safeTrigger = job.trigger.replace(Regex("[^A-Za-z0-9_-]"), "_")
        var dir = File(root, "$stamp-$safeTrigger")
        var k = 2
        while (dir.exists()) dir = File(root, "$stamp-$safeTrigger-${k++}")
        dir.mkdirs()

        val realtimeTs = job.timestampSource == CameraMetadata.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME
        // sensor timestamp (ns) -> wall clock ms; exact when the source is REALTIME, else relative to the first frame
        val firstTs = job.frames.firstNotNullOfOrNull { it.result?.get(CaptureResult.SENSOR_TIMESTAMP) }
        fun wallFor(ts: Long?): Long = when {
            ts == null -> job.wallMs
            realtimeTs -> job.wallMs + (ts - job.elapsedNs) / 1_000_000
            firstTs != null -> job.wallMs + (ts - firstTs) / 1_000_000
            else -> job.wallMs
        }

        val framesJson = JSONArray()
        var bytes = 0L
        job.frames.forEachIndexed { i, f ->
            val name = "%03d.jpg".format(i)
            val file = File(dir, name)
            file.writeBytes(f.jpeg!!)
            val r = f.result
            val ts = r?.get(CaptureResult.SENSOR_TIMESTAMP)
            val exp = r?.get(CaptureResult.SENSOR_EXPOSURE_TIME)
            val iso = r?.get(CaptureResult.SENSOR_SENSITIVITY)
            val wall = wallFor(ts)
            try { writeExif(file, job, i, wall, exp, iso, r?.get(CaptureResult.LENS_FOCAL_LENGTH)) } catch (_: Exception) {}
            bytes += file.length()
            framesJson.put(JSONObject().apply {
                put("file", name)
                put("bytes", file.length())
                put("time_ms", wall)
                ts?.let { put("sensor_ts_ns", it) }
                if (ts != null && firstTs != null) put("t_rel_ms", (ts - firstTs) / 1e6)
                exp?.let { put("exposure_ns", it); put("exposure", CameraController.shutter(it)) }
                iso?.let { put("iso", it) }
                r?.get(CaptureResult.SENSOR_FRAME_DURATION)?.let { put("frame_duration_ns", it) }
                r?.get(CaptureResult.LENS_FOCUS_DISTANCE)?.let { put("focus_dpt", it.toDouble()) }
                r?.get(CaptureResult.LENS_FOCAL_LENGTH)?.let { put("focal_length_mm", it.toDouble()) }
                r?.get(CaptureResult.LENS_APERTURE)?.let { put("aperture", it.toDouble()) }
                r?.get(CaptureResult.CONTROL_AE_MODE)?.let { put("ae_mode", it) }
                r?.get(CaptureResult.CONTROL_AF_MODE)?.let { put("af_mode", it) }
                r?.get(CaptureResult.CONTROL_AF_STATE)?.let { put("af_state", it) }
                if (android.os.Build.VERSION.SDK_INT >= 30)
                    r?.get(CaptureResult.CONTROL_ZOOM_RATIO)?.let { put("zoom_ratio", it.toDouble()) }
                r?.get(CaptureResult.SCALER_CROP_REGION)?.let { put("crop_region", it.flattenToString()) }
                r?.get(CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW)?.let { put("rolling_shutter_skew_ns", it) }
                r?.get(CaptureResult.LENS_STATE)?.let { put("lens_moving", it == 1) }
                if (r == null) put("note", "no capture result matched this image")
            })
        }

        val tss = job.frames.mapNotNull { it.result?.get(CaptureResult.SENSOR_TIMESTAMP) }
        val spanMs = if (tss.size >= 2) (tss.max() - tss.min()) / 1e6 else 0.0
        val firstResult = job.frames.firstNotNullOfOrNull { it.result }
        val problems = buildList {
            if (job.failures > 0) add("${job.failures} frames failed")
            if (job.timedOut) add("timed out")
            if (job.frames.size < job.requested) add("got ${job.frames.size}/${job.requested}")
            if (job.isoCapped) add("ISO capped")
            // AF lock reported "not focused" (CONTROL_AF_STATE_NOT_FOCUSED_LOCKED = 5)
            if (job.focusDpt == null && firstResult?.get(CaptureResult.CONTROL_AF_STATE) == 5) add("AF did not focus")
        }.joinToString(", ").ifEmpty { null }

        val json = JSONObject().apply {
            put("format", "bike-flock-burst/1")
            put("trigger", job.trigger)
            put("time", iso8601(job.wallMs))
            put("time_ms", job.wallMs)
            put("camera", JSONObject().apply {
                put("id", job.cameraId)
                put("jpeg_size", "${job.jpegSize.width}x${job.jpegSize.height}")
                put("zoom_ratio", job.zoom.toDouble())
                put("jpeg_orientation", job.orientation)
                put("focus_dpt_requested", job.focusDpt?.toDouble() ?: JSONObject.NULL)
                job.plannedExposureNs?.let { put("exposure_ns_requested", it) }
                job.plannedIso?.let { put("iso_requested", it) }
                put("iso_capped", job.isoCapped)
                job.metering?.let { m ->
                    put("preview_metering", JSONObject().apply {
                        put("exposure_ns", m.exposureNs); put("iso", m.iso)
                        put("focus_dpt", m.focusDpt.toDouble()); put("af_state", m.afState ?: JSONObject.NULL)
                    })
                }
            })
            put("frames_requested", job.requested)
            put("frames_saved", job.frames.size)
            put("frames_failed", job.failures)
            put("timed_out", job.timedOut)
            put("burst_span_ms", spanMs)
            if (tss.size >= 2) put("fps", (tss.size - 1) * 1000.0 / spanMs)
            put("gps", job.location?.let { locJson(it, job.elapsedNs) } ?: JSONObject.NULL)
            put("radar", job.extra?.optJSONObject("radar") ?: JSONObject.NULL)
            job.extra?.let { e -> e.keys().forEach { k -> if (k != "radar") put(k, e.get(k)) } }
            put("settings", JSONObject(job.settings))
            put("frames", framesJson)
            if (problems != null) put("problems", problems)
        }
        // Written last, via a temp file + rename, so a reader never sees a half-written burst.json.
        val tmp = File(dir, "burst.json.tmp")
        tmp.writeText(json.toString(2))
        tmp.renameTo(File(dir, "burst.json"))
        bytes += File(dir, "burst.json").length()

        return Saved(dir, job.frames.size, bytes, spanMs,
            firstResult?.get(CaptureResult.SENSOR_EXPOSURE_TIME),
            firstResult?.get(CaptureResult.SENSOR_SENSITIVITY), problems)
    }

    private fun writeExif(file: File, job: Job, index: Int, wallMs: Long, expNs: Long?, iso: Int?, focal: Float?) {
        val exif = ExifInterface(file)
        val d = Date(wallMs)
        val dt = SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).format(d)
        exif.setAttribute(ExifInterface.TAG_DATETIME, dt)
        exif.setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, dt)
        exif.setAttribute(ExifInterface.TAG_SUBSEC_TIME_ORIGINAL, "%03d".format(wallMs % 1000))
        exif.setAttribute(ExifInterface.TAG_OFFSET_TIME_ORIGINAL, SimpleDateFormat("XXX", Locale.US).format(d))
        expNs?.let { exif.setAttribute(ExifInterface.TAG_EXPOSURE_TIME, (it / 1e9).toString()) }
        iso?.let { exif.setAttribute(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, it.toString()) }
        focal?.let { exif.setAttribute(ExifInterface.TAG_FOCAL_LENGTH, "${(it * 1000).toInt()}/1000") }
        exif.setAttribute(ExifInterface.TAG_IMAGE_DESCRIPTION,
            "bike-flock ${job.trigger} frame $index cam ${job.cameraId} zoom ${job.zoom}")
        job.location?.let { exif.setGpsInfo(it) }
        exif.saveAttributes()
    }

    private fun locJson(l: Location, nowElapsedNs: Long) = JSONObject().apply {
        put("lat", l.latitude); put("lon", l.longitude)
        if (l.hasAltitude()) put("alt_m", l.altitude)
        if (l.hasAccuracy()) put("accuracy_m", l.accuracy.toDouble())
        if (l.hasSpeed()) { put("speed_mps", l.speed.toDouble()); put("speed_kmh", l.speed * 3.6) }
        if (l.hasBearing()) put("bearing_deg", l.bearing.toDouble())
        put("provider", l.provider ?: "")
        put("fix_time", iso8601(l.time))
        put("age_ms", (nowElapsedNs - l.elapsedRealtimeNanos) / 1_000_000)
    }

    fun iso8601(ms: Long): String =
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSSXXX", Locale.US).format(Date(ms))

    /** (number of complete bursts, total bytes) */
    fun usage(context: Context): Pair<Int, Long> {
        val dirs = burstsDir(context).listFiles()?.filter { it.isDirectory } ?: return 0 to 0L
        val n = dirs.count { File(it, "burst.json").exists() }
        val b = dirs.sumOf { d -> d.listFiles()?.sumOf { it.length() } ?: 0L }
        return n to b
    }

}
