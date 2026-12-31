package com.waenhancer.xposed.utils

import org.junit.Assert.*
import org.junit.Test

class MediaKeyDerivationTest {
    private fun hex(value: String) = value.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    @Test fun rfc5869CaseOne() {
        val actual = HKDFv3().deriveSecrets(ByteArray(22) { 11 }, ByteArray(13) { it.toByte() },
            ByteArray(10) { (240 + it).toByte() }, 42)
        assertArrayEquals(hex("3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865"), actual)
    }

    @Test fun rfc5869CaseThree() {
        val actual = HKDFv3().deriveSecrets(ByteArray(22) { 11 }, info = null, outputLength = 42)
        assertArrayEquals(hex("8da4e775a563c18f715f802a063c5a31b8a11f5c5ee1879ec3454e5f3c738d2d9d201395faa4b61a96c8"), actual)
    }
}
