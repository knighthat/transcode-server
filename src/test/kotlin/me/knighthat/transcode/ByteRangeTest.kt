package me.knighthat.transcode

import me.knighthat.transcode.api.ByteRange
import me.knighthat.transcode.media.MetadataFile
import me.knighthat.transcode.media.Planner
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class ByteRangeTest {

    @Test
    fun `single ranges`() {
        assertEquals(ByteRange.Part(0, 0), ByteRange.parse("bytes=0-0", 10))
        assertEquals(ByteRange.Part(2, 9), ByteRange.parse("bytes=2-", 10))
        assertEquals(ByteRange.Part(7, 9), ByteRange.parse("bytes=-3", 10))
        assertEquals(ByteRange.Part(0, 9), ByteRange.parse("bytes=-30", 10))
        assertEquals(ByteRange.Part(5, 9), ByteRange.parse("bytes=5-99999999999999999999", 10))
    }

    @Test
    fun `unsatisfiable ranges`() {
        listOf("bytes=10-", "bytes=11-12", "bytes=-0", "bytes=99999999999999999999-").forEach {
            assertEquals(ByteRange.Unsatisfiable, ByteRange.parse(it, 10)) { it }
        }
    }

    @Test
    fun `anything else means the whole file`() {
        listOf(null, "", "bytes=", "bytes=-", "items=0-1", "bytes=0-1,3-4", "bytes=5-2", "bytes=a-b").forEach {
            assertEquals(ByteRange.Whole, ByteRange.parse(it, 10)) { it }
        }
    }

    @Test
    fun `pixel formats are preserved or refused`() {
        val supported = setOf("yuv420p", "yuv420p10le", "yuvj420p")

        assertEquals("yuv420p10le", Planner.encoderPixelFormat("yuv420p10le", supported))
        assertEquals("yuvj420p", Planner.encoderPixelFormat("yuvj420p", supported))
        assertEquals("yuv420p", Planner.encoderPixelFormat("nv12", supported))
        assertEquals("yuv420p10le", Planner.encoderPixelFormat("p010le", supported))
        assertNull(Planner.encoderPixelFormat("yuv420p12le", supported))
        assertNull(Planner.encoderPixelFormat("rgb24", supported))
        assertNull(Planner.encoderPixelFormat(null, supported))
    }

    @Test
    fun `metadata values cannot break out of their line`() {
        assertEquals("a\\=b\\;c\\#d\\\\e\\\nf", MetadataFile.escape("a=b;c#d\\e\nf\r\u0000"))
    }
}
