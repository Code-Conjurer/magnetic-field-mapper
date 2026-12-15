package dev.codeconjurer.magmapper

import android.opengl.GLES30
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import com.google.ar.core.Pose
import com.google.ar.core.Session
import com.google.ar.core.TrackingState
import java.util.Locale
import java.util.Random
import java.util.concurrent.Executors
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.sqrt

class FieldRenderer(private val act: MainActivity) : GLSurfaceView.Renderer {
    companion object {
        const val VIEW_SOURCES = 0
        const val VIEW_CELLS = 1
        const val VIEW_ANOMALY = 2
        const val LINE_MAX = 6000
        const val MAX_B = 200f
    }

    @Volatile var session: Session? = null
    @Volatile var recording = true
    @Volatile var view = VIEW_SOURCES
    @Volatile var viewDirty = true

    /** Only read or written on the GL thread (use queueEvent from the UI). */
    var sim = false
    val map = FieldMap()

    private val bg = BackgroundRenderer()
    private val arrows = ArrowRenderer()
    private val lines = ArrowRenderer()
    private val lineInst = FloatArray(LINE_MAX * 9)
    private var lineCount = 0
    private var texSession: Session? = null
    private var vpW = 1
    private var vpH = 1
    private var geomChanged = false
    private var frameN = 0
    private var lastSeq = -1L
    private var t0 = 0L

    // Source fitting runs on its own thread; results come back through `fit`.
    private val fitter = SourceFitter()
    private val worker = Executors.newSingleThreadExecutor()
    @Volatile private var fit: FitResult? = null
    @Volatile private var fitBusy = false
    @Volatile private var generation = 0
    private var shownFit: FitResult? = null
    private var lastFitSamples = -1

    private val proj = FloatArray(16)
    private val view4 = FloatArray(16)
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
    private val blue = floatArrayOf(0.23f, 0.31f, 0.85f)
    private val tmpP = FloatArray(3)
    private val tmpD = FloatArray(3)

    /** GL thread. */
    fun clearAll() {
        map.clear()
        generation++
        fit = null
        shownFit = null
        lineCount = 0
        lastFitSamples = -1
        livePos = null
        worker.execute { fitter.reset() }
    }

    /** GL thread. */
    fun cycleGrid() {
        map.cycleGrid()
        lastFitSamples = -1
    }

    fun resetSim(on: Boolean) {
        sim = on
        dipPlaced = false
        clearAll()
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES30.glClearColor(0f, 0f, 0f, 1f)
        bg.create()
        arrows.create(FieldMap.MAX)
        lines.create(LINE_MAX)
        texSession = null
        viewDirty = true
        shownFit = null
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

        // Cell arrows (cells views) — rebuilt a few times a second.
        if ((map.dirty || viewDirty) && frameN % 10 == 0) {
            viewDirty = false
            map.rebuild(view == VIEW_ANOMALY)
            arrows.upload(map.inst, map.count)
        }

        // Kick off a source fit about once a second when there is new data.
        if (!fitBusy && frameN % 30 == 0 && map.sampleCount != lastFitSamples && map.cellCount >= 12) {
            lastFitSamples = map.sampleCount
            val (cp, cb, cn) = map.cells()
            val gen = generation
            fitBusy = true
            worker.execute {
                try {
                    val r = fitter.fit(cp, cb, cn)
                    if (gen == generation) fit = r
                } catch (t: Throwable) {
                    // keep the previous result
                } finally {
                    fitBusy = false
                }
            }
        }
        val f = fit
        if (f !== shownFit) {
            shownFit = f
            lineCount = if (f != null && f.found) FieldLines.build(f.sources, f.threshold, MAX_B, lineInst, LINE_MAX) else 0
            lines.upload(lineInst, lineCount)
        }

        if (tracking) {
            cam.getProjectionMatrix(proj, 0, 0.01f, 50f)
            cam.getViewMatrix(view4, 0)
            Matrix.multiplyMM(vp, 0, proj, 0, view4, 0)
            if (view == VIEW_SOURCES) {
                lines.drawMap(vp, lineCount, 0.0045f, 0.016f)
                if (f != null) for (src in f.sources) drawMarker(src)
            } else {
                val len = map.vox * 0.85f
                arrows.drawMap(vp, map.count, len * 0.22f, len)
            }
            if (sim && dipPlaced && view != VIEW_SOURCES) {
                tmpD[0] = 1f; tmpD[1] = 0f; tmpD[2] = 0f
                arrows.drawOne(vp, dip, tmpD, red, 0.02f, 0.08f)
            }
        }

        // Live reading: anomaly over the fitted background in sources view.
        val sourcesView = view == VIEW_SOURCES
        val bgRef = if (sourcesView) (f?.b0 ?: map.bg) else if (view == VIEW_ANOMALY) map.bg else null
        val lo = if (sourcesView) (f?.threshold ?: 3f) else map.lo
        val hi = if (sourcesView) MAX_B else map.hi
        var liveMag = Float.NaN
        val lp = livePos
        val lb = liveB
        if (lp != null && lb != null) {
            var x = lb[0]; var y = lb[1]; var z = lb[2]
            if (bgRef != null) { x -= bgRef[0]; y -= bgRef[1]; z -= bgRef[2] }
            val m = sqrt(x * x + y * y + z * z)
            liveMag = m
            if (tracking && m > 1e-6f) {
                liveDir[0] = x / m; liveDir[1] = y / m; liveDir[2] = z / m
                val t = if (sourcesView) ln(max(m, 1e-3f) / lo) / ln(hi / lo) else (m - lo) / (hi - lo)
                Palette.write(t, liveCol, 0)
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
            val mode = when (view) {
                VIEW_SOURCES -> "Source field, log scale"
                VIEW_ANOMALY -> if (map.bg != null) "Cells: anomaly" else "Cells: anomaly needs 8+ cells"
                else -> "Cells: total field"
            }
            act.postStatus(liveMag, bgRef != null, parts.joinToString(" · "), fitText(f), f?.locked == true, lo, hi, mode)
        }
        frameN++
    }

    private fun fitText(f: FitResult?): String {
        if (f == null) return if (map.cellCount < 12) "Sweep slowly to start mapping" else "Looking for a localized source…"
        if (!f.found) return f.note + String.format(Locale.US, " · threshold %.0f µT", f.threshold)
        val worst = f.sources.maxOf { it.sigma }
        val sig = if (worst < 0.005f) "<0.5 cm" else String.format(Locale.US, "±%.1f cm", worst * 100)
        val n = f.sources.size
        val head = String.format(Locale.US, "%d source%s · %s · fit %d%%", n, if (n == 1) "" else "s", sig, (f.explained * 100).toInt())
        return head + if (f.locked) " · Locked: you can stop sampling" else " · keep sweeping around it"
    }

    private fun drawMarker(src: Source) {
        val m = src.strength
        if (m < 1e-9f) return
        for (k in 0..2) tmpD[k] = src.m[k] / m
        for (k in 0..2) tmpP[k] = src.pos[k] + tmpD[k] * 0.012f
        arrows.drawOne(vp, tmpP, tmpD, red, 0.012f, 0.024f)
        for (k in 0..2) { tmpP[k] = src.pos[k] - tmpD[k] * 0.012f; tmpD[k] = -tmpD[k] }
        arrows.drawOne(vp, tmpP, tmpD, blue, 0.012f, 0.024f)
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
