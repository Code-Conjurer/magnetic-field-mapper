package dev.codeconjurer.magmapper

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/** A fitted point dipole: position (m), moment (A·m²), 1-sigma position uncertainty (m). */
class Source(val pos: FloatArray, val m: FloatArray, val sigma: Float) {
    val strength: Float get() = sqrt(m[0] * m[0] + m[1] * m[1] + m[2] * m[2])
}

class FitResult(
    val sources: List<Source>,
    val b0: FloatArray?,          // fitted uniform background (µT)
    val explained: Float,         // share of the anomaly the sources explain, 0..1
    val anomalous: Int,           // cells above the detection threshold
    val threshold: Float,         // detection threshold (µT above background)
    val stable: Int,              // consecutive fits in which every source stayed put
    val note: String,
) {
    val found: Boolean get() = sources.isNotEmpty()
    val locked: Boolean get() = found && stable >= 3 && anomalous >= 15 && explained >= 0.85f && sources.all { it.sigma < 0.015f }
}

/**
 * Finds localized magnetic sources in the cell map.
 *
 * Model: B(r) = B0 + Σ_k G(r − s_k)·m_k, with G the point-dipole kernel.
 * B0 and the moments m_k are linear, so they are solved exactly for any set of
 * positions s_k (variable projection); the positions are refined with
 * Levenberg–Marquardt. Sources are added one at a time while each clearly
 * improves the fit (up to 3).
 */
class SourceFitter {
    private var prev: FitResult? = null
    private var stable = 0

    fun reset() { prev = null; stable = 0 }

    // working set
    private var nw = 0
    private var wp = DoubleArray(0)   // positions, 3 per cell
    private var wb = DoubleArray(0)   // fields, 3 per cell
    private var ww = DoubleArray(0)   // weights

    private class Lin(val x: DoubleArray, val ssr: Double)

    fun fit(cellPos: FloatArray, cellB: FloatArray, cellN: IntArray): FitResult {
        val n = cellN.size
        if (n < 12) return none("Keep sweeping: not enough cells yet", 0f)

        val b0 = floatArrayOf(median(cellB, 0, n), median(cellB, 1, n), median(cellB, 2, n))
        val dev = FloatArray(n) {
            val dx = cellB[3 * it] - b0[0]; val dy = cellB[3 * it + 1] - b0[1]; val dz = cellB[3 * it + 2] - b0[2]
            sqrt(dx * dx + dy * dy + dz * dz)
        }
        val noise = 1.4826f * dev.copyOf().also { it.sort() }[n / 2]
        val thr = max(3f, 5f * noise)
        val anom = (0 until n).filter { dev[it] > thr }.sortedByDescending { dev[it] }.take(400)
        if (anom.size < 6) return none("No localized source yet", thr)

        // Working set: every anomalous cell plus an even sample of quiet ones.
        val quiet = (0 until n).filter { dev[it] <= thr }
        val stride = max(1, quiet.size / 300)
        val idx = anom + quiet.filterIndexed { i, _ -> i % stride == 0 }
        nw = idx.size
        wp = DoubleArray(3 * nw); wb = DoubleArray(3 * nw); ww = DoubleArray(nw)
        for ((j, i) in idx.withIndex()) {
            for (c in 0..2) { wp[3 * j + c] = cellPos[3 * i + c].toDouble(); wb[3 * j + c] = cellB[3 * i + c].toDouble() }
            ww[j] = min(cellN[i], 10).toDouble()
        }
        val cx = anom.sumOf { cellPos[3 * it].toDouble() } / anom.size
        val cy = anom.sumOf { cellPos[3 * it + 1].toDouble() } / anom.size
        val cz = anom.sumOf { cellPos[3 * it + 2].toDouble() } / anom.size

        var pos = DoubleArray(0)
        var best = solve(pos) ?: return none("No localized source yet", thr)
        val ssr0 = best.ssr
        var jtj = DoubleArray(0)

        for (k in 1..3) {
            // Seed the next source around the worst-explained cell.
            val peak = worstCell(pos, best.x)
            var seedBest: DoubleArray? = null
            var seedSsr = Double.MAX_VALUE
            for (cand in candidates(wp[3 * peak], wp[3 * peak + 1], wp[3 * peak + 2])) {
                val trial = pos + cand
                val l = solve(trial) ?: continue
                if (l.ssr < seedSsr) { seedSsr = l.ssr; seedBest = trial }
            }
            val seed = seedBest ?: break
            val (refined, lin, h) = refine(seed) ?: break
            // Must be a clear improvement and explain a real share of the original anomaly...
            if (lin.ssr > best.ssr * 0.75 || best.ssr - lin.ssr < 0.05 * ssr0) break
            // ...and be seen above threshold by several cells, not one noisy cell.
            if (support(refined, lin.x, k - 1, thr.toDouble()) < 4) break
            var sane = true
            for (j in 0 until k) {
                val dx = refined[3 * j] - cx; val dy = refined[3 * j + 1] - cy; val dz = refined[3 * j + 2] - cz
                if (sqrt(dx * dx + dy * dy + dz * dz) > 1.5) sane = false
            }
            if (!sane) break
            pos = refined; best = lin; jtj = h
        }

        val k = pos.size / 3
        val explained = if (ssr0 > 0) (1 - best.ssr / ssr0).toFloat().coerceIn(0f, 1f) else 0f
        if (k == 0 || explained < 0.6f) {
            reset()
            return FitResult(emptyList(), b0, explained, anom.size, thr, 0,
                "Anomaly found, no clear source yet: sweep around it")
        }

        // Position uncertainty from the curvature of the fit.
        val p = 3 * k
        val dof = max(1, 3 * nw - 3 - 3 * k - p)
        val s2 = best.ssr / dof
        val cov = invert(jtj, p)
        val sources = (0 until k).map { j ->
            var v = 0.0
            if (cov != null) for (t in 0..2) v = max(v, cov[(3 * j + t) * p + 3 * j + t])
            val sigma = if (cov != null) sqrt(max(0.0, v * s2)).toFloat() else 1f
            Source(
                floatArrayOf(pos[3 * j].toFloat(), pos[3 * j + 1].toFloat(), pos[3 * j + 2].toFloat()),
                floatArrayOf(best.x[3 + 3 * j].toFloat(), best.x[4 + 3 * j].toFloat(), best.x[5 + 3 * j].toFloat()),
                sigma,
            )
        }

        // Stability: same number of sources, each within max(1 cm, its sigma) of before.
        val pr = prev
        stable = if (pr != null && pr.sources.size == k && sources.all { s ->
                pr.sources.minOf { dist(it.pos, s.pos) } < max(0.01f, s.sigma)
            }) stable + 1 else 1
        val b0fit = floatArrayOf(best.x[0].toFloat(), best.x[1].toFloat(), best.x[2].toFloat())
        val r = FitResult(sources, b0fit, explained, anom.size, thr, stable, "")
        prev = r
        return r
    }

    private fun none(note: String, thr: Float): FitResult {
        reset()
        return FitResult(emptyList(), null, 0f, 0, thr, 0, note)
    }

    private fun dist(a: FloatArray, b: FloatArray): Float {
        val dx = a[0] - b[0]; val dy = a[1] - b[1]; val dz = a[2] - b[2]
        return sqrt(dx * dx + dy * dy + dz * dz)
    }

    private fun median(a: FloatArray, c: Int, n: Int): Float {
        val v = FloatArray(n) { a[3 * it + c] }
        v.sort()
        return if (n % 2 == 1) v[n / 2] else (v[n / 2 - 1] + v[n / 2]) / 2f
    }

    private fun candidates(x: Double, y: Double, z: Double): List<DoubleArray> {
        val dirs = ArrayList<DoubleArray>()
        for (a in -1..1) for (b in -1..1) for (c in -1..1) {
            if (a == 0 && b == 0 && c == 0) continue
            if (abs(a) + abs(b) + abs(c) == 2) continue // 6 faces + 8 corners
            val l = sqrt((a * a + b * b + c * c).toDouble())
            dirs.add(doubleArrayOf(a / l, b / l, c / l))
        }
        val out = ArrayList<DoubleArray>()
        out.add(doubleArrayOf(x, y, z))
        for (d in doubleArrayOf(0.04, 0.10, 0.20)) for (u in dirs) out.add(doubleArrayOf(x + d * u[0], y + d * u[1], z + d * u[2]))
        return out
    }

    /** Dipole kernel for cell i and source at (sx,sy,sz), written row-major into g[o..o+8]. */
    private fun kernel(i: Int, sx: Double, sy: Double, sz: Double, g: DoubleArray, o: Int) {
        var dx = wp[3 * i] - sx; var dy = wp[3 * i + 1] - sy; var dz = wp[3 * i + 2] - sz
        val r = sqrt(dx * dx + dy * dy + dz * dz)
        if (r < 1e-9) { dx = 0.0; dy = 1.0; dz = 0.0 } else { dx /= r; dy /= r; dz /= r }
        val d = max(r, 0.01)
        val f = 0.1 / (d * d * d)          // µ0/4π · 1e6, so m in A·m² gives µT
        val u = doubleArrayOf(dx, dy, dz)
        for (a in 0..2) for (b in 0..2) g[o + 3 * a + b] = f * (3 * u[a] * u[b] - if (a == b) 1.0 else 0.0)
    }

    private fun solve(pos: DoubleArray): Lin? {
        val k = pos.size / 3
        val q = 3 + 3 * k
        val ata = DoubleArray(q * q)
        val aty = DoubleArray(q)
        val row = DoubleArray(q)
        val g = DoubleArray(9 * k)
        for (i in 0 until nw) {
            for (j in 0 until k) kernel(i, pos[3 * j], pos[3 * j + 1], pos[3 * j + 2], g, 9 * j)
            val w = ww[i]
            for (c in 0..2) {
                row.fill(0.0); row[c] = 1.0
                for (j in 0 until k) for (t in 0..2) row[3 + 3 * j + t] = g[9 * j + 3 * c + t]
                val y = wb[3 * i + c]
                for (a in 0 until q) {
                    val ra = w * row[a]
                    if (ra == 0.0) continue
                    aty[a] += ra * y
                    for (b in 0 until q) ata[a * q + b] += ra * row[b]
                }
            }
        }
        for (a in 3 until q) ata[a * q + a] += 1e-9
        val x = gauss(ata, aty, q) ?: return null
        var ssr = 0.0
        for (i in 0 until nw) {
            for (j in 0 until k) kernel(i, pos[3 * j], pos[3 * j + 1], pos[3 * j + 2], g, 9 * j)
            for (c in 0..2) {
                var pred = x[c]
                for (j in 0 until k) for (t in 0..2) pred += g[9 * j + 3 * c + t] * x[3 + 3 * j + t]
                val e = wb[3 * i + c] - pred
                ssr += ww[i] * e * e
            }
        }
        return Lin(x, ssr)
    }

    private fun residual(pos: DoubleArray, x: DoubleArray): DoubleArray {
        val k = pos.size / 3
        val g = DoubleArray(9 * k)
        val r = DoubleArray(3 * nw)
        for (i in 0 until nw) {
            for (j in 0 until k) kernel(i, pos[3 * j], pos[3 * j + 1], pos[3 * j + 2], g, 9 * j)
            val sw = sqrt(ww[i])
            for (c in 0..2) {
                var pred = x[c]
                for (j in 0 until k) for (t in 0..2) pred += g[9 * j + 3 * c + t] * x[3 + 3 * j + t]
                r[3 * i + c] = sw * (wb[3 * i + c] - pred)
            }
        }
        return r
    }

    /** Number of working cells where source j alone predicts more than thr µT. */
    private fun support(pos: DoubleArray, x: DoubleArray, j: Int, thr: Double): Int {
        val g = DoubleArray(9)
        var n = 0
        for (i in 0 until nw) {
            kernel(i, pos[3 * j], pos[3 * j + 1], pos[3 * j + 2], g, 0)
            var s = 0.0
            for (c in 0..2) {
                var v = 0.0
                for (t in 0..2) v += g[3 * c + t] * x[3 + 3 * j + t]
                s += v * v
            }
            if (s > thr * thr) n++
        }
        return n
    }

    private fun worstCell(pos: DoubleArray, x: DoubleArray): Int {
        val r = residual(pos, x)
        var bi = 0; var bv = -1.0
        for (i in 0 until nw) {
            val v = (r[3 * i] * r[3 * i] + r[3 * i + 1] * r[3 * i + 1] + r[3 * i + 2] * r[3 * i + 2]) / ww[i]
            if (v > bv) { bv = v; bi = i }
        }
        return bi
    }

    /** Levenberg–Marquardt on the source positions. Returns positions, linear fit and JᵀJ. */
    private fun refine(start: DoubleArray): Triple<DoubleArray, Lin, DoubleArray>? {
        val p = start.size
        var pos = start.copyOf()
        var lin = solve(pos) ?: return null
        var r = residual(pos, lin.x)
        val m = r.size
        var lambda = 1e-3
        var jtj = DoubleArray(p * p)
        val h = 1e-4
        for (iter in 0 until 30) {
            val jac = Array(p) { a ->
                val pp = pos.copyOf(); pp[a] += h
                val la = solve(pp) ?: return null
                val ra = residual(pp, la.x)
                DoubleArray(m) { (ra[it] - r[it]) / h }
            }
            jtj = DoubleArray(p * p)
            val jtr = DoubleArray(p)
            for (a in 0 until p) {
                for (b in a until p) {
                    var s = 0.0
                    for (t in 0 until m) s += jac[a][t] * jac[b][t]
                    jtj[a * p + b] = s; jtj[b * p + a] = s
                }
                var s = 0.0
                for (t in 0 until m) s += jac[a][t] * r[t]
                jtr[a] = s
            }
            var moved = false
            var stepLen = 0.0
            for (attempt in 0 until 8) {
                val aug = jtj.copyOf()
                for (a in 0 until p) aug[a * p + a] += lambda * jtj[a * p + a] + 1e-12
                val delta = gauss(aug, DoubleArray(p) { -jtr[it] }, p) ?: break
                var len = sqrt(delta.sumOf { it * it })
                if (len > 0.1) { for (a in 0 until p) delta[a] *= 0.1 / len; len = 0.1 }
                val cand = DoubleArray(p) { pos[it] + delta[it] }
                val lc = solve(cand)
                if (lc != null && lc.ssr < lin.ssr) {
                    pos = cand; lin = lc; r = residual(pos, lin.x)
                    lambda = max(lambda / 3, 1e-7)
                    moved = true; stepLen = len
                    break
                }
                lambda *= 4
            }
            if (!moved || stepLen < 1e-5) break
        }
        return Triple(pos, lin, jtj)
    }

    private fun gauss(a0: DoubleArray, b0: DoubleArray, n: Int): DoubleArray? {
        val a = a0.copyOf(); val b = b0.copyOf()
        for (col in 0 until n) {
            var piv = col
            for (r in col + 1 until n) if (abs(a[r * n + col]) > abs(a[piv * n + col])) piv = r
            if (abs(a[piv * n + col]) < 1e-300) return null
            if (piv != col) {
                for (c in 0 until n) { val t = a[col * n + c]; a[col * n + c] = a[piv * n + c]; a[piv * n + c] = t }
                val t = b[col]; b[col] = b[piv]; b[piv] = t
            }
            for (r in col + 1 until n) {
                val f = a[r * n + col] / a[col * n + col]
                if (f == 0.0) continue
                for (c in col until n) a[r * n + c] -= f * a[col * n + c]
                b[r] -= f * b[col]
            }
        }
        val x = DoubleArray(n)
        for (r in n - 1 downTo 0) {
            var s = b[r]
            for (c in r + 1 until n) s -= a[r * n + c] * x[c]
            x[r] = s / a[r * n + r]
        }
        return if (x.all { it.isFinite() }) x else null
    }

    private fun invert(a: DoubleArray, n: Int): DoubleArray? {
        if (n == 0) return null
        val inv = DoubleArray(n * n)
        for (c in 0 until n) {
            val e = DoubleArray(n); e[c] = 1.0
            val col = gauss(a, e, n) ?: return null
            for (r in 0 until n) inv[r * n + c] = col[r]
        }
        return inv
    }
}

/** Turns fitted sources into needles along their field lines (dipole part only). */
object FieldLines {
    private fun field(sources: List<Source>, x: Double, y: Double, z: Double, out: DoubleArray) {
        out[0] = 0.0; out[1] = 0.0; out[2] = 0.0
        for (s in sources) {
            var dx = x - s.pos[0]; var dy = y - s.pos[1]; var dz = z - s.pos[2]
            val r = sqrt(dx * dx + dy * dy + dz * dz)
            if (r < 1e-9) continue
            dx /= r; dy /= r; dz /= r
            val d = max(r, 0.005)
            val f = 0.1 / (d * d * d)
            val mdot = s.m[0] * dx + s.m[1] * dy + s.m[2] * dz
            out[0] += f * (3 * mdot * dx - s.m[0])
            out[1] += f * (3 * mdot * dy - s.m[1])
            out[2] += f * (3 * mdot * dz - s.m[2])
        }
    }

    /**
     * Writes needles (position 3, direction 3, colour 3) into [out] and returns how many.
     * Lines stop where the source's field falls below [cutoff] µT.
     */
    fun build(sources: List<Source>, cutoff: Float, maxB: Float, out: FloatArray, maxCount: Int): Int {
        var count = 0
        val step = 0.006
        val spacing = 0.018
        val rs = 0.02
        val b = DoubleArray(3)
        val logSpan = kotlin.math.ln(maxB / cutoff.toDouble())
        val col = FloatArray(3)
        for (s in sources) {
            val mm = s.strength.toDouble()
            if (mm < 1e-9) continue
            val mh = doubleArrayOf(s.m[0] / mm, s.m[1] / mm, s.m[2] / mm)
            val helper = if (abs(mh[1]) < 0.9) doubleArrayOf(0.0, 1.0, 0.0) else doubleArrayOf(1.0, 0.0, 0.0)
            val e1 = cross(helper, mh).let { v -> val l = sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2]); doubleArrayOf(v[0] / l, v[1] / l, v[2] / l) }
            val e2 = cross(mh, e1)
            val seeds = ArrayList<DoubleArray>()
            seeds.add(mh)
            for ((ring, deg) in doubleArrayOf(25.0, 45.0, 65.0).withIndex()) {
                val th = Math.toRadians(deg)
                for (k in 0 until 8) {
                    val ph = 2 * Math.PI * (k + 0.5 * ring) / 8
                    seeds.add(DoubleArray(3) { cos(th) * mh[it] + sin(th) * (cos(ph) * e1[it] + sin(ph) * e2[it]) })
                }
            }
            for (u in seeds) {
                var x = s.pos[0] + rs * u[0]; var y = s.pos[1] + rs * u[1]; var z = s.pos[2] + rs * u[2]
                var since = 0.0
                for (iter in 0 until 400) {
                    field(sources, x, y, z, b)
                    val m0 = sqrt(b[0] * b[0] + b[1] * b[1] + b[2] * b[2])
                    if (m0 < cutoff) break
                    val mx = x + 0.5 * step * b[0] / m0; val my = y + 0.5 * step * b[1] / m0; val mz = z + 0.5 * step * b[2] / m0
                    field(sources, mx, my, mz, b)
                    val m1 = sqrt(b[0] * b[0] + b[1] * b[1] + b[2] * b[2])
                    if (m1 < 1e-12) break
                    val dx = b[0] / m1; val dy = b[1] / m1; val dz = b[2] / m1
                    x += step * dx; y += step * dy; z += step * dz
                    since += step
                    if (since >= spacing) {
                        since = 0.0
                        if (count >= maxCount) return count
                        val o = count * 9
                        out[o] = x.toFloat(); out[o + 1] = y.toFloat(); out[o + 2] = z.toFloat()
                        out[o + 3] = dx.toFloat(); out[o + 4] = dy.toFloat(); out[o + 5] = dz.toFloat()
                        Palette.write((kotlin.math.ln(m1 / cutoff) / logSpan).toFloat(), col, 0)
                        out[o + 6] = col[0]; out[o + 7] = col[1]; out[o + 8] = col[2]
                        count++
                    }
                    // Arrived back at a pole, or wandered off.
                    if (iter > 4 && sources.any { t ->
                            val ex = x - t.pos[0]; val ey = y - t.pos[1]; val ez = z - t.pos[2]
                            ex * ex + ey * ey + ez * ez < rs * rs * 0.8
                        }) break
                    val fx = x - s.pos[0]; val fy = y - s.pos[1]; val fz = z - s.pos[2]
                    if (fx * fx + fy * fy + fz * fz > 2.25) break
                }
            }
        }
        return count
    }

    private fun cross(a: DoubleArray, b: DoubleArray) =
        doubleArrayOf(a[1] * b[2] - a[2] * b[1], a[2] * b[0] - a[0] * b[2], a[0] * b[1] - a[1] * b[0])
}
