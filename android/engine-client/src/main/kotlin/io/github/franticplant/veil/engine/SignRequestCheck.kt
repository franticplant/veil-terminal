package io.github.franticplant.veil.engine

import io.github.franticplant.veil.engine.proto.SignRequest
import java.security.MessageDigest
import java.util.Base64

/**
 * Checks that a [SignRequest]'s opaque bytes really are the SSH publickey login the request claims:
 * a string session id followed by SSH_MSG_USERAUTH_REQUEST for [SignRequest.username] with the key
 * in [SignRequest.publicKey].
 *
 * Pure Kotlin/JVM (no Android APIs) so the rules are unit-testable. Every length is bounds checked;
 * malformed input yields [Mismatch] instead of an exception.
 */
object SignRequestCheck {
    /** The outcome of [check]. */
    sealed interface Result

    /** [SignRequest.data] is the claimed login. */
    data class Ok(val algorithm: String, val fingerprint: String?) : Result

    /** [SignRequest.data] is not the claimed login; [reason] is safe to log. */
    data class Mismatch(val reason: String) : Result

    private const val SSH_MSG_USERAUTH_REQUEST = 50
    private const val SERVICE = "ssh-connection"
    private const val METHOD = "publickey"

    /** Key blob types we recognise, with the request algorithm names each may use. */
    private val ALGORITHMS =
        mapOf(
            "ssh-ed25519" to setOf("ssh-ed25519"),
            "ecdsa-sha2-nistp256" to setOf("ecdsa-sha2-nistp256"),
            "ecdsa-sha2-nistp384" to setOf("ecdsa-sha2-nistp384"),
            "ecdsa-sha2-nistp521" to setOf("ecdsa-sha2-nistp521"),
            "ssh-rsa" to setOf("rsa-sha2-256", "rsa-sha2-512"),
            "sk-ssh-ed25519@openssh.com" to setOf("sk-ssh-ed25519@openssh.com"),
            "sk-ecdsa-sha2-nistp256@openssh.com" to setOf("sk-ecdsa-sha2-nistp256@openssh.com"),
        )

    fun check(request: SignRequest): Result {
        val reader = Reader(request.data.toByteArray())
        val sessionId = reader.string() ?: return Mismatch("data ends before the session id")
        if (sessionId.isEmpty()) return Mismatch("session id is empty")
        val payload = reader.rest()
        if (payload.isEmpty()) return Mismatch("data has no userauth request after the session id")
        return checkPayload(request, payload)
    }

    private fun checkPayload(request: SignRequest, payload: ByteArray): Result {
        val reader = Reader(payload)
        val message = reader.u8() ?: return Mismatch("userauth message is truncated")
        if (message != SSH_MSG_USERAUTH_REQUEST) {
            return Mismatch("payload is not SSH_MSG_USERAUTH_REQUEST")
        }
        val username = reader.string() ?: return Mismatch("username is truncated")
        if (!username.contentEquals(request.username.toByteArray(Charsets.UTF_8))) {
            return Mismatch("username does not match the request")
        }
        val service = reader.string() ?: return Mismatch("service is truncated")
        if (!service.contentEquals(SERVICE.toByteArray(Charsets.US_ASCII))) {
            return Mismatch("service is not '$SERVICE'")
        }
        val method = reader.string() ?: return Mismatch("method is truncated")
        if (!method.contentEquals(METHOD.toByteArray(Charsets.US_ASCII))) {
            return Mismatch("method is not '$METHOD'")
        }
        val hasSignature = reader.u8() ?: return Mismatch("signature flag is missing")
        if (hasSignature != 0 && hasSignature != 1) {
            return Mismatch("signature flag is not a boolean")
        }
        if (hasSignature != 1) return Mismatch("request has no signature; not the signing step")

        val algorithmBytes = reader.string() ?: return Mismatch("algorithm is truncated")
        if (algorithmBytes.isEmpty()) return Mismatch("algorithm is empty")
        val algorithm = String(algorithmBytes, Charsets.UTF_8)
        val keyBlob = reader.string() ?: return Mismatch("key blob is truncated")
        if (keyBlob.isEmpty()) return Mismatch("key blob is empty")
        if (reader.remaining != 0) return Mismatch("trailing bytes after the userauth request")

        val expected =
            decodePublicKey(request.publicKey)
                ?: return Mismatch("public_key is not a valid OpenSSH public key")
        if (!keyBlob.contentEquals(expected)) {
            return Mismatch("key blob does not match public_key")
        }
        val keyType = keyType(keyBlob) ?: return Mismatch("key blob has no type")
        val allowed = ALGORITHMS[keyType] ?: return Mismatch("unsupported key type '$keyType'")
        if (algorithm !in allowed) {
            return Mismatch("algorithm '$algorithm' does not match key type '$keyType'")
        }
        return Ok(algorithm, fingerprint(keyBlob))
    }

    /** The key blob from an OpenSSH public key line ("type base64 [comment]"). */
    private fun decodePublicKey(openssh: String): ByteArray? {
        val fields = openssh.trim().split(Regex("\\s+"))
        if (fields.size < 2 || fields[1].isEmpty()) return null
        val blob =
            try {
                Base64.getDecoder().decode(fields[1])
            } catch (_: IllegalArgumentException) {
                return null
            }
        val type = keyType(blob) ?: return null
        if (fields[0] != type) return null
        return blob
    }

    /** The key type at the start of a key blob (a string), or null if it is malformed. */
    private fun keyType(blob: ByteArray): String? {
        val reader = Reader(blob)
        val type = reader.string() ?: return null
        if (type.isEmpty() || reader.remaining == 0) return null
        return String(type, Charsets.UTF_8)
    }

    /** OpenSSH's fingerprint: SHA-256 of the key blob, base64 without padding. */
    private fun fingerprint(blob: ByteArray): String? =
        try {
            val digest = MessageDigest.getInstance("SHA-256").digest(blob)
            "SHA256:" + Base64.getEncoder().withoutPadding().encodeToString(digest)
        } catch (_: java.security.NoSuchAlgorithmException) {
            null
        }

    /** A bounds-checked SSH wire reader: malformed reads return null instead of throwing. */
    private class Reader(private val bytes: ByteArray) {
        private var position = 0

        val remaining: Int
            get() = bytes.size - position

        fun u8(): Int? {
            if (remaining < 1) return null
            return bytes[position++].toInt() and 0xff
        }

        fun u32(): Long? {
            if (remaining < 4) return null
            val value =
                ((bytes[position].toLong() and 0xff) shl 24) or
                    ((bytes[position + 1].toLong() and 0xff) shl 16) or
                    ((bytes[position + 2].toLong() and 0xff) shl 8) or
                    (bytes[position + 3].toLong() and 0xff)
            position += 4
            return value
        }

        /** A string: 4-byte big-endian length, then exactly that many bytes. */
        fun string(): ByteArray? {
            val length = u32() ?: return null
            if (length > remaining.toLong()) return null
            val end = position + length.toInt()
            val value = bytes.copyOfRange(position, end)
            position = end
            return value
        }

        fun rest(): ByteArray = bytes.copyOfRange(position, bytes.size)
    }
}
