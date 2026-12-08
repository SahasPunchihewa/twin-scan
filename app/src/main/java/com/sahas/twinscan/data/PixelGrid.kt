package com.sahas.twinscan.data

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min

/**
 * The eight ways a picture can be turned or mirrored without changing its pixels.
 * [swapsAxes] is true when width and height trade places.
 */
enum class Transform(val swapsAxes: Boolean) {
    IDENTITY(false),
    ROTATE_90(true),
    ROTATE_180(false),
    ROTATE_270(true),
    MIRROR(false),
    FLIP(false),
    TRANSPOSE(true),
    TRANSVERSE(true);

    /** Index in a [side]×[side] grid of the cell that lands at ([x], [y]) after this transform. */
    internal fun sourceIndex(x: Int, y: Int, side: Int): Int {
        val last = side - 1
        val sx = when (this) {
            IDENTITY, FLIP -> x
            ROTATE_90, TRANSPOSE -> y
            ROTATE_180, MIRROR -> last - x
            ROTATE_270, TRANSVERSE -> last - y
        }
        val sy = when (this) {
            IDENTITY, MIRROR -> y
            ROTATE_90, TRANSVERSE -> last - x
            ROTATE_180, FLIP -> last - y
            ROTATE_270, TRANSPOSE -> x
        }
        return sy * side + sx
    }
}

/**
 * A tiny square RGB copy of a picture: every cell is the average colour of the part of the
 * picture beneath it. The picture is squeezed to a square, so turning the picture and then
 * shrinking it gives the same grid as shrinking it and then turning the grid.
 */
class PixelGrid(val side: Int, private val rgb: ByteArray) {
    init {
        require(rgb.size == side * side * 3)
    }

    fun transformed(transform: Transform): PixelGrid {
        if (transform == Transform.IDENTITY) return this
        val out = ByteArray(rgb.size)
        var o = 0
        for (y in 0 until side) {
            for (x in 0 until side) {
                val s = transform.sourceIndex(x, y, side) * 3
                out[o++] = rgb[s]
                out[o++] = rgb[s + 1]
                out[o++] = rgb[s + 2]
            }
        }
        return PixelGrid(side, out)
    }

    /**
     * 64-bit perceptual hash: the low-frequency DCT coefficients of the brightness, each
     * compared with their median. Pictures that look alike have hashes a few bits apart.
     */
    fun perceptualHash(): Long {
        val n = side
        val cos = cosineTable(n)
        // Rows first: rows[y * F + u] = sum over x of luma(x, y) * cos(u, x).
        val rows = FloatArray(n * HASH_FREQS)
        for (y in 0 until n) {
            for (x in 0 until n) {
                val i = (y * n + x) * 3
                val luma = 0.299f * (rgb[i].toInt() and 0xff) +
                    0.587f * (rgb[i + 1].toInt() and 0xff) +
                    0.114f * (rgb[i + 2].toInt() and 0xff)
                for (u in 0 until HASH_FREQS) rows[y * HASH_FREQS + u] += luma * cos[u * n + x]
            }
        }
        val coeffs = FloatArray(HASH_FREQS * HASH_FREQS)
        for (v in 0 until HASH_FREQS) {
            for (u in 0 until HASH_FREQS) {
                var sum = 0f
                for (y in 0 until n) sum += rows[y * HASH_FREQS + u] * cos[v * n + y]
                coeffs[v * HASH_FREQS + u] = sum
            }
        }
        // Leave out the DC term (overall brightness) when picking the median.
        val median = coeffs.copyOfRange(1, coeffs.size).also { it.sort() }[31]
        var hash = 0L
        for (i in coeffs.indices) if (coeffs[i] > median) hash = hash or (1L shl i)
        return hash
    }

    /** True when the two grids show the same picture, allowing for re-compression noise. */
    fun looksLike(other: PixelGrid): Boolean {
        require(other.side == side)
        var total = 0L
        var outliers = 0
        for (i in rgb.indices step 3) {
            var worst = 0
            for (c in 0 until 3) {
                val d = abs((rgb[i + c].toInt() and 0xff) - (other.rgb[i + c].toInt() and 0xff))
                total += d
                if (d > worst) worst = d
            }
            if (worst > OUTLIER_DIFF) outliers++
        }
        val cells = side * side
        return total.toDouble() / rgb.size <= MAX_MEAN_DIFF && outliers.toDouble() / cells <= MAX_OUTLIER_SHARE
    }

    companion object {
        /** Grid size used for matching. */
        const val SIDE = 64

        private const val HASH_FREQS = 8
        /** Average difference per colour channel (0–255) still treated as the same picture. */
        private const val MAX_MEAN_DIFF = 6.0
        /** A cell differing by more than this in any channel counts as changed. */
        private const val OUTLIER_DIFF = 40
        /** Share of changed cells still treated as the same picture. */
        private const val MAX_OUTLIER_SHARE = 0.01

        private val cosineTables = HashMap<Int, FloatArray>()

        private fun cosineTable(n: Int): FloatArray = synchronized(cosineTables) {
            cosineTables.getOrPut(n) {
                FloatArray(HASH_FREQS * n) { i ->
                    val u = i / n
                    val x = i % n
                    cos(Math.PI * u * (2 * x + 1) / (2 * n)).toFloat()
                }
            }
        }

        /**
         * Shrinks [width]×[height] ARGB pixels to a [side]×[side] grid by area averaging, so
         * every source pixel counts in proportion to how much of a cell it covers.
         */
        fun fromPixels(argb: IntArray, width: Int, height: Int, side: Int = SIDE): PixelGrid {
            require(width > 0 && height > 0 && argb.size >= width * height)
            val xs = Axis(width, side)
            val ys = Axis(height, side)

            // Horizontal pass: each source row becomes `side` averaged cells.
            val rows = FloatArray(height * side * 3)
            for (y in 0 until height) {
                val rowStart = y * width
                for (cx in 0 until side) {
                    var r = 0f
                    var g = 0f
                    var b = 0f
                    var w = xs.offset[cx]
                    for (x in xs.from[cx] until xs.to[cx]) {
                        val p = argb[rowStart + x]
                        val weight = xs.weights[w++]
                        r += weight * (p shr 16 and 0xff)
                        g += weight * (p shr 8 and 0xff)
                        b += weight * (p and 0xff)
                    }
                    val o = (y * side + cx) * 3
                    rows[o] = r
                    rows[o + 1] = g
                    rows[o + 2] = b
                }
            }

            // Vertical pass.
            val out = ByteArray(side * side * 3)
            for (cy in 0 until side) {
                for (cx in 0 until side) {
                    var r = 0f
                    var g = 0f
                    var b = 0f
                    var w = ys.offset[cy]
                    for (y in ys.from[cy] until ys.to[cy]) {
                        val weight = ys.weights[w++]
                        val i = (y * side + cx) * 3
                        r += weight * rows[i]
                        g += weight * rows[i + 1]
                        b += weight * rows[i + 2]
                    }
                    val o = (cy * side + cx) * 3
                    out[o] = toByte(r)
                    out[o + 1] = toByte(g)
                    out[o + 2] = toByte(b)
                }
            }
            return PixelGrid(side, out)
        }

        private fun toByte(value: Float): Byte = (value + 0.5f).toInt().coerceIn(0, 255).toByte()
    }

    /** Which source pixels, and how much of each, make up every cell along one axis. */
    private class Axis(source: Int, cells: Int) {
        val from = IntArray(cells)
        val to = IntArray(cells)
        val offset = IntArray(cells)
        val weights: FloatArray

        init {
            val scale = source.toDouble() / cells
            val list = ArrayList<Float>()
            for (i in 0 until cells) {
                val start = i * scale
                val end = (i + 1) * scale
                val a = floor(start).toInt()
                val b = min(source, ceil(end).toInt())
                from[i] = a
                to[i] = b
                offset[i] = list.size
                for (j in a until b) {
                    list += ((min(end, j + 1.0) - max(start, j.toDouble())) / scale).toFloat()
                }
            }
            weights = list.toFloatArray()
        }
    }
}

/**
 * The turns and flips that can map a [w2]×[h2] picture onto a [w1]×[h1] one. Pictures that
 * are nearly square could be either way round, so all eight are allowed.
 */
fun allowedTransforms(w1: Int, h1: Int, w2: Int, h2: Int): List<Transform> {
    val r1 = w1.toDouble() / h1
    val r2 = w2.toDouble() / h2
    fun close(a: Double, b: Double) = abs(a - b) <= ASPECT_TOLERANCE * max(a, b)
    val same = close(r1, r2)
    val swapped = close(r1, 1 / r2)
    return Transform.entries.filter { (same && !it.swapsAxes) || (swapped && it.swapsAxes) }
}

private const val ASPECT_TOLERANCE = 0.02
