package me.knighthat.transcode.media

import jakarta.annotation.PreDestroy
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component
import java.io.IOException
import java.io.InputStream
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

enum class Outcome { EXITED, TIMED_OUT, STALLED, CANCELLED }

data class ProcessResult(val outcome: Outcome, val exitCode: Int, val stderrTail: String) {
    val succeeded: Boolean get() = outcome == Outcome.EXITED && exitCode == 0
}

/** Lets the owner of a long-running process ask for it to be killed; cancelling a parent cancels its children. */
class Cancellation(private val parent: Cancellation? = null) {
    @Volatile
    private var cancelled = false

    val isCancelled: Boolean get() = cancelled || parent?.isCancelled == true

    fun cancel() {
        cancelled = true
    }
}

/**
 * The only place that starts ffmpeg and ffprobe: argument lists only, a minimal environment, both output
 * pipes drained on their own threads, and a forced kill on timeout, stall, cancellation or shutdown.
 */
@Component
class ProcessRunner {
    private val log = LoggerFactory.getLogger(javaClass)
    private val running = ConcurrentHashMap.newKeySet<Process>()

    @Volatile
    private var shuttingDown = false

    /**
     * Runs [command] to completion. With a [stallTimeout], stdout must be ffmpeg `-progress` output, and the
     * process is killed when its counters stop advancing for that long.
     */
    fun run(
        command: List<String>,
        hardTimeout: Duration,
        directory: Path? = null,
        stallTimeout: Duration? = null,
        cancellation: Cancellation? = null,
        onStdout: (String) -> Unit = {},
    ): ProcessResult {
        if (shuttingDown || cancellation?.isCancelled == true) return ProcessResult(Outcome.CANCELLED, -1, "")

        val builder = ProcessBuilder(command)
        directory?.let { builder.directory(it.toFile()) }
        builder.environment().apply {
            clear()
            put("LC_ALL", "C")
            // SVT-AV1 prints its banner regardless of ffmpeg's -v; this limits it to errors.
            put("SVT_LOG", "1")
        }
        val process = builder.start()
        running.add(process)
        try {
            process.outputStream.close()
            val lastAdvance = AtomicLong(System.nanoTime())
            val tail = TailBuffer(STDERR_TAIL_CHARS)
            val counters = HashMap<String, String>()
            var callbackFailure: Throwable? = null
            val stdout = drain(process.inputStream, "stdout") { line ->
                if (isAdvance(line, counters)) lastAdvance.set(System.nanoTime())
                if (callbackFailure == null) {
                    // Keep reading after a failing callback, otherwise the child blocks on a full pipe.
                    runCatching { onStdout(line) }.onFailure { callbackFailure = it }
                }
            }
            val stderr = drain(process.errorStream, "stderr", tail::append)

            val deadline = System.nanoTime() + hardTimeout.toNanos()
            var outcome = Outcome.EXITED
            while (!process.waitFor(POLL_MILLIS, TimeUnit.MILLISECONDS)) {
                val now = System.nanoTime()
                outcome = when {
                    shuttingDown || cancellation?.isCancelled == true -> Outcome.CANCELLED
                    now > deadline -> Outcome.TIMED_OUT
                    stallTimeout != null && now - lastAdvance.get() > stallTimeout.toNanos() -> Outcome.STALLED
                    else -> continue
                }
                process.destroyForcibly()
                process.waitFor()
                break
            }
            stdout.join()
            stderr.join()
            // A kill issued by shutdown() between two polls shows up as a normal exit.
            if (outcome == Outcome.EXITED && process.exitValue() != 0 && shuttingDown) outcome = Outcome.CANCELLED
            callbackFailure?.let { throw IllegalStateException("Could not process the output of ${command.first()}", it) }
            return ProcessResult(outcome, process.exitValue(), tail.toString())
        } finally {
            if (process.isAlive) process.destroyForcibly()
            running.remove(process)
        }
    }

    @PreDestroy
    fun shutdown() {
        shuttingDown = true
        if (running.isNotEmpty()) log.info("Stopping {} running ffmpeg process(es)", running.size)
        running.forEach { it.destroyForcibly() }
    }

    private fun drain(stream: InputStream, name: String, onLine: (String) -> Unit): Thread =
        Thread.ofVirtual().name("process-$name").start {
            try {
                stream.bufferedReader().forEachLine(onLine)
            } catch (e: IOException) {
                log.debug("Process {} closed early: {}", name, e.message)
            }
        }

    /** `frame=`, `out_time_us=` or `total_size=` changing value means ffmpeg is still getting somewhere. */
    private fun isAdvance(line: String, counters: MutableMap<String, String>): Boolean {
        val key = line.substringBefore('=', "")
        if (key != "frame" && key != "out_time_us" && key != "total_size") return false
        val value = line.substringAfter('=')
        return counters.put(key, value) != value
    }

    private class TailBuffer(private val limit: Int) {
        private val text = StringBuilder()

        @Synchronized
        fun append(line: String) {
            text.append(line).append('\n')
            if (text.length > limit) text.delete(0, text.length - limit)
        }

        @Synchronized
        override fun toString() = text.toString()
    }

    private companion object {
        const val STDERR_TAIL_CHARS = 8_000
        const val POLL_MILLIS = 100L
    }
}
