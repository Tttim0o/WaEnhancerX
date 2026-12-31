package com.waenhancer.xposed.features.media

import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test

class AacUploadPolicyTest {
    @Test fun honorsProfilesAndLeavesExtractorPositionAlone() {
        for (profile in 0..30) {
            val data = ByteBuffer.wrap(byteArrayOf(99, (profile shl 3).toByte(), 0)).apply { position(1) }
            val expected = profile !in setOf(0, 1, 2, 5, 29)
            assertEquals(expected, AacUploadPolicy.requiresConversion(data, 3))
            assertEquals(1, data.position())
            assertEquals(expected, AacUploadPolicy.requiresConversion(null, profile))
        }
    }

    @Test fun handlesEscapedOrMissingObjectType() {
        assertTrue(AacUploadPolicy.requiresConversion(ByteBuffer.wrap(byteArrayOf(-8, 32)), 2))
        assertFalse(AacUploadPolicy.requiresConversion(ByteBuffer.wrap(byteArrayOf(-8)), null))
        assertFalse(AacUploadPolicy.requiresConversion(ByteBuffer.allocate(0), 2))
        assertFalse(AacUploadPolicy.requiresConversion(null, null))
    }
}
