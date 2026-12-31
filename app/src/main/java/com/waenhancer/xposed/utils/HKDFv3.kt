package com.waenhancer.xposed.utils

import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/** RFC 5869 SHA-256. A single JCA instance is local to each derivation. */
class HKDFv3 {
    fun deriveSecrets(inputKeyMaterial: ByteArray, salt: ByteArray = ByteArray(32),
                      info: ByteArray?, outputLength: Int): ByteArray {
        val hmac = Mac.getInstance("HmacSHA256")
        require(outputLength in 0..(255 * hmac.macLength))
        val output = ByteArray(outputLength)
        if (output.isEmpty()) return output
        hmac.init(SecretKeySpec(if (salt.isEmpty()) ByteArray(hmac.macLength) else salt, hmac.algorithm))
        val extracted = hmac.doFinal(inputKeyMaterial)
        val block = ByteArray(hmac.macLength)
        try {
            hmac.init(SecretKeySpec(extracted, hmac.algorithm))
            for (offset in output.indices step block.size) {
                if (offset != 0) hmac.update(block)
                info?.let(hmac::update)
                hmac.update((offset / block.size + 1).toByte())
                hmac.doFinal(block, 0)
                block.copyInto(output, offset, endIndex = minOf(block.size, output.size - offset))
            }
        } finally {
            block.fill(0)
            extracted.fill(0)
        }
        return output
    }
}
