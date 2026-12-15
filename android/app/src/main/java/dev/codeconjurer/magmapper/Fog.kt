package dev.codeconjurer.magmapper

import java.util.Random
import kotlin.math.floor
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Fog particles carried along the measured field. They appear inside sampled cells,
 * drift along the field direction interpolated between neighbouring cells, and fade
 * when they leave the sampled area. Colour and density follow the cell colour value.
 */
class FogField(private val n: Int) {
    private val px = FloatArray(n); private val py = FloatArray(n); private val pz = FloatArray(n)
    private val age = FloatArray(n); private val life = FloatArray(n)
    private val live = BooleanArray(n)
    private val rnd = Random(7)
    private val b = FloatArray(3)
    private var tOut = 0f
    private val col = FloatArray(3)

    fun reset() { live.fill(false) }

    /** Trilinear blend of the 8 surrounding cell centres; false outside the sampled area. */
    private fun sample(g: CellGrid, x: Float, y: Float, z: Float): Boolean {
        val fx = x / g.vox - 0.5f; val fy = y / g.vox - 0.5f; val fz = z / g.vox - 0.5f
        val ix = floor(fx).toInt(); val iy = floor(fy).toInt(); val iz = floor(fz).toInt()
        val tx = fx - ix; val ty = fy - iy; val tz = fz - iz
        var w = 0f; var bx = 0f; var by = 0f; var bz = 0f; var tc = 0f
        for (a in 0..1) for (c in 0..1) for (d in 0..1) {
            val i = g.find(ix + a, iy + c, iz + d)
            if (i < 0) continue
            val wi = (if (a == 1) tx else 1 - tx) * (if (c == 1) ty else 1 - ty) * (if (d == 1) tz else 1 - tz)
            if (wi <= 0f) continue
            bx += wi * g.b[3 * i]; by += wi * g.b[3 * i + 1]; bz += wi * g.b[3 * i + 2]
            tc += wi * g.t[i]
            w += wi
        }
        if (w < 0.2f) return false
        b[0] = bx / w; b[1] = by / w; b[2] = bz / w
        tOut = tc / w
        return true
    }

    private fun spawn(i: Int, g: CellGrid) {
        val c = rnd.nextInt(g.n)
        px[i] = (g.idx[3 * c] + rnd.nextFloat()) * g.vox
        py[i] = (g.idx[3 * c + 1] + rnd.nextFloat()) * g.vox
        pz[i] = (g.idx[3 * c + 2] + rnd.nextFloat()) * g.vox
        live[i] = true
        age[i] = 0f
        life[i] = 1.5f + 2.5f * rnd.nextFloat()
    }

    /**
     * Advances every particle by dt seconds and writes the visible ones to [out] as
     * position(3), premultiplied colour(4), size(1). Returns how many were written.
     */
    fun update(g: CellGrid?, dt: Float, out: FloatArray): Int {
        if (g == null || g.n == 0) { reset(); return 0 }
        var count = 0
        for (i in 0 until n) {
            if (!live[i] || age[i] > life[i]) spawn(i, g)
            if (!sample(g, px[i], py[i], pz[i])) { live[i] = false; continue }
            val m = sqrt(b[0] * b[0] + b[1] * b[1] + b[2] * b[2])
            if (m < 1e-6f) { live[i] = false; continue }
            val t = tOut
            val speed = 0.025f + 0.12f * t
            px[i] += b[0] / m * speed * dt; py[i] += b[1] / m * speed * dt; pz[i] += b[2] / m * speed * dt
            age[i] += dt

            val fade = min(1f, age[i] / 0.4f) * min(1f, (life[i] - age[i]).coerceAtLeast(0f) / 0.6f)
            val a = (0.08f + 0.30f * t) * fade
            Palette.write(t, col, 0)
            val o = count * 8
            out[o] = px[i]; out[o + 1] = py[i]; out[o + 2] = pz[i]
            out[o + 3] = col[0] * a; out[o + 4] = col[1] * a; out[o + 5] = col[2] * a; out[o + 6] = a
            out[o + 7] = 0.024f + 0.014f * (1f - t)
            count++
        }
        return count
    }
}
