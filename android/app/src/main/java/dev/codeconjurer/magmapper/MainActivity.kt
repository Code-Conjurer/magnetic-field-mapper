package dev.codeconjurer.magmapper

import android.Manifest
import android.app.Activity
import android.content.ContentValues
import android.content.pm.PackageManager
import android.graphics.drawable.GradientDrawable
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.opengl.GLSurfaceView
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import com.google.ar.core.ArCoreApk
import com.google.ar.core.Config
import com.google.ar.core.Session
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.roundToLong

class MainActivity : Activity(), SensorEventListener {
    private lateinit var glView: GLSurfaceView
    private lateinit var renderer: FieldRenderer
    private var session: Session? = null
    private var installRequested = false

    private lateinit var sensorManager: SensorManager
    private var magSensor: Sensor? = null
    private var uncalibrated = false
    private var frozenBias: FloatArray? = null

    /** Latest field reading in device coordinates (µT). Written on the main thread, read on the GL thread. */
    @Volatile var latestMag: FloatArray? = null
    @Volatile var magSeq = 0L

    private lateinit var tvLive: TextView
    private lateinit var tvLiveU: TextView
    private lateinit var tvStat: TextView
    private lateinit var tvLo: TextView
    private lateinit var tvHi: TextView
    private lateinit var tvMode: TextView
    private lateinit var tvFit: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        sensorManager = getSystemService(SENSOR_SERVICE) as SensorManager
        magSensor = sensorManager.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD_UNCALIBRATED)
        uncalibrated = magSensor != null
        if (magSensor == null) magSensor = sensorManager.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD)

        tvLive = findViewById(R.id.live)
        tvLiveU = findViewById(R.id.liveU)
        tvStat = findViewById(R.id.stat)
        tvLo = findViewById(R.id.lo)
        tvHi = findViewById(R.id.hi)
        tvMode = findViewById(R.id.modeLbl)
        tvFit = findViewById(R.id.fit)
        findViewById<View>(R.id.scale).background =
            GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, Palette.STOPS_ARGB).apply { cornerRadius = 12f }

        renderer = FieldRenderer(this)
        glView = findViewById(R.id.gl)
        glView.preserveEGLContextOnPause = true
        glView.setEGLContextClientVersion(3)
        glView.setEGLConfigChooser(8, 8, 8, 8, 16, 0)
        glView.setRenderer(renderer)
        glView.renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY

        val rec = findViewById<Button>(R.id.rec)
        rec.isActivated = true
        rec.setOnClickListener {
            renderer.recording = !renderer.recording
            rec.text = if (renderer.recording) "Recording" else "Paused"
            rec.isActivated = renderer.recording
        }
        val mode = findViewById<Button>(R.id.mode)
        mode.setOnClickListener {
            renderer.view = (renderer.view + 1) % 3
            renderer.viewDirty = true
            mode.text = when (renderer.view) {
                FieldRenderer.VIEW_SOURCES -> "View: sources"
                FieldRenderer.VIEW_CELLS -> "View: cells"
                else -> "View: anomaly"
            }
        }
        val grid = findViewById<Button>(R.id.grid)
        grid.setOnClickListener {
            glView.queueEvent {
                renderer.cycleGrid()
                val cm = (renderer.map.vox * 100).roundToLong()
                runOnUiThread { grid.text = "Grid $cm cm" }
            }
        }
        findViewById<Button>(R.id.clr).setOnClickListener {
            frozenBias = null // re-capture the calibration offset on the next reading
            glView.queueEvent { renderer.clearAll() }
        }
        val sim = findViewById<Button>(R.id.sim)
        sim.setOnClickListener {
            glView.queueEvent {
                val on = !renderer.sim
                renderer.resetSim(on)
                runOnUiThread { sim.text = if (on) "Sim: on" else "Sim: off"; sim.isActivated = on }
            }
        }
        findViewById<Button>(R.id.exp).setOnClickListener { export() }

        if (magSensor == null) toast("This phone reports no magnetometer. Only the simulated magnet will work.")
    }

    override fun onResume() {
        super.onResume()
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), 1)
            return
        }
        if (session == null) {
            try {
                if (ArCoreApk.getInstance().requestInstall(this, !installRequested) == ArCoreApk.InstallStatus.INSTALL_REQUESTED) {
                    installRequested = true
                    return
                }
                val s = Session(this)
                val cfg = Config(s)
                cfg.focusMode = Config.FocusMode.AUTO
                cfg.updateMode = Config.UpdateMode.LATEST_CAMERA_IMAGE
                cfg.planeFindingMode = Config.PlaneFindingMode.DISABLED
                cfg.lightEstimationMode = Config.LightEstimationMode.DISABLED
                s.configure(cfg)
                session = s
            } catch (e: Exception) {
                tvStat.text = "AR unavailable: " + e.javaClass.simpleName
                return
            }
        }
        try {
            session?.resume()
        } catch (e: Exception) {
            tvStat.text = "Camera unavailable: " + e.javaClass.simpleName
            session = null
            return
        }
        renderer.session = session
        glView.onResume()
        magSensor?.let { sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
    }

    override fun onPause() {
        super.onPause()
        sensorManager.unregisterListener(this)
        glView.onPause()
        session?.pause()
    }

    override fun onDestroy() {
        super.onDestroy()
        renderer.session = null
        session?.close()
        session = null
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (grantResults.isEmpty() || grantResults[0] != PackageManager.PERMISSION_GRANTED) {
            tvStat.text = "Camera permission is needed for AR tracking."
        }
    }

    override fun onSensorChanged(e: SensorEvent) {
        val v = e.values
        if (uncalibrated) {
            var fb = frozenBias
            if (fb == null) {
                fb = floatArrayOf(v[3], v[4], v[5])
                if (abs(fb[0]) + abs(fb[1]) + abs(fb[2]) < 0.01f) {
                    // No bias estimate from this phone: fall back to the calibrated sensor.
                    switchToCalibrated()
                    return
                }
                frozenBias = fb
            }
            // Uncalibrated reading minus a bias frozen at the start, so Android's
            // background recalibration can't shift readings mid-session.
            latestMag = floatArrayOf(v[0] - fb[0], v[1] - fb[1], v[2] - fb[2])
        } else {
            latestMag = floatArrayOf(v[0], v[1], v[2])
        }
        magSeq++
    }

    private fun switchToCalibrated() {
        sensorManager.unregisterListener(this)
        uncalibrated = false
        magSensor = sensorManager.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD)
        magSensor?.let { sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    @Suppress("DEPRECATION")
    fun displayRotation(): Int =
        if (Build.VERSION.SDK_INT >= 30) (display?.rotation ?: 0) else windowManager.defaultDisplay.rotation

    fun postStatus(live: Float, isAnomaly: Boolean, stat: String, fit: String, locked: Boolean, lo: Float, hi: Float, mode: String) {
        runOnUiThread {
            tvLive.text = if (live.isNaN()) "–" else String.format(Locale.US, "%.1f", live)
            tvLiveU.text = if (isAnomaly) "µT above background" else "µT here"
            tvStat.text = stat
            tvFit.text = fit
            tvFit.setTextColor(if (locked) 0xFF4FC1C6.toInt() else 0xFFF7E463.toInt())
            tvLo.text = String.format(Locale.US, "%.1f µT", lo)
            tvHi.text = String.format(Locale.US, "%.1f µT", hi)
            tvMode.text = mode
        }
    }

    private fun toast(msg: String) = runOnUiThread { Toast.makeText(this, msg, Toast.LENGTH_LONG).show() }

    private fun export() {
        glView.queueEvent {
            val snap = renderer.map.snapshot()
            val grid = renderer.map.vox
            val source = when {
                renderer.sim -> "simulated magnet"
                uncalibrated -> "measured: uncalibrated minus frozen bias"
                else -> "measured: calibrated"
            }
            thread {
                try {
                    val n = snap.size / 7
                    val sb = StringBuilder(snap.size * 9 + 400)
                    sb.append("{\"app\":\"magnetic-field-mapper-android\",\"version\":1,\"source\":\"").append(source)
                        .append("\",\"units\":{\"t\":\"s\",\"position\":\"m\",\"field\":\"uT\"}")
                        .append(",\"frame\":\"ARCore world space, +Y up\",\"grid_m\":").append(grid)
                        .append(",\"columns\":[\"t\",\"px\",\"py\",\"pz\",\"bx\",\"by\",\"bz\"],\"samples\":[")
                    for (i in 0 until n) {
                        if (i > 0) sb.append(',')
                        sb.append('[')
                        for (k in 0..6) {
                            if (k > 0) sb.append(',')
                            sb.append((snap[i * 7 + k] * 10000.0).roundToLong() / 10000.0)
                        }
                        sb.append(']')
                    }
                    sb.append("]}")
                    val name = "magnetic-field-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date()) + ".json"
                    val cv = ContentValues().apply {
                        put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                        put(MediaStore.MediaColumns.MIME_TYPE, "application/json")
                        put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                    }
                    val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv)
                        ?: throw IllegalStateException("could not create file")
                    contentResolver.openOutputStream(uri)?.use { it.write(sb.toString().toByteArray()) }
                        ?: throw IllegalStateException("could not open file")
                    toast(String.format(Locale.US, "Saved %s to Downloads (%,d samples)", name, n))
                } catch (e: Exception) {
                    toast("Export failed: " + (e.message ?: e.javaClass.simpleName))
                }
            }
        }
    }
}
