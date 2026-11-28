package me.knighthat.transcode.media

import me.knighthat.transcode.codec.Container

enum class StreamKind { AUDIO, SUBTITLE, VIDEO, ATTACHMENT }

/** A source stream, other than the main video and cover art, that goes into the output. */
data class PlannedStream(
    val sourceIndex: Int,
    val kind: StreamKind,
    val sourceCodec: String,
    /** The ffmpeg codec argument for producing the final container directly from the source. */
    val target: String,
    val tags: Map<String, String>,
)

data class CoverArt(val sourceIndex: Int, val extension: String)

/** Everything decided about a job once its input has been probed. */
data class Plan(
    val container: Container,
    /** Whether `other_streams` is `keep`: the streams, chapters and tags below are then part of the output. */
    val keep: Boolean,
    val videoIndex: Int,
    val sourceVideoCodec: String,
    val outputVideoCodec: String,
    val copyVideo: Boolean,
    /** Pixel format to encode to; unused when the video is copied. */
    val pixelFormat: String?,
    val width: Int,
    val height: Int,
    val rotation: Int?,
    val videoTags: Map<String, String>,
    /** In output order, following the main video: all audio streams first, then the kept streams. */
    val streams: List<PlannedStream>,
    val covers: List<CoverArt>,
    val globalTags: Map<String, String>,
    val chapters: List<Chapter>,
)
