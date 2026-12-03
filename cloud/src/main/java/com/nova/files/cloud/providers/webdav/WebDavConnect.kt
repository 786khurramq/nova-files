package com.nova.files.cloud.providers.webdav

import com.nova.files.cloud.core.AccountProfile
import com.nova.files.cloud.core.AccountSession
import com.nova.files.cloud.core.CloudException
import com.nova.files.cloud.core.ProviderId
import com.nova.files.cloud.core.Quota
import com.nova.files.cloud.net.CertInfo
import com.nova.files.cloud.net.Certs
import com.nova.files.cloud.net.CloudHttp
import com.nova.files.cloud.net.Origin
import com.nova.files.cloud.net.PinnedTrustManager
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.security.cert.CertificateExpiredException
import java.security.cert.CertificateNotYetValidException
import javax.net.ssl.SSLPeerUnverifiedException

/** Checks a WebDAV server before an account is saved, so problems are reported precisely. */
object WebDavConnect {

    sealed class Result {
        data class Connected(val profile: AccountProfile, val baseUrl: String, val config: String, val quota: Quota?) : Result()
        /** No trusted authority vouches for the certificate: the user may choose to trust exactly this one. */
        data class NeedsTrust(val cert: CertInfo) : Result()
        data class Failed(val message: String) : Result()
    }

    /** "nas.local:5006/dav" → "https://nas.local:5006/dav/". Throws [IllegalArgumentException] with a readable message. */
    fun normalize(input: String): HttpUrl {
        val t = input.trim()
        require(t.isNotEmpty()) { "Enter the server address" }
        val withScheme = if (Regex("^[a-zA-Z][a-zA-Z0-9+.-]*://").containsMatchIn(t)) t else "https://$t"
        val u = withScheme.toHttpUrlOrNull() ?: throw IllegalArgumentException("That doesn't look like a web address")
        require(u.scheme == "https" || u.scheme == "http") { "Use an https:// (or http://) address" }
        require(u.username.isEmpty() && u.password.isEmpty()) { "Put the username and password in their own boxes, not in the address" }
        val b = u.newBuilder().query(null).fragment(null)
        if (!u.encodedPath.endsWith("/")) b.addPathSegment("")
        return b.build()
    }

    fun isUnencrypted(input: String): Boolean = runCatching { normalize(input).scheme == "http" }.getOrDefault(false)

    /** Where Nextcloud/ownCloud keep a user's files, tried when the address is just the server. */
    fun candidates(base: HttpUrl, user: String): List<HttpUrl> {
        val out = mutableListOf(base)
        if (base.pathSegments.all { it.isEmpty() } && user.isNotBlank()) {
            out += base.newBuilder().addPathSegments("remote.php/dav/files").addPathSegment(user).addPathSegment("").build()
            out += base.newBuilder().addPathSegments("remote.php/webdav/").build()
        }
        return out
    }

    suspend fun probe(http: CloudHttp, input: String, user: String, password: String, pinnedSha256: String?): Result {
        val base = try { normalize(input) } catch (e: IllegalArgumentException) { return Result.Failed(e.message ?: "Invalid address") }
        if (user.isBlank()) return Result.Failed("Enter your username")
        val provider = WebDavProvider()
        var notDav: String? = null
        for (url in candidates(base, user.trim())) {
            val trust = PinnedTrustManager(Certs.systemTrustManager(), pinnedSha256)
            val client = http.forWebDav(Origin.of(url), user.trim(), password, pinnedSha256, trust)
            val cfg = buildMap { put("url", url.toString()); put("user", user.trim()); pinnedSha256?.let { put("pin", it) } }
            val session = AccountSession("probe", ProviderId.WEBDAV, client, cfg)
            try {
                val profile = provider.profile(session)
                val quota = runCatching { provider.quota(session) }.getOrNull()
                val json = buildJsonObject { cfg.forEach { (k, v) -> put(k, v) } }.toString()
                return Result.Connected(profile, url.toString(), json, quota)
            } catch (e: CloudException.AuthRequired) {
                return Result.Failed("The server rejected that username or password")
            } catch (e: CloudException.Tls) {
                return tlsFailure(e, trust, url, pinnedSha256)
            } catch (e: CloudException.Network) {
                return Result.Failed(e.userMessage.ifBlank { "Couldn't reach the server" })
            } catch (e: CloudException.Forbidden) {
                if (e.userMessage.startsWith("The server redirected")) return Result.Failed(e.userMessage)
                notDav = "The server refused access to this folder"
            } catch (e: CloudException) {
                notDav = notDav ?: e.userMessage
            }
        }
        return Result.Failed(
            "No WebDAV folder found at this address" + (notDav?.let { " ($it)" } ?: "") +
                ". For Nextcloud use https://your-server/remote.php/dav/files/USERNAME/")
    }

    private fun tlsFailure(e: CloudException.Tls, trust: PinnedTrustManager, url: HttpUrl, pinned: String?): Result {
        var c: Throwable? = e.cause
        while (c != null) {
            when (c) {
                is SSLPeerUnverifiedException -> return Result.Failed(
                    "The server's certificate is for a different name than ${url.host}. Use the exact name on the certificate in the address. (Nova Files never turns off this check.)")
                is CertificateExpiredException -> return Result.Failed("The server's certificate has expired. Renew it on the server, then try again.")
                is CertificateNotYetValidException -> return Result.Failed("The server's certificate isn't valid yet. Check the date and time on the server and this device.")
            }
            c = c.cause
        }
        val leaf = trust.lastChain?.firstOrNull()
        return if (leaf != null && pinned == null) Result.NeedsTrust(Certs.info(leaf))
        else Result.Failed("Couldn't make a secure connection to ${url.host}. The certificate isn't trusted.")
    }
}
