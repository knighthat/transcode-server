package me.knighthat.transcode

import me.knighthat.transcode.config.TranscodeProperties
import me.knighthat.transcode.security.Purpose
import me.knighthat.transcode.security.SignedUrls
import me.knighthat.transcode.support.testProperties
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.time.Instant
import java.util.Base64
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

class SignedUrlsTest {
    private val properties: TranscodeProperties = testProperties()
    private val urls = SignedUrls(properties)
    private val id = UUID.fromString("123e4567-e89b-42d3-a456-426614174000")
    private val expires = Instant.ofEpochSecond(1_800_000_000)

    @Test
    fun `the signature is HMAC-SHA256 over id, expiry and purpose`() {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(properties.signingSecret.toByteArray(), "HmacSHA256"))
        val expected = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(mac.doFinal("$id|1800000000|upload".toByteArray()))

        assertEquals(expected, urls.signature(id, expires, Purpose.UPLOAD))
        assertEquals(
            "https://host/base/v1/uploads/$id?exp=1800000000&sig=$expected",
            urls.url("https://host/base/", id, expires, Purpose.UPLOAD),
        )
    }

    @Test
    fun `a signature only verifies for exactly what was signed`() {
        val signature = urls.signature(id, expires, Purpose.UPLOAD)

        assertTrue(urls.isValid(id, expires, Purpose.UPLOAD, signature))
        assertFalse(urls.isValid(id, expires, Purpose.DOWNLOAD, signature))
        assertFalse(urls.isValid(id, expires.plusSeconds(1), Purpose.UPLOAD, signature))
        assertFalse(urls.isValid(UUID.randomUUID(), expires, Purpose.UPLOAD, signature))
        assertFalse(urls.isValid(id, expires, Purpose.UPLOAD, ""))
        assertFalse(urls.isValid(id, expires, Purpose.UPLOAD, signature.dropLast(1)))
        assertFalse(urls.isValid(id, expires, Purpose.UPLOAD, "$signature="))
    }

    @Test
    fun `no alternative spelling of a signature is accepted`() {
        val signature = urls.signature(id, expires, Purpose.UPLOAD)
        val alphabet = ('A'..'Z') + ('a'..'z') + ('0'..'9') + '-' + '_'

        val accepted = alphabet.filter { urls.isValid(id, expires, Purpose.UPLOAD, signature.dropLast(1) + it) }

        assertEquals(listOf(signature.last()), accepted)
    }

    @Test
    fun `another secret gives another signature`() {
        val other = SignedUrls(testProperties(secret = "another-secret-another-secret-123456"))

        assertFalse(other.isValid(id, expires, Purpose.UPLOAD, urls.signature(id, expires, Purpose.UPLOAD)))
    }
}
