package me.knighthat.transcode

import me.knighthat.transcode.config.TranscodeProperties
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.boot.runApplication

@SpringBootApplication
@EnableConfigurationProperties(TranscodeProperties::class)
class Application

fun main(args: Array<String>) {
    runApplication<Application>(*args)
}
