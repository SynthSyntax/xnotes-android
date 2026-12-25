package com.xnotes.platform.sync

import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSink
import org.w3c.dom.Element
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.net.URLDecoder
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.TimeUnit
import javax.xml.parsers.DocumentBuilderFactory

/** A request the WebDAV server answered with a status that is not the one wanted. */
class DavException(val code: Int, message: String) : IOException("HTTP $code: $message")

/** The WebDAV requests sync makes (RFC 4918), under [base]; paths are '/'-separated names relative to it. */
internal class WebDavClient(private val base: HttpUrl, user: String, password: String) {

    /** What the server says of one file or folder. [props] are xnotes' own properties, by name. */
    class Entry(val path: String, val folder: Boolean, val etag: String, val size: Long, val modified: Long, val props: Map<String, String>)

    private val authorization = Credentials.basic(user, password, Charsets.UTF_8)

    private val http = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        // A redirect would carry the password, and a PUT or MOVE, somewhere the user did not name.
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    private val basePath: List<String> = base.pathSegments.filter { it.isNotEmpty() }

    // --- requests ---

    /** The item at [path], a [folder] or not, and with [children] what the folder holds; null when nothing is there. */
    fun find(path: String, children: Boolean = false, folder: Boolean = children): List<Entry>? {
        val body = "<?xml version=\"1.0\" encoding=\"utf-8\"?><propfind xmlns=\"DAV:\" xmlns:x=\"$NS\"><prop>" +
            "<resourcetype/><getetag/><getcontentlength/><getlastmodified/>" +
            PROPS.joinToString("") { "<x:$it/>" } + "</prop></propfind>"
        return call("PROPFIND", url(path, folder), body.toRequestBody(XML), mapOf("Depth" to if (children) "1" else "0")) { r ->
            if (r.code == 404) return@call null
            if (r.code != 207) throw failure(r)
            entries(r.body!!.bytes())
        }
    }

    /** Sets xnotes' own [props] on the item at [path], [token] being the lock held on it. */
    fun mark(path: String, props: Map<String, String>, token: String?, folder: Boolean = false) {
        val body = "<?xml version=\"1.0\" encoding=\"utf-8\"?><propertyupdate xmlns=\"DAV:\" xmlns:x=\"$NS\"><set><prop>" +
            props.entries.joinToString("") { "<x:${it.key}>${escape(it.value)}</x:${it.key}>" } + "</prop></set></propertyupdate>"
        call("PROPPATCH", url(path, folder), body.toRequestBody(XML), held(token)) { r ->
            if (r.code != 207) throw failure(r)
            // Each property answers for itself inside the 207.
            val refused = statuses(r.body!!.bytes()).firstOrNull { it !in 200..299 }
            if (refused != null) throw DavException(refused, "the server keeps no properties")
        }
    }

    fun put(path: String, source: File, type: String, token: String?, progress: (Long) -> Unit, cancelled: () -> Boolean) {
        val body = object : RequestBody() {
            override fun contentType() = type.toMediaType()
            override fun contentLength() = source.length()
            override fun writeTo(sink: BufferedSink) {
                source.inputStream().use { input ->
                    val buf = ByteArray(64 * 1024)
                    var sent = 0L
                    while (true) {
                        if (cancelled()) throw IOException("stopped")
                        val n = input.read(buf)
                        if (n < 0) break
                        sink.write(buf, 0, n)
                        sent += n
                        progress(sent)
                    }
                }
            }
        }
        call("PUT", url(path), body, held(token)) { r -> wanted(r, 200, 201, 204) }
    }

    fun get(path: String, out: OutputStream, progress: (Long) -> Unit = {}) {
        call("GET", url(path), null, mapOf("Accept-Encoding" to "identity")) { r ->
            wanted(r, 200)
            r.body!!.byteStream().use { input ->
                val buf = ByteArray(64 * 1024)
                var got = 0L
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    got += n
                    progress(got)
                }
            }
        }
    }

    /** Makes the folder at [path]; one already there is fine. */
    fun makeFolder(path: String) {
        call("MKCOL", url(path, true), null) { r -> if (r.code != 405) wanted(r, 201) }
    }

    /** Moves [from] to [to], [over] what is there only when told so. */
    fun move(from: String, to: String, over: Boolean = false) {
        call("MOVE", url(from), null, mapOf("Destination" to url(to).toString(), "Overwrite" to if (over) "T" else "F")) { r -> wanted(r, 201, 204) }
    }

    /** Has the server copy the file [from] to [to], where there is nothing yet. */
    fun copy(from: String, to: String) {
        call("COPY", url(from), null, mapOf("Destination" to url(to).toString(), "Overwrite" to "F", "Depth" to "0")) { r -> wanted(r, 201, 204) }
    }

    /** Deletes the item at [path], on which the lock [token] is held when there is one; a folder goes with all it holds. */
    fun delete(path: String, token: String?, folder: Boolean = false) {
        val at = url(path, folder)
        call("DELETE", at, null, if (token == null) emptyMap() else mapOf("If" to "<$at> ($token)")) { r -> if (r.code != 404) wanted(r, 200, 204) }
    }

    /** Takes the write lock on [path], and on all a [folder] there holds, for at most [LOCK_SECONDS]. */
    fun lock(path: String, folder: Boolean = false): String {
        val body = "<?xml version=\"1.0\" encoding=\"utf-8\"?><lockinfo xmlns=\"DAV:\"><lockscope><exclusive/></lockscope>" +
            "<locktype><write/></locktype><owner>xnotes</owner></lockinfo>"
        val headers = mapOf("Depth" to if (folder) "infinity" else "0", "Timeout" to "Second-$LOCK_SECONDS")
        return call("LOCK", url(path, folder), body.toRequestBody(XML), headers) { r ->
            wanted(r, 200, 201)
            r.header("Lock-Token")?.trim()?.takeIf { it.startsWith("<") && it.endsWith(">") } ?: throw DavException(501, "the server gave no lock")
        }
    }

    /** Gives a lock back; one that cannot be runs out by itself. */
    fun unlock(path: String, token: String, folder: Boolean = false) {
        runCatching { call("UNLOCK", url(path, folder), null, mapOf("Lock-Token" to token)) { } }
    }

    // --- the wire ---

    private fun held(token: String?): Map<String, String> = if (token == null) emptyMap() else mapOf("If" to "($token)")

    private fun <T> call(method: String, url: HttpUrl, body: RequestBody?, headers: Map<String, String> = emptyMap(), read: (Response) -> T): T {
        val b = Request.Builder().url(url).method(method, body).header("Authorization", authorization)
        for ((k, v) in headers) b.header(k, v)
        return http.newCall(b.build()).execute().use(read)
    }

    /** Anything but [codes] is a failure, a 207 too: it tells of a part refused. */
    private fun wanted(r: Response, vararg codes: Int) {
        if (r.code !in codes) throw failure(r)
    }

    private fun failure(r: Response) = DavException(r.code, "${r.request.method} ${r.message}")

    private fun url(path: String, folder: Boolean = false): HttpUrl {
        val b = base.newBuilder()
        // The base's own trailing slash shows as an empty last segment.
        if (base.pathSegments.last().isEmpty()) b.removePathSegment(base.pathSegments.size - 1)
        if (path.isNotEmpty()) for (name in path.split('/')) b.addPathSegment(name)
        if (folder) b.addPathSegment("")
        return b.build()
    }

    private fun entries(xml: ByteArray): List<Entry> {
        val out = ArrayList<Entry>()
        for (r in parse(xml).all(DAV, "response")) {
            val href = r.first(DAV, "href")?.textContent?.trim() ?: continue
            val path = pathOf(href) ?: throw IOException("the server listed $href, outside its folder")
            // An item that could not be read is not an item that is gone: nothing may be planned on this listing.
            r.children(DAV, "status").firstOrNull()?.let { s -> codeOf(s.textContent)?.let { if (it !in 200..299) throw DavException(it, "could not read $path") } }
            var folder = false
            var etag = ""
            var size = 0L
            var modified = 0L
            val props = HashMap<String, String>()
            for (stat in r.children(DAV, "propstat")) {
                if (codeOf(stat.children(DAV, "status").firstOrNull()?.textContent)?.let { it in 200..299 } == false) continue
                val prop = stat.children(DAV, "prop").firstOrNull() ?: continue
                prop.children(DAV, "resourcetype").firstOrNull()?.let { folder = it.children(DAV, "collection").isNotEmpty() }
                prop.children(DAV, "getetag").firstOrNull()?.let { etag = it.textContent.trim().removePrefix("W/") }
                prop.children(DAV, "getcontentlength").firstOrNull()?.let { size = it.textContent.trim().toLongOrNull() ?: 0L }
                prop.children(DAV, "getlastmodified").firstOrNull()?.let { modified = dateOf(it.textContent.trim()) }
                for (name in PROPS) prop.children(NS, name).firstOrNull()?.let { props[name] = it.textContent }
            }
            out += Entry(path, folder, etag, size, modified, props)
        }
        return out
    }

    /** [href] relative to the base, decoded, or null when it lies outside it. */
    private fun pathOf(href: String): String? {
        val raw = if (href.startsWith("/")) href else href.toHttpUrlOrNull()?.encodedPath ?: return null
        // A plus is itself in a path; the decoder is made for forms, where it is a space.
        val names = raw.split('/').filter { it.isNotEmpty() }.map { URLDecoder.decode(it.replace("+", "%2B"), "UTF-8") }
        if (names.size < basePath.size || names.subList(0, basePath.size) != basePath) return null
        return names.drop(basePath.size).joinToString("/")
    }

    private fun statuses(xml: ByteArray): List<Int> = parse(xml).all(DAV, "status").mapNotNull { codeOf(it.textContent) }

    private fun codeOf(line: String?): Int? = line?.trim()?.split(' ')?.getOrNull(1)?.toIntOrNull()

    private fun parse(xml: ByteArray): Element {
        // WebDAV has no use for a document type, and one could name files or other hosts to read.
        if ("<!DOCTYPE" in String(xml, Charsets.UTF_8)) throw IOException("the server's answer holds a document type")
        return try {
            DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder().parse(ByteArrayInputStream(xml)).documentElement
        } catch (e: Exception) {
            throw IOException("the server's answer is not XML", e)
        }
    }

    private fun Element.all(ns: String, name: String): List<Element> = getElementsByTagNameNS(ns, name).let { l -> (0 until l.length).map { l.item(it) as Element } }

    private fun Element.first(ns: String, name: String): Element? = all(ns, name).firstOrNull()

    private fun Element.children(ns: String, name: String): List<Element> =
        (0 until childNodes.length).mapNotNull { childNodes.item(it) as? Element }.filter { it.namespaceURI == ns && it.localName == name }

    private fun dateOf(s: String): Long = runCatching {
        SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US).apply { timeZone = TimeZone.getTimeZone("GMT") }.parse(s)!!.time
    }.getOrDefault(0L)

    private fun escape(s: String): String =
        s.filter { it >= ' ' }.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    companion object {
        private const val DAV = "DAV:"

        /** The namespace of xnotes' own properties. A name only: nothing is ever read from it. */
        private const val NS = "https://github.com/shardulvs/xnotes-android/sync"

        const val ID = "id"
        const val MD5 = "md5"
        const val ETAG = "etag"
        const val DEVICE = "device"
        const val CREATED = "created"

        /** On a PDF copy: which file it is of, at what content, and its size as made. */
        const val OF = "of"
        private val PROPS = listOf(ID, MD5, ETAG, DEVICE, CREATED, OF)

        private const val LOCK_SECONDS = 600
        private val XML = "application/xml; charset=utf-8".toMediaType()
    }
}
