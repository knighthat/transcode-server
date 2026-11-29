package me.knighthat.transcode.config

import jakarta.validation.constraints.AssertTrue
import jakarta.validation.constraints.DecimalMin
import jakarta.validation.constraints.Max
import jakarta.validation.constraints.Min
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.NotEmpty
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.validation.annotation.Validated
import java.nio.file.Path

/**
 * Bound from `transcode.*`; `application.yml` maps each documented environment variable onto it.
 * Invalid values stop the application at startup.
 */
@Validated
@ConfigurationProperties("transcode")
data class TranscodeProperties(
    @field:Min(1) val maxQueueSize: Int,
    @field:Min(1) val uploadWindowSeconds: Long,
    @field:Min(1) val defaultRetentionSeconds: Long,
    @field:Min(1) val retentionMinSeconds: Long,
    @field:Min(1) val retentionMaxSeconds: Long,
    @field:Min(1) val segmentSeconds: Int,
    /** 0 means: derive from the processor count, see [EncodingLayout]. */
    @field:Min(0) @field:Max(256) val concurrentSegments: Int,
    @field:Min(0) @field:Max(256) val threadsPerSegment: Int,
    val signingSecret: String = "",
    @field:NotBlank val storageDir: String = "",
    val sqlitePath: String = "",
    /** An ffmpeg installation: `bin/ffmpeg` and `bin/ffprobe`. The launch script sets it. */
    val ffmpegHome: String = "",
    @field:Min(1) val maxFileBytes: Long,
    @field:DecimalMin("1.0") val diskReserveFactor: Double,
    @field:Min(8) @field:Max(512) val defaultAudioBitrateKbps: Int,
    @field:Min(0) val expiredGraceSeconds: Long,
    @field:Min(1) val segmentMaxAttempts: Int,
    @field:Min(1) val stallTimeoutSeconds: Long,
    @field:Min(1) val sweepIntervalSeconds: Long,
    @field:Min(0) @field:Max(51) val x265CrfMin: Int,
    @field:Min(0) @field:Max(51) val x265CrfMax: Int,
    @field:Min(0) @field:Max(51) val x264CrfMin: Int,
    @field:Min(0) @field:Max(51) val x264CrfMax: Int,
    @field:Min(0) @field:Max(63) val svtAv1CrfMin: Int,
    @field:Min(0) @field:Max(63) val svtAv1CrfMax: Int,
    @field:Min(0) @field:Max(63) val vp9CrfMin: Int,
    @field:Min(0) @field:Max(63) val vp9CrfMax: Int,
    val benchmarkEnabled: Boolean,
    @field:Min(1) val benchmarkTimeoutSeconds: Long,
    @field:NotEmpty val inputFormats: List<String>,
    @field:Min(1) val ffmpegTimeoutSeconds: Long,
    @field:Min(1) val ffprobeTimeoutSeconds: Long,
    @field:Min(1) val verifyConcurrency: Int,
    @field:Min(1) val timestampToleranceMs: Long,
    @field:Min(1) val durationToleranceMs: Long,
) {
    val storagePath: Path get() = Path.of(storageDir).toAbsolutePath().normalize()

    val databasePath: Path
        get() = if (sqlitePath.isBlank()) storagePath.resolve("transcode.db") else Path.of(sqlitePath).toAbsolutePath()

    val ffmpegHomePath: Path get() = Path.of(ffmpegHome).toAbsolutePath().normalize()

    @get:AssertTrue(message = "FFMPEG_HOME is required: a directory with bin/ffmpeg and bin/ffprobe")
    val isFfmpegHomeSet: Boolean
        get() = ffmpegHome.isNotBlank()

    @get:AssertTrue(message = "SIGNING_SECRET is required and must be at least $MIN_SECRET_BYTES bytes long")
    val isSigningSecretValid: Boolean
        get() = signingSecret.toByteArray().size >= MIN_SECRET_BYTES

    @get:AssertTrue(message = "DEFAULT_RETENTION_SECONDS must lie within [RETENTION_MIN_SECONDS, RETENTION_MAX_SECONDS]")
    val isRetentionRangeValid: Boolean
        get() = retentionMinSeconds <= retentionMaxSeconds &&
            defaultRetentionSeconds in retentionMinSeconds..retentionMaxSeconds

    @get:AssertTrue(message = "Each *_CRF_MIN must not exceed its *_CRF_MAX")
    val isCrfRangeValid: Boolean
        get() = x265CrfMin <= x265CrfMax && x264CrfMin <= x264CrfMax && svtAv1CrfMin <= svtAv1CrfMax &&
            vp9CrfMin <= vp9CrfMax

    @get:AssertTrue(message = "INPUT_FORMATS must contain only demuxer names (letters, digits, underscore)")
    val isInputFormatListValid: Boolean
        get() = inputFormats.all { it.matches(Regex("[a-z0-9_]+")) }

    /** ffmpeg reads `%` in an output file name as a numbering pattern. */
    @get:AssertTrue(message = "STORAGE_DIR must not contain '%'")
    val isStorageDirUsable: Boolean
        get() = '%' !in storageDir

    // The secret must never reach logs through a generated toString().
    override fun toString(): String = "TranscodeProperties(storageDir=$storageDir)"

    companion object {
        const val MIN_SECRET_BYTES = 32
    }
}
