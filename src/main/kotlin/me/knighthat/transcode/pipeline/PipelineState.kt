package me.knighthat.transcode.pipeline

import com.fasterxml.jackson.annotation.JsonAutoDetect
import com.fasterxml.jackson.annotation.PropertyAccessor
import com.fasterxml.jackson.databind.json.JsonMapper
import com.fasterxml.jackson.module.paramnames.ParameterNamesModule
import me.knighthat.transcode.job.JobRepository
import me.knighthat.transcode.media.Expectation
import me.knighthat.transcode.media.Plan
import me.knighthat.transcode.media.Rational
import org.springframework.stereotype.Component
import java.util.UUID

/**
 * What the later stages of a segmented job need to know about the source, which no longer exists by then.
 * File names are relative to the job's work directory.
 */
data class PipelineState(
    val plan: Plan,
    val expectation: Expectation,
    val sourceStartMicros: Long,
    val frameRate: Rational,
    val auxName: String?,
    val metadataName: String?,
    val coverNames: List<String>,
)

@Component
class PipelineStateStore(private val jobs: JobRepository) {
    fun save(id: UUID, state: PipelineState) = jobs.savePipelineState(id, MAPPER.writeValueAsString(state))

    fun load(id: UUID): PipelineState {
        val json = jobs.pipelineState(id) ?: error("Job $id has no stored pipeline state")
        return MAPPER.readValue(json, PipelineState::class.java)
    }

    companion object {
        /** Fields only, so that computed properties are neither stored nor expected. */
        val MAPPER: JsonMapper = JsonMapper.builder()
            .addModule(ParameterNamesModule())
            .visibility(PropertyAccessor.ALL, JsonAutoDetect.Visibility.NONE)
            .visibility(PropertyAccessor.FIELD, JsonAutoDetect.Visibility.ANY)
            .visibility(PropertyAccessor.CREATOR, JsonAutoDetect.Visibility.ANY)
            .build()
    }
}
