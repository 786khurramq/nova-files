package com.nova.files.cloud.providers.webdav

import com.nova.files.cloud.core.*
import com.nova.files.cloud.net.HttpErrors
import com.nova.files.cloud.net.Origin
import com.nova.files.cloud.providers.StreamBody
import com.nova.files.cloud.providers.exec
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSink
import org.w3c.dom.Element
import java.net.URLConnection
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import javax.xml.parsers.DocumentBuilderFactory

/**
 * Standards WebDAV (RFC 4918) for Nextcloud, ownCloud, NAS boxes and other compatible servers.
 *
 * Item ids are paths relative to the account's base URL ("/Photos/a.jpg"); the root is null.
 * Browsing uses PROPFIND with Depth: 1 only – nothing is listed recursively.
 * Uploads are a single PUT: WebDAV has no standard resumable upload, so an interrupted upload
 * starts again from the beginning. Downloads resume with Range + If-Range on the ETag.
 */
class WebDavProvider : CloudProviderAdapter {
    override val providerId = ProviderId.WEBDAV
    override val capabilities = setOf(
        Operation.BROWSE, Operation.UPLOAD, Operation.DOWNLOAD, Operation.CREATE_FOLDER, Operation.RENAME,
        Operation.MOVE, Operation.COPY, Operation.SERVER_COPY, Operation.DELETE, Operation.METADATA, Operation.QUOTA,
        Operation.RESUMABLE_DOWNLOAD,
    )

    // ------------------------------------------------------------------ account

    override suspend fun profile(session: AccountSession): AccountProfile {
        val base = base(session)
        val me = propfind(session, base, 0, PROPS).firstOrNull() ?: throw CloudException.Http(207, "The server didn't describe this folder")
        if (!me.isCollection) throw CloudException.Http(200, "This address is a file, not a WebDAV folder")
        val user = session.config["user"].orEmpty()
        return AccountProfile(accountIdFor(user, base), user.ifEmpty { base.host }, displayLocation(base))
    }

    override suspend fun quota(session: AccountSession): Quota? = runCatching {
        val r = propfind(session, base(session), 0, QUOTA_PROPS).firstOrNull() ?: return null
        val used = r.props["quota-used-bytes"]?.toLongOrNull()
        val avail = r.props["quota-available-bytes"]?.toLongOrNull()
        if (used == null && avail == null) null else Quota(used, if (used != null && avail != null && avail >= 0) used + avail else null)
    }.getOrNull()

    // ------------------------------------------------------------------ browsing

    override suspend fun list(session: AccountSession, folderId: String?, cursor: String?): Page {
        val base = base(session)
        val folder = normId(folderId)
        val items = propfind(session, urlFor(base, folder, collection = true), 1, PROPS)
            .mapNotNull { e -> e.toFile(session, base) }
            .filter { it.id != (folder ?: "/") }
        return Page(items, null)
    }

    override suspend fun metadata(session: AccountSession, id: String): CloudFile {
        val base = base(session)
        val nid = normId(id)
        val r = propfind(session, urlFor(base, nid, collection = false), 0, PROPS).firstOrNull() ?: throw CloudException.NotFound()
        return r.toFile(session, base) ?: throw CloudException.NotFound()
    }

    // ------------------------------------------------------------------ changes

    override suspend fun createFolder(session: AccountSession, parentId: String?, name: String, conflict: ConflictPolicy): CloudFile {
        val parent = normId(parentId)
        val clean = FileNames.sanitize(name, NameTarget.CLOUD_GENERIC)
        val id = child(parent, clean)
        if (mkcol(session, id)) return metadata(session, id)
        if (conflict != ConflictPolicy.KEEP_BOTH) throw CloudException.Conflict(clean)
        val other = child(parent, freeName(session, parent, clean))
        if (mkcol(session, other)) return metadata(session, other)
        throw CloudException.Conflict(clean)
    }

    /** True if created, false if something already exists at [id]. */
    private suspend fun mkcol(session: AccountSession, id: String): Boolean =
        send(session, Request.Builder().url(urlFor(base(session), id, collection = true)).method("MKCOL", null)).use {
            when (it.code) {
                200, 201 -> true
                405 -> false
                409 -> throw CloudException.NotFound("The folder this would go into no longer exists")
                else -> throw error(it, session)
            }
        }

    override suspend fun rename(session: AccountSession, item: CloudFile, newName: String): CloudFile =
        moveTo(session, item, child(item.parentId, FileNames.sanitize(newName, NameTarget.CLOUD_GENERIC)), "MOVE")

    override suspend fun move(session: AccountSession, item: CloudFile, newParentId: String?): CloudFile =
        moveTo(session, item, child(normId(newParentId), item.name), "MOVE")

    override suspend fun copy(session: AccountSession, item: CloudFile, newParentId: String?, newName: String?): CloudFile =
        moveTo(session, item, child(normId(newParentId), newName?.let { FileNames.sanitize(it, NameTarget.CLOUD_GENERIC) } ?: item.name), "COPY")

    private suspend fun moveTo(session: AccountSession, item: CloudFile, destId: String, method: String): CloudFile {
        val base = base(session)
        if (normId(destId) == normId(item.id)) return item
        if (item.isFolder && (destId + "/").startsWith(item.id + "/")) throw CloudException.Forbidden("A folder can't be put inside itself")
        val req = Request.Builder().url(urlFor(base, item.id, item.isFolder))
            .method(method, null)
            .header("Destination", urlFor(base, destId, item.isFolder).toString())
            .header("Overwrite", "F")
            .apply { if (method == "COPY") header("Depth", "infinity") }
        send(session, req).use { r ->
            when (r.code) {
                201, 204 -> {}
                412 -> throw CloudException.Conflict(destId.substringAfterLast('/'))
                409 -> throw CloudException.NotFound("The destination folder no longer exists")
                else -> throw error(r, session)
            }
        }
        return metadata(session, destId)
    }

    override suspend fun delete(session: AccountSession, item: CloudFile) {
        val req = Request.Builder().url(urlFor(base(session), item.id, item.isFolder)).delete()
        // Only delete the version the user saw: a file changed on the server since is left alone.
        strongEtag(item.revision)?.takeIf { !item.isFolder }?.let { req.header("If-Match", it) }
        send(session, req).use { r ->
            when (r.code) {
                200, 202, 204, 404 -> {}
                412 -> throw CloudException.Conflict(item.name, "${item.name} changed on the server. Refresh and try again.")
                else -> throw error(r, session)
            }
        }
    }

    // ------------------------------------------------------------------ content

    override suspend fun download(session: AccountSession, item: CloudFile, offset: Long, export: ExportFormat?): DownloadStream {
        if (item.isFolder) throw CloudException.Unsupported(Operation.DOWNLOAD, "Folders are transferred file by file")
        val req = Request.Builder().url(urlFor(base(session), item.id, false)).get()
        if (offset > 0) {
            req.header("Range", "bytes=$offset-")
            // If the file changed, the server sends the whole new file (200) instead of a mismatched tail.
            strongEtag(item.revision)?.let { req.header("If-Range", it) }
        }
        val r = send(session, req)
        if (!r.isSuccessful) throw r.use { error(it, session) }
        val body = r.body ?: throw CloudException.Http(r.code, "Empty download")
        val start = if (offset > 0 && r.code == 206) offset else 0L
        val len = body.contentLength().takeIf { it >= 0 }?.let { it + start } ?: item.size
        return DownloadStream(body.byteStream(), len, start)
    }

    override suspend fun upload(
        session: AccountSession, parentId: String?, name: String, size: Long?, mimeType: String?,
        source: ByteSource, conflict: ConflictPolicy, resumeFrom: UploadCheckpoint?,
        onProgress: (Long) -> Unit, onCheckpoint: (UploadCheckpoint) -> Unit,
    ): CloudFile {
        val base = base(session)
        val parent = normId(parentId)
        val clean = FileNames.sanitize(name, NameTarget.CLOUD_GENERIC)
        var target = child(parent, clean)
        val existing = exists(session, target)
        when {
            existing && conflict == ConflictPolicy.REPLACE -> {}
            existing && conflict == ConflictPolicy.KEEP_BOTH -> target = child(parent, freeName(session, parent, clean))
            existing -> throw CloudException.Conflict(clean)
        }
        // Single PUT from byte 0: there's no standard way to resume a WebDAV upload.
        var sent = 0L
        val input = source.open(0)
        val body: RequestBody = if (size != null) StreamBody(input, size) { n -> sent += n; onProgress(sent) }
            else object : RequestBody() {
                override fun contentType() = OCTET
                override fun isOneShot() = true
                override fun writeTo(sink: BufferedSink) { val b = ByteArray(256 * 1024); while (true) { val n = input.read(b); if (n < 0) break; sink.write(b, 0, n); sent += n; onProgress(sent) } }
            }
        val req = Request.Builder().url(urlFor(base, target, false)).put(body)
        if (conflict != ConflictPolicy.REPLACE) req.header("If-None-Match", "*")   // never silently overwrite
        val r = try { send(session, req) } finally { runCatching { input.close() } }
        r.use {
            when (it.code) {
                200, 201, 204 -> {}
                412 -> throw CloudException.Conflict(target.substringAfterLast('/'))
                409 -> throw CloudException.NotFound("The folder this would go into no longer exists")
                else -> throw error(it, session)
            }
        }
        val f = metadata(session, target)
        if (size != null && f.size != null && f.size != size) throw CloudException.Integrity("Upload of ${f.name} is incomplete on the server (${f.size} of $size bytes)")
        return f
    }

    // ------------------------------------------------------------------ HTTP plumbing

    /**
     * Sends [b] and handles redirects itself: a redirect is followed only to the same origin
     * (same scheme, host and port), at most 5 times; anything else is refused with a clear message.
     * This blocks HTTPS→HTTP downgrades and sending the password to another server.
     */
    internal suspend fun send(session: AccountSession, b: Request.Builder): Response {
        var req = b.build()
        val origin = Origin.of(base(session))
        repeat(6) { hop ->
            val r = session.http.exec(req)
            if (r.code !in REDIRECTS) return r
            val loc = r.header("Location"); r.close()
            val next = loc?.let { req.url.resolve(it) } ?: throw CloudException.Http(r.code, "The server sent a redirect without a destination")
            if (!origin.matches(next)) {
                val why = if (next.scheme == "http" && origin.scheme == "https") "to an unencrypted (http) address" else "to a different server (${Origin.of(next)})"
                throw CloudException.Forbidden("The server redirected $why. For your security Nova Files didn't follow it. If this is expected, update the server address on this account.")
            }
            if (req.body?.isOneShot() == true) throw CloudException.Http(r.code, "The server redirected an upload. Check the server address on this account.")
            if (hop == 5) throw CloudException.Http(r.code, "Too many redirects")
            req = req.newBuilder().url(next).build()
        }
        throw CloudException.Http(0, "Too many redirects")
    }

    private fun error(r: Response, session: AccountSession): CloudException {
        val body = runCatching { r.peekBody(2048).string() }.getOrDefault("")
        return when (r.code) {
            401 -> CloudException.AuthRequired(session.accountId, "The server rejected the username or password – reconnect this account")
            405 -> CloudException.Http(405, "The server doesn't allow this here")
            423 -> CloudException.Http(423, "This item is locked on the server")
            else -> HttpErrors.map(r.code, r.header("Retry-After"), body, session.accountId)
        }
    }

    private suspend fun exists(session: AccountSession, id: String): Boolean =
        send(session, Request.Builder().url(urlFor(base(session), id, false)).method("PROPFIND", PROPS_BODY.toRequestBody(XML)).header("Depth", "0")).use { r ->
            when (r.code) { 207, 200 -> true; 404 -> false; else -> throw error(r, session) }
        }

    private suspend fun freeName(session: AccountSession, parent: String?, name: String): String {
        val taken = runCatching { list(session, parent, null).items.map { it.name.lowercase() }.toSet() }.getOrDefault(emptySet())
        val stem = name.substringBeforeLast('.', name); val ext = if (name.contains('.') && !name.startsWith('.')) "." + name.substringAfterLast('.') else ""
        var i = 1
        while (true) { val n = "$stem ($i)$ext"; if (n.lowercase() !in taken && !exists(session, child(parent, n))) return n; i++ }
    }

    internal suspend fun propfind(session: AccountSession, url: HttpUrl, depth: Int, body: String): List<DavEntry> {
        val req = Request.Builder().url(url).method("PROPFIND", body.toRequestBody(XML)).header("Depth", depth.toString())
        val r = send(session, req)
        r.use {
            if (it.code != 207) throw if (it.isSuccessful) CloudException.Http(it.code, "This server doesn't look like a WebDAV server") else error(it, session)
            val stream = it.body?.byteStream() ?: throw CloudException.Http(207, "Empty response from server")
            return try { DavXml.parse(stream) } catch (e: Exception) { throw CloudException.Http(207, "The server's folder listing couldn't be read") }
        }
    }

    private fun DavEntry.toFile(session: AccountSession, base: HttpUrl): CloudFile? {
        val id = idForHref(base, href) ?: return null
        val name = if (id == "/") "" else id.substringAfterLast('/')
        val mime = props["getcontenttype"]?.substringBefore(';')?.trim()?.ifEmpty { null } ?: if (isCollection) null else URLConnection.guessContentTypeFromName(name)
        return CloudFile(
            accountId = session.accountId, providerId = ProviderId.WEBDAV, id = id, parentId = parentOf(id), name = name,
            mimeType = mime, kind = if (isCollection) ItemKind.FOLDER else ItemKind.FILE,
            size = if (isCollection) null else props["getcontentlength"]?.toLongOrNull(),
            created = props["creationdate"]?.let { runCatching { java.time.Instant.parse(it).toEpochMilli() }.getOrNull() },
            modified = props["getlastmodified"]?.let { httpDate(it) },
            revision = props["getetag"],
            extra = mapOf("path" to id),
        )
    }

    companion object {
        private val XML = "application/xml; charset=utf-8".toMediaType()
        private val OCTET = "application/octet-stream".toMediaType()
        private val REDIRECTS = setOf(301, 302, 303, 307, 308)

        const val PROPS = """<?xml version="1.0" encoding="utf-8"?><d:propfind xmlns:d="DAV:"><d:prop><d:resourcetype/><d:getcontentlength/><d:getlastmodified/><d:getetag/><d:getcontenttype/><d:creationdate/></d:prop></d:propfind>"""
        const val QUOTA_PROPS = """<?xml version="1.0" encoding="utf-8"?><d:propfind xmlns:d="DAV:"><d:prop><d:quota-available-bytes/><d:quota-used-bytes/></d:prop></d:propfind>"""
        private const val PROPS_BODY = PROPS

        fun base(session: AccountSession): HttpUrl = session.config["url"]?.toHttpUrlOrNull() ?: throw CloudException.AuthRequired(session.accountId, "Server address missing – reconnect this account")

        fun accountIdFor(user: String, base: HttpUrl) = "${user}@${base.scheme}://${base.host.lowercase()}:${base.port}${base.encodedPath}"
        fun displayLocation(base: HttpUrl): String = buildString {
            append(base.host)
            if (!(base.scheme == "https" && base.port == 443) && !(base.scheme == "http" && base.port == 80)) append(":").append(base.port)
            base.encodedPath.trimEnd('/').takeIf { it.isNotEmpty() }?.let { append(java.net.URLDecoder.decode(it.replace("+", "%2B"), "UTF-8")) }
        }

        /** Null and "/" both mean the root. */
        fun normId(id: String?): String? = id?.trim()?.trimEnd('/')?.let { if (it.isEmpty()) null else if (it.startsWith("/")) it else "/$it" }
        fun child(parent: String?, name: String): String = (normId(parent) ?: "") + "/" + name
        fun parentOf(id: String): String? = if (id == "/") null else id.substringBeforeLast('/', "").ifEmpty { null }

        /** Base URL + path segments, each percent-encoded; collections end with "/". */
        fun urlFor(base: HttpUrl, id: String?, collection: Boolean): HttpUrl {
            val b = base.newBuilder()
            val segs = base.pathSegments.toMutableList().also { if (it.lastOrNull() == "") it.removeAt(it.size - 1) }
            b.encodedPath("/")
            segs.forEach { b.addPathSegment(it) }
            normId(id)?.split('/')?.filter { it.isNotEmpty() }?.forEach { b.addPathSegment(it) }
            if (collection) b.addPathSegment("")
            return b.build()
        }

        /** Maps a response href (absolute URL or absolute path, percent-encoded) to an item id under [base]. */
        fun idForHref(base: HttpUrl, href: String): String? {
            // Only the path is used: servers behind a reverse proxy sometimes report an internal host name.
            val u = base.resolve(href.trim()) ?: return null
            val baseSegs = base.pathSegments.filter { it.isNotEmpty() }
            val segs = u.pathSegments.filter { it.isNotEmpty() }
            if (segs.size < baseSegs.size || segs.subList(0, baseSegs.size) != baseSegs) return null
            val rest = segs.drop(baseSegs.size)
            if (rest.any { it == ".." || it == "." }) return null
            return "/" + rest.joinToString("/")
        }

        fun strongEtag(etag: String?): String? = etag?.trim()?.takeIf { it.isNotEmpty() && !it.startsWith("W/") }

        fun httpDate(s: String): Long? = runCatching { ZonedDateTime.parse(s.trim(), DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() }.getOrNull()
    }
}

/** One <d:response>: its href, whether it's a collection, and the props that came back with status 200. */
data class DavEntry(val href: String, val isCollection: Boolean, val props: Map<String, String>)

/** Minimal, safe multistatus parser (namespace-aware; DOCTYPEs and external entities refused). */
object DavXml {
    private const val DAV = "DAV:"

    fun parse(input: java.io.InputStream): List<DavEntry> {
        val f = DocumentBuilderFactory.newInstance().apply {
            isNamespaceAware = true
            isExpandEntityReferences = false
            runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
            runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
            runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
        }
        val doc = f.newDocumentBuilder().parse(input)
        val out = ArrayList<DavEntry>()
        val responses = doc.getElementsByTagNameNS(DAV, "response")
        for (i in 0 until responses.length) {
            val resp = responses.item(i) as Element
            val href = resp.childrenNS("href").firstOrNull()?.textContent?.trim() ?: continue
            var collection = false
            val props = HashMap<String, String>()
            for (ps in resp.childrenNS("propstat")) {
                val status = ps.childrenNS("status").firstOrNull()?.textContent.orEmpty()
                if (!status.contains(" 200")) continue
                val prop = ps.childrenNS("prop").firstOrNull() ?: continue
                var n = prop.firstChild
                while (n != null) {
                    if (n is Element) {
                        val name = n.localName ?: n.nodeName
                        if (name == "resourcetype") { if (n.getElementsByTagNameNS(DAV, "collection").length > 0) collection = true }
                        else n.textContent?.trim()?.takeIf { it.isNotEmpty() }?.let { props[name] = it }
                    }
                    n = n.nextSibling
                }
            }
            out += DavEntry(href, collection, props)
        }
        return out
    }

    private fun Element.childrenNS(local: String): List<Element> {
        val l = ArrayList<Element>(); var n = firstChild
        while (n != null) { if (n is Element && n.namespaceURI == DAV && n.localName == local) l += n; n = n.nextSibling }
        return l
    }
}
