package dev.codeconjurer.magmapper

import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Raw samples plus a voxel grid of averaged field vectors.
 * Only touched from the GL thread.
 */
class FieldMap {
    companion object {
        const val MAX = 8000
        const val MAX_SAMPLES = 300_000
        val GRIDS = floatArrayOf(0.03f, 0.05f, 0.10f)
    }

    private class Cell {
        var px = 0.0; var py = 0.0; var pz = 0.0
        var bx = 0.0; var by = 0.0; var bz = 0.0
        var n = 0
    }

    var gridIndex = 1
        private set
    val vox: Float get() = GRIDS[gridIndex]

    private var s = FloatArray(7 * 4096)
    var sampleCount = 0
        private set

    private val cells = HashMap<Long, Cell>()
    private val list = ArrayList<Cell>()
    val cellCount: Int get() = list.size

    var dirty = true

    /** Per-instance data for the renderer: position(3), unit direction(3), colour(3). */
    val inst = FloatArray(MAX * 9)
    var count = 0
        private set
    var lo = 40f
        private set
    var hi = 60f
        private set
    var bg: FloatArray? = null
        private set

    fun add(t: Float, px: Float, py: Float, pz: Float, b: FloatArray) {
        if (sampleCount < MAX_SAMPLES) {
            if ((sampleCount + 1) * 7 > s.size) s = s.copyOf(s.size * 2)
            val o = sampleCount * 7
            s[o] = t; s[o + 1] = px; s[o + 2] = py; s[o + 3] = pz
            s[o + 4] = b[0]; s[o + 5] = b[1]; s[o + 6] = b[2]
            sampleCount++
        }
        bin(px, py, pz, b[0], b[1], b[2])
    }

    private fun key(ix: Int, iy: Int, iz: Int): Long =
        ((ix + 1_000_000).toLong() shl 42) or ((iy + 1_000_000).toLong() shl 21) or (iz + 1_000_000).toLong()

    private fun bin(px: Float, py: Float, pz: Float, bx: Float, by: Float, bz: Float) {
        val v = vox
        val k = key(floor(px / v).toInt(), floor(py / v).toInt(), floor(pz / v).toInt())
        var c = cells[k]
        if (c == null) {
            if (list.size >= MAX) return
            c = Cell()
            cells[k] = c
            list.add(c)
        }
        c.px += px; c.py += py; c.pz += pz
        c.bx += bx; c.by += by; c.bz += bz
        c.n++
        dirty = true
    }

    fun cycleGrid() {
        gridIndex = (gridIndex + 1) % GRIDS.size
        cells.clear(); list.clear()
        for (i in 0 until sampleCount) {
            val o = i * 7
            bin(s[o + 1], s[o + 2], s[o + 3], s[o + 4], s[o + 5], s[o + 6])
        }
        dirty = true
    }

    fun clear() {
        sampleCount = 0
        cells.clear(); list.clear()
        bg = null; count = 0
        dirty = true
    }

    fun snapshot(): FloatArray = s.copyOf(sampleCount * 7)

    /** Cell centres, mean fields (3 floats each) and sample counts, for the source fitter. */
    fun cells(): Triple<FloatArray, FloatArray, IntArray> {
        val n = list.size
        val p = FloatArray(3 * n); val b = FloatArray(3 * n); val c = IntArray(n)
        for (i in 0 until n) {
            val e = list[i]
            p[3 * i] = (e.px / e.n).toFloat(); p[3 * i + 1] = (e.py / e.n).toFloat(); p[3 * i + 2] = (e.pz / e.n).toFloat()
            b[3 * i] = (e.bx / e.n).toFloat(); b[3 * i + 1] = (e.by / e.n).toFloat(); b[3 * i + 2] = (e.bz / e.n).toFloat()
            c[i] = e.n
        }
        return Triple(p, b, c)
    }

    private fun median(n: Int, f: (Cell) -> Double): Float {
        val a = DoubleArray(n) { f(list[it]) }
        a.sort()
        return (if (n % 2 == 1) a[n / 2] else (a[n / 2 - 1] + a[n / 2]) / 2).toFloat()
    }

    private fun pct(a: FloatArray, p: Float): Float = a[min(a.size - 1, (p * (a.size - 1)).toInt())]

    fun rebuild(anomaly: Boolean) {
        dirty = false
        val n = list.size
        val b = if (n >= 8) floatArrayOf(
            median(n) { it.bx / it.n }, median(n) { it.by / it.n }, median(n) { it.bz / it.n }
        ) else null
        bg = b
        val vals = FloatArray(n)
        for (i in 0 until n) {
            val c = list[i]
            var bx = (c.bx / c.n).toFloat()
            var by = (c.by / c.n).toFloat()
            var bz = (c.bz / c.n).toFloat()
            if (anomaly && b != null) { bx -= b[0]; by -= b[1]; bz -= b[2] }
            val m = sqrt(bx * bx + by * by + bz * bz)
            vals[i] = m
            val o = i * 9
            inst[o] = (c.px / c.n).toFloat()
            inst[o + 1] = (c.py / c.n).toFloat()
            inst[o + 2] = (c.pz / c.n).toFloat()
            if (m > 1e-6f) {
                inst[o + 3] = bx / m; inst[o + 4] = by / m; inst[o + 5] = bz / m
            } else {
                inst[o + 3] = 0f; inst[o + 4] = 1f; inst[o + 5] = 0f
            }
        }
        val sorted = vals.copyOf().also { it.sort() }
        if (anomaly) {
            lo = 0f
            hi = if (n > 0) max(2f, pct(sorted, 0.95f)) else 2f
        } else {
            lo = if (n > 0) pct(sorted, 0.05f) else 40f
            hi = if (n > 0) pct(sorted, 0.95f) else 60f
            if (hi - lo < 5f) {
                val mid = (hi + lo) / 2f
                lo = mid - 2.5f; hi = mid + 2.5f
            }
        }
        for (i in 0 until n) Palette.write((vals[i] - lo) / (hi - lo), inst, i * 9 + 6)
        count = n
    }
}
