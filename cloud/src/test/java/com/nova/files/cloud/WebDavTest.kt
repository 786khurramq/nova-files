package com.nova.files.cloud

import com.nova.files.cloud.core.*
import com.nova.files.cloud.net.CloudHttp
import com.nova.files.cloud.net.Origin
import com.nova.files.cloud.providers.webdav.DavXml
import com.nova.files.cloud.providers.webdav.WebDavConnect
import com.nova.files.cloud.providers.webdav.WebDavProvider
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

/** Always-run WebDAV tests: XML parsing, path mapping, redirects and credential isolation. */
class WebDavTest {
    private val dav = WebDavProvider()

    private fun session(server: MockWebServer, path: String = "/dav/") = AccountSession("A", ProviderId.WEBDAV,
        CloudHttp().forWebDav(Origin.of(server.url(path)), "nova", "pw", null), mapOf("url" to server.url(path).toString(), "user" to "nova"))

    private fun multistatus(vararg responses: String) =
        """<?xml version="1.0"?><d:multistatus xmlns:d="DAV:" xmlns:oc="http://owncloud.org/ns">${responses.joinToString("")}</d:multistatus>"""
    private fun resp(href: String, collection: Boolean, extra: String = "") =
        """<d:response><d:href>$href</d:href><d:propstat><d:prop>${if (collection) "<d:resourcetype><d:collection/></d:resourcetype>" else "<d:resourcetype/>"}$extra</d:prop><d:status>HTTP/1.1 200 OK</d:status></d:propstat>""" +
        """<d:propstat><d:prop><d:getcontenttype/><oc:size/></d:prop><d:status>HTTP/1.1 404 Not Found</d:status></d:propstat></d:response>"""

    @Test fun parsesMultistatusLikeNextcloud() {
        val xml = multistatus(
            resp("/remote.php/dav/files/nova/", true),
            resp("/remote.php/dav/files/nova/Holiday%20Photos/", true, "<d:getlastmodified>Tue, 01 Dec 2026 10:00:00 GMT</d:getlastmodified>"),
            resp("https://cloud.example.com/remote.php/dav/files/nova/Report%20%231%20%C3%BC.pdf", false,
                "<d:getcontentlength>1234</d:getcontentlength><d:getetag>\"abc\"</d:getetag><d:getcontenttype>application/pdf</d:getcontenttype>"))
        val entries = DavXml.parse(xml.byteInputStream())
        assertEquals(3, entries.size)
        assertTrue(entries[1].isCollection); assertFalse(entries[2].isCollection)
        assertEquals("1234", entries[2].props["getcontentlength"]); assertEquals("\"abc\"", entries[2].props["getetag"])
        assertNull("props from a 404 propstat are ignored", entries[0].props["size"])
        val base = "https://cloud.example.com/remote.php/dav/files/nova/".toHttpUrl()
        assertEquals("/", WebDavProvider.idForHref(base, entries[0].href))
        assertEquals("/Holiday Photos", WebDavProvider.idForHref(base, entries[1].href))
        assertEquals("/Report #1 ü.pdf", WebDavProvider.idForHref(base, entries[2].href))
        assertNull(WebDavProvider.idForHref(base, "/somewhere/else.txt"))
    }

    @Test fun refusesXmlEntities() {
        val evil = """<?xml version="1.0"?><!DOCTYPE d [<!ENTITY x SYSTEM "file:///etc/passwd">]><d:multistatus xmlns:d="DAV:"><d:response><d:href>&x;</d:href></d:response></d:multistatus>"""
        val r = runCatching { DavXml.parse(evil.byteInputStream()) }
        assertTrue("DOCTYPE must be rejected or entity left unexpanded", r.isFailure || r.getOrThrow().none { it.href.contains("root:") })
    }

    @Test fun buildsEncodedUrlsAndIds() {
        val base = "https://nas.local:5006/dav/home/".toHttpUrl()
        assertEquals("https://nas.local:5006/dav/home/a%20b/c%23d%3F.txt", WebDavProvider.urlFor(base, "/a b/c#d?.txt", false).toString())
        assertEquals("https://nas.local:5006/dav/home/Music/", WebDavProvider.urlFor(base, "/Music", true).toString())
        assertEquals("https://nas.local:5006/dav/home/", WebDavProvider.urlFor(base, null, true).toString())
        assertEquals("/a b/c#d?.txt", WebDavProvider.idForHref(base, WebDavProvider.urlFor(base, "/a b/c#d?.txt", false).encodedPath))
        assertNull(WebDavProvider.parentOf("/a")); assertEquals("/a", WebDavProvider.parentOf("/a/b"))
        assertNull(WebDavProvider.normId("/")); assertEquals("/x", WebDavProvider.normId("x/"))
        assertNull(WebDavProvider.idForHref(base, "/dav/home/../../etc/"))
        assertEquals("\"e\"", WebDavProvider.strongEtag("\"e\"")); assertNull(WebDavProvider.strongEtag("W/\"e\""))
    }

    @Test fun normalisesAddresses() {
        assertEquals("https://nas.local:5006/dav/", WebDavConnect.normalize(" nas.local:5006/dav ").toString())
        assertEquals("http://192.168.1.5/", WebDavConnect.normalize("http://192.168.1.5").toString())
        assertTrue(WebDavConnect.isUnencrypted("http://192.168.1.5")); assertFalse(WebDavConnect.isUnencrypted("nas.local"))
        assertTrue(runCatching { WebDavConnect.normalize("ftp://x") }.isFailure)
        assertTrue(runCatching { WebDavConnect.normalize("https://me:pw@x") }.isFailure)
        val c = WebDavConnect.candidates("https://cloud.example.com/".toHttpUrl(), "nova@mail.com")
        assertEquals("https://cloud.example.com/remote.php/dav/files/nova@mail.com/", c[1].toString())
        assertEquals(1, WebDavConnect.candidates("https://x/dav/".toHttpUrl(), "u").size)
    }

    @Test fun followsSameOriginRedirectsOnly() = runBlocking {
        val server = MockWebServer().apply { start() }
        val other = MockWebServer().apply { start() }
        // Same origin: folder without slash → with slash. Followed, and the password goes to both requests.
        server.enqueue(MockResponse().setResponseCode(301).setHeader("Location", "/dav/Docs/"))
        server.enqueue(MockResponse().setResponseCode(207).setBody(multistatus(resp("/dav/Docs/", true), resp("/dav/Docs/a.txt", false, "<d:getcontentlength>3</d:getcontentlength>"))))
        val page = dav.list(session(server), "/Docs", null)
        assertEquals(listOf("a.txt"), page.items.map { it.name })
        assertNotNull(server.takeRequest().getHeader("Authorization")); assertNotNull(server.takeRequest().getHeader("Authorization"))
        // Different server (or port, or scheme): refused, and nothing is sent there.
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", other.url("/dav/").toString()))
        val e = runCatching { dav.list(session(server), null, null) }.exceptionOrNull()
        assertTrue("$e", e is CloudException.Forbidden && e.userMessage.contains("different server"))
        assertEquals(0, other.requestCount)
        server.shutdown(); other.shutdown()
    }

    @Test fun mapsWebDavStatusCodes() = runBlocking {
        val server = MockWebServer().apply { start() }
        val s = session(server)
        val file = CloudFile("A", ProviderId.WEBDAV, "/a.txt", null, "a.txt", null, ItemKind.FILE, 3, null, null, "\"v1\"")
        server.enqueue(MockResponse().setResponseCode(412))
        val e = runCatching { dav.delete(s, file) }.exceptionOrNull()
        assertTrue(e is CloudException.Conflict)
        assertEquals("\"v1\"", server.takeRequest().getHeader("If-Match"))
        server.enqueue(MockResponse().setResponseCode(401))
        assertTrue(runCatching { dav.list(s, null, null) }.exceptionOrNull() is CloudException.AuthRequired)
        server.enqueue(MockResponse().setResponseCode(200).setBody("<html>not dav</html>"))
        assertTrue(runCatching { dav.list(s, null, null) }.exceptionOrNull()?.message!!.contains("WebDAV"))
        server.enqueue(MockResponse().setResponseCode(405))   // MKCOL on an existing name
        val conflict = runCatching { dav.createFolder(s, null, "Docs", ConflictPolicy.SKIP) }.exceptionOrNull()
        assertTrue("$conflict", conflict is CloudException.Conflict)
        server.shutdown()
    }
}
