package me.knighthat.transcode.config

/** How the machine's hardware threads are shared between segments. */
data class EncodingLayout(val concurrentSegments: Int, val threadsPerSegment: Int) {
    companion object {
        /** More threads per segment than this add little speed; more segments use them better. */
        private const val PREFERRED_THREADS = 4
        private const val LIMIT = 256

        /** Fills in what is not configured (0) from the number of [processors] this process may use. */
        fun resolve(processors: Int, concurrentSegments: Int, threadsPerSegment: Int): EncodingLayout {
            val threads = when {
                threadsPerSegment > 0 -> threadsPerSegment
                concurrentSegments > 0 -> (processors / concurrentSegments).coerceIn(1, LIMIT)
                else -> processors.coerceIn(1, PREFERRED_THREADS)
            }
            val concurrent =
                if (concurrentSegments > 0) concurrentSegments else (processors / threads).coerceIn(1, LIMIT)
            return EncodingLayout(concurrent, threads)
        }
    }
}
