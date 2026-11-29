package me.knighthat.transcode.api

import me.knighthat.transcode.codec.CodecRegistry
import me.knighthat.transcode.codec.Container
import me.knighthat.transcode.codec.ContainerMatrix
import me.knighthat.transcode.config.TranscodeProperties
import me.knighthat.transcode.job.OtherStreams
import me.knighthat.transcode.job.OutputSpec
import me.knighthat.transcode.job.ReservationRequest
import org.springframework.stereotype.Component
import tools.jackson.core.JacksonException
import tools.jackson.core.StreamReadFeature
import tools.jackson.databind.DeserializationFeature
import tools.jackson.databind.JsonNode
import tools.jackson.databind.ObjectMapper

/**
 * Validates the reservation body field by field, on the JSON tree rather than on bound objects, so that
 * "absent", "null" and "wrong type" stay distinguishable and every failure names the offending field.
 */
@Component
class ReserveRequestParser(
    objectMapper: ObjectMapper,
    private val registry: CodecRegistry,
    private val properties: TranscodeProperties,
) {
    private val reader = objectMapper.reader()
        .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
        .with(StreamReadFeature.STRICT_DUPLICATE_DETECTION)

    fun parse(body: ByteArray): ReservationRequest {
        val root = try {
            reader.readTree(body)
        } catch (e: JacksonException) {
            fail("The request body is not valid JSON: ${e.originalMessage}")
        }
        val top = obj(root, "", setOf("file", "output", "retention"))

        val file = obj(top.need("file"), "file", setOf("size", "sha256"))
        val size = integer(file.need("file.size", "size"), "file.size")
        if (size <= 0) fail("file.size must be greater than 0.")
        if (size > properties.maxFileBytes) {
            fail("file.size $size exceeds the maximum of ${properties.maxFileBytes} bytes.")
        }
        val sha256 = string(file.need("file.sha256", "sha256"), "file.sha256")
        if (!SHA256.matches(sha256)) fail("file.sha256 must be exactly 64 hexadecimal characters.")

        val output = parseOutput(top.need("output"))

        val retention = top.get("retention")?.let { integer(it, "retention") } ?: properties.defaultRetentionSeconds
        if (retention !in properties.retentionMinSeconds..properties.retentionMaxSeconds) {
            fail(
                "retention must be between ${properties.retentionMinSeconds} and " +
                    "${properties.retentionMaxSeconds} seconds, got $retention.",
            )
        }
        return ReservationRequest(size, sha256.lowercase(), output, retention)
    }

    private fun parseOutput(node: JsonNode): OutputSpec {
        val output = obj(node, "output", setOf("container", "video", "audio", "other_streams", "force"))

        val containerName = string(output.need("output.container", "container"), "output.container")
        val container = Container.fromWire(containerName)
            ?: fail("output.container must be one of ${Container.entries.map { it.wireName }}.")

        val video = obj(output.need("output.video", "video"), "output.video", setOf("codec", "preset", "crf"))
        val videoCodec = string(video.need("output.video.codec", "codec"), "output.video.codec")
        var preset: String? = null
        var crf: Int? = null
        if (videoCodec == "copy") {
            listOf("preset", "crf").filter(video::has).forEach {
                fail("output.video.$it must be absent when output.video.codec is \"copy\".")
            }
        } else {
            val encoder = registry.video[videoCodec]
                ?: fail("output.video.codec must be one of ${registry.video.keys + "copy"}.")
            preset = string(video.need("output.video.preset", "preset"), "output.video.preset")
            if (preset !in encoder.presets) fail("output.video.preset must be one of ${encoder.presets}.")
            val requested = integer(video.need("output.video.crf", "crf"), "output.video.crf")
            if (requested !in encoder.crfRange) {
                fail("output.video.crf must be between ${encoder.crfRange.first} and ${encoder.crfRange.last}.")
            }
            crf = requested.toInt()
            if (!ContainerMatrix.acceptsVideo(container, encoder.outputCodec)) {
                fail("Container ${container.wireName} cannot hold ${encoder.outputCodec} video.")
            }
        }

        val audio = obj(output.need("output.audio", "audio"), "output.audio", setOf("codec"))
        val audioCodec = string(audio.need("output.audio.codec", "codec"), "output.audio.codec")
        if (audioCodec != "copy") {
            val encoder = registry.audio[audioCodec]
                ?: fail("output.audio.codec must be one of ${registry.audio.keys + "copy"}.")
            if (!ContainerMatrix.acceptsAudio(container, encoder.outputCodec)) {
                fail("Container ${container.wireName} cannot hold ${encoder.outputCodec} audio.")
            }
        }

        val otherName = string(output.need("output.other_streams", "other_streams"), "output.other_streams")
        val other = OtherStreams.entries.find { it.wireName == otherName }
            ?: fail("output.other_streams must be \"drop\" or \"keep\".")

        val force = output.get("force")?.let { boolean(it, "output.force") } ?: false

        return OutputSpec(
            container, videoCodec, preset, crf, audioCodec, properties.defaultAudioBitrateKbps, other, force,
        )
    }

    private fun obj(node: JsonNode?, path: String, allowed: Set<String>): JsonNode {
        val name = path.ifEmpty { "The request body" }
        if (node == null || !node.isObject) fail("$name must be a JSON object.")
        node.propertyNames().firstOrNull { it !in allowed }?.let {
            fail("Unknown field \"${if (path.isEmpty()) it else "$path.$it"}\".")
        }
        return node
    }

    private fun JsonNode.need(path: String, field: String = path): JsonNode =
        get(field) ?: fail("$path is required.")

    private fun string(node: JsonNode, path: String): String =
        if (node.isString) node.stringValue() else fail("$path must be a string.")

    private fun integer(node: JsonNode, path: String): Long =
        if (node.isIntegralNumber && node.canConvertToLong()) node.longValue() else fail("$path must be an integer.")

    private fun boolean(node: JsonNode, path: String): Boolean =
        if (node.isBoolean) node.booleanValue() else fail("$path must be true or false.")

    private fun fail(detail: String): Nothing = throw ApiException.badRequest(detail)

    private companion object {
        val SHA256 = Regex("[0-9a-fA-F]{64}")
    }
}
