package me.knighthat.transcode.api

import me.knighthat.transcode.codec.CodecRegistry
import me.knighthat.transcode.codec.Container
import me.knighthat.transcode.codec.ContainerMatrix
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RestController

/** What a reservation may ask this server for, as found by the scan at startup. */
@RestController
class CapabilitiesController(private val registry: CodecRegistry) {

    @GetMapping("/v1/capabilities")
    fun capabilities(): Map<String, Any> = mapOf(
        "containers" to Container.entries.map { it.wireName },
        // "copy" is always accepted as a codec; whether it fits depends on the uploaded file.
        "video" to registry.video.values.map { encoder ->
            mapOf(
                "codec" to encoder.encoder,
                "output_codec" to encoder.outputCodec,
                "presets" to encoder.presets,
                "crf" to mapOf("min" to encoder.crfRange.first, "max" to encoder.crfRange.last),
                "pixel_formats" to encoder.pixelFormats.toList(),
                "containers" to containers { ContainerMatrix.acceptsVideo(it, encoder.outputCodec) },
            )
        },
        "audio" to registry.audio.values.map { encoder ->
            mapOf(
                "codec" to encoder.encoder,
                "output_codec" to encoder.outputCodec,
                "containers" to containers { ContainerMatrix.acceptsAudio(it, encoder.outputCodec) },
            )
        },
    )

    private fun containers(accepts: (Container) -> Boolean): List<String> =
        Container.entries.filter(accepts).map { it.wireName }
}
