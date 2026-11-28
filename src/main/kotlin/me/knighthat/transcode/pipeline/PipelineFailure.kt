package me.knighthat.transcode.pipeline

import me.knighthat.transcode.job.ErrorCode

/** Ends the job as FAILED. [message] is shown to the client; [log] (ffmpeg's stderr) is only stored. */
class PipelineFailure(val code: ErrorCode, override val message: String, val log: String? = null) :
    RuntimeException(message)

/** The work was stopped from outside, normally by a shutdown. The job keeps its state and resumes later. */
class PipelineInterrupted : RuntimeException("Processing was interrupted")
