package com.the412banner.bfe.nearby

import com.the412banner.bfe.i18n.L
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * The maths behind "both screens show the same code". Pure JVM.
 *
 * The asking device first sends only a hash of its random number ([commit]); the other answers with its
 * own number, and then the first is revealed and checked. Both certificates and both numbers go into the
 * code, so a device sitting in between gets one blind guess in a million and can't search for a match.
 */
object NearbyPairing {
    const val NONCE_BYTES = 32

    fun nonce(): ByteArray = ByteArray(NONCE_BYTES).also { SecureRandom().nextBytes(it) }

    fun commit(askerId: String, askerNonce: ByteArray): String =
        NearbyIdentity.hex(NearbyIdentity.sha256("bfe-nearby-commit|$askerId|".toByteArray(), askerNonce))

    fun commitMatches(commit: String, askerId: String, askerNonce: ByteArray): Boolean =
        MessageDigest.isEqual(commit.toByteArray(), commit(askerId, askerNonce).toByteArray())

    /** The six digits both devices show, as "123 456". */
    fun code(askerId: String, otherId: String, askerNonce: ByteArray, otherNonce: ByteArray): String {
        val h = NearbyIdentity.sha256("bfe-nearby-code|$askerId|$otherId|".toByteArray(), askerNonce, otherNonce)
        var v = 0L
        for (i in 0 until 7) v = (v shl 8) or (h[i].toLong() and 0xff)
        val six = "%06d".format(v % 1_000_000)
        return six.substring(0, 3) + " " + six.substring(3)
    }

    /**
     * A secret both sides derive while pairing. The app sends it with every request, so another app on
     * the same phone that finds [NearbyProxy]'s local port still can't use it.
     */
    fun token(askerNonce: ByteArray, otherNonce: ByteArray): String =
        NearbyIdentity.hex(NearbyIdentity.sha256("bfe-nearby-token|".toByteArray(), askerNonce, otherNonce))

    fun unhex(s: String): ByteArray? =
        if (s.length % 2 != 0 || s.any { it !in "0123456789abcdef" }) null
        else ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    /** A device name as shown and stored: one line, no control or direction characters, at most 40 long. */
    fun cleanName(raw: String): String =
        raw.filter { !it.isISOControl() && Character.getType(it) != Character.FORMAT.toInt() }
            .replace(Regex("\\s+"), " ").trim().take(40).ifEmpty { L("Unnamed device") }
}
