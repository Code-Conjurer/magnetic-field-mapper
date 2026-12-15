package dev.codeconjurer.magmapper

import java.util.Random
import kotlin.math.floor
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Large fog puffs carried along the measured field. They appear anywhere in the fog
 * grid (sampled blocks plus the rings grown sideways), drift along the field blended
 * between neighbouring blocks, and fade at the grid's edge and near the camera.
 * Colour and density follow the block colour value.
 */
class FogField(private val n: Int) {
    private val px = FloatArray(n); private val py = FloatArray(n); private val pz = FloatArray(n)
    private val age = FloatArray(n); private val life = FloatArray(n)
    private val scale = FloatArray(n); private val seed = FloatArray(n)
    private val live = BooleanArray(n)
    private val rnd = Random(7)
    private val b = FloatArray(3)
    private var tOut = 0f
    private var fadeOut = 0f
    private val col = FloatArray(3)

    fun reset() { live.fill(false) }

    /** Trilinear blend of the 8 surrounding block centres; false outside the fog grid. */
    private fun sample(g: CellGrid, x: Float, y: Float, z: Float): Boolean {
        val fx = x / g.vx - 0.5f; val fy = y / g.vy - 0.5f; val fz = z / g.vz - 0.5f
        val ix = floor(fx).toInt(); val iy = floor(fy).toInt(); val iz = floor(fz).toInt()
        val tx = fx - ix; val ty = fy - iy; val tz = fz - iz
        var w = 0f; var bx = 0f; var by = 0f; var bz = 0f; var tc = 0f; var fc = 0f
        for (a in 0..1) for (c in 0..1) for (d in 0..1) {
            val i = g.find(ix + a, iy + c, iz + d)
            if (i < 0) continue
            val wi = (if (a == 1) tx else 1 - tx) * (if (c == 1) ty else 1 - ty) * (if (d == 1) tz else 1 - tz)
            if (wi <= 0f) continue
            bx += wi * g.b[3 * i]; by += wi * g.b[3 * i + 1]; bz += wi * g.b[3 * i + 2]
            tc += wi * g.t[i]
            fc += wi * g.fade[i]
            w += wi
        }
        if (w < 0.15f) return false
        b[0] = bx / w; b[1] = by / w; b[2] = bz / w
        tOut = tc / w
        // Thin out towards the grid's edge as well as by each block's own fade.
        fadeOut = fc / w * min(1f, w / 0.6f)
        return true
    }

    private fun spawn(i: Int, g: CellGrid) {
        val c = rnd.nextInt(g.n)
        px[i] = (g.idx[3 * c] + rnd.nextFloat()) * g.vx
        py[i] = (g.idx[3 * c + 1] + rnd.nextFloat()) * g.vy
        pz[i] = (g.idx[3 * c + 2] + rnd.nextFloat()) * g.vz
        live[i] = true
        age[i] = 0f
        life[i] = 4f + 5f * rnd.nextFloat()
        scale[i] = 0.75f + 0.5f * rnd.nextFloat()
        seed[i] = rnd.nextFloat() * 10f
    }

    private fun smooth(e0: Float, e1: Float, x: Float): Float {
        val t = ((x - e0) / (e1 - e0)).coerceIn(0f, 1f)
        return t * t * (3 - 2 * t)
    }

    /**
     * Advances every puff by dt seconds and writes the visible ones to [out]:
     * position(3), premultiplied colour(4), half width, half height, seed.
     * [cam] is the camera position, used to fade puffs that come too close.
     */
    fun update(g: CellGrid?, dt: Float, cam: FloatArray, out: FloatArray): Int {
        if (g == null || g.n == 0) { reset(); return 0 }
        val stride = FogRenderer.STRIDE
        var count = 0
        for (i in 0 until n) {
            if (!live[i] || age[i] > life[i]) spawn(i, g)
            if (!sample(g, px[i], py[i], pz[i])) { live[i] = false; continue }
            val m = sqrt(b[0] * b[0] + b[1] * b[1] + b[2] * b[2])
            if (m < 1e-6f) { live[i] = false; continue }
            val t = tOut
            val speed = 0.015f + 0.06f * t
            px[i] += b[0] / m * speed * dt; py[i] += b[1] / m * speed * dt; pz[i] += b[2] / m * speed * dt
            age[i] += dt

            val dx = px[i] - cam[0]; val dy = py[i] - cam[1]; val dz = pz[i] - cam[2]
            val near = smooth(0.35f, 1.0f, sqrt(dx * dx + dy * dy + dz * dz))
            val life01 = min(1f, age[i] / 1.5f) * min(1f, (life[i] - age[i]).coerceAtLeast(0f) / 1.5f)
            val a = (0.05f + 0.17f * t) * life01 * fadeOut * near
            if (a < 0.003f) continue
            Palette.write(t, col, 0)
            val hw = (0.20f + 0.10f * (1f - t)) * scale[i]
            val o = count * stride
            out[o] = px[i]; out[o + 1] = py[i]; out[o + 2] = pz[i]
            out[o + 3] = col[0] * a; out[o + 4] = col[1] * a; out[o + 5] = col[2] * a; out[o + 6] = a
            out[o + 7] = hw
            out[o + 8] = hw * 0.55f
            out[o + 9] = seed[i] + age[i] * 0.04f
            count++
        }
        return count
    }
}
