package local.bikeflock

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.os.Bundle
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.widget.Button
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.io.File

/** Camera probe screen: dumps Camera2 characteristics and takes one test shot per camera. */
class ProbeActivity : Activity() {

    private lateinit var out: TextView
    private var lastReport: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        out = TextView(this).apply {
            typeface = Typeface.MONOSPACE
            textSize = 10f
            setTextIsSelectable(true)
            setPadding(16, 16, 16, 16)
        }
        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            addView(Button(context).apply { text = "Probe again"; setOnClickListener { probe() } })
            addView(Button(context).apply { text = "Share"; setOnClickListener { share() } })
            addView(Button(context).apply { text = "Test shots"; setOnClickListener { testShots() } })
            addView(Button(context).apply { text = "Focus sweep"; setOnClickListener { focusSweep() } })
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            fitsSystemWindows = true
            addView(buttons, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(ScrollView(context).apply {
                addView(HorizontalScrollView(context).apply { addView(out) })
            }, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        }
        setContentView(root)

        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            out.text = "Asking for camera permission (some characteristics are hidden without it)…"
            requestPermissions(arrayOf(Manifest.permission.CAMERA), 1)
        } else if (intent.getBooleanExtra("testshots", false)) {
            testShots()   // adb shell am start -n local.bikeflock/.ProbeActivity --ez testshots true
        } else if (intent.getBooleanExtra("sweep", false)) {
            focusSweep()  // adb shell am start -n local.bikeflock/.ProbeActivity --ez sweep true
        } else {
            probe()
        }
    }

    private fun testShots() {
        out.text = "Test shots: point the phone at something with detail (a parked car, a sign)…\n"
        Thread {
            TestShots.runAll(this) { line -> runOnUiThread { out.append(line + "\n") } }
        }.start()
    }

    private fun focusSweep() {
        out.text = "Focus sweep: aim at a detailed subject (a plate) at a MEASURED distance, centred, and hold still (~25 s)…\n"
        Thread {
            FocusSweep.run(this) { line -> runOnUiThread { out.append(line + "\n") } }
        }.start()
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, perms, results)
        probe()
    }

    private fun probe() {
        out.text = "Probing…"
        Thread {
            val report = try { CameraProbe.run(this) } catch (e: Exception) { "Probe crashed: $e\n${e.stackTraceToString()}" }
            val file = File(getExternalFilesDir(null), "camera-probe.txt")
            val saved = try { file.writeText(report); "saved to ${file.absolutePath}\n\n" } catch (e: Exception) { "save failed: $e\n\n" }
            runOnUiThread {
                lastReport = report
                out.text = saved + report
            }
        }.start()
    }

    private fun share() {
        if (lastReport.isEmpty()) return
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "bike-flock camera probe")
            putExtra(Intent.EXTRA_TEXT, lastReport)
        }
        startActivity(Intent.createChooser(send, "Share probe report"))
    }
}
