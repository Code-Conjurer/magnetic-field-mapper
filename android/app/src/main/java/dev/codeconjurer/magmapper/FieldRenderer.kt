package dev.codeconjurer.magmapper

import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import com.google.ar.core.Pose
import com.google.ar.core.Session
import com.google.ar.core.TrackingState
import java.util.Locale
import java.util.Random
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.max
import kotlin.math.sqrt

class FieldRenderer(private val act: MainActivity) : GLSurfaceView.Renderer {
    companion object {
        const val PARTICLES = 450
    }

    @Volatile var session: Session? = null
    @Volatile var recording = true
    @Volatile var anomaly = true
    @Volatile var gridDirty = true

    /** Only read or written on the GL thread (use queueEvent from the UI). */
    var sim = false
    val map = FieldMap()

    private val bg = BackgroundRenderer()
    private val fogGl = FogRenderer()
    private val fog = FogField(PARTICLES)
    private val fogData = FloatArray(PARTICLES * FogRenderer.STRIDE)
    private val camPos = FloatArray(3)
    private var texSession: Session? = null
    private var vpW = 1
    private var vpH = 1
    private var geomChanged = false
    private var frameN = 0
    private var lastSeq = -1L
    private var lastTs = 0L

    private var grid: CellGrid? = null

    private val proj = FloatArray(16)
    private val view = FloatArray(16)
    private val vp = FloatArray(16)
    private var liveB: FloatArray? = null

    // Simulated magnet: 3 A·m² dipole along +X plus a 52 µT field dipping 70°.
    private val dip = FloatArray(3)
    private var dipPlaced = false
    private val rnd = Random()

    /** GL thread. */
    fun clearAll() {
        map.clear()
        grid = null
        liveB = null
        fog.reset()
    }

    fun resetSim(on: Boolean) {
        sim = on
        dipPlaced = false
        clearAll()
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES30.glClearColor(0f, 0f, 0f, 1f)
        bg.create()
        fogGl.create(PARTICLES)
        texSession = null
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        GLES30.glViewport(0, 0, width, height)
        vpW = width; vpH = height
        geomChanged = true
    }

    override fun onDrawFrame(gl: GL10?) {
        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT or GLES30.GL_DEPTH_BUFFER_BIT)
        val s = session ?: return
        if (texSession !== s) {
            s.setCameraTextureName(bg.textureId)
            texSession = s
            geomChanged = true
        }
        if (geomChanged) {
            s.setDisplayGeometry(act.displayRotation(), vpW, vpH)
            geomChanged = false
        }
        val frame = try { s.update() } catch (t: Throwable) { return }
        bg.draw(frame)
        val dt = if (lastTs == 0L) 0f else ((frame.timestamp - lastTs) * 1e-9f).coerceIn(0f, 0.1f)
        lastTs = frame.timestamp

        val cam = frame.camera
        val tracking = cam.trackingState == TrackingState.TRACKING
        if (tracking) {
            val pose = cam.displayOrientedPose
            camPos[0] = pose.tx(); camPos[1] = pose.ty(); camPos[2] = pose.tz()
            var b: FloatArray? = null
            if (sim) {
                if (!dipPlaced) placeDipole(pose)
                b = simField(pose.tx(), pose.ty(), pose.tz())
            } else {
                val seq = act.magSeq
                val m = act.latestMag
                if (m != null && seq != lastSeq) {
                    lastSeq = seq
                    // Portrait-locked: the display-oriented pose axes match the sensor axes.
                    b = pose.rotateVector(m)
                }
            }
            if (b != null) {
                if (recording) map.add(pose.tx(), pose.ty(), pose.tz(), b)
                liveB = b
            }
        }

        // Rebuild the fog grid about once a second when cells change.
        if ((map.dirty || gridDirty) && frameN % 30 == 0) {
            gridDirty = false
            grid = if (map.cellCount > 0) map.grid(anomaly) else null
        }
        val g = grid
        if (tracking) {
            cam.getProjectionMatrix(proj, 0, 0.01f, 50f)
            cam.getViewMatrix(view, 0)
            Matrix.multiplyMM(vp, 0, proj, 0, view, 0)
            val count = fog.update(g, dt, camPos, fogData)
            fogGl.draw(view, proj, fogData, count)
        }

        // Live reading: how far the field here stands above the background.
        var liveMag = Float.NaN
        val ref = if (anomaly) g?.bg else null
        val lb = liveB
        if (lb != null) {
            var x = lb[0]; var y = lb[1]; var z = lb[2]
            if (ref != null) { x -= ref[0]; y -= ref[1]; z -= ref[2] }
            liveMag = sqrt(x * x + y * y + z * z)
        }

        if (frameN % 10 == 0) {
            val parts = ArrayList<String>()
            parts.add(if (recording) "Recording" else "Paused")
            parts.add(String.format(Locale.US, "%,d cells (%,d covered)", map.cellCount, map.fullCells))
            val total = map.kept + map.skipped
            if (total > 0) parts.add(String.format(Locale.US, "%d%% of readings new", 100L * map.kept / total))
            if (map.cellCount >= FieldMap.MAX) parts.add("map full")
            if (!tracking) parts.add("tracking: " + cam.trackingFailureReason.name.lowercase(Locale.US).replace('_', ' '))
            if (sim) parts.add("simulated")
            act.postStatus(liveMag, ref != null, parts.joinToString(" · "), g?.lo ?: 0f, g?.hi ?: 0f,
                if (anomaly) "Strength above background" else "Total field strength")
        }
        frameN++
    }

    private fun placeDipole(pose: Pose) {
        val f = pose.rotateVector(floatArrayOf(0f, 0f, -1f))
        var fx = f[0]; var fz = f[2]
        val l = sqrt(fx * fx + fz * fz)
        if (l < 1e-3f) { fx = 0f; fz = -1f } else { fx /= l; fz /= l }
        dip[0] = pose.tx() + fx * 0.6f
        dip[1] = pose.ty() - 0.35f
        dip[2] = pose.tz() + fz * 0.6f
        dipPlaced = true
    }

    private fun simField(px: Float, py: Float, pz: Float): FloatArray {
        var rx = px - dip[0]; var ry = py - dip[1]; var rz = pz - dip[2]
        val d0 = sqrt(rx * rx + ry * ry + rz * rz)
        val d = max(d0, 0.03f)
        if (d0 > 1e-6f) { rx /= d0; ry /= d0; rz /= d0 }
        val mx = 3f
        val mdot = mx * rx
        val k = 0.1f / (d * d * d) // µ0/4π · 1e6 → µT
        fun noise() = (rnd.nextGaussian() * 0.4).toFloat()
        return floatArrayOf(
            (3f * mdot * rx - mx) * k + noise(),
            (3f * mdot * ry) * k - 48.9f + noise(),
            (3f * mdot * rz) * k - 17.8f + noise(),
        )
    }
}
