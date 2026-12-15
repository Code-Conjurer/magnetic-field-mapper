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
        const val CX = 0.20f       // fog block width/depth (m)
        const val CY = 0.10f       // fog block height (m)
        const val SPREAD = 2       // rings of fog grown sideways past the sampled area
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
     * The fog grid: fine cells merged into coarse 20 × 10 × 20 cm blocks (wide and
     * flat), then grown sideways by [SPREAD] rings so the fog reaches past where you
     * sampled, fading out ring by ring. Each block holds a mean field and a colour
     * value t in 0..1: strength above the background (anomaly) or total strength.
     */
    fun grid(anomaly: Boolean): CellGrid {
        dirty = false
        val n = list.size
        val bg = if (anomaly) background() else null
        val vals = FloatArray(n)
        val mean = FloatArray(3 * n)
        for (i in 0 until n) {
            val c = list[i]
            val bx = (c.bx / c.n).toFloat(); val by = (c.by / c.n).toFloat(); val bz = (c.bz / c.n).toFloat()
            mean[3 * i] = bx; mean[3 * i + 1] = by; mean[3 * i + 2] = bz
            var x = bx; var y = by; var z = bz
            if (bg != null) { x -= bg[0]; y -= bg[1]; z -= bg[2] }
            vals[i] = sqrt(x * x + y * y + z * z)
        }
        val s = vals.copyOf().also { it.sort() }
        fun pct(p: Float) = s[min(n - 1, (p * (n - 1)).toInt())]
        var lo: Float; var hi: Float
        if (anomaly) {
            lo = 0f
            hi = if (n > 0) max(5f, pct(0.97f)) else 5f
        } else {
            lo = if (n > 0) pct(0.03f) else 40f
            hi = if (n > 0) pct(0.97f) else 60f
            if (hi - lo < 5f) { val mid = (hi + lo) / 2; lo = mid - 2.5f; hi = mid + 2.5f }
        }

        // Merge fine cells into coarse blocks: [bx, by, bz, t, count, fade, ix, iy, iz]
        val blocks = LinkedHashMap<Long, FloatArray>()
        for (i in 0 until n) {
            val c = list[i]
            val ix = floor((c.ix + 0.5f) * VOX / CX).toInt()
            val iy = floor((c.iy + 0.5f) * VOX / CY).toInt()
            val iz = floor((c.iz + 0.5f) * VOX / CX).toInt()
            val e = blocks.getOrPut(CellGrid.key(ix, iy, iz)) {
                floatArrayOf(0f, 0f, 0f, 0f, 0f, 1f, ix.toFloat(), iy.toFloat(), iz.toFloat())
            }
            e[0] += mean[3 * i]; e[1] += mean[3 * i + 1]; e[2] += mean[3 * i + 2]
            e[3] += ((vals[i] - lo) / (hi - lo)).coerceIn(0f, 1f)
            e[4] += 1f
        }
        for (e in blocks.values) { val k = e[4]; e[0] /= k; e[1] /= k; e[2] /= k; e[3] /= k; e[4] = 1f }

        // Grow sideways: each ring takes the average of its filled horizontal neighbours.
        for (ring in 1..SPREAD) {
            val pending = HashMap<Long, FloatArray>()
            for (e in blocks.values) {
                val ix = e[6].toInt(); val iy = e[7].toInt(); val iz = e[8].toInt()
                for (dx in -1..1) for (dz in -1..1) {
                    if (dx == 0 && dz == 0) continue
                    val k = CellGrid.key(ix + dx, iy, iz + dz)
                    if (blocks.containsKey(k)) continue
                    val p = pending.getOrPut(k) {
                        floatArrayOf(0f, 0f, 0f, 0f, 0f, 1f - ring / (SPREAD + 1f), (ix + dx).toFloat(), iy.toFloat(), (iz + dz).toFloat())
                    }
                    p[0] += e[0]; p[1] += e[1]; p[2] += e[2]; p[3] += e[3]; p[4] += 1f
                }
            }
            for ((k, p) in pending) {
                val c = p[4]; p[0] /= c; p[1] /= c; p[2] /= c; p[3] /= c; p[4] = 1f
                blocks[k] = p
            }
        }

        val g = CellGrid(blocks.size, CX, CY, CX)
        var i = 0
        for (e in blocks.values) {
            g.put(i, e[6].toInt(), e[7].toInt(), e[8].toInt(), e[0], e[1], e[2])
            g.t[i] = e[3]
            g.fade[i] = e[5]
            i++
        }
        g.lo = lo; g.hi = hi; g.bg = bg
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

/** Open-addressing table from block index to that block's mean field, colour value and edge fade. */
class CellGrid(val n: Int, val vx: Float, val vy: Float, val vz: Float) {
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
    val fade = FloatArray(n)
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
