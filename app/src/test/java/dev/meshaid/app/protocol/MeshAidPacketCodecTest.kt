package dev.meshaid.app.protocol

import dev.meshaid.app.domain.models.MeshAidMessage
import dev.meshaid.app.domain.models.PayloadType
import dev.meshaid.app.domain.models.Priority
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MeshAidPacketCodecTest {

    @Test
    fun testSerializationAndDeserializationRoundtrip() {
        val messageId = byteArrayOf(0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08)
        val signature = ByteArray(64) { (it + 1).toByte() }
        val payload = "{\"sos\":\"trapped\",\"victims\":2}".toByteArray(Charsets.UTF_8)
        val timestamp = 1716000000L
        val ttl = 172800L
        val lat = 37.7749f
        val lng = -122.4194f

        val originalPacket = MeshAidPacket(
            version = 1,
            priority = Priority.CIVILIAN_SOS,
            hopCount = 3,
            messageId = messageId,
            timestampSeconds = timestamp,
            ttlSeconds = ttl,
            latitude = lat,
            longitude = lng,
            signature = signature,
            payload = payload
        )

        val encoded = MeshAidPacketCodec.encodePacket(originalPacket)
        assertEquals(MeshAidPacketCodec.FIXED_HEADER_SIZE + payload.size, encoded.size)

        // Verify magic bytes
        assertEquals(MeshAidPacketCodec.MAGIC_BYTE_0, encoded[0])
        assertEquals(MeshAidPacketCodec.MAGIC_BYTE_1, encoded[1])

        val decoded = MeshAidPacketCodec.decodePacket(encoded)
        assertEquals(originalPacket.version, decoded.version)
        assertEquals(originalPacket.priority, decoded.priority)
        assertEquals(originalPacket.hopCount, decoded.hopCount)
        assertArrayEquals(originalPacket.messageId, decoded.messageId)
        assertEquals(originalPacket.timestampSeconds, decoded.timestampSeconds)
        assertEquals(originalPacket.ttlSeconds, decoded.ttlSeconds)
        assertNotNull(decoded.latitude)
        assertEquals(lat, decoded.latitude!!, 0.0001f)
        assertNotNull(decoded.longitude)
        assertEquals(lng, decoded.longitude!!, 0.0001f)
        assertArrayEquals(originalPacket.signature, decoded.signature)
        assertArrayEquals(originalPacket.payload, decoded.payload)
    }

    @Test
    fun testMagicHeaderValidation() {
        val packet = MeshAidPacket(
            version = 1,
            priority = Priority.GENERAL_INFO,
            hopCount = 0,
            messageId = ByteArray(8) { 0x01 },
            timestampSeconds = 1716000000L,
            ttlSeconds = 3600L,
            payload = "{\"status\":\"ok\"}".toByteArray(Charsets.UTF_8)
        )
        val encoded = MeshAidPacketCodec.encodePacket(packet)

        // Verify valid magic header at bytes 0 and 1
        assertEquals(MeshAidPacketCodec.MAGIC_BYTE_0, encoded[0])
        assertEquals(MeshAidPacketCodec.MAGIC_BYTE_1, encoded[1])

        // Tamper with magic byte 0
        val tamperedMagic0 = encoded.clone()
        tamperedMagic0[0] = 0x00
        var caughtMagic0 = false
        try {
            MeshAidPacketCodec.decodePacket(tamperedMagic0)
        } catch (e: PacketIntegrityException) {
            caughtMagic0 = true
        }
        assertTrue("Corrupted magic byte 0 must throw PacketIntegrityException", caughtMagic0)

        // Tamper with magic byte 1
        val tamperedMagic1 = encoded.clone()
        tamperedMagic1[1] = 0x00
        var caughtMagic1 = false
        try {
            MeshAidPacketCodec.decodePacket(tamperedMagic1)
        } catch (e: PacketIntegrityException) {
            caughtMagic1 = true
        }
        assertTrue("Corrupted magic byte 1 must throw PacketIntegrityException", caughtMagic1)
    }

    @Test
    fun testBufferBoundaryChecks() {
        assertEquals(96, MeshAidPacketCodec.FIXED_HEADER_SIZE)
        assertEquals(96, MeshAidPacketCodec.HEADER_SIZE)

        // Buffer smaller than 96 bytes (e.g. 95 bytes)
        val truncated95 = ByteArray(95) { 0x00 }
        truncated95[0] = MeshAidPacketCodec.MAGIC_BYTE_0
        truncated95[1] = MeshAidPacketCodec.MAGIC_BYTE_1
        var caughtTruncated = false
        try {
            MeshAidPacketCodec.decodePacket(truncated95)
        } catch (e: PacketIntegrityException) {
            caughtTruncated = true
        }
        assertTrue("Buffer of 95 bytes must throw PacketIntegrityException", caughtTruncated)

        // Empty payload packet should have exact size of FIXED_HEADER_SIZE (96 bytes)
        val emptyPayloadPacket = MeshAidPacket(
            version = 1,
            priority = Priority.GENERAL_INFO,
            hopCount = 0,
            messageId = ByteArray(8) { 0x02 },
            timestampSeconds = 1716000000L,
            ttlSeconds = 3600L,
            payload = ByteArray(0)
        )
        val encodedEmpty = MeshAidPacketCodec.encodePacket(emptyPayloadPacket)
        assertEquals(MeshAidPacketCodec.FIXED_HEADER_SIZE, encodedEmpty.size)
        val decodedEmpty = MeshAidPacketCodec.decodePacket(encodedEmpty)
        assertEquals(0, decodedEmpty.payload.size)
    }

    @Test
    fun testNullableCoordinatesHandling() {
        val messageId = ByteArray(8) { 0xAA.toByte() }
        val payload = "{\"info\":\"power outage\"}".toByteArray(Charsets.UTF_8)

        val packetNoCoords = MeshAidPacket(
            version = 1,
            priority = Priority.GENERAL_INFO,
            hopCount = 0,
            messageId = messageId,
            timestampSeconds = 1700000000L,
            ttlSeconds = 86400L,
            latitude = null,
            longitude = null,
            payload = payload
        )

        val encoded = MeshAidPacketCodec.encodePacket(packetNoCoords)
        val decoded = MeshAidPacketCodec.decodePacket(encoded)

        assertNull(decoded.latitude)
        assertNull(decoded.longitude)
        assertEquals(Priority.GENERAL_INFO, decoded.priority)
    }

    @Test
    fun testDomainMessageRoundtrip() {
        val payloadJson = "{\"medical\":\"insulin required\"}"
        val checksum = MeshAidPacketCodec.computeChecksum(payloadJson.toByteArray(Charsets.UTF_8))
        val message = MeshAidMessage(
            version = 1,
            id = "a82f19d4e5b2c701",
            senderId = "CIVILIAN_123",
            recipientId = "BROADCAST",
            timestamp = 1716000000000L, // ms
            ttl = 86400L,
            priority = Priority.RESOURCE_LOGISTICS,
            hopCount = 1,
            maxHops = 4,
            type = PayloadType.RESOURCE_REQ,
            payloadJson = payloadJson,
            latitude = 12.9716,
            longitude = 77.5946,
            signature = null,
            checksum = checksum
        )

        val encoded = MeshAidPacketCodec.encodePacket(message)
        val decodedPacket = MeshAidPacketCodec.decodePacket(encoded)
        val decodedMessage = MeshAidPacketCodec.packetToMessage(
            decodedPacket,
            senderId = message.senderId,
            type = message.type
        )

        assertEquals(message.id, decodedMessage.id)
        assertEquals(message.priority, decodedMessage.priority)
        assertEquals(message.hopCount, decodedMessage.hopCount)
        assertEquals(message.payloadJson, decodedMessage.payloadJson)
        assertEquals(message.checksum, decodedMessage.checksum)
        assertEquals(message.latitude!!, decodedMessage.latitude!!, 0.001)
        assertEquals(message.longitude!!, decodedMessage.longitude!!, 0.001)
    }

    @Test(expected = PacketIntegrityException::class)
    fun testPayloadChecksumTamperDetection() {
        val payload = "{\"status\":\"ok\"}".toByteArray(Charsets.UTF_8)
        val expectedChecksum = MeshAidPacketCodec.computeChecksum(payload)

        val packet = MeshAidPacket(
            version = 1,
            priority = Priority.GENERAL_INFO,
            hopCount = 0,
            messageId = ByteArray(8) { 0x01 },
            timestampSeconds = 1716000000L,
            ttlSeconds = 3600L,
            payload = payload
        )

        val encoded = MeshAidPacketCodec.encodePacket(packet)

        // Tamper with payload byte in encoded array (last byte)
        encoded[encoded.size - 1] = (encoded[encoded.size - 1].toInt() xor 0xFF).toByte()

        // Should detect checksum mismatch and throw PacketIntegrityException
        MeshAidPacketCodec.decodePacket(encoded, expectedChecksum = expectedChecksum)
    }

    @Test
    fun testEd25519SignatureSigningAndTamperDetection() {
        val keyPair = MeshAidPacketCodec.generateKeyPair()
        val payload = "{\"alert\":\"Flash Flood Warning\"}".toByteArray(Charsets.UTF_8)

        val unsignedPacket = MeshAidPacket(
            version = 1,
            priority = Priority.EMERGENCY_AUTHORITY,
            hopCount = 0,
            messageId = ByteArray(8) { 0x42 },
            timestampSeconds = 1716000000L,
            ttlSeconds = 7200L,
            latitude = 25.0f,
            longitude = 80.0f,
            payload = payload
        )

        val signedPacket = MeshAidPacketCodec.signPacket(unsignedPacket, keyPair.private)
        val publicKeyBytes = keyPair.public.encoded

        // Valid signature should verify
        assertTrue(MeshAidPacketCodec.verifySignature(signedPacket, keyPair.public))
        assertTrue(MeshAidPacketCodec.verifySignature(signedPacket, publicKeyBytes))

        val encoded = MeshAidPacketCodec.encodePacket(signedPacket)
        val decoded = MeshAidPacketCodec.decodePacket(encoded, publicKeyBytes = publicKeyBytes)
        assertEquals(signedPacket.priority, decoded.priority)

        // 1. Tamper with packet payload
        val tamperedPayloadBytes = encoded.clone()
        tamperedPayloadBytes[tamperedPayloadBytes.size - 1] =
            (tamperedPayloadBytes[tamperedPayloadBytes.size - 1].toInt() xor 0x01).toByte()

        var tamperedPayloadCaught = false
        try {
            MeshAidPacketCodec.decodePacket(tamperedPayloadBytes, publicKeyBytes = publicKeyBytes)
        } catch (e: PacketIntegrityException) {
            tamperedPayloadCaught = true
        }
        assertTrue("Tampered payload should be rejected by signature verification", tamperedPayloadCaught)

        // 2. Tamper with signature directly (located at offset 32..95)
        val tamperedSigBytes = encoded.clone()
        tamperedSigBytes[35] = (tamperedSigBytes[35].toInt() xor 0x55).toByte()

        var sigTamperCaught = false
        try {
            MeshAidPacketCodec.decodePacket(tamperedSigBytes, publicKeyBytes = publicKeyBytes)
        } catch (e: PacketIntegrityException) {
            sigTamperCaught = true
        }
        assertTrue("Tampered signature should be rejected", sigTamperCaught)

        // 3. Tamper with header field (priority at offset 3)
        val tamperedHeaderBytes = encoded.clone()
        tamperedHeaderBytes[3] = Priority.CIVILIAN_SOS.tier.toByte()

        var headerTamperCaught = false
        try {
            MeshAidPacketCodec.decodePacket(tamperedHeaderBytes, publicKeyBytes = publicKeyBytes)
        } catch (e: PacketIntegrityException) {
            headerTamperCaught = true
        }
        assertTrue("Tampered header field should be rejected by signature verification", headerTamperCaught)
    }

    @Test
    fun testRejectionOfExpiredPacket() {
        val now = 1716100000L
        val expiredTimestamp = now - 5000L // created 5000 seconds ago
        val ttl = 3600L // valid for 3600 seconds -> expired 1400s ago

        val expiredPacket = MeshAidPacket(
            version = 1,
            priority = Priority.CIVILIAN_SOS,
            hopCount = 1,
            messageId = ByteArray(8) { 0x11 },
            timestampSeconds = expiredTimestamp,
            ttlSeconds = ttl,
            payload = "{\"emergency\":\"expired\"}".toByteArray(Charsets.UTF_8)
        )

        assertTrue(expiredPacket.isExpired(now))

        val encoded = MeshAidPacketCodec.encodePacket(expiredPacket)

        var caughtExpired = false
        try {
            MeshAidPacketCodec.decodePacket(encoded, currentTimeSeconds = now)
        } catch (e: ExpiredPacketException) {
            caughtExpired = true
        }
        assertTrue("Decoding expired packet must throw ExpiredPacketException", caughtExpired)

        // Non-expired should decode cleanly
        val validTimestamp = now - 1000L // created 1000s ago, ttl 3600s -> valid
        val validPacket = expiredPacket.copy(timestampSeconds = validTimestamp)
        assertFalse(validPacket.isExpired(now))
        val validEncoded = MeshAidPacketCodec.encodePacket(validPacket)
        val decoded = MeshAidPacketCodec.decodePacket(validEncoded, currentTimeSeconds = now)
        assertEquals(validPacket.timestampSeconds, decoded.timestampSeconds)
    }

    @Test(expected = PacketIntegrityException::class)
    fun testRejectTruncatedPacket() {
        val truncated = ByteArray(40) { 0x00 }
        MeshAidPacketCodec.decodePacket(truncated)
    }

    @Test(expected = PacketIntegrityException::class)
    fun testRejectPayloadLengthMismatch() {
        val packet = MeshAidPacket(
            version = 1,
            priority = Priority.CIVILIAN_SOS,
            hopCount = 0,
            messageId = ByteArray(8),
            timestampSeconds = 1000L,
            ttlSeconds = 1000L,
            payload = byteArrayOf(1, 2, 3)
        )
        val encoded = MeshAidPacketCodec.encodePacket(packet)
        // Alter payload length at offset 30..31 (2B UInt16 BE)
        encoded[30] = 0
        encoded[31] = 10 // declares 10 bytes, but only 3 exist
        MeshAidPacketCodec.decodePacket(encoded)
    }

    @Test
    fun testCrossHopRelayPreservesSignatureAndRejectsZeroSignature() {
        val keyPair = MeshAidPacketCodec.generateKeyPair()
        val publicKeyBytes = keyPair.public.encoded
        val payload = "{\"sos\":\"relay-hop-test\"}".toByteArray(Charsets.UTF_8)

        val originPacket = MeshAidPacketCodec.signPacket(
            MeshAidPacket(
                version = 1,
                priority = Priority.CIVILIAN_SOS,
                hopCount = 0,
                messageId = byteArrayOf(0x10, 0x20, 0x30, 0x40, 0x50, 0x60, 0x70, 0x80.toByte()),
                timestampSeconds = 1716000000L,
                ttlSeconds = 7200L,
                latitude = 12.9716f,
                longitude = 77.5946f,
                payload = payload
            ),
            keyPair.private
        )

        // Increment hopCount on relay (0 -> 5) without re-signing
        val relayedEncoded = MeshAidPacketCodec.encodePacket(originPacket.copy(hopCount = 5))
        val decodedRelayed = MeshAidPacketCodec.decodePacket(
            relayedEncoded,
            publicKeyBytes = publicKeyBytes,
            requireSignature = true
        )
        assertEquals(5, decodedRelayed.hopCount)
        assertTrue(MeshAidPacketCodec.verifySignature(decodedRelayed, publicKeyBytes))

        // Tampering with priority (offset 3) must fail
        val tamperedPriority = relayedEncoded.clone()
        tamperedPriority[3] = Priority.EMERGENCY_AUTHORITY.tier.toByte()
        var priorityFailed = false
        try {
            MeshAidPacketCodec.decodePacket(tamperedPriority, publicKeyBytes = publicKeyBytes)
        } catch (e: PacketIntegrityException) {
            priorityFailed = true
        }
        assertTrue("Tampering priority must fail Ed25519 verification", priorityFailed)

        // Tampering with payload must fail
        val tamperedPayload = relayedEncoded.clone()
        tamperedPayload[tamperedPayload.size - 2] = (tamperedPayload[tamperedPayload.size - 2].toInt() xor 0xFF).toByte()
        var payloadFailed = false
        try {
            MeshAidPacketCodec.decodePacket(tamperedPayload, publicKeyBytes = publicKeyBytes)
        } catch (e: PacketIntegrityException) {
            payloadFailed = true
        }
        assertTrue("Tampering payload must fail Ed25519 verification", payloadFailed)

        // All-zero signature must be rejected
        val unsignedPacket = originPacket.copy(signature = ByteArray(64))
        assertFalse(MeshAidPacketCodec.verifySignature(unsignedPacket, publicKeyBytes))
        var zeroSigRejected = false
        try {
            MeshAidPacketCodec.decodePacket(
                MeshAidPacketCodec.encodePacket(unsignedPacket),
                requireSignature = true
            )
        } catch (e: PacketIntegrityException) {
            zeroSigRejected = true
        }
        assertTrue("All-zero signature must be rejected", zeroSigRejected)

        // Non-hex ID with >= 16 chars should normalize consistently via SHA-256 (not corrupt bytes)
        val nonHexId = "NODE_USER_EMERGENCY_1"
        val packetWithNonHexId = originPacket.copy(
            messageId = MeshAidPacketCodec.messageToPacket(
                MeshAidMessage(
                    id = nonHexId,
                    senderId = "NODE",
                    timestamp = 1716000000000L,
                    ttl = 7200L,
                    priority = Priority.CIVILIAN_SOS,
                    type = PayloadType.SOS,
                    payloadJson = "{}",
                    checksum = "00000000"
                )
            ).messageId
        )
        assertEquals(8, packetWithNonHexId.messageId.size)
    }
}
