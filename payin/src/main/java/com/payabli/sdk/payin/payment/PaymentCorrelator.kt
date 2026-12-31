package com.payabli.sdk.payin.payment

import java.security.MessageDigest
import kotlin.io.encoding.Base64

/** Bytes of the SHA-256 digest kept: 128 bits, which no two payments in one process share by chance. */
private const val PAYMENT_CORRELATOR_BYTES = 16

/**
 * The correlator every send of one payment reports: the first 16 bytes of the SHA-256 digest of
 * [key]'s UTF-8 bytes, as unpadded base64url, so always 22 characters of `[A-Za-z0-9_-]`. The same key gives
 * the same value, and the key cannot be read back from it.
 *
 * @param key the idempotency key a send carried.
 * @return the 22-character correlator.
 */
internal fun paymentCorrelatorOf(key: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(key.toByteArray(Charsets.UTF_8))
    return Base64.UrlSafe
        .withPadding(Base64.PaddingOption.ABSENT)
        .encode(digest, endIndex = PAYMENT_CORRELATOR_BYTES)
}
