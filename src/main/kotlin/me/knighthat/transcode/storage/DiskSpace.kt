package me.knighthat.transcode.storage

import me.knighthat.transcode.config.TranscodeProperties
import org.springframework.stereotype.Component
import java.nio.file.Files

fun interface DiskSpace {
    fun usableBytes(): Long
}

@Component
class FileStoreDiskSpace(private val properties: TranscodeProperties, @Suppress("unused") storage: Storage) : DiskSpace {
    override fun usableBytes(): Long = Files.getFileStore(properties.storagePath).usableSpace
}
