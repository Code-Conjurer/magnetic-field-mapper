package dev.codeconjurer.magmapper

import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Samples grouped into 5 cm cells. No raw samples are kept: each cell holds running
 * sums, and stops accepting readings once it has [CAP] of them, so re-sweeping an
 * area costs nothing and memory grows with the area covered, not with time.
 * Only touched from the GL thread.
 */
class FieldMap {
    companion object {
        const val MAX = 20_000     // cells (≈ 2.5 m³ at 5 cm); about 2 MB at most
        const val CAP = 24         // samples per cell before it counts as covered
        const val VOX = 0.05f
    }

    private class Cell(val ix: Int, val iy: Int, val iz: Int) {
        var bx = 0.0; var by = 0.0; var bz = 0.0
        var sq = 0.0               // Σ|b|², for the per-cell spread
        var n = 0
    }

    private val cells = HashMap<Long, Cell>()
    private val list = ArrayList<Cell>()

    val cellCount: Int get() = list.size
    var fullCells = 0
        private set
    var kept = 0                   // samples folded into a cell
        private set
    var skipped = 0                // samples dropped because their cell was covered
        private set
    var dirty = false

    /** Returns false when the sample was dropped (cell already covered, or map full). */
    fun add(px: Float, py: Float, pz: Float, b: FloatArray): Boolean {
        val ix = floor(px / VOX).toInt(); val iy = floor(py / VOX).toInt(); val iz = floor(pz / VOX).toInt()
        val k = CellGrid.key(ix, iy, iz)
        var c = cells[k]
        if (c == null) {
            if (list.size >= MAX) { skipped++; return false }
            c = Cell(ix, iy, iz)
            cells[k] = c
            list.add(c)
        }
        if (c.n >= CAP) { skipped++; return false }
        c.bx += b[0]; c.by += b[1]; c.bz += b[2]
        c.sq += (b[0] * b[0] + b[1] * b[1] + b[2] * b[2]).toDouble()
        c.n++
        if (c.n == CAP) fullCells++
        kept++
        dirty = true
        return true
    }

    fun clear() {
        cells.clear(); list.clear()
        fullCells = 0; kept = 0; skipped = 0
        dirty = true
    }

    /** Per-axis median of the cell means: a robust background estimate. */
    fun background(): FloatArray? {
        val n = list.size
        if (n < 8) return null
        fun med(f: (Cell) -> Double): Float {
            val a = DoubleArray(n) { f(list[it]) }
            a.sort()
            return (if (n % 2 == 1) a[n / 2] else (a[n / 2 - 1] + a[n / 2]) / 2).toFloat()
        }
        return floatArrayOf(med { it.bx / it.n }, med { it.by / it.n }, med { it.bz / it.n })
    }

    /**
     * A compact, allocation-free lookup of every cell's mean field plus a colour
     * value t in 0..1: strength above the background (anomaly) or total strength.
     */
    fun grid(anomaly: Boolean): CellGrid {
        dirty = false
        val n = list.size
        val g = CellGrid(n, VOX)
        val bg = if (anomaly) background() else null
        val vals = FloatArray(n)
        for (i in 0 until n) {
            val c = list[i]
            val bx = (c.bx / c.n).toFloat(); val by = (c.by / c.n).toFloat(); val bz = (c.bz / c.n).toFloat()
            g.put(i, c.ix, c.iy, c.iz, bx, by, bz)
            var x = bx; var y = by; var z = bz
            if (bg != null) { x -= bg[0]; y -= bg[1]; z -= bg[2] }
            vals[i] = sqrt(x * x + y * y + z * z)
        }
        val s = vals.copyOf().also { it.sort() }
        fun pct(p: Float) = s[min(n - 1, (p * (n - 1)).toInt())]
        if (anomaly) {
            g.lo = 0f
            g.hi = if (n > 0) max(5f, pct(0.97f)) else 5f
        } else {
            g.lo = if (n > 0) pct(0.03f) else 40f
            g.hi = if (n > 0) pct(0.97f) else 60f
            if (g.hi - g.lo < 5f) { val mid = (g.hi + g.lo) / 2; g.lo = mid - 2.5f; g.hi = mid + 2.5f }
        }
        for (i in 0 until n) g.t[i] = ((vals[i] - g.lo) / (g.hi - g.lo)).coerceIn(0f, 1f)
        g.bg = bg
        return g
    }

    /** For export: px, py, pz (cell centre), bx, by, bz, spread (µT), n per cell. */
    fun exportRows(): FloatArray {
        val n = list.size
        val out = FloatArray(8 * n)
        for (i in 0 until n) {
            val e = list[i]
            val bx = e.bx / e.n; val by = e.by / e.n; val bz = e.bz / e.n
            val spread = sqrt(max(0.0, e.sq / e.n - (bx * bx + by * by + bz * bz)))
            val o = 8 * i
            out[o] = (e.ix + 0.5f) * VOX; out[o + 1] = (e.iy + 0.5f) * VOX; out[o + 2] = (e.iz + 0.5f) * VOX
            out[o + 3] = bx.toFloat(); out[o + 4] = by.toFloat(); out[o + 5] = bz.toFloat()
            out[o + 6] = spread.toFloat(); out[o + 7] = e.n.toFloat()
        }
        return out
    }
}

/** Open-addressing table from cell index to that cell's mean field and colour value. */
class CellGrid(val n: Int, val vox: Float) {
    companion object {
        private const val EMPTY = Long.MIN_VALUE
        fun key(ix: Int, iy: Int, iz: Int): Long =
            ((ix + 1_000_000).toLong() shl 42) or ((iy + 1_000_000).toLong() shl 21) or (iz + 1_000_000).toLong()
    }

    private val bits: Int
    private val keys: LongArray
    private val slot: IntArray
    val b = FloatArray(3 * n)
    val t = FloatArray(n)
    val idx = IntArray(3 * n)
    var lo = 0f
    var hi = 1f
    var bg: FloatArray? = null

    init {
        var cap = 16
        var bb = 4
        while (cap < n * 2) { cap = cap shl 1; bb++ }
        bits = bb
        keys = LongArray(cap) { EMPTY }
        slot = IntArray(cap)
    }

    private fun home(k: Long): Int = ((k * -7046029254386353131L) ushr (64 - bits)).toInt()

    fun put(i: Int, ix: Int, iy: Int, iz: Int, bx: Float, by: Float, bz: Float) {
        val k = key(ix, iy, iz)
        val mask = keys.size - 1
        var h = home(k)
        while (keys[h] != EMPTY && keys[h] != k) h = (h + 1) and mask
        keys[h] = k; slot[h] = i
        b[3 * i] = bx; b[3 * i + 1] = by; b[3 * i + 2] = bz
        idx[3 * i] = ix; idx[3 * i + 1] = iy; idx[3 * i + 2] = iz
    }

    fun find(ix: Int, iy: Int, iz: Int): Int {
        val k = key(ix, iy, iz)
        val mask = keys.size - 1
        var h = home(k)
        while (true) {
            val v = keys[h]
            if (v == EMPTY) return -1
            if (v == k) return slot[h]
            h = (h + 1) and mask
        }
    }
}
