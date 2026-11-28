package me.knighthat.transcode.support

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.file.Files
import java.nio.file.Path

/** Sources with the extra streams that `other_streams` is about. */
object Fixtures {
    private val subtitles: Path by lazy {
        TestMedia.directory.resolve("subtitles.srt").also {
            Files.writeString(
                it,
                "1\n00:00:00,500 --> 00:00:01,500\nhello\n\n2\n00:00:02,500 --> 00:00:03,500\nworld\n",
            )
        }
    }

    /** Tags and chapters, with characters that need escaping in an ffmetadata file. */
    private val metadata: Path by lazy {
        TestMedia.directory.resolve("source.ffmeta").also {
            Files.writeString(
                it,
                ";FFMETADATA1\ntitle=A \\= B\\; \\#1\nCUSTOMTAG=custom value\n" +
                    "[CHAPTER]\nTIMEBASE=1/1000\nSTART=0\nEND=2000\ntitle=One\n" +
                    "[CHAPTER]\nTIMEBASE=1/1000\nSTART=2000\nEND=4000\ntitle=Two\n",
            )
        }
    }

    /** Matroska with a titled German SubRip track, chapters, global tags, a font and cover art. */
    fun rich(): Path {
        val font = TestMedia.directory.resolve("font.ttf").also { if (!Files.exists(it)) Files.write(it, ByteArray(64)) }
        val cover = TestMedia.build(
            "cover.png", "-f", "lavfi", "-i", "color=red:size=32x32:duration=1", "-frames:v", "1",
        )
        return TestMedia.build(
            "rich.mkv",
            "-i", TestMedia.simple().toString(), "-i", subtitles.toString(), "-i", metadata.toString(),
            "-map", "0", "-map", "1", "-map_metadata", "2", "-map_chapters", "2", "-c", "copy", "-c:s", "srt",
            "-metadata:s:s:0", "language=ger", "-metadata:s:s:0", "title=Signs",
            "-metadata:s:a:0", "language=fre", "-metadata:s:a:0", "title=Commentary",
            "-attach", font.toString(), "-metadata:s:3", "mimetype=application/x-truetype-font",
            "-attach", cover.toString(), "-metadata:s:4", "mimetype=image/png", "-metadata:s:4", "filename=cover.png",
        )
    }

    /** MP4 with a `mov_text` track that has a title, chapters and standard tags. */
    fun richMp4(): Path = TestMedia.build(
        "rich.mp4",
        "-i", TestMedia.simple().toString(), "-i", subtitles.toString(), "-i", metadata.toString(),
        "-map", "0", "-map", "1", "-map_metadata", "2", "-map_chapters", "2", "-c", "copy", "-c:s", "mov_text",
        "-metadata:s:s:0", "language=deu", "-metadata:s:s:0", "title=Signs", "-movflags", "+use_metadata_tags",
    )

    fun withBitmapSubtitles(): Path {
        val pgs = TestMedia.directory.resolve("subtitles.sup").also { Files.write(it, pgs()) }
        return TestMedia.build(
            "pgs.mkv", "-i", TestMedia.simple().toString(), "-i", pgs.toString(),
            "-map", "0", "-map", "1", "-c", "copy",
        )
    }

    /** A minimal Blu-ray PGS stream with one picture; ffmpeg can read this format but cannot create it. */
    private fun pgs(): ByteArray {
        val out = ByteArrayOutputStream()
        val data = DataOutputStream(out)
        fun segment(seconds: Double, type: Int, body: DataOutputStream.() -> Unit) {
            val bytes = ByteArrayOutputStream()
            DataOutputStream(bytes).body()
            data.writeBytes("PG")
            data.writeInt((seconds * 90_000).toInt())
            data.writeInt(0)
            data.writeByte(type)
            data.writeShort(bytes.size())
            data.write(bytes.toByteArray())
        }
        fun DataOutputStream.shorts(vararg values: Int) = values.forEach { writeShort(it) }
        fun DataOutputStream.bytes(vararg values: Int) = values.forEach { writeByte(it) }

        val width = 8
        val height = 2
        // Run-length data: one byte per pixel, two zero bytes at the end of each line.
        val line = ByteArray(width) { 1 } + byteArrayOf(0, 0)
        val runs = line + line
        segment(0.5, 0x16) {
            shorts(160, 90); bytes(0x10); shorts(0); bytes(0x80, 0, 0, 1)
            shorts(0); bytes(0, 0); shorts(10, 10)
        }
        segment(0.5, 0x17) { bytes(1, 0); shorts(10, 10, width, height) }
        segment(0.5, 0x14) { bytes(0, 0, 1, 235, 128, 128, 255) }
        segment(0.5, 0x15) {
            shorts(0); bytes(0, 0xC0, 0); shorts(runs.size + 4, width, height); write(runs)
        }
        segment(0.5, 0x80) {}
        segment(1.5, 0x16) { shorts(160, 90); bytes(0x10); shorts(1); bytes(0, 0, 0, 0) }
        segment(1.5, 0x80) {}
        return out.toByteArray()
    }
}
