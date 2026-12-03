package com.nova.files.cloud

import com.nova.files.cloud.core.*
import com.nova.files.cloud.net.CloudHttp
import com.nova.files.cloud.net.Origin
import com.nova.files.cloud.providers.webdav.WebDavConnect
import com.nova.files.cloud.providers.webdav.WebDavProvider
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test

/**
 * Runs against a REAL WebDAV server when these are set (skipped otherwise):
 *   NOVA_WEBDAV_HTTP   e.g. http://127.0.0.1:8081/dav/
 *   NOVA_WEBDAV_HTTPS  e.g. https://localhost:8443/dav/   (server with its own, not publicly trusted, certificate)
 *   NOVA_WEBDAV_HTTPS_WRONG_NAME  same server by a name not on its certificate, e.g. https://127.0.0.1:8443/dav/
 *   NOVA_WEBDAV_USER / NOVA_WEBDAV_PASS
 */
class WebDavLiveTest {
    private val http = CloudHttp()
    private val dav = WebDavProvider()
    private val user = System.getenv("NOVA_WEBDAV_USER") ?: "nova"
    private val pass = System.getenv("NOVA_WEBDAV_PASS") ?: ""

    private fun connected(r: WebDavConnect.Result): WebDavConnect.Result.Connected {
        assertTrue("expected Connected, got $r", r is WebDavConnect.Result.Connected); return r as WebDavConnect.Result.Connected
    }
    private fun sessionFor(c: WebDavConnect.Result.Connected, pin: String? = null): AccountSession =
        AccountSession("live", ProviderId.WEBDAV, http.forWebDav(Origin.of(c.baseUrl.toHttpUrl()), user, pass, pin),
            buildMap { put("url", c.baseUrl); put("user", user); pin?.let { put("pin", it) } })

    @Test fun plainHttpServerEndToEnd(): Unit = runBlocking {
        val base = System.getenv("NOVA_WEBDAV_HTTP"); assumeTrue(base != null)
        // Wrong password is reported as such.
        val bad = WebDavConnect.probe(http, base!!, user, "wrong-password", null)
        assertTrue("$bad", bad is WebDavConnect.Result.Failed && (bad as WebDavConnect.Result.Failed).message.contains("username or password"))
        val c = connected(WebDavConnect.probe(http, base, user, pass, null))
        assertTrue(c.profile.providerAccountId.startsWith("$user@http://"))
        exerciseEverything(sessionFor(c))
    }

    @Test fun selfSignedHttpsNeedsExplicitTrustAndKeepsHostnameCheck(): Unit = runBlocking {
        val base = System.getenv("NOVA_WEBDAV_HTTPS"); assumeTrue(base != null)
        val first = WebDavConnect.probe(http, base!!, user, pass, null)
        assertTrue("untrusted certificate must not connect silently: $first", first is WebDavConnect.Result.NeedsTrust)
        val cert = (first as WebDavConnect.Result.NeedsTrust).cert
        assertTrue(cert.selfSigned); assertEquals(64, cert.sha256.length)
        System.getenv("NOVA_WEBDAV_HTTPS_SHA256")?.let { assertEquals(it.lowercase(), cert.sha256) }
        // A different pinned certificate is still refused.
        val wrongPin = WebDavConnect.probe(http, base, user, pass, "00".repeat(32))
        assertTrue("$wrongPin", wrongPin is WebDavConnect.Result.Failed)
        // After the user approves exactly this certificate, it works.
        val c = connected(WebDavConnect.probe(http, base, user, pass, cert.sha256))
        exerciseEverything(sessionFor(c, cert.sha256))
        // Same server by a name the certificate doesn't cover: refused even with the pin.
        System.getenv("NOVA_WEBDAV_HTTPS_WRONG_NAME")?.let { wrongName ->
            val r = WebDavConnect.probe(http, wrongName, user, pass, cert.sha256)
            assertTrue("$r", r is WebDavConnect.Result.Failed && (r as WebDavConnect.Result.Failed).message.contains("different name"))
        }
    }

    private suspend fun exerciseEverything(s: AccountSession) {
        val root = "/Nova Live Test ü #${System.nanoTime()}"
        val top = dav.createFolder(s, null, root.removePrefix("/"), ConflictPolicy.SKIP)
        assertTrue(top.isFolder); assertEquals(root, top.id)
        assertTrue(runCatching { dav.createFolder(s, null, root.removePrefix("/"), ConflictPolicy.SKIP) }.exceptionOrNull() is CloudException.Conflict)
        val dup = dav.createFolder(s, null, root.removePrefix("/"), ConflictPolicy.KEEP_BOTH)
        assertEquals("$root (1)", dup.id)
        dav.delete(s, dup)

        // Upload (name with spaces, %, # and non-ASCII), list, metadata with ETag.
        val bytes = ByteArray(300_000) { (it * 31 % 251).toByte() }
        var progress = 0L
        val up = dav.upload(s, root, "Report 100% #1 ü.bin", bytes.size.toLong(), null, { off -> bytes.inputStream().also { it.skip(off) } },
            ConflictPolicy.SKIP, null, { progress = it }, {})
        assertEquals(bytes.size.toLong(), up.size); assertEquals(bytes.size.toLong(), progress)
        assertNotNull("server returns an ETag", up.revision)
        assertEquals(listOf("Report 100% #1 ü.bin"), dav.list(s, root, null).items.map { it.name })

        // Conflicts: SKIP refuses, KEEP_BOTH makes a copy, REPLACE overwrites.
        assertTrue(runCatching { dav.upload(s, root, up.name, 3, null, { "abc".byteInputStream() }, ConflictPolicy.SKIP, null, {}, {}) }.exceptionOrNull() is CloudException.Conflict)
        val both = dav.upload(s, root, up.name, 3, null, { "abc".byteInputStream() }, ConflictPolicy.KEEP_BOTH, null, {}, {})
        assertEquals("Report 100% #1 ü (1).bin", both.name)
        val replaced = dav.upload(s, root, both.name, 5, null, { "hello".byteInputStream() }, ConflictPolicy.REPLACE, null, {}, {})
        assertEquals(5L, replaced.size)

        // Download whole, then resume from an offset (Range); a stale ETag gets the whole file again.
        val all = dav.download(s, up, 0, null).let { d -> d.stream.use { it.readBytes() } }
        assertArrayEquals(bytes, all)
        val tail = dav.download(s, up, 100_000, null)
        assertEquals(100_000L, tail.startOffset); assertEquals(bytes.size.toLong(), tail.length)
        assertArrayEquals(bytes.copyOfRange(100_000, bytes.size), tail.stream.use { it.readBytes() })

        // Rename, copy, move – then a folder can't go inside itself.
        val renamed = dav.rename(s, replaced, "greeting.txt")
        assertEquals("$root/greeting.txt", renamed.id)
        val sub = dav.createFolder(s, root, "Sub folder", ConflictPolicy.SKIP)
        val copied = dav.copy(s, renamed, sub.id, null)
        assertEquals("${sub.id}/greeting.txt", copied.id)
        assertTrue(runCatching { dav.copy(s, renamed, sub.id, null) }.exceptionOrNull() is CloudException.Conflict)
        val moved = dav.move(s, up, sub.id)
        assertEquals("${sub.id}/${up.name}", moved.id)
        assertTrue(runCatching { dav.move(s, top.copy(), sub.id) }.exceptionOrNull() is CloudException.Forbidden)
        assertEquals(setOf("greeting.txt", up.name), dav.list(s, sub.id, null).items.map { it.name }.toSet())

        // Delete with a stale ETag is refused; with the current one it works.
        val stale = copied.copy(revision = "\"definitely-not-current\"")
        assertTrue(runCatching { dav.delete(s, stale) }.exceptionOrNull() is CloudException.Conflict)
        dav.delete(s, copied)
        assertTrue(runCatching { dav.metadata(s, copied.id) }.exceptionOrNull() is CloudException.NotFound)

        // Clean up the whole test folder.
        dav.delete(s, top)
        assertTrue(dav.list(s, null, null).items.none { it.id == root })
    }
}
