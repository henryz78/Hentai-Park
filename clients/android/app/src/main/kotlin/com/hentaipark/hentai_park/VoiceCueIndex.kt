package com.hentaipark.hentai_park

import uniffi.park_ffi.VoiceCue

/** Sorted starts plus subtree maximum end times. A long overlapping translation
 * must not force every later seek to scan the entire subtitle prefix. */
internal class VoiceCueIndex(val cues: List<VoiceCue>) {
    private val base = Integer.highestOneBit((cues.size - 1).coerceAtLeast(1)) shl 1
    private val ends = LongArray(2 * base) { Long.MIN_VALUE }

    init {
        for (i in cues.indices) ends[base + i] = cues[i].endMs ?: Long.MAX_VALUE
        for (i in base - 1 downTo 1) ends[i] = maxOf(ends[i * 2], ends[i * 2 + 1])
    }

    fun active(position: Long): Set<Int> {
        val result = linkedSetOf<Int>()
        fun visit(node: Int, start: Int, end: Int) {
            if (start >= cues.size || ends[node] <= position || cues[start].startMs > position) return
            if (end - start == 1) { result.add(start); return }
            val mid = (start + end) ushr 1
            visit(node * 2, start, mid)
            visit(node * 2 + 1, mid, end)
        }
        visit(1, 0, base)
        return result
    }
}
