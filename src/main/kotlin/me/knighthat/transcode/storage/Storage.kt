package me.knighthat.transcode.storage

import me.knighthat.transcode.codec.Container
import me.knighthat.transcode.config.TranscodeProperties
import org.springframework.stereotype.Component
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.util.UUID

enum class FileRole { PARTIAL_UPLOAD, UPLOAD, WORK_DIRECTORY, OUTPUT, TEMPORARY_OUTPUT }

/** A file or directory that carries a job id in its name. */
data class StoredFile(val path: Path, val jobId: UUID, val role: FileRole)

/** Every path the service touches. All of them are derived from a job id and nothing else. */
@Component
class Storage(properties: TranscodeProperties) {
    private val root = properties.storagePath

    val uploads: Path = root.resolve("uploads")
    val work: Path = root.resolve("work")
    val outputs: Path = root.resolve("outputs")

    init {
        listOf(uploads, work, outputs).forEach { Files.createDirectories(it) }
    }

    /** An upload that is still receiving bytes. */
    fun partialUpload(id: UUID): Path = uploads.resolve("$id.part")

    /** A complete upload. */
    fun upload(id: UUID): Path = uploads.resolve("$id.upload")

    /** Scratch directory for segments and the aux intermediate. */
    fun workDirectory(id: UUID): Path = work.resolve(id.toString())

    fun output(id: UUID, container: Container): Path = outputs.resolve("$id.${container.extension}")

    fun temporaryOutput(id: UUID, container: Container): Path = outputs.resolve("$id.${container.extension}.tmp")

    /** Removes everything that belongs to a job. Safe to call repeatedly. */
    fun deleteAll(id: UUID) {
        deleteInputs(id)
        Container.entries.forEach {
            Files.deleteIfExists(output(id, it))
            Files.deleteIfExists(temporaryOutput(id, it))
        }
    }

    /** Removes everything except the finished output. */
    fun deleteInputs(id: UUID) {
        Files.deleteIfExists(partialUpload(id))
        Files.deleteIfExists(upload(id))
        deleteRecursively(workDirectory(id))
    }

    /**
     * Everything in the storage directories that follows the naming scheme above. Anything else is somebody
     * else's file and is never reported, so never deleted.
     */
    fun storedFiles(): List<StoredFile> = buildList {
        fun scan(directory: Path, pattern: Regex, role: (suffix: String) -> FileRole) {
            Files.list(directory).use { entries ->
                entries.forEach { path ->
                    val match = pattern.matchEntire(path.fileName.toString()) ?: return@forEach
                    add(StoredFile(path, UUID.fromString(match.groupValues[1]), role(match.groupValues.last())))
                }
            }
        }
        scan(uploads, Regex("($ID)\\.(part|upload)")) {
            if (it == "part") FileRole.PARTIAL_UPLOAD else FileRole.UPLOAD
        }
        scan(work, Regex("($ID)")) { FileRole.WORK_DIRECTORY }
        scan(outputs, Regex("($ID)\\.(?:mp4|mkv)(\\.tmp)?")) {
            if (it.isEmpty()) FileRole.OUTPUT else FileRole.TEMPORARY_OUTPUT
        }
    }

    /** Half-written files of work that was cut off. */
    fun deleteTemporaryFiles() {
        storedFiles().forEach { file ->
            when (file.role) {
                FileRole.TEMPORARY_OUTPUT -> Files.deleteIfExists(file.path)
                FileRole.WORK_DIRECTORY -> if (Files.isDirectory(file.path)) {
                    Files.list(file.path).use { entries ->
                        entries.filter { it.fileName.toString().endsWith(".tmp") }.forEach(Files::delete)
                    }
                }
                else -> Unit
            }
        }
    }

    fun deleteRecursively(path: Path) {
        if (!Files.exists(path)) return
        Files.walkFileTree(path, object : SimpleFileVisitor<Path>() {
            override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                Files.deleteIfExists(file)
                return FileVisitResult.CONTINUE
            }

            override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                Files.deleteIfExists(dir)
                return FileVisitResult.CONTINUE
            }
        })
    }

    private companion object {
        const val ID = "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"
    }
}
