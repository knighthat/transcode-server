package me.knighthat.transcode.config

import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import me.knighthat.transcode.media.FfmpegBinaries
import org.slf4j.LoggerFactory
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.sqlite.SQLiteConfig
import org.sqlite.SQLiteDataSource
import java.nio.file.Files
import java.time.Clock
import javax.sql.DataSource

@Configuration
class CoreConfiguration {

    @Bean
    fun clock(): Clock = Clock.systemUTC()

    @Bean
    fun ffmpegBinaries(properties: TranscodeProperties): FfmpegBinaries {
        val binaries = FfmpegBinaries.of(properties.ffmpegHomePath)
        LoggerFactory.getLogger(CoreConfiguration::class.java).info("Using ffmpeg in {}", properties.ffmpegHomePath)
        return binaries
    }

    @Bean
    fun encodingLayout(properties: TranscodeProperties): EncodingLayout {
        // Respects the CPU limit of a container.
        val processors = Runtime.getRuntime().availableProcessors()
        val layout = EncodingLayout.resolve(processors, properties.concurrentSegments, properties.threadsPerSegment)
        LoggerFactory.getLogger(CoreConfiguration::class.java).info(
            "{} processors: encoding {} segment(s) at once with {} thread(s) each",
            processors, layout.concurrentSegments, layout.threadsPerSegment,
        )
        return layout
    }

    @Bean(destroyMethod = "close")
    fun dataSource(properties: TranscodeProperties): DataSource {
        val path = properties.databasePath
        Files.createDirectories(path.parent)
        val sqlite = SQLiteConfig().apply {
            setJournalMode(SQLiteConfig.JournalMode.WAL)
            setSynchronous(SQLiteConfig.SynchronousMode.NORMAL)
            setBusyTimeout(10_000)
            enforceForeignKeys(true)
            // Take the write lock at BEGIN, so a transaction can never fail while upgrading from read to write.
            setTransactionMode(SQLiteConfig.TransactionMode.IMMEDIATE)
        }
        val source = SQLiteDataSource(sqlite).apply { url = "jdbc:sqlite:$path" }
        return HikariDataSource(HikariConfig().apply {
            dataSource = source
            maximumPoolSize = 8
            poolName = "sqlite"
        })
    }
}
