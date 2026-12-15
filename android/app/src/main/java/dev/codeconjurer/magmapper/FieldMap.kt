package dev.codeconjurer.magmapper

import kotlin.math.floor
import kotlin.math.max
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

    private class Cell {
        var px = 0.0; var py = 0.0; var pz = 0.0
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

    private fun key(ix: Int, iy: Int, iz: Int): Long =
        ((ix + 1_000_000).toLong() shl 42) or ((iy + 1_000_000).toLong() shl 21) or (iz + 1_000_000).toLong()

    /** Returns false when the sample was dropped (cell already covered, or map full). */
    fun add(px: Float, py: Float, pz: Float, b: FloatArray): Boolean {
        val k = key(floor(px / VOX).toInt(), floor(py / VOX).toInt(), floor(pz / VOX).toInt())
        var c = cells[k]
        if (c == null) {
            if (list.size >= MAX) { skipped++; return false }
            c = Cell()
            cells[k] = c
            list.add(c)
        }
        if (c.n >= CAP) { skipped++; return false }
        c.px += px; c.py += py; c.pz += pz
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

    /** For export: px, py, pz, bx, by, bz, spread (µT), n per cell. */
    fun exportRows(): FloatArray {
        val n = list.size
        val out = FloatArray(8 * n)
        for (i in 0 until n) {
            val e = list[i]
            val bx = e.bx / e.n; val by = e.by / e.n; val bz = e.bz / e.n
            val spread = sqrt(max(0.0, e.sq / e.n - (bx * bx + by * by + bz * bz)))
            val o = 8 * i
            out[o] = (e.px / e.n).toFloat(); out[o + 1] = (e.py / e.n).toFloat(); out[o + 2] = (e.pz / e.n).toFloat()
            out[o + 3] = bx.toFloat(); out[o + 4] = by.toFloat(); out[o + 5] = bz.toFloat()
            out[o + 6] = spread.toFloat(); out[o + 7] = e.n.toFloat()
        }
        return out
    }
}
