package com.xnotes.platform.sync

import android.util.Log
import com.xnotes.core.sync.Cloud
import com.xnotes.core.sync.CloudException
import com.xnotes.core.sync.CloudException.Kind
import com.xnotes.core.sync.RemoteItem
import com.xnotes.core.sync.SyncPaths
import com.xnotes.core.util.DocumentKind
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * A folder on a WebDAV server as sync's [Cloud]: everything under one "xnotes" folder at the address given.
 *
 * WebDAV names a file by its path alone and says nothing of its content, so xnotes writes what sync needs onto each
 * file as properties: an id that stays through renames, the content's MD5, and the ETag that MD5 was taken at. A file
 * whose ETag has moved on since was changed by something else, and is read and marked again.
 *
 * There are no revisions to fall back on, so nothing is ever replaced blindly: a file is locked, seen to be still the
 * one this device last looked at, and only then written or deleted. When it is not, the step is refused and the next
 * pass plans on what is there now.
 */
internal class WebDavCloud(
    private val dav: WebDavClient,
    /** The app folder's own id, as the records were made against it. */
    private val known: () -> String?,
    private val remember: (String) -> Unit,
    private val pause: (Long) -> Unit = { Thread.sleep(it) },
    private val pdfs: PdfCopies? = null,
    private val page: NotesPage? = null,
) : CloudService {

    @Volatile private var closed = false

    private class Seen(val path: String, val etag: String)

    /** Files by id, where and at which ETag they were last seen. */
    private val seen = ConcurrentHashMap<String, Seen>()

    /** The server's folders by path key, as they are spelled there: the server tells Note from note, sync does not. */
    private val folders = ConcurrentHashMap<String, String>()

    override fun ensureAppFolder(check: Boolean): Boolean = answering {
        // One small request, so it is asked every time: a folder swapped for another must never pass for notes deleted.
        val found = dav.find(ROOT, folder = true)?.firstOrNull()
        val had = known()
        val id = found?.props?.get(WebDavClient.ID)?.takeIf { it.isNotEmpty() } ?: UUID.randomUUID().toString().also { fresh ->
            if (found == null) dav.makeFolder(ROOT)
            dav.mark(ROOT, mapOf(WebDavClient.ID to fresh), null, folder = true)
        }
        if (id == had) return@answering false
        // Read back: a server that takes properties without keeping them would lose every file's id.
        val kept = dav.find(ROOT, folder = true)?.firstOrNull()?.props?.get(WebDavClient.ID)
        if (kept != id) throw DavException(501, "the server keeps no properties")
        forget()
        remember(id)
        had != null
    }

    /** Checks that the server gives and honours locks, for the first connection to it. */
    fun checkLocks() = answering { dav.unlock(ROOT, dav.lock(ROOT, folder = true), folder = true) }

    override fun list(): List<RemoteItem> = answering {
        val items = ArrayList<RemoteItem>()
        val files = ArrayList<WebDavClient.Entry>()
        val found = HashMap<String, String>()
        val todo = ArrayDeque(listOf(""))
        while (todo.isNotEmpty()) {
            val at = todo.removeFirst()
            // A folder gone since it was listed is another device at work: half a listing would read as notes deleted.
            val inside = dav.find(full(at), children = true) ?: throw IOException("$at went while it was read")
            for (e in inside) {
                val path = short(e.path)
                if (path == at) {
                    if (at.isEmpty() && e.props[WebDavClient.ID] != known()) throw IOException("the xnotes folder was replaced while it was read")
                    continue
                }
                if (!SyncPaths.synced(SyncPaths.kind(path, e.folder))) continue
                if (e.folder) {
                    if (found.putIfAbsent(SyncPaths.key(path), path) == null) items += RemoteItem("dir:$path", path, true, modified = e.modified, created = e.modified)
                    todo += path
                } else {
                    files += e
                }
            }
        }
        // Marks copied along with a file give two files one id: the one they fit keeps it.
        val ids = HashSet<String>()
        val now = HashMap<String, Seen>()
        for (e in files.sortedByDescending { fits(it) }) {
            val marked = if (fits(e) && e.props[WebDavClient.ID] !in ids) e else {
                marked(short(e.path), ids) ?: throw IOException("${e.path} went while it was read")
            }
            val item = itemOf(marked)
            ids += item.id
            now[item.id] = Seen(item.path, marked.etag)
            items += item
        }
        seen.clear()
        seen.putAll(now)
        folders.clear()
        folders.putAll(found)
        items
    }

    /** WebDAV has no list of changes to ask for: the folders are read each time. */
    override fun changed(): Boolean = true

    override fun get(id: String, path: String): RemoteItem? = answering { entry(id, path)?.let(::itemOf) }

    override fun upload(path: String, over: String?, source: File, cover: ByteArray?, device: String, progress: (Long) -> Unit, cancelled: () -> Boolean): RemoteItem = answering {
        val before = if (over == null) null else seen[over] ?: throw gone()
        val at = before?.path ?: SyncPaths.join(folder(SyncPaths.parent(path)), SyncPaths.name(path))
        locked(at) { token ->
            val there = dav.find(full(at))?.firstOrNull()
            if (before == null) {
                // Some servers put an empty file under a new lock; anything else is a file this device has not seen.
                if (there != null && (there.size > 0L || there.props.isNotEmpty())) throw movedOn()
            } else if (there == null || there.props[WebDavClient.ID] != over || there.etag != before.etag) {
                throw movedOn()
            }
            val md5 = source.inputStream().use { md5(it) }
            dav.put(full(at), source, mimeOf(at), token, progress, cancelled)
            val put = dav.find(full(at))?.firstOrNull() ?: throw gone()
            if (put.size != source.length()) throw IOException("the server holds ${put.size} bytes of ${source.length()}")
            val id = over ?: UUID.randomUUID().toString()
            val created = there?.props?.get(WebDavClient.CREATED)?.toLongOrNull() ?: System.currentTimeMillis()
            dav.mark(full(at), marks(id, md5, put.etag, device, created), token)
            seen[id] = Seen(at, put.etag)
            RemoteItem(id, path, false, md5, put.etag, put.size, put.modified, created, device)
        }
    }

    /** There are no older revisions here, so [revision] can only be the file as it is. */
    override fun download(id: String, revision: String?, out: OutputStream, progress: (Long) -> Unit) = answering {
        val at = seen[id]?.path ?: throw gone()
        dav.get(full(at), out, progress)
    }

    override fun move(id: String, from: String, to: String) = answering {
        val at = entry(id, from) ?: throw gone()
        val target = SyncPaths.join(folder(SyncPaths.parent(to)), SyncPaths.name(to))
        dav.move(at.path, full(target))
        seen[id] = Seen(target, at.etag)
    }

    override fun delete(id: String) = answering {
        val at = seen[id] ?: return@answering
        locked(at.path) { token ->
            val there = dav.find(full(at.path))?.firstOrNull()
            if (there != null) {
                if (there.props[WebDavClient.ID] != id || there.etag != at.etag) throw movedOn()
                dav.delete(full(at.path), token)
            }
        }
        seen.remove(id)
        Unit
    }

    override fun revisions(id: String): List<Cloud.Revision> = emptyList()

    override fun deleteRevision(id: String, revision: String) = Unit

    /** Deleting a folder deletes what is in it, so it is locked whole while it is seen to be empty; one that cannot be stays. */
    override fun removeFolder(path: String, id: String): Boolean = answering {
        val at = folders[SyncPaths.key(path)] ?: path
        val token = try {
            dav.lock(full(at), folder = true)
        } catch (e: DavException) {
            if (e.code == 404) return@answering true
            if (e.code in BLOCKED) return@answering false
            throw e
        }
        var done = false
        try {
            val inside = dav.find(full(at), children = true)
            if (inside == null || inside.any { short(it.path) != at }) return@answering false
            dav.delete(full(at), token, folder = true)
            done = true
            folders.remove(SyncPaths.key(path))
            true
        } finally {
            if (!done) dav.unlock(full(at), token, folder = true)
        }
    }

    override fun copies(items: List<RemoteItem>, here: (String) -> Boolean, drawer: CopyDrawer, stop: () -> Boolean) = answering {
        // The page is small and rarely new, and there is something to look at while the first copies are made.
        try {
            page?.bring()
        } catch (e: DavException) {
            // The copies can do without it.
            Log.w("xnotes.copies", "no page: $e")
        }
        pdfs?.bring(items, here, drawer) { closed || stop() }
        Unit
    }

    override fun cover(id: String): ByteArray? = null

    override fun space(): Pair<Long, Long>? = null

    override fun forget() {
        seen.clear()
        folders.clear()
    }

    override fun close() {
        closed = true
    }

    // --- helpers ---

    /** The file [id], looked for where it was last seen, then at [path], then everywhere; null when it is gone. */
    private fun entry(id: String, path: String): WebDavClient.Entry? {
        for (at in listOfNotNull(seen[id]?.path, path).distinct()) {
            val e = dav.find(full(at))?.firstOrNull() ?: continue
            if (e.folder || e.props[WebDavClient.ID] != id) continue
            val marked = (if (fits(e)) e else marked(at, emptySet())) ?: continue
            seen[id] = Seen(at, marked.etag)
            return marked
        }
        list()
        val at = seen[id]?.path ?: return null
        return dav.find(full(at))?.firstOrNull()?.takeIf { it.props[WebDavClient.ID] == id && fits(it) }
    }

    /** Whether the marks on [e] are about the content it holds now. */
    private fun fits(e: WebDavClient.Entry): Boolean =
        !e.props[WebDavClient.ID].isNullOrEmpty() && !e.props[WebDavClient.MD5].isNullOrEmpty() && e.etag.isNotEmpty() && e.props[WebDavClient.ETAG] == e.etag

    /** Reads the file at [path], which something other than sync put there or changed, and marks it; [taken] ids are other files'. Null when it is gone. */
    private fun marked(path: String, taken: Set<String>): WebDavClient.Entry? = locked(path, tries = 4) { token ->
        val e = dav.find(full(path))?.firstOrNull() ?: return@locked null
        // Another device was between its upload and its marks: they are there now.
        if (fits(e) && e.props[WebDavClient.ID] !in taken) return@locked e
        if (e.etag.isEmpty()) throw DavException(501, "the server gives no ETags")
        val digest = MessageDigest.getInstance("MD5")
        dav.get(full(path), object : OutputStream() {
            override fun write(b: Int) = digest.update(b.toByte())
            override fun write(b: ByteArray, off: Int, len: Int) = digest.update(b, off, len)
        })
        // The lock binds WebDAV alone: a program on the server itself may still have written it meanwhile.
        if (dav.find(full(path))?.firstOrNull()?.etag != e.etag) throw IOException("$path changed while it was read")
        val id = e.props[WebDavClient.ID]?.takeIf { it.isNotEmpty() && it !in taken } ?: UUID.randomUUID().toString()
        val marks = marks(id, hex(digest), e.etag, "", e.props[WebDavClient.CREATED]?.toLongOrNull() ?: e.modified)
        dav.mark(full(path), marks, token)
        WebDavClient.Entry(e.path, false, e.etag, e.size, e.modified, marks)
    }

    private fun marks(id: String, md5: String, etag: String, device: String, created: Long) = mapOf(
        WebDavClient.ID to id, WebDavClient.MD5 to md5, WebDavClient.ETAG to etag, WebDavClient.DEVICE to device, WebDavClient.CREATED to created.toString(),
    )

    private fun itemOf(e: WebDavClient.Entry) = RemoteItem(
        e.props.getValue(WebDavClient.ID), short(e.path), false, e.props[WebDavClient.MD5].orEmpty(), e.etag, e.size, e.modified,
        e.props[WebDavClient.CREATED]?.toLongOrNull() ?: e.modified, e.props[WebDavClient.DEVICE].orEmpty(),
    )

    /** Runs [work] with the file at [path] locked. Another device's lock is waited for a second at a time, [tries] in all. */
    private fun <T> locked(path: String, tries: Int = 1, work: (String) -> T): T {
        var left = tries
        while (true) {
            val token = try {
                dav.lock(full(path))
            } catch (e: DavException) {
                if (e.code != LOCKED) throw e
                if (--left > 0) {
                    pause(1_000L)
                    continue
                }
                // While listing, a file that cannot be read stops the pass; a step of its own just waits for the next.
                throw CloudException(if (tries > 1) Kind.BUSY else Kind.REFUSED, "locked by another device")
            }
            try {
                return work(token)
            } finally {
                dav.unlock(full(path), token)
            }
        }
    }

    /** The folder at [path] as the server spells it, made with any missing above it. */
    private fun folder(path: String): String {
        if (path.isEmpty()) return ""
        folders[SyncPaths.key(path)]?.let { return it }
        val at = SyncPaths.join(folder(SyncPaths.parent(path)), SyncPaths.name(path))
        dav.makeFolder(full(at))
        folders[SyncPaths.key(path)] = at
        return at
    }

    private fun full(path: String): String = SyncPaths.join(ROOT, path).trimEnd('/')

    private fun short(path: String): String = path.removePrefix(ROOT).removePrefix("/")

    private fun mimeOf(path: String): String = when {
        DocumentKind.ofName(SyncPaths.name(path)) == DocumentKind.PDF -> "application/pdf"
        path.endsWith(".json") -> "application/json"
        else -> "application/octet-stream"
    }

    private fun movedOn() = CloudException(Kind.REFUSED, "changed on the server since it was looked at")

    private fun gone() = CloudException(Kind.GONE, "gone")

    /** [call], with the server's refusals told apart by what the pass does about them. */
    private inline fun <T> answering(call: () -> T): T = try {
        if (closed) throw CloudException(Kind.SIGNED_OUT, "signed out")
        call()
    } catch (e: DavException) {
        val kind = when {
            e.code == 401 -> Kind.SIGNED_OUT
            e.code == 507 -> Kind.FULL
            e.code == 501 -> Kind.REFUSED
            e.code >= 500 || e.code == 429 -> Kind.BUSY
            e.code == 404 || e.code == 410 -> Kind.GONE
            else -> Kind.REFUSED
        }
        throw CloudException(kind, e.message ?: "refused").apply { initCause(e) }
    }

    companion object {
        private const val ROOT = "xnotes"
        private const val LOCKED = 423

        /** A lock on a folder refused as something in it is locked, or as the server locks no folders. */
        private val BLOCKED = setOf(207, LOCKED, 403, 405, 412, 501)

        /**
         * The address the user typed as a url, with https taken for granted as Zotero does; null when it is not one, or
         * is plain http, which would show the password to the network. On this device itself there is none to show it to.
         */
        fun address(typed: String): HttpUrl? {
            val t = typed.trim()
            if (t.isEmpty()) return null
            val url = (if ("://" in t) t else "https://$t").toHttpUrlOrNull() ?: return null
            if (!url.isHttps && url.host != "127.0.0.1" && url.host != "localhost") return null
            return url.newBuilder().query(null).fragment(null).username("").password("").build()
        }

        private fun md5(input: java.io.InputStream): String {
            val digest = MessageDigest.getInstance("MD5")
            val buf = ByteArray(256 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) return hex(digest)
                digest.update(buf, 0, n)
            }
        }

        private fun hex(digest: MessageDigest): String = digest.digest().joinToString("") { "%02x".format(it) }
    }
}
