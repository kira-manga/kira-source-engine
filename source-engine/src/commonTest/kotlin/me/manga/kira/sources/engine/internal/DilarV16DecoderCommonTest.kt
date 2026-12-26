package me.manga.kira.source.engine.internal

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import me.manga.kira.source.contracts.SourceP256Session
import me.manga.kira.source.contracts.SourceSessionCryptography
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Platform-neutral commonTest coverage for [DilarV16Decoder] envelope parsing, KDF plumbing, and buffer zeroing. */
class DilarV16DecoderCommonTest {
    private val clientPoint = ByteArray(65) { i -> if (i == 0) 4 else (i + 1).toByte() }
    private val serverPoint = ByteArray(65) { i -> if (i == 0) 4 else (i + 71).toByte() }
    private val ivBytes = ByteArray(16) { it.toByte() }
    private val ctBytes = ByteArray(24) { (it + 10).toByte() }
    private val tagBytes = ByteArray(16) { (it + 40).toByte() }

    private fun validEnvelopeMap(
        v: JsonPrimitive = JsonPrimitive(16),
        e: JsonPrimitive = JsonPrimitive(1729000000L),
        epk: JsonPrimitive = JsonPrimitive(DilarV16Decoder.encodeBase64Url(serverPoint)),
        iv: JsonPrimitive = JsonPrimitive(DilarV16Decoder.encodeBase64Url(ivBytes)),
        ct: JsonPrimitive = JsonPrimitive(DilarV16Decoder.encodeBase64Url(ctBytes)),
        tag: JsonPrimitive = JsonPrimitive(DilarV16Decoder.encodeBase64Url(tagBytes)),
    ): Map<String, JsonPrimitive> = mapOf(
        "v" to v,
        "e" to e,
        "epk" to epk,
        "iv" to iv,
        "ct" to ct,
        "tag" to tag,
    )

    @Test
    fun encodeBase64Url_emits_paddingless_url_safe_alphabet() {
        assertEquals("", DilarV16Decoder.encodeBase64Url(ByteArray(0)))
        assertEquals("AA", DilarV16Decoder.encodeBase64Url(byteArrayOf(0)))
        assertEquals("-_8", DilarV16Decoder.encodeBase64Url(byteArrayOf(0xfb.toByte(), 0xff.toByte())))
        val encoded = DilarV16Decoder.encodeBase64Url(ByteArray(32) { it.toByte() })
        assertTrue('=' !in encoded && '+' !in encoded && '/' !in encoded)
    }

    @Test
    fun decrypt_runs_hkdf_and_xchacha_derivation_and_zeroes_all_sensitive_buffers() = runTest {
        val crypto = RecordingCrypto(plaintextBytes = """{"pages":[{"url":"1.webp"}]}""".encodeToByteArray())
        val body = JsonObject(validEnvelopeMap()).toString()

        val plaintext = DilarV16Decoder(crypto).decrypt(body, crypto.session(), clientPoint)

        assertEquals("""{"pages":[{"url":"1.webp"}]}""", plaintext)
        assertEquals(1, crypto.agreements)
        assertEquals(4, crypto.hmacCalls.size)
        assertEquals(1, crypto.sha384Calls.size)
        assertEquals(1, crypto.sha256Calls.size)
        assertEquals(1, crypto.decryptions)

        // Verify HKDF-SHA384 expand block 1 and block 2 suffixes (0x01 and 0x02).
        val firstExpandInput = crypto.hmacCalls[2].second
        val secondExpandInput = crypto.hmacCalls[3].second
        assertEquals(1.toByte(), firstExpandInput.last())
        assertEquals(2.toByte(), secondExpandInput.last())
        assertEquals(48 + firstExpandInput.size, secondExpandInput.size)

        // Verify XChaCha20-Poly1305 subkey and IETF 12-byte nonce (4 zero bytes + last 8 bytes).
        val derivedKey = crypto.recordedFirstHmacOutput.copyOfRange(0, 32)
        val noncePrefix = crypto.recordedFirstHmacOutput.copyOfRange(32, 48)
        val expectedSubkey = HChaCha20.derive(derivedKey, noncePrefix)
        val expectedIetfNonce = ByteArray(12).also { out ->
            crypto.recordedSecondHmacOutput.copyInto(out, destinationOffset = 4, startIndex = 0, endIndex = 8)
        }
        assertContentEquals(expectedSubkey, requireNotNull(crypto.capturedSubkeySnapshot))
        assertContentEquals(expectedIetfNonce, requireNotNull(crypto.capturedNonceSnapshot))
        assertContentEquals(ctBytes + tagBytes, requireNotNull(crypto.capturedCiphertextAndTag))
        assertEquals(32, requireNotNull(crypto.capturedAad).size)

        // All owned secret buffers must be zeroed in finally.
        assertTrue(crypto.sensitiveBuffers.size >= 5)
        assertTrue(crypto.sensitiveBuffers.all { buf -> buf.all { it == 0.toByte() } })
        assertTrue(requireNotNull(crypto.capturedSubkeyBuffer).all { it == 0.toByte() })
        assertTrue(requireNotNull(crypto.capturedNonceBuffer).all { it == 0.toByte() })
    }

    @Test
    fun rejects_malformed_envelopes_and_invalid_client_point_before_key_agreement() = runTest {
        val validBody = JsonObject(validEnvelopeMap()).toString()

        // Invalid clientPoint (wrong size or non-0x04 uncompressed SEC1 prefix).
        for (badClientPoint in listOf(ByteArray(64) { 4 }, ByteArray(65) { 2 }, ByteArray(0))) {
            val crypto = RecordingCrypto()
            assertFailsWith<InvalidEncryptedSourceResponse> {
                DilarV16Decoder(crypto).decrypt(validBody, crypto.session(), badClientPoint)
            }
            assertEquals(0, crypto.agreements)
        }

        val badBodies = listOf(
            "not json",
            "[]",
            JsonObject(validEnvelopeMap(v = JsonPrimitive(15))).toString(),
            JsonObject(validEnvelopeMap(v = JsonPrimitive("16"))).toString(),
            JsonObject(validEnvelopeMap(e = JsonPrimitive(-1L))).toString(),
            JsonObject(validEnvelopeMap(e = JsonPrimitive(9_007_199_254_740_992L))).toString(),
            JsonObject(validEnvelopeMap(e = JsonPrimitive("1729000000"))).toString(),
            JsonObject(validEnvelopeMap() - "tag").toString(),
            JsonObject(validEnvelopeMap() + ("extra" to JsonPrimitive(1))).toString(),
            // Wrong epk length and prefix
            JsonObject(validEnvelopeMap(epk = JsonPrimitive(DilarV16Decoder.encodeBase64Url(ByteArray(32) { 4 })))).toString(),
            JsonObject(validEnvelopeMap(epk = JsonPrimitive(DilarV16Decoder.encodeBase64Url(ByteArray(65) { 2 })))).toString(),
            // Noncanonical base64url trailing bits ("AB" decodes to 0x00, canonical is "AA")
            JsonObject(validEnvelopeMap(iv = JsonPrimitive("AB"))).toString(),
            // Invalid padding / characters
            JsonObject(validEnvelopeMap(iv = JsonPrimitive("AA="))).toString(),
            JsonObject(validEnvelopeMap(iv = JsonPrimitive("not+base64/url"))).toString(),
            // Empty iv, oversized iv (> 256), empty ct, wrong tag length (!= 16)
            JsonObject(validEnvelopeMap(iv = JsonPrimitive(""))).toString(),
            JsonObject(validEnvelopeMap(iv = JsonPrimitive(DilarV16Decoder.encodeBase64Url(ByteArray(257))))).toString(),
            JsonObject(validEnvelopeMap(ct = JsonPrimitive(""))).toString(),
            JsonObject(validEnvelopeMap(tag = JsonPrimitive(DilarV16Decoder.encodeBase64Url(ByteArray(15))))).toString(),
        )

        for (body in badBodies) {
            val crypto = RecordingCrypto()
            assertFailsWith<InvalidEncryptedSourceResponse>("Expected rejection for $body") {
                DilarV16Decoder(crypto).decrypt(body, crypto.session(), clientPoint)
            }
            assertEquals(0, crypto.agreements, "Key agreement must not run for $body")
            assertEquals(0, crypto.decryptions)
        }
    }

    @Test
    fun rejects_invalid_provider_output_lengths_and_invalid_utf8_plaintext_while_zeroing_secrets() = runTest {
        val body = JsonObject(validEnvelopeMap()).toString()

        // Invalid UTF-8 bytes in decrypted plaintext must fail closed and clear sensitive buffers.
        val badUtf8 = RecordingCrypto(plaintextBytes = byteArrayOf(0xFF.toByte(), 0xFE.toByte()))
        assertFailsWith<InvalidEncryptedSourceResponse> {
            DilarV16Decoder(badUtf8).decrypt(body, badUtf8.session(), clientPoint)
        }
        assertTrue(badUtf8.sensitiveBuffers.all { buf -> buf.all { it == 0.toByte() } })

        // Wrong shared secret length (!= 32)
        val shortSecret = RecordingCrypto(sharedSecretLength = 16)
        assertFailsWith<InvalidEncryptedSourceResponse> {
            DilarV16Decoder(shortSecret).decrypt(body, shortSecret.session(), clientPoint)
        }
        assertEquals(0, shortSecret.decryptions)
        assertTrue(shortSecret.sensitiveBuffers.all { buf -> buf.all { it == 0.toByte() } })

        // Wrong SHA-384 output length (!= 48)
        val shortSha384 = RecordingCrypto(sha384Length = 32)
        assertFailsWith<InvalidEncryptedSourceResponse> {
            DilarV16Decoder(shortSha384).decrypt(body, shortSha384.session(), clientPoint)
        }
        assertEquals(0, shortSha384.decryptions)
        assertTrue(shortSha384.sensitiveBuffers.all { buf -> buf.all { it == 0.toByte() } })
    }

    @Test
    fun cancellation_is_rethrown_with_same_identity_and_clears_owned_secrets() = runTest {
        val cancelled = CancellationException("synthetic commonTest cancellation")
        val crypto = RecordingCrypto(cancelOnHmacCall = 3, cancellation = cancelled)
        val body = JsonObject(validEnvelopeMap()).toString()

        val actual = assertFailsWith<CancellationException> {
            DilarV16Decoder(crypto).decrypt(body, crypto.session(), clientPoint)
        }
        assertSame(cancelled, actual)
        assertEquals(0, crypto.decryptions)
        assertTrue(crypto.sensitiveBuffers.isNotEmpty())
        assertTrue(crypto.sensitiveBuffers.all { buf -> buf.all { it == 0.toByte() } })
    }

    private class RecordingCrypto(
        private val plaintextBytes: ByteArray = "ok".encodeToByteArray(),
        private val sharedSecretLength: Int = 32,
        private val sha384Length: Int = 48,
        private val cancelOnHmacCall: Int? = null,
        private val cancellation: CancellationException? = null,
    ) : SourceSessionCryptography {
        var agreements = 0
        var decryptions = 0
        val hmacCalls = mutableListOf<Pair<ByteArray, ByteArray>>()
        val sha384Calls = mutableListOf<ByteArray>()
        val sha256Calls = mutableListOf<ByteArray>()
        val sensitiveBuffers = mutableListOf<ByteArray>()
        var recordedFirstHmacOutput: ByteArray = ByteArray(0)
        var recordedSecondHmacOutput: ByteArray = ByteArray(0)
        var capturedSubkeySnapshot: ByteArray? = null
        var capturedNonceSnapshot: ByteArray? = null
        var capturedSubkeyBuffer: ByteArray? = null
        var capturedNonceBuffer: ByteArray? = null
        var capturedCiphertextAndTag: ByteArray? = null
        var capturedAad: ByteArray? = null

        fun session(): SourceP256Session = object : SourceP256Session {
            override val publicKey: ByteArray get() = ByteArray(65) { if (it == 0) 4 else 1 }

            override suspend fun sharedSecret(peerPublicKey: ByteArray): ByteArray {
                agreements++
                return ByteArray(sharedSecretLength) { (it + 3).toByte() }.also { sensitiveBuffers += it }
            }

            override fun close() = Unit
        }

        override suspend fun createP256Session(): SourceP256Session = session()

        override suspend fun sha256(input: ByteArray): ByteArray {
            sha256Calls += input.copyOf()
            return ByteArray(32) { (it + 5).toByte() }
        }

        override suspend fun sha384(input: ByteArray): ByteArray {
            sha384Calls += input.copyOf()
            return ByteArray(sha384Length) { (it + 9).toByte() }
        }

        override suspend fun hmacSha384(key: ByteArray, input: ByteArray): ByteArray {
            val callNumber = hmacCalls.size + 1
            if (cancelOnHmacCall == callNumber && cancellation != null) throw cancellation
            hmacCalls += key.copyOf() to input.copyOf()
            val out = ByteArray(48) { (it + callNumber * 17).toByte() }
            if (callNumber >= 2) sensitiveBuffers += out
            if (callNumber == 3) recordedFirstHmacOutput = out.copyOf()
            if (callNumber == 4) recordedSecondHmacOutput = out.copyOf()
            return out
        }

        override suspend fun decryptChaCha20Poly1305(
            key: ByteArray,
            nonce: ByteArray,
            ciphertextAndTag: ByteArray,
            associatedData: ByteArray,
        ): ByteArray {
            decryptions++
            capturedSubkeySnapshot = key.copyOf()
            capturedNonceSnapshot = nonce.copyOf()
            capturedSubkeyBuffer = key
            capturedNonceBuffer = nonce
            capturedCiphertextAndTag = ciphertextAndTag.copyOf()
            capturedAad = associatedData.copyOf()
            return plaintextBytes.copyOf().also { sensitiveBuffers += it }
        }
    }
}
