package me.knighthat.transcode.media

/**
 * Tags and chapters are handed to ffmpeg in an ffmetadata file. Their text comes from the uploaded file, so it
 * never becomes part of the command line.
 */
object MetadataFile {
    /** Written by muxers about the file itself; comparing or copying them would be meaningless. */
    private val CONTAINER_KEYS =
        setOf("major_brand", "minor_version", "compatible_brands", "encoder", "creation_time", "duration")
    private val STREAM_KEYS = setOf("handler_name", "vendor_id", "encoder", "creation_time", "duration")

    fun globalTags(tags: Map<String, String>): Map<String, String> =
        tags.filterKeys { it.lowercase() !in CONTAINER_KEYS }

    fun streamTags(stream: StreamInfo): Map<String, String> {
        val tags = stream.tags.filterKeys { it.lowercase() !in STREAM_KEYS }.toMutableMap()
        // MP4 reports a track title as "name" but only writes it when it is called "title".
        val name = stream.tag("name")
        if (name != null && stream.tag("title") == null) {
            tags.keys.removeIf { it.equals("name", ignoreCase = true) }
            tags["title"] = name
        }
        return tags
    }

    /** One `[STREAM]` section per output stream, in output order, then the chapters. */
    fun render(plan: Plan, sourceStartMicros: Long): String = buildString {
        appendLine(";FFMETADATA1")
        tags(plan.globalTags)
        (listOf(plan.videoTags) + plan.streams.map { it.tags }).forEach {
            appendLine("[STREAM]")
            tags(it)
        }
        plan.chapters.forEach { chapter ->
            appendLine("[CHAPTER]")
            appendLine("TIMEBASE=1/1000000")
            appendLine("START=${(chapter.startMicros - sourceStartMicros).coerceAtLeast(0)}")
            appendLine("END=${(chapter.endMicros - sourceStartMicros).coerceAtLeast(0)}")
            tags(chapter.tags)
        }
    }

    private fun StringBuilder.tags(tags: Map<String, String>) = tags.forEach { (key, value) ->
        // A key starting like a section header would change how the line is read.
        if (key.isNotEmpty() && !key.startsWith('[')) appendLine("${escape(key)}=${escape(value)}")
    }

    fun escape(text: String): String = buildString {
        for (c in text) {
            if (c == '\u0000' || c == '\r') continue
            if (c == '=' || c == ';' || c == '#' || c == '\\' || c == '\n') append('\\')
            append(c)
        }
    }
}
