package com.sahas.twinscan.data

import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PixelGridTest {

    /** A smooth but asymmetric test picture, as ARGB pixels. */
    private fun picture(width: Int, height: Int, seed: Int = 1): IntArray {
        val random = Random(seed)
        val blobs = List(6) { Triple(random.nextDouble(), random.nextDouble(), random.nextInt(0xffffff)) }
        return IntArray(width * height) { i ->
            val x = (i % width).toDouble() / width
            val y = (i / width).toDouble() / height
            var r = 40.0 + 120 * x
            var g = 30.0 + 150 * y * y
            var b = 60.0
            for ((bx, by, color) in blobs) {
                val d = (x - bx) * (x - bx) + (y - by) * (y - by)
                val weight = kotlin.math.exp(-d * 40)
                r += weight * (color shr 16 and 0xff)
                g += weight * (color shr 8 and 0xff)
                b += weight * (color and 0xff)
            }
            fun c(v: Double) = v.toInt().coerceIn(0, 255)
            (0xff shl 24) or (c(r) shl 16) or (c(g) shl 8) or c(b)
        }
    }

    /** Turns raw pixels, independently of [PixelGrid.transformed]. */
    private fun turnPixels(argb: IntArray, width: Int, height: Int, t: Transform): Triple<IntArray, Int, Int> {
        val outW = if (t.swapsAxes) height else width
        val outH = if (t.swapsAxes) width else height
        val out = IntArray(argb.size)
        for (y in 0 until outH) for (x in 0 until outW) {
            val (sx, sy) = when (t) {
                Transform.IDENTITY -> x to y
                Transform.ROTATE_90 -> y to (height - 1 - x)
                Transform.ROTATE_180 -> (width - 1 - x) to (height - 1 - y)
                Transform.ROTATE_270 -> (width - 1 - y) to x
                Transform.MIRROR -> (width - 1 - x) to y
                Transform.FLIP -> x to (height - 1 - y)
                Transform.TRANSPOSE -> y to x
                Transform.TRANSVERSE -> (width - 1 - y) to (height - 1 - x)
            }
            out[y * outW + x] = argb[sy * width + sx]
        }
        return Triple(out, outW, outH)
    }

    @Test
    fun shrinkingATurnedPictureMatchesTurningTheGrid() {
        val (w, h) = 403 to 301
        val pixels = picture(w, h)
        val grid = PixelGrid.fromPixels(pixels, w, h)
        for (t in Transform.entries) {
            val (turned, tw, th) = turnPixels(pixels, w, h, t)
            val turnedGrid = PixelGrid.fromPixels(turned, tw, th)
            assertTrue("$t", turnedGrid.looksLike(grid.transformed(t)))
            val distance = java.lang.Long.bitCount(turnedGrid.perceptualHash() xor grid.transformed(t).perceptualHash())
            assertTrue("$t: hashes $distance bits apart", distance <= 2)
        }
    }

    @Test
    fun aTurnedPictureDoesNotLookLikeTheOriginalAsItIs() {
        val (w, h) = 300 to 300
        val pixels = picture(w, h)
        val grid = PixelGrid.fromPixels(pixels, w, h)
        for (t in Transform.entries - Transform.IDENTITY) {
            val (turned, tw, th) = turnPixels(pixels, w, h, t)
            assertFalse("$t", PixelGrid.fromPixels(turned, tw, th).looksLike(grid))
        }
    }

    @Test
    fun noiseIsTolerated() {
        val (w, h) = 320 to 240
        val pixels = picture(w, h)
        val random = Random(7)
        val noisy = IntArray(pixels.size) { i ->
            val p = pixels[i]
            fun n(v: Int) = (v + random.nextInt(-12, 13)).coerceIn(0, 255)
            (0xff shl 24) or (n(p shr 16 and 0xff) shl 16) or (n(p shr 8 and 0xff) shl 8) or n(p and 0xff)
        }
        val a = PixelGrid.fromPixels(pixels, w, h)
        val b = PixelGrid.fromPixels(noisy, w, h)
        assertTrue(a.looksLike(b))
        assertTrue(java.lang.Long.bitCount(a.perceptualHash() xor b.perceptualHash()) <= 8)
    }

    @Test
    fun differentPicturesDoNotMatch() {
        val a = PixelGrid.fromPixels(picture(320, 240, seed = 1), 320, 240)
        val b = PixelGrid.fromPixels(picture(320, 240, seed = 2), 320, 240)
        assertFalse(a.looksLike(b))
        assertTrue(java.lang.Long.bitCount(a.perceptualHash() xor b.perceptualHash()) > 8)
    }

    @Test
    fun allowedTransformsFollowTheShape() {
        val landscape = allowedTransforms(4000, 3000, 4000, 3000)
        assertTrue(landscape.none { it.swapsAxes })
        assertEquals(4, landscape.size)

        val swapped = allowedTransforms(4000, 3000, 3000, 4000)
        assertTrue(swapped.all { it.swapsAxes })
        assertEquals(4, swapped.size)

        assertEquals(8, allowedTransforms(1000, 1000, 1000, 1000).size)
        assertTrue(allowedTransforms(4000, 3000, 1000, 1000).isEmpty())
    }
}
