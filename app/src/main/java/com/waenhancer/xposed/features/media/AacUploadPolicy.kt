package com.waenhancer.xposed.features.media

import java.nio.ByteBuffer

/** Read AudioSpecificConfig without consuming the buffer owned by MediaExtractor. */
internal object AacUploadPolicy {
    fun requiresConversion(config: ByteBuffer?, fallback: Int?): Boolean {
        val profile = config?.let(::objectType) ?: fallback ?: return false
        return when (profile) {
            1, 2, 5, 29 -> false // Main, LC, HE and HE-v2
            else -> profile > 0
        }
    }

    private fun objectType(data: ByteBuffer): Int? {
        if (!data.hasRemaining()) return null
        val offset = data.position()
        val prefix = (data[offset].toInt() and 255) / 8
        if (prefix != 31) return prefix
        if (data.remaining() < 2) return null
        // Five escape bits followed by a six-bit extension, in network bit order.
        val header = (data[offset].toInt() shl 8) or (data[offset + 1].toInt() and 255)
        return 32 + ((header ushr 5) and 63)
    }
}
