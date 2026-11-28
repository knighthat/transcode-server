package me.knighthat.transcode.pipeline

import java.util.Locale

/** Names of the files in a job's work directory. */
object SegmentFiles {
    const val AUX = "aux.mka"
    const val CONCAT_LIST = "list.ffconcat"
    const val SOURCE_PATTERN = "src%05d.nut"

    fun source(index: Int): String = String.format(Locale.ROOT, SOURCE_PATTERN, index)

    fun output(index: Int): String = String.format(Locale.ROOT, "seg%05d.mp4", index)
}
