package io.github.franticplant.veil.engine

import com.google.protobuf.ByteString
import io.github.franticplant.veil.engine.proto.SignRequest
import java.nio.ByteBuffer
import java.util.Base64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SignRequestCheckTest {
    private val keyBlob = sshString("ssh-ed25519") + sshString(ByteArray(32) { it.toByte() })
    private val keyLine = "ssh-ed25519 ${base64(keyBlob)} test"

    private fun sshString(value: ByteArray): ByteArray =
        ByteBuffer.allocate(4).putInt(value.size).array() + value

    private fun sshString(value: String): ByteArray = sshString(value.toByteArray(Charsets.UTF_8))

    private fun base64(value: ByteArray): String = Base64.getEncoder().encodeToString(value)

    private fun login(
        user: String = "alice",
        sessionId: ByteArray = ByteArray(32) { (it + 1).toByte() },
        message: Int = 50,
        service: String = "ssh-connection",
        method: String = "publickey",
        hasSignature: Int = 1,
        algorithm: String = "ssh-ed25519",
        key: ByteArray = keyBlob,
        extra: ByteArray = ByteArray(0),
    ): ByteArray =
        sshString(sessionId) +
            byteArrayOf(message.toByte()) +
            sshString(user) +
            sshString(service) +
            sshString(method) +
            byteArrayOf(hasSignature.toByte()) +
            sshString(algorithm) +
            sshString(key) +
            extra

    private fun request(
        data: ByteArray = login(),
        username: String = "alice",
        publicKey: String = keyLine,
    ): SignRequest =
        SignRequest.newBuilder()
            .setSessionId(1L)
            .setPromptId(2L)
            .setPublicKey(publicKey)
            .setUsername(username)
            .setHost("keynest.example")
            .setPort(22)
            .setData(ByteString.copyFrom(data))
            .build()

    private fun validate(
        data: ByteArray = login(),
        username: String = "alice",
        publicKey: String = keyLine,
    ): SignRequestCheck.Result =
        SignRequestCheck.check(request(data = data, username = username, publicKey = publicKey))

    private fun assertMismatch(result: SignRequestCheck.Result, reason: String) {
        assertTrue("expected Mismatch, got $result", result is SignRequestCheck.Mismatch)
        val text = (result as SignRequestCheck.Mismatch).reason
        assertTrue("reason '$text' should mention '$reason'", text.contains(reason))
    }

    @Test
    fun acceptsTheClaimedLogin() {
        val result = validate()
        assertTrue("expected Ok, got $result", result is SignRequestCheck.Ok)
        val ok = result as SignRequestCheck.Ok
        assertEquals("ssh-ed25519", ok.algorithm)
        assertEquals("SHA256:ZkAslGjFiUHdGf/WUL8rQvkib4PTvQatUV0OUQSncCA", ok.fingerprint)
    }

    @Test
    fun rejectsAnotherUsername() {
        assertMismatch(validate(data = login(user = "mallory")), "username")
        assertMismatch(validate(username = "mallory"), "username")
    }

    @Test
    fun rejectsAnotherService() {
        assertMismatch(validate(data = login(service = "ssh-other")), "service")
    }

    @Test
    fun rejectsAnotherMethod() {
        assertMismatch(validate(data = login(method = "password")), "method")
    }

    @Test
    fun rejectsAnotherKeyBlob() {
        val other = sshString("ssh-ed25519") + sshString(ByteArray(32) { (it + 2).toByte() })
        assertMismatch(validate(publicKey = "ssh-ed25519 ${base64(other)}"), "key blob")
    }

    @Test
    fun rejectsTruncatedData() {
        val data = login()
        assertMismatch(validate(data = data.copyOf(data.size - 1)), "truncated")
        // A session-id length that runs past the end of the buffer.
        assertMismatch(validate(data = byteArrayOf(0, 0, 0, 32, 1, 2)), "session id")
    }

    @Test
    fun rejectsTrailingBytes() {
        assertMismatch(validate(data = login(extra = byteArrayOf(0))), "trailing")
    }

    @Test
    fun rejectsEmptySessionId() {
        assertMismatch(validate(data = login(sessionId = ByteArray(0))), "session id is empty")
    }

    @Test
    fun rejectsAnotherMessage() {
        assertMismatch(validate(data = login(message = 51)), "SSH_MSG_USERAUTH_REQUEST")
    }

    @Test
    fun rejectsSignatureFlagsOtherThanTheSigningStep() {
        assertMismatch(validate(data = login(hasSignature = 0)), "not the signing step")
        assertMismatch(validate(data = login(hasSignature = 2)), "boolean")
    }

    @Test
    fun rejectsAlgorithmThatDoesNotMatchTheKey() {
        assertMismatch(
            validate(data = login(algorithm = "rsa-sha2-256")),
            "does not match key type",
        )
    }

    @Test
    fun rejectsMalformedPublicKey() {
        assertMismatch(validate(publicKey = "ssh-ed25519 not-base64"), "public_key")
        assertMismatch(validate(publicKey = "ssh-rsa ${base64(keyBlob)}"), "public_key")
    }
}
