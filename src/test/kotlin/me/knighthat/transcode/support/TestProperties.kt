package me.knighthat.transcode.support

import me.knighthat.transcode.config.TranscodeProperties

fun testProperties(
    secret: String = IntegrationTest.SECRET,
    storageDir: String = IntegrationTest.STORAGE.toString(),
    ffmpegPath: String = "ffmpeg",
    ffprobePath: String = "ffprobe",
) = TranscodeProperties(
    maxQueueSize = 10,
    uploadWindowSeconds = 86_400,
    defaultRetentionSeconds = 86_400,
    retentionMinSeconds = 3_600,
    retentionMaxSeconds = 604_800,
    segmentSeconds = 2,
    concurrentSegments = 2,
    threadsPerSegment = 2,
    signingSecret = secret,
    storageDir = storageDir,
    sqlitePath = "",
    ffmpegPath = ffmpegPath,
    ffprobePath = ffprobePath,
    maxFileBytes = 1L shl 36,
    diskReserveFactor = 3.0,
    defaultAudioBitrateKbps = 192,
    expiredGraceSeconds = 3_600,
    segmentMaxAttempts = 3,
    stallTimeoutSeconds = 600,
    sweepIntervalSeconds = 60,
    x265CrfMin = 18,
    x265CrfMax = 35,
    inputFormats = listOf("mov", "matroska", "mpegts"),
    ffmpegTimeoutSeconds = 600,
    ffprobeTimeoutSeconds = 60,
    verifyConcurrency = 2,
    timestampToleranceMs = 2,
    durationToleranceMs = 250,
)
