package me.knighthat.transcode.observability

import io.micrometer.core.instrument.Gauge
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.binder.BaseUnits
import io.micrometer.core.instrument.binder.MeterBinder
import me.knighthat.transcode.job.JobRepository
import me.knighthat.transcode.job.JobStatus
import me.knighthat.transcode.job.SegmentRepository
import me.knighthat.transcode.job.SegmentSummary
import me.knighthat.transcode.storage.DiskSpace
import org.springframework.stereotype.Component

/**
 * Gauges read at scrape time. None of them names a job: whoever knows a job id can read its status and from
 * there its download URL, so ids appear in logs only.
 */
@Component
class TranscodeMetrics(
    private val jobs: JobRepository,
    private val segments: SegmentRepository,
    private val disk: DiskSpace,
) : MeterBinder {

    override fun bindTo(registry: MeterRegistry) {
        gauge(registry, "transcode.queue.size", "Jobs occupying a slot of MAX_QUEUE_SIZE") {
            jobs.countByStatus(JobStatus.OCCUPYING).toDouble()
        }
        gauge(registry, "transcode.job.active", "1 while a job is being processed") {
            if (jobs.active() == null) 0.0 else 1.0
        }
        gauge(registry, "transcode.segments.done", "Finished segments of the active job") {
            activeSegments()?.done?.toDouble() ?: 0.0
        }
        gauge(registry, "transcode.segments.total", "Segments of the active job") {
            activeSegments()?.total?.toDouble() ?: 0.0
        }
        gauge(registry, "transcode.disk.reserved", "Disk space reserved by unfinished jobs", BaseUnits.BYTES) {
            jobs.reservedBytes().toDouble()
        }
        gauge(registry, "transcode.disk.free", "Usable space in the storage directory", BaseUnits.BYTES) {
            disk.usableBytes().toDouble()
        }
    }

    private fun activeSegments(): SegmentSummary? = jobs.active()?.let { segments.summary(it.id) }

    private fun gauge(
        registry: MeterRegistry,
        name: String,
        description: String,
        unit: String? = null,
        value: () -> Double,
    ) {
        Gauge.builder(name) { value() }.description(description).baseUnit(unit).register(registry)
    }
}
