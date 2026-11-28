package me.knighthat.transcode.api

/** The part of a file a `Range` header asks for (RFC 9110, section 14). */
sealed interface ByteRange {
    /** No usable single range: send the whole file. */
    data object Whole : ByteRange

    data object Unsatisfiable : ByteRange

    /** Both ends inclusive. */
    data class Part(val first: Long, val last: Long) : ByteRange

    companion object {
        // Multiple ranges deliberately do not match; a server may answer them with the whole file.
        private val SINGLE = Regex("bytes=(\\d*)-(\\d*)")

        fun parse(header: String?, size: Long): ByteRange {
            val match = header?.let { SINGLE.matchEntire(it.trim()) } ?: return Whole
            val (from, to) = match.destructured
            if (from.isEmpty()) {
                // A suffix: the last n bytes.
                if (to.isEmpty()) return Whole
                val suffix = to.toLongOrNull() ?: Long.MAX_VALUE
                if (suffix == 0L || size == 0L) return Unsatisfiable
                return Part((size - suffix).coerceAtLeast(0), size - 1)
            }
            val first = from.toLongOrNull() ?: return Unsatisfiable
            val last = if (to.isEmpty()) size - 1 else to.toLongOrNull() ?: (size - 1)
            return when {
                to.isNotEmpty() && last < first -> Whole
                first >= size -> Unsatisfiable
                else -> Part(first, minOf(last, size - 1))
            }
        }
    }
}
