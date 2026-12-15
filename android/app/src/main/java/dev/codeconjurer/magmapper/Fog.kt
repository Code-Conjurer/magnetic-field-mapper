package dev.codeconjurer.magmapper

import java.util.Random
import kotlin.math.cbrt
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Fog particles carried along the field of the fitted sources (dipole part only).
 * They leave each north pole, drift along the field lines and fade where the field
 * drops below the detection threshold. Colour and density follow field strength.
 */
class FogField(private val n: Int) {
    private val px = FloatArray(n); private val py = FloatArray(n); private val pz = FloatArray(n)
    private val age = FloatArray(n); private val life = FloatArray(n)
    private val live = BooleanArray(n)
    private val rnd = Random(7)
    private val b = FloatArray(3)
    private val col = FloatArray(3)

    fun reset() { live.fill(false) }

    private fun field(src: List<Source>, x: Float, y: Float, z: Float, out: FloatArray) {
        out[0] = 0f; out[1] = 0f; out[2] = 0f
        for (s in src) {
            var dx = x - s.pos[0]; var dy = y - s.pos[1]; var dz = z - s.pos[2]
            val r = sqrt(dx * dx + dy * dy + dz * dz)
            if (r < 1e-6f) continue
            dx /= r; dy /= r; dz /= r
            val d = max(r, 0.008f)
            val f = 0.1f / (d * d * d)
            val md = s.m[0] * dx + s.m[1] * dy + s.m[2] * dz
            out[0] += f * (3 * md * dx - s.m[0])
            out[1] += f * (3 * md * dy - s.m[1])
            out[2] += f * (3 * md * dz - s.m[2])
        }
    }

    private fun spawn(i: Int, src: List<Source>, cutoff: Float) {
        val s = src[rnd.nextInt(src.size)]
        val mm = s.strength
        val mh = floatArrayOf(s.m[0] / mm, s.m[1] / mm, s.m[2] / mm)
        var ok = false
        if (rnd.nextFloat() < 0.5f) {
            // Leave from the north pole, within 75° of the moment direction.
            for (t in 0 until 12) {
                val u = randomUnit()
                if (u[0] * mh[0] + u[1] * mh[1] + u[2] * mh[2] > 0.26f) {
                    px[i] = s.pos[0] + 0.02f * u[0]; py[i] = s.pos[1] + 0.02f * u[1]; pz[i] = s.pos[2] + 0.02f * u[2]
                    ok = true; break
                }
            }
        }
        if (!ok) {
            // Anywhere inside the volume where this source stands above the threshold.
            val reach = cbrt(0.2f * mm / cutoff)
            for (t in 0 until 8) {
                val u = randomUnit()
                val r = reach * cbrt(rnd.nextFloat())
                val x = s.pos[0] + r * u[0]; val y = s.pos[1] + r * u[1]; val z = s.pos[2] + r * u[2]
                field(src, x, y, z, b)
                if (b[0] * b[0] + b[1] * b[1] + b[2] * b[2] > cutoff * cutoff) {
                    px[i] = x; py[i] = y; pz[i] = z; ok = true; break
                }
            }
        }
        live[i] = ok
        age[i] = 0f
        life[i] = 1.5f + 2.5f * rnd.nextFloat()
    }

    private fun randomUnit(): FloatArray {
        while (true) {
            val x = rnd.nextFloat() * 2 - 1; val y = rnd.nextFloat() * 2 - 1; val z = rnd.nextFloat() * 2 - 1
            val l = x * x + y * y + z * z
            if (l in 1e-4f..1f) { val s = 1f / sqrt(l); return floatArrayOf(x * s, y * s, z * s) }
        }
    }

    /**
     * Advances every particle by dt seconds and writes the visible ones to [out] as
     * position(3), premultiplied colour(4), size(1). Returns how many were written.
     */
    fun update(src: List<Source>, cutoff: Float, maxB: Float, dt: Float, out: FloatArray): Int {
        if (src.isEmpty()) { reset(); return 0 }
        val logSpan = ln(maxB / cutoff)
        var count = 0
        for (i in 0 until n) {
            if (!live[i] || age[i] > life[i]) { spawn(i, src, cutoff); if (!live[i]) continue }
            field(src, px[i], py[i], pz[i], b)
            val m = sqrt(b[0] * b[0] + b[1] * b[1] + b[2] * b[2])
            if (m < cutoff * 0.7f) { live[i] = false; continue }
            val t = (ln(m / cutoff) / logSpan).coerceIn(0f, 1f)
            val speed = 0.03f + 0.15f * t
            px[i] += b[0] / m * speed * dt; py[i] += b[1] / m * speed * dt; pz[i] += b[2] / m * speed * dt
            age[i] += dt
            // Arrived at a south pole: recycle.
            if (age[i] > 0.2f && src.any { s ->
                    val dx = px[i] - s.pos[0]; val dy = py[i] - s.pos[1]; val dz = pz[i] - s.pos[2]
                    dx * dx + dy * dy + dz * dz < 0.014f * 0.014f
                }) { live[i] = false; continue }

            val fade = min(1f, age[i] / 0.4f) * min(1f, max(0f, life[i] - age[i]) / 0.6f)
            val a = (0.10f + 0.28f * t) * fade
            Palette.write(t, col, 0)
            val o = count * 8
            out[o] = px[i]; out[o + 1] = py[i]; out[o + 2] = pz[i]
            out[o + 3] = col[0] * a; out[o + 4] = col[1] * a; out[o + 5] = col[2] * a; out[o + 6] = a
            out[o + 7] = 0.022f + 0.018f * (1f - t)
            count++
        }
        // A bright core at each source.
        for (s in src) {
            if ((count + 1) * 8 > out.size) break
            val o = count * 8
            out[o] = s.pos[0]; out[o + 1] = s.pos[1]; out[o + 2] = s.pos[2]
            out[o + 3] = 0.95f * 0.7f; out[o + 4] = 0.40f * 0.7f; out[o + 5] = 0.30f * 0.7f; out[o + 6] = 0.7f
            out[o + 7] = 0.04f
            count++
        }
        return count
    }
}
