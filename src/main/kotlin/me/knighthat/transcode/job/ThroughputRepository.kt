package me.knighthat.transcode.job

import org.springframework.stereotype.Repository

data class Throughput(val codec: String, val preset: String, val resolution: String, val fps: Double)

@Repository
class ThroughputRepository(private val db: Database) {

    /** Per-segment encoding speed in frames per second, or `null` when nothing is known. */
    fun fps(codec: String, preset: String, resolution: String): Double? =
        db.jdbc.sql("SELECT fps FROM throughput WHERE codec = ? AND preset = ? AND resolution = ?")
            .params(codec, preset, resolution)
            .query(Double::class.java).optional().orElse(null)

    /** Identifies what the table was last benchmarked on, or `null` if never. */
    fun benchmarkFingerprint(): String? =
        db.jdbc.sql("SELECT fingerprint FROM benchmark WHERE id = 1").query(String::class.java).optional().orElse(null)

    /** Drops everything known, which belongs to other hardware or software, in favour of a new benchmark. */
    fun replaceAll(measurements: List<Throughput>, fingerprint: String) = db.write { jdbc ->
        jdbc.sql("DELETE FROM throughput").update()
        measurements.forEach {
            jdbc.sql("INSERT INTO throughput (codec, preset, resolution, fps, samples) VALUES (?, ?, ?, ?, 0)")
                .params(it.codec, it.preset, it.resolution, it.fps)
                .update()
        }
        jdbc.sql("INSERT OR REPLACE INTO benchmark (id, fingerprint) VALUES (1, ?)").params(fingerprint).update()
    }

    /** Folds a finished segment's speed into the table. The first measurement replaces the benchmark value. */
    fun record(codec: String, preset: String, resolution: String, fps: Double) = db.write {
        it.sql(
            """
            INSERT INTO throughput (codec, preset, resolution, fps, samples)
            VALUES (:codec, :preset, :resolution, :fps, 1)
            ON CONFLICT (codec, preset, resolution) DO UPDATE SET
                fps = CASE WHEN samples = 0 THEN :fps ELSE fps * (1 - :weight) + :fps * :weight END,
                samples = samples + 1
            """,
        )
            .param("codec", codec).param("preset", preset).param("resolution", resolution)
            .param("fps", fps).param("weight", NEW_SAMPLE_WEIGHT)
            .update()
    }

    private companion object {
        const val NEW_SAMPLE_WEIGHT = 0.2
    }
}
