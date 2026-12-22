package com.the412banner.bfe.nearby

import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder
import java.io.ByteArrayInputStream
import java.math.BigInteger
import java.net.Socket
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import java.util.Date
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager

/**
 * This device's identity for "Nearby devices": an EC key with a self-signed certificate, made once. The
 * certificate's SHA-256 ([id]) is how other devices recognise it, whatever its name or address. Pure JVM.
 */
class NearbyIdentity private constructor(private val key: PrivateKey, private val cert: X509Certificate) {
    val id: String = idOf(cert)

    /** Certificate and private key as one line of text, for the credential vault. */
    fun encode(): String = B64E.encodeToString(cert.encoded) + "." + B64E.encodeToString(key.encoded)

    /**
     * TLS with this identity on either side. The trust manager accepts any certificate because there is
     * no authority to ask: every caller compares the other side's [peerId] with the paired devices.
     */
    val ssl: SSLContext by lazy {
        val pw = CharArray(0)
        val ks = KeyStore.getInstance("PKCS12").apply { load(null, null); setKeyEntry("bfe", key, pw, arrayOf(cert)) }
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply { init(ks, pw) }
        SSLContext.getInstance("TLS").apply { init(kmf.keyManagers, arrayOf(AnyPeer), SecureRandom()) }
    }

    /** Wraps a connected [raw] socket in TLS; [server] says which side this device plays. */
    fun wrap(raw: Socket, server: Boolean): SSLSocket {
        val s = ssl.socketFactory.createSocket(raw, raw.inetAddress.hostAddress, raw.port, true) as SSLSocket
        s.useClientMode = !server
        if (server) s.needClientAuth = true
        s.enabledProtocols = s.supportedProtocols.filter { it == "TLSv1.3" || it == "TLSv1.2" }.toTypedArray()
        return s
    }

    private object AnyPeer : X509TrustManager {
        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = Unit
        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) = Unit
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }

    companion object {
        private val B64E = Base64.getEncoder()

        fun create(): NearbyIdentity {
            val pair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
            val name = X500Name("CN=BFE nearby device")
            val now = System.currentTimeMillis()
            val day = 86_400_000L
            val holder = JcaX509v3CertificateBuilder(
                name, BigInteger(127, SecureRandom()).add(BigInteger.ONE), Date(now - 366 * day), Date(now + 36_500 * day), name, pair.public,
            ).build(JcaContentSignerBuilder("SHA256withECDSA").build(pair.private))
            return NearbyIdentity(pair.private, JcaX509CertificateConverter().getCertificate(holder))
        }

        fun decode(text: String): NearbyIdentity {
            val (c, k) = text.split('.').map { Base64.getDecoder().decode(it) }
            val cert = CertificateFactory.getInstance("X.509").generateCertificate(ByteArrayInputStream(c)) as X509Certificate
            return NearbyIdentity(KeyFactory.getInstance("EC").generatePrivate(PKCS8EncodedKeySpec(k)), cert)
        }

        fun idOf(cert: X509Certificate): String = hex(sha256(cert.encoded))

        /** Who is at the other end of [s] (the handshake proves it holds that certificate's key). */
        fun peerId(s: SSLSocket): String = idOf(s.session.peerCertificates[0] as X509Certificate)

        internal fun sha256(vararg parts: ByteArray): ByteArray =
            MessageDigest.getInstance("SHA-256").apply { parts.forEach { update(it) } }.digest()

        internal fun hex(b: ByteArray): String = b.joinToString("") { "%02x".format(it) }
    }
}
