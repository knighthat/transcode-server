package me.knighthat.transcode.security

import me.knighthat.transcode.config.TranscodeProperties
import org.springframework.stereotype.Component
import java.security.MessageDigest
import java.time.Instant
import java.util.Base64
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

enum class Purpose(val wireName: String, val path: String) {
    UPLOAD("upload", "/v1/uploads"),
    DOWNLOAD("download", "/v1/downloads"),
}

/** HMAC-SHA256 over `id|exp|purpose`. */
@Component
class SignedUrls(properties: TranscodeProperties) {
    private val key = SecretKeySpec(properties.signingSecret.toByteArray(), ALGORITHM)

    fun signature(id: UUID, expiresAt: Instant, purpose: Purpose): String {
        val mac = Mac.getInstance(ALGORITHM).apply { init(key) }
        val digest = mac.doFinal("$id|${expiresAt.epochSecond}|${purpose.wireName}".toByteArray())
        return Base64.getUrlEncoder().withoutPadding().encodeToString(digest)
    }

    fun url(baseUrl: String, id: UUID, expiresAt: Instant, purpose: Purpose): String =
        "${baseUrl.trimEnd('/')}${purpose.path}/$id?exp=${expiresAt.epochSecond}&sig=${signature(id, expiresAt, purpose)}"

    fun isValid(id: UUID, expiresAt: Instant, purpose: Purpose, signature: String): Boolean =
        // Compare the encoded text, not decoded bytes: Base64 has several spellings of the same final byte.
        MessageDigest.isEqual(signature(id, expiresAt, purpose).toByteArray(), signature.toByteArray())

    private companion object {
        const val ALGORITHM = "HmacSHA256"
    }
}
