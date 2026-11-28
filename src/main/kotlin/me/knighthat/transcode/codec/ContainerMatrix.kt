package me.knighthat.transcode.codec

enum class Container(val wireName: String, val extension: String, val contentType: String, val muxer: String) {
    MP4("mp4", "mp4", "video/mp4", "mp4"),
    MKV("mkv", "mkv", "video/x-matroska", "matroska");

    companion object {
        fun fromWire(name: String): Container? = entries.find { it.wireName == name }
    }
}

enum class SubtitleKind { TEXT, BITMAP }

/** The one table that says what each container can hold. Codec names are ffprobe `codec_name` values. */
object ContainerMatrix {

    /** `null` means any codec: Matroska takes practically everything, and ffmpeg reports the exceptions. */
    private data class Support(
        val video: Set<String>?,
        val audio: Set<String>?,
        /** Subtitle codecs that can be stream-copied. */
        val subtitleCopy: Set<String>,
        /** Codec that other text subtitles are converted to, by source codec; `""` is the fallback. */
        val textSubtitleConversion: Map<String, String>,
        val attachments: Boolean,
        val coverArt: Boolean,
        val dataStreams: Set<String>,
    )

    private val textSubtitles = setOf("subrip", "srt", "ass", "ssa", "webvtt", "mov_text", "text")
    private val bitmapSubtitles = setOf("hdmv_pgs_subtitle", "dvd_subtitle", "dvb_subtitle", "xsub")

    private val table: Map<Container, Support> = mapOf(
        Container.MP4 to Support(
            video = setOf("h264", "hevc", "av1", "mpeg4"),
            audio = setOf("aac", "ac3", "eac3", "mp3", "alac", "opus"),
            subtitleCopy = setOf("mov_text"),
            textSubtitleConversion = mapOf("" to "mov_text"),
            attachments = false,
            coverArt = true,
            dataStreams = emptySet(),
        ),
        Container.MKV to Support(
            video = null,
            audio = null,
            subtitleCopy = setOf("subrip", "srt", "ass", "ssa", "webvtt") + bitmapSubtitles,
            textSubtitleConversion = mapOf("mov_text" to "ass", "text" to "srt"),
            attachments = true,
            coverArt = true,
            dataStreams = emptySet(),
        ),
    )

    fun acceptsVideo(container: Container, codec: String): Boolean =
        table.getValue(container).video?.contains(codec) ?: true

    fun acceptsAudio(container: Container, codec: String): Boolean =
        table.getValue(container).audio?.contains(codec) ?: true

    fun subtitleKind(codec: String): SubtitleKind? = when (codec) {
        in textSubtitles -> SubtitleKind.TEXT
        in bitmapSubtitles -> SubtitleKind.BITMAP
        else -> null
    }

    /** The ffmpeg subtitle codec argument for keeping a subtitle stream, or `null` if it cannot be kept. */
    fun subtitleTarget(container: Container, codec: String): String? {
        val support = table.getValue(container)
        if (codec in support.subtitleCopy) return "copy"
        if (subtitleKind(codec) != SubtitleKind.TEXT) return null
        return support.textSubtitleConversion[codec] ?: support.textSubtitleConversion[""]
    }

    fun acceptsAttachments(container: Container): Boolean = table.getValue(container).attachments

    fun acceptsCoverArt(container: Container): Boolean = table.getValue(container).coverArt

    fun acceptsData(container: Container, codec: String): Boolean = codec in table.getValue(container).dataStreams
}
