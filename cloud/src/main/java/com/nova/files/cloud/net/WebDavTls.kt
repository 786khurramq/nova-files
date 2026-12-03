package com.nova.files.cloud.net

import okhttp3.HttpUrl
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

/** Scheme + host + port: the only place a WebDAV account's password may be sent. */
data class Origin(val scheme: String, val host: String, val port: Int) {
    fun matches(u: HttpUrl) = u.scheme == scheme && u.host.equals(host, ignoreCase = true) && u.port == port
    override fun toString() = if ((scheme == "https" && port == 443) || (scheme == "http" && port == 80)) "$scheme://$host" else "$scheme://$host:$port"
    companion object { fun of(u: HttpUrl) = Origin(u.scheme, u.host.lowercase(), u.port) }
}

/** What the user sees before choosing to trust a certificate that no system authority vouches for. */
data class CertInfo(
    val subject: String,
    val issuer: String,
    val validFrom: Long,
    val validUntil: Long,
    /** SHA-256 of the DER certificate, lower-case hex without separators. */
    val sha256: String,
    val selfSigned: Boolean,
) {
    /** "AB:CD:…" for display. */
    val fingerprint: String get() = sha256.uppercase().chunked(2).joinToString(":")
}

object Certs {
    fun sha256(c: X509Certificate): String = MessageDigest.getInstance("SHA-256").digest(c.encoded).joinToString("") { "%02x".format(it) }

    fun info(c: X509Certificate) = CertInfo(
        subject = c.subjectX500Principal.name, issuer = c.issuerX500Principal.name,
        validFrom = c.notBefore.time, validUntil = c.notAfter.time, sha256 = sha256(c),
        selfSigned = c.subjectX500Principal == c.issuerX500Principal,
    )

    fun systemTrustManager(): X509TrustManager {
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm())
        tmf.init(null as KeyStore?)
        return tmf.trustManagers.filterIsInstance<X509TrustManager>().first()
    }
}

/**
 * Trusts what the system trusts. In addition, and only when the user explicitly approved it, trusts the
 * single server certificate whose SHA-256 is [pinnedSha256] (for NAS boxes with their own certificate).
 * Hostname verification is never touched: OkHttp still checks the name on every certificate.
 * The last chain seen is kept so the UI can show certificate details when trust fails.
 */
class PinnedTrustManager(private val system: X509TrustManager, private val pinnedSha256: String?) : X509TrustManager {
    @Volatile var lastChain: Array<X509Certificate>? = null; private set

    override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
        lastChain = chain
        try {
            system.checkServerTrusted(chain, authType)
        } catch (e: CertificateException) {
            val leaf = chain.firstOrNull() ?: throw e
            if (pinnedSha256 == null || !Certs.sha256(leaf).equals(pinnedSha256, ignoreCase = true)) throw e
            leaf.checkValidity()   // an approved certificate still has to be in date
        }
    }

    override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = system.checkClientTrusted(chain, authType)
    override fun getAcceptedIssuers(): Array<X509Certificate> = system.acceptedIssuers

    fun socketFactory(): SSLSocketFactory = SSLContext.getInstance("TLS").apply { init(null, arrayOf(this@PinnedTrustManager), null) }.socketFactory
}
