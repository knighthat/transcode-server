package me.knighthat.transcode.media

import me.knighthat.transcode.codec.Container
import java.nio.file.Path

/** Where one output stream comes from, as an ffmpeg `input:stream` specifier, and how it is coded. */
data class MappedStream(val source: String, val codec: String)

/** The output side of the ffmpeg command that writes the final file, for both the remux and the merge. */
object OutputArguments {

    fun finalFile(
        plan: Plan,
        videoSource: String,
        streams: List<MappedStream>,
        /** Input number of the ffmetadata file; only used when streams and tags are kept. */
        metadataInput: Int?,
        /** Input number of the first cover image; MP4 takes cover art as an extra input. */
        firstCoverInput: Int?,
        coverFiles: List<Path>,
        audioBitrateKbps: Int,
        target: Path,
    ): List<String> = buildList {
        addAll(listOf("-map", videoSource))
        streams.forEach { addAll(listOf("-map", it.source)) }
        val mp4 = plan.container == Container.MP4
        if (mp4) plan.covers.indices.forEach { addAll(listOf("-map", "${firstCoverInput!! + it}:v:0")) }

        addAll(listOf("-c", "copy"))
        streams.forEachIndexed { index, stream ->
            val output = index + 1
            if (stream.codec != "copy") {
                addAll(listOf("-c:$output", stream.codec))
                addAll(encoderOptions(output, stream.codec, audioBitrateKbps))
            }
        }

        if (plan.outputVideoCodec == "hevc" && mp4) addAll(listOf("-tag:0", "hvc1"))

        if (plan.keep) {
            val metadata = metadataInput!!
            addAll(listOf("-map_metadata", "$metadata", "-map_chapters", "$metadata"))
            (0..streams.size).forEach { addAll(listOf("-map_metadata:s:$it", "$metadata:s:$it")) }
            val first = streams.size + 1
            if (mp4) {
                plan.covers.indices.forEach { addAll(listOf("-disposition:${first + it}", "attached_pic")) }
            } else {
                // Matroska stores cover art as an attachment; mapped as a stream it would become a video track.
                coverFiles.forEachIndexed { index, file ->
                    val name = "cover${if (index == 0) "" else index.toString()}.${plan.covers[index].extension}"
                    val type = if (plan.covers[index].extension == "png") "image/png" else "image/jpeg"
                    addAll(listOf("-attach", file.toString()))
                    addAll(listOf("-metadata:s:${first + index}", "mimetype=$type"))
                    addAll(listOf("-metadata:s:${first + index}", "filename=$name"))
                }
            }
        } else {
            addAll(listOf("-map_metadata", "-1", "-map_metadata:s", "-1", "-map_chapters", "-1"))
        }

        if (mp4) {
            // use_metadata_tags stores arbitrary tag names, but makes the muxer discard cover art.
            val flags = "+faststart" + if (plan.keep && plan.covers.isEmpty()) "+use_metadata_tags" else ""
            addAll(listOf("-movflags", flags))
        }
        addAll(listOf("-f", plan.container.muxer, target.toString()))
    }

    /** Options of an audio encoder for the output stream with the given index. */
    fun encoderOptions(stream: Int, codec: String, audioBitrateKbps: Int): List<String> = when (codec) {
        "aac" -> listOf("-b:$stream", "${audioBitrateKbps}k")
        // libopus rejects layouts such as 5.1(side); this picks the closest one it knows.
        "libopus" -> listOf(
            "-b:$stream", "${audioBitrateKbps}k", "-filter:$stream", "aformat=channel_layouts=7.1|5.1|stereo|mono",
        )
        else -> emptyList()
    }
}
