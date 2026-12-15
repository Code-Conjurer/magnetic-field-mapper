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
    @Volatile var session: Session? = null
    @Volatile var recording = true
    @Volatile var anomaly = false
    @Volatile var viewDirty = true

    /** Only read or written on the GL thread (use queueEvent from the UI). */
    var sim = false
    val map = FieldMap()

    private val bg = BackgroundRenderer()
    private val arrows = ArrowRenderer()
    private var texSession: Session? = null
    private var vpW = 1
    private var vpH = 1
    private var geomChanged = false
    private var frameN = 0
    private var lastSeq = -1L
    private var t0 = 0L

    private val proj = FloatArray(16)
    private val view = FloatArray(16)
    private val vp = FloatArray(16)

    private var livePos: FloatArray? = null
    private var liveB: FloatArray? = null
    private val liveDir = FloatArray(3)
    private val liveCol = FloatArray(3)

    // Simulated magnet: 3 A·m² dipole along +X plus a 52 µT field dipping 70°.
    private val dip = FloatArray(3)
    private var dipPlaced = false
    private val rnd = Random()
    private val red = floatArrayOf(0.91f, 0.27f, 0.17f)
    private val plusX = floatArrayOf(1f, 0f, 0f)

    fun resetSim(on: Boolean) {
        sim = on
        dipPlaced = false
        map.clear()
        livePos = null
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES30.glClearColor(0f, 0f, 0f, 1f)
        bg.create()
        arrows.create(FieldMap.MAX)
        texSession = null
        viewDirty = true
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

        val cam = frame.camera
        val tracking = cam.trackingState == TrackingState.TRACKING
        if (tracking) {
            val pose = cam.displayOrientedPose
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
                if (t0 == 0L) t0 = frame.timestamp
                if (recording) map.add((frame.timestamp - t0) * 1e-9f, pose.tx(), pose.ty(), pose.tz(), b)
                livePos = pose.transformPoint(floatArrayOf(0f, -0.04f, -0.3f))
                liveB = b
            }
        }

        if ((map.dirty || viewDirty) && frameN % 10 == 0) {
            viewDirty = false
            map.rebuild(anomaly)
            arrows.upload(map.inst, map.count)
        }

        if (tracking) {
            cam.getProjectionMatrix(proj, 0, 0.01f, 50f)
            cam.getViewMatrix(view, 0)
            Matrix.multiplyMM(vp, 0, proj, 0, view, 0)
            val len = map.vox * 0.85f
            arrows.drawMap(vp, map.count, len * 0.22f, len)
            if (sim && dipPlaced) arrows.drawOne(vp, dip, plusX, red, 0.02f, 0.08f)
        }

        var liveMag = Float.NaN
        val lp = livePos
        val lb = liveB
        if (lp != null && lb != null) {
            var x = lb[0]; var y = lb[1]; var z = lb[2]
            val g = map.bg
            if (anomaly && g != null) { x -= g[0]; y -= g[1]; z -= g[2] }
            val m = sqrt(x * x + y * y + z * z)
            liveMag = m
            if (tracking && m > 1e-6f) {
                liveDir[0] = x / m; liveDir[1] = y / m; liveDir[2] = z / m
                Palette.write((m - map.lo) / (map.hi - map.lo), liveCol, 0)
                arrows.drawOne(vp, lp, liveDir, liveCol, 0.013f, 0.06f)
            }
        }

        if (frameN % 10 == 0) {
            val parts = ArrayList<String>()
            parts.add(if (recording) "Recording" else "Paused")
            parts.add(String.format(Locale.US, "%,d samples", map.sampleCount))
            parts.add(String.format(Locale.US, "%,d cells", map.cellCount) + if (map.cellCount >= FieldMap.MAX) " (full)" else "")
            if (!tracking) parts.add("tracking: " + cam.trackingFailureReason.name.lowercase(Locale.US).replace('_', ' '))
            if (sim) parts.add("simulated")
            val mode = if (anomaly) (if (map.bg != null) "Anomaly (minus median)" else "Anomaly: needs 8+ cells") else "Total field"
            act.postStatus(liveMag, anomaly && map.bg != null, parts.joinToString(" · "), map.lo, map.hi, mode)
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
