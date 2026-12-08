package com.sahas.twinscan.data

import android.net.Uri

data class MediaItem(
    val id: Long,
    val uri: Uri,
    val path: String,
    val name: String,
    val size: Long,
    /** Seconds since epoch, as stored by MediaStore. */
    val dateModified: Long,
    val isVideo: Boolean,
    /** Pixel size from the MediaStore index; 0 when unknown. */
    val width: Int = 0,
    val height: Int = 0,
    /** Videos only; 0 when unknown. */
    val durationMs: Long = 0,
    /** Rotation in degrees recorded in the file's metadata (images only). */
    val orientation: Int = 0,
) {
    /** Absolute path of the containing directory, without a trailing slash. */
    val dir: String = path.substringBeforeLast('/', "")
}

/**
 * A set of copies of the same photo or video. Normally they are byte-for-byte identical; when
 * [transformed] is true, at least one copy is a rotated or mirrored version of the others.
 */
data class DuplicateGroup(
    val key: String,
    val items: List<MediaItem>,
    val transformed: Boolean = false,
) {
    /** Space freed by keeping only the largest copy. */
    val wastedBytes: Long get() = items.sumOf { it.size } - (items.maxOfOrNull { it.size } ?: 0)

    val sameSize: Boolean get() = items.all { it.size == items[0].size }
}

data class ScanProgress(
    val stage: Stage,
    val fraction: Float,
    val done: Int,
    val total: Int,
    val currentName: String = "",
    /** 2 for exact matching only, 4 when also looking for rotated and flipped copies. */
    val totalSteps: Int = 2,
    /** What [done] and [total] count. */
    val unit: String = "file",
) {
    /** In the order they run; the step number is the ordinal plus one. */
    enum class Stage { QUICK_CHECK, FULL_CHECK, VISUAL_CHECK, VISUAL_CONFIRM }
}

class FolderNode(
    val path: String,
    val name: String,
    /** Media files directly inside this folder. */
    val directCount: Int,
    /** Media files inside this folder and all of its subfolders. */
    val totalCount: Int,
    val children: List<FolderNode>,
)

/** Tree of every folder that contains media, built from the MediaStore index. */
class FolderIndex(
    val root: FolderNode?,
    val byPath: Map<String, FolderNode>,
) {
    companion object {
        fun build(items: List<MediaItem>): FolderIndex {
            if (items.isEmpty()) return FolderIndex(null, emptyMap())

            val rootBuilder = Builder("", "")
            for ((dir, count) in items.groupingBy { it.dir }.eachCount()) {
                var node = rootBuilder
                for (segment in dir.split('/')) {
                    if (segment.isEmpty()) continue
                    val parent = node
                    node = parent.children.getOrPut(segment) {
                        Builder("${parent.path}/$segment", segment)
                    }
                }
                node.direct += count
            }

            // Skip the empty chain at the top (e.g. /storage/emulated/0) so browsing starts
            // at the first folder that offers a real choice.
            var root = freeze(rootBuilder)
            while (root.directCount == 0 && root.children.size == 1) {
                root = root.children[0]
            }

            val byPath = HashMap<String, FolderNode>()
            fun register(node: FolderNode) {
                byPath[node.path] = node
                node.children.forEach(::register)
            }
            register(root)
            return FolderIndex(root, byPath)
        }

        private fun freeze(builder: Builder): FolderNode {
            val children = builder.children.values.map(::freeze).sortedBy { it.name.lowercase() }
            return FolderNode(
                path = builder.path,
                name = builder.name,
                directCount = builder.direct,
                totalCount = builder.direct + children.sumOf { it.totalCount },
                children = children,
            )
        }

        private class Builder(val path: String, val name: String) {
            var direct = 0
            val children = HashMap<String, Builder>()
        }
    }
}
