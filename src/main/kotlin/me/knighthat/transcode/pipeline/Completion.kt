package me.knighthat.transcode.pipeline

import me.knighthat.transcode.job.Job
import me.knighthat.transcode.job.JobRepository
import me.knighthat.transcode.media.Cancellation
import me.knighthat.transcode.media.Expectation
import me.knighthat.transcode.media.OutputVerifier
import me.knighthat.transcode.media.Plan
import me.knighthat.transcode.storage.Storage
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Clock
import java.time.temporal.ChronoUnit

/** The last step of both pipelines: verify the written file, publish it, then remove everything else. */
@Component
class Completion(
    private val verifier: OutputVerifier,
    private val jobs: JobRepository,
    private val storage: Storage,
    private val clock: Clock,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    fun verifyAndFinish(job: Job, plan: Plan, expectation: Expectation, cancellation: Cancellation) {
        val temporary = storage.temporaryOutput(job.id, plan.container)
        verifier.verify(temporary, plan, expectation, cancellation)
        if (cancellation.isCancelled) throw PipelineInterrupted()

        Files.move(temporary, storage.output(job.id, plan.container), StandardCopyOption.ATOMIC_MOVE)
        // Whole seconds: the value is part of the signed download URL.
        val deadline = clock.instant().truncatedTo(ChronoUnit.SECONDS).plusSeconds(job.retentionSeconds)
        jobs.markFinished(job.id, deadline)
        log.atInfo().addKeyValue("jobId", job.id).log("Job finished; download available until {}", deadline)
        // Only now: until the state is committed these are needed to repeat the work after a crash.
        storage.deleteInputs(job.id)
    }
}
