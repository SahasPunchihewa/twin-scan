package com.sahas.twinscan.data

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.os.Build
import android.os.ParcelFileDescriptor
import java.io.InputStream
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * Finds photos and videos that are rotated or mirrored copies of each other. Their bytes
 * differ, so the exact hash can't see them; instead each picture is shrunk to a small grid
 * and compared with the others in all eight orientations.
 *
 * 1. Only pictures with the same pixel size (either way round) can match; videos must also
 *    be about as long as each other.
 * 2. A perceptual hash of every candidate, in all eight orientations, finds likely pairs.
 * 3. Each likely pair is confirmed by comparing the grids cell by cell. A pair that matches
 *    without turning or flipping is only accepted when the files record different rotations;
 *    otherwise it is a similar shot or a re-saved copy, not a turned one.
 *
 * Call from a background dispatcher; all I/O is blocking.
 */
internal class VisualMatcher(
    private val openStream: (MediaItem) -> InputStream?,
    private val openDescriptor: (MediaItem) -> ParcelFileDescriptor?,
) {

    /** Groups of two or more [items] that are turned or mirrored copies of each other. */
    suspend fun findGroups(
        items: List<MediaItem>,
        onProgress: (ScanProgress) -> Unit,
    ): List<List<MediaItem>> {
        val context = currentCoroutineContext()
        val buckets = buckets(items)
        val total = buckets.sumOf { it.size }

        // Fingerprint every candidate.
        val prints = ArrayList<Print>()
        var done = 0
        for ((bucket, members) in buckets.withIndex()) {
            for (item in members) {
                context.ensureActive()
                onProgress(progress(ScanProgress.Stage.VISUAL_CHECK, done, total, item))
                fingerprint(item, bucket)?.let { prints += it }
                done++
            }
        }

        // Confirm each likely pair by comparing pixels.
        val pairs = likelyPairs(prints)
        val sets = UnionFind(prints.size)
        val decoded = object : LinkedHashMap<Int, List<PixelGrid>?>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, List<PixelGrid>?>) =
                size > GRID_CACHE_SIZE
        }

        fun framesOf(index: Int): List<PixelGrid>? {
            prints[index].frames?.let { return it }
            if (decoded.containsKey(index)) return decoded[index]
            return decodeImage(prints[index].item)?.let { listOf(it.grid) }.also { decoded[index] = it }
        }

        for ((n, key) in pairs.withIndex()) {
            context.ensureActive()
            val a = (key ushr 32).toInt()
            val b = (key and 0xffffffffL).toInt()
            onProgress(progress(ScanProgress.Stage.VISUAL_CONFIRM, n, pairs.size, prints[b].item))
            if (sets.find(a) == sets.find(b)) continue
            val framesA = framesOf(a) ?: continue
            val framesB = framesOf(b) ?: continue
            if (isTurnedCopy(prints[a], framesA, prints[b], framesB)) sets.union(a, b)
        }

        return prints.indices
            .groupBy { sets.find(it) }
            .values
            .filter { it.size > 1 }
            .map { group -> group.map { prints[it].item } }
    }

    private class Print(
        val item: MediaItem,
        val bucket: Int,
        /** Shape of the decoded pixels, before any rotation recorded in the file. */
        val width: Int,
        val height: Int,
        val orientation: Int,
        val durationMs: Long,
        /** Perceptual hash of the picture after each [Transform], by ordinal. */
        val hashes: LongArray,
        /** Kept for videos, whose frames are slow to extract. Photos are decoded again when needed. */
        val frames: List<PixelGrid>?,
    )

    private class Shape(val item: MediaItem, val longSide: Int, val shortSide: Int, val durationMs: Long)

    private class DecodedImage(val grid: PixelGrid, val width: Int, val height: Int)

    // region Candidates

    /** Items that could have a turned copy, grouped so that only items in one group can match. */
    private suspend fun buckets(items: List<MediaItem>): List<List<MediaItem>> {
        val context = currentCoroutineContext()
        val result = ArrayList<List<MediaItem>>()
        for ((video, sameKind) in items.groupBy { it.isVideo }) {
            val byShape = HashMap<Long, MutableList<Shape>>()
            for (item in sameKind) {
                context.ensureActive()
                val shape = shapeOf(item) ?: continue
                byShape.getOrPut((shape.longSide.toLong() shl 32) or shape.shortSide.toLong()) { ArrayList() } += shape
            }
            for (group in byShape.values) {
                if (group.size < 2) continue
                if (!video) {
                    result += group.map { it.item }
                    continue
                }
                // A video can only be a copy of one that runs about as long.
                val sorted = group.sortedBy { it.durationMs }
                val keep = sorted.filterIndexed { i, s ->
                    (i > 0 && closeDurations(sorted[i - 1].durationMs, s.durationMs)) ||
                        (i < sorted.lastIndex && closeDurations(s.durationMs, sorted[i + 1].durationMs))
                }
                if (keep.size > 1) result += keep.map { it.item }
            }
        }
        return result
    }

    /** Pixel size and length, from the MediaStore index or, failing that, the file itself. */
    private fun shapeOf(item: MediaItem): Shape? = guarded {
        var width = item.width
        var height = item.height
        var duration = item.durationMs
        if (item.isVideo && (width <= 0 || height <= 0 || duration <= 0)) {
            withRetriever(item) { retriever ->
                width = retriever.metadataInt(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                height = retriever.metadataInt(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                duration = retriever.metadataInt(MediaMetadataRetriever.METADATA_KEY_DURATION).toLong()
            }
            if (duration <= 0) return@guarded null
        } else if (!item.isVideo && (width <= 0 || height <= 0)) {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            openStream(item)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            width = bounds.outWidth
            height = bounds.outHeight
        }
        if (width <= 0 || height <= 0) null
        else Shape(item, max(width, height), min(width, height), duration)
    }

    /** Pairs of [prints] indices, packed as (lower shl 32) or higher, whose hashes are close. */
    private suspend fun likelyPairs(prints: List<Print>): LongArray {
        val context = currentCoroutineContext()
        val pairs = HashSet<Long>()
        for (members in prints.indices.groupBy { prints[it].bucket }.values) {
            if (members.size < 2) continue
            // Two hashes within MAX_HASH_DISTANCE bits must agree on at least one of the
            // HASH_CHUNKS slices, so only items sharing a slice need comparing.
            val index = HashMap<Int, MutableList<Int>>()
            for (i in members) {
                for (c in 0 until HASH_CHUNKS) index.getOrPut(chunkKey(c, prints[i].hashes[0])) { ArrayList() } += i
            }
            for (j in members) {
                context.ensureActive()
                val b = prints[j]
                for (t in Transform.entries) {
                    val turned = b.hashes[t.ordinal]
                    for (c in 0 until HASH_CHUNKS) {
                        val hits = index[chunkKey(c, turned)] ?: continue
                        for (i in hits) {
                            if (i == j) continue
                            val a = prints[i]
                            if (distance(a.hashes[0], turned) > MAX_HASH_DISTANCE) continue
                            if (!plausible(a, b, t)) continue
                            pairs += (min(i, j).toLong() shl 32) or max(i, j).toLong()
                        }
                    }
                }
            }
        }
        return pairs.toLongArray().also { it.sort() }
    }

    /** Cheap checks that [b] turned by [t] could be a copy of [a] rather than a similar picture. */
    private fun plausible(a: Print, b: Print, t: Transform): Boolean {
        val allowed = allowedTransforms(a.width, a.height, b.width, b.height)
        if (t !in allowed) return false
        if (a.item.isVideo && !closeDurations(a.durationMs, b.durationMs)) return false
        if (a.orientation != b.orientation) return true
        // Same recorded rotation: they must look alike only once turned, not as they are.
        if (t == Transform.IDENTITY) return false
        return Transform.IDENTITY !in allowed || distance(a.hashes[0], b.hashes[0]) > MAX_HASH_DISTANCE
    }

    // endregion

    // region Confirmation

    private fun isTurnedCopy(a: Print, framesA: List<PixelGrid>, b: Print, framesB: List<PixelGrid>): Boolean {
        if (framesA.size != framesB.size) return false
        if (a.item.isVideo && !closeDurations(a.durationMs, b.durationMs)) return false
        val allowed = allowedTransforms(a.width, a.height, b.width, b.height)
        val rotatedByMetadata = a.orientation != b.orientation

        fun matches(t: Transform) = framesA.indices.all { k -> framesA[k].looksLike(framesB[k].transformed(t)) }

        // Alike without turning and stored the same way round: a similar shot, not a turned copy.
        if (!rotatedByMetadata && Transform.IDENTITY in allowed && matches(Transform.IDENTITY)) return false
        return allowed.any { t -> (t != Transform.IDENTITY || rotatedByMetadata) && matches(t) }
    }

    // endregion

    // region Decoding

    private fun fingerprint(item: MediaItem, bucket: Int): Print? = guarded {
        if (item.isVideo) fingerprintVideo(item, bucket) else fingerprintImage(item, bucket)
    }

    private fun fingerprintImage(item: MediaItem, bucket: Int): Print? {
        val image = decodeImage(item) ?: return null
        return Print(
            item = item,
            bucket = bucket,
            width = image.width,
            height = image.height,
            orientation = item.orientation,
            durationMs = 0,
            hashes = hashes(image.grid),
            frames = null,
        )
    }

    private fun fingerprintVideo(item: MediaItem, bucket: Int): Print? = withRetriever(item) { retriever ->
        val duration = item.durationMs.takeIf { it > 0 }
            ?: retriever.metadataInt(MediaMetadataRetriever.METADATA_KEY_DURATION).toLong()
        if (duration <= 0) return@withRetriever null
        var width = 0
        var height = 0
        val frames = ArrayList<PixelGrid>(FRAME_POSITIONS.size)
        for (position in FRAME_POSITIONS) {
            val timeUs = (duration * position * 1000).toLong()
            val bitmap = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                retriever.getScaledFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST, FRAME_BOUNDS, FRAME_BOUNDS)
            } else {
                retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST)
            } ?: return@withRetriever null
            if (width == 0) {
                width = bitmap.width
                height = bitmap.height
            }
            frames += gridOf(bitmap)
        }
        Print(
            item = item,
            bucket = bucket,
            width = width,
            height = height,
            orientation = retriever.metadataInt(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION),
            durationMs = duration,
            hashes = hashes(frames[frames.size / 2]),
            frames = frames,
        )
    }

    private fun hashes(grid: PixelGrid) = LongArray(Transform.entries.size) { grid.transformed(Transform.entries[it]).perceptualHash() }

    /** Decodes a photo at a reduced size, ignoring any rotation recorded in its metadata. */
    private fun decodeImage(item: MediaItem): DecodedImage? = guarded {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        openStream(item)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        val width = bounds.outWidth
        val height = bounds.outHeight
        if (width <= 0 || height <= 0) return@guarded null

        var sample = 1
        while (min(width, height) / (sample * 2) >= DECODE_MIN_SIDE) sample *= 2
        val options = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val bitmap = openStream(item)?.use { BitmapFactory.decodeStream(it, null, options) }
            ?: return@guarded null
        DecodedImage(gridOf(bitmap), width, height)
    }

    private fun gridOf(bitmap: Bitmap): PixelGrid = try {
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        PixelGrid.fromPixels(pixels, bitmap.width, bitmap.height)
    } finally {
        bitmap.recycle()
    }

    private inline fun <T> withRetriever(item: MediaItem, block: (MediaMetadataRetriever) -> T?): T? {
        val descriptor = openDescriptor(item) ?: return null
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(descriptor.fileDescriptor)
            return block(retriever)
        } finally {
            try {
                retriever.release()
            } catch (_: Exception) {
            }
            descriptor.close()
        }
    }

    private fun MediaMetadataRetriever.metadataInt(key: Int): Int = extractMetadata(key)?.toIntOrNull() ?: 0

    /** Runs [block], treating an unreadable or undecodable file as no result. */
    private inline fun <T> guarded(block: () -> T?): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    } catch (_: OutOfMemoryError) {
        null
    }

    // endregion

    private fun progress(stage: ScanProgress.Stage, done: Int, total: Int, item: MediaItem) = ScanProgress(
        stage = stage,
        fraction = if (total > 0) done.toFloat() / total else 0f,
        done = done,
        total = total,
        currentName = item.name,
        totalSteps = 4,
        unit = if (stage == ScanProgress.Stage.VISUAL_CONFIRM) "pair" else "file",
    )

    private class UnionFind(size: Int) {
        private val parent = IntArray(size) { it }

        fun find(x: Int): Int {
            var root = x
            while (parent[root] != root) root = parent[root]
            var node = x
            while (parent[node] != root) {
                val next = parent[node]
                parent[node] = root
                node = next
            }
            return root
        }

        fun union(a: Int, b: Int) {
            parent[find(a)] = find(b)
        }
    }

    private companion object {
        /** Photos are decoded at the smallest power-of-two reduction that keeps this many pixels. */
        const val DECODE_MIN_SIDE = 128
        /** Video frames are extracted scaled to fit in this square. */
        const val FRAME_BOUNDS = 256
        /** Where in a video to compare frames, as fractions of its length. */
        val FRAME_POSITIONS = doubleArrayOf(0.25, 0.5, 0.75)
        /** Hashes this many bits apart or fewer are worth comparing pixel by pixel. */
        const val MAX_HASH_DISTANCE = 8
        /** MAX_HASH_DISTANCE + 1 slices, so two close hashes always share one. */
        const val HASH_CHUNKS = MAX_HASH_DISTANCE + 1
        const val CHUNK_BITS = 64 / HASH_CHUNKS
        /** Decoded photo grids kept during confirmation (about 12 KB each). */
        const val GRID_CACHE_SIZE = 512

        fun distance(a: Long, b: Long) = java.lang.Long.bitCount(a xor b)

        /** Slice [c] of [hash], tagged with [c]. The last slice takes the leftover bits. */
        fun chunkKey(c: Int, hash: Long): Int {
            val start = c * CHUNK_BITS
            val bits = if (c == HASH_CHUNKS - 1) 64 - start else CHUNK_BITS
            return (c shl 16) or ((hash ushr start) and ((1L shl bits) - 1)).toInt()
        }

        /** Re-encoding a video can shift its length by a few frames. */
        fun closeDurations(a: Long, b: Long) = abs(a - b) <= max(500L, max(a, b) / 100)
    }
}
