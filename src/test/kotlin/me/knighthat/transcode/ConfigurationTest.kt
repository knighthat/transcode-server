package me.knighthat.transcode

import me.knighthat.transcode.config.TranscodeProperties
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.springframework.boot.autoconfigure.context.ConfigurationPropertiesAutoConfiguration
import org.springframework.boot.validation.autoconfigure.ValidationAutoConfiguration
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.env.YamlPropertySourceLoader
import org.springframework.boot.test.context.runner.ApplicationContextRunner
import org.springframework.context.annotation.Configuration
import org.springframework.core.io.ClassPathResource

/** Binds the real application.yml with "environment variables" supplied as properties. */
class ConfigurationTest {

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(TranscodeProperties::class)
    class Binding

    private val valid = mapOf(
        "SIGNING_SECRET" to "x".repeat(32), "STORAGE_DIR" to "/tmp/unused", "FFMPEG_HOME" to "/opt/ffmpeg",
    )

    /** Returns the startup failure as one string, or `null` when the configuration is accepted. */
    private fun start(environment: Map<String, String>): String? {
        var failure: String? = null
        ApplicationContextRunner()
            .withConfiguration(
                org.springframework.boot.autoconfigure.AutoConfigurations.of(
                    ConfigurationPropertiesAutoConfiguration::class.java, ValidationAutoConfiguration::class.java,
                ),
            )
            .withUserConfiguration(Binding::class.java)
            .withInitializer { context ->
                YamlPropertySourceLoader().load("application", ClassPathResource("application.yml"))
                    .forEach { context.environment.propertySources.addLast(it) }
            }
            .withPropertyValues(*environment.map { "${it.key}=${it.value}" }.toTypedArray())
            .run { context ->
                failure = context.startupFailure?.let { error ->
                    generateSequence<Throwable>(error) { it.cause }.joinToString("\n") { it.message.orEmpty() }
                }
            }
        return failure
    }

    @Test
    fun `the documented defaults are valid`() {
        assertNull(start(valid))
    }

    @Test
    fun `a missing or short signing secret stops startup`() {
        listOf(valid - "SIGNING_SECRET", valid + ("SIGNING_SECRET" to "x".repeat(31))).forEach {
            val failure = start(it)
            assertNotNull(failure)
            assertTrue("SIGNING_SECRET" in failure!!) { failure }
        }
    }

    @Test
    fun `a missing storage directory stops startup`() {
        val failure = start(valid - "STORAGE_DIR")

        assertTrue("storageDir" in failure.orEmpty()) { failure.orEmpty() }
    }

    @Test
    fun `a default retention outside the allowed range stops startup`() {
        listOf("3599", "604801").forEach {
            val failure = start(valid + ("DEFAULT_RETENTION_SECONDS" to it))
            assertTrue("DEFAULT_RETENTION_SECONDS" in failure.orEmpty()) { failure.orEmpty() }
        }
        assertNotNull(start(valid + mapOf("RETENTION_MIN_SECONDS" to "100", "RETENTION_MAX_SECONDS" to "50")))
    }

    @Test
    fun `a missing ffmpeg home stops startup`() {
        val failure = start(valid - "FFMPEG_HOME")

        assertTrue("FFMPEG_HOME is required" in failure.orEmpty()) { failure.orEmpty() }
    }

    @Test
    fun `nonsense numbers stop startup`() {
        listOf(
            "MAX_QUEUE_SIZE" to "0", "SEGMENT_SECONDS" to "0", "CONCURRENT_SEGMENTS" to "-1",
            "DISK_RESERVE_FACTOR" to "0.5", "MAX_FILE_BYTES" to "many", "INPUT_FORMATS" to "mov;rm",
            "STORAGE_DIR" to "/data/100%",
        ).forEach { assertNotNull(start(valid + it)) { "${it.first}=${it.second} was accepted" } }
    }
}
