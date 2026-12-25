package com.xnotes.platform.sync

import android.util.Log
import com.xnotes.core.sync.RemoteItem
import com.xnotes.core.sync.SyncPaths
import com.xnotes.core.util.DocumentKind
import java.io.File
import java.io.IOException
import java.util.UUID

/** Draws a note or canvas as a PDF, for [PdfCopies]. */
internal fun interface CopyDrawer {
    enum class Drawn { DONE, NOT_HERE, FAILED }

    /** Draws [item], as it is on the server, into [to]; NOT_HERE when this device does not hold that very content. */
    fun draw(item: RemoteItem, to: File): Drawn
}

/**
 * A PDF of every document in the notes' folder, kept in a folder beside it for whatever cannot open xnotes' own files.
 *
 * Nothing is recorded on the device: each copy says in a property which file it is of, at what content, and how large it
 * was made, so any device can see what is missing, behind or left over and put it right. A PDF is copied by the server; a
 * note or canvas is drawn by a device that holds it. A copy is made under a hidden name and moved into place whole.
 *
 * A file here without the property is somebody else's and is left alone. So is a copy whose size is no longer the one it
 * was made with: something wrote on it, and it is set aside under a name of its own before a new one is made.
 */
internal class PdfCopies(private val dav: WebDavClient, private val work: File) {

    private class Mark(val id: String, val md5: String, val size: Long)

    private class Copy(val path: String, val mark: Mark, val size: Long) {
        val edited: Boolean get() = size != mark.size
    }

    /** What the copies were last seen to be level with, so a pass that changed nothing asks the server nothing. */
    private var level: Set<String>? = null

    /** Contents that would not draw, with how often they were tried. */
    private val failures = HashMap<String, Int>()

    private val made = HashSet<String>()

    /**
     * Brings the copies level with [items], the server's own listing. [here] says which paths this device holds. [stop] is
     * asked before each copy; what is left then waits for the next time.
     */
    fun bring(items: List<RemoteItem>, here: (String) -> Boolean, drawer: CopyDrawer, stop: () -> Boolean) {
        val sources = items.filter { !it.folder && it.md5.isNotEmpty() && SyncPaths.kind(it.path, false) == SyncPaths.Kind.DOCUMENT }.sortedBy { SyncPaths.key(it.path) }
        val now = sources.mapTo(HashSet()) { "${it.id} ${it.md5} ${here(it.path)} ${it.path}" }
        if (now == level) return
        level = null
        made.clear()

        val taken = HashSet<String>()
        val copies = ArrayList<Copy>()
        list(taken, copies)
        val wanted = names(sources, taken)
        val left = HashSet<String>()

        // Each source keeps the copy already at its name, or else any other of it, which is moved there when the name is free.
        val occupied = copies.mapTo(HashSet()) { SyncPaths.key(it.path) }
        val kept = HashMap<String, Copy>()
        for ((id, found) in copies.filter { !it.edited }.groupBy { it.mark.id }) {
            val at = wanted[id] ?: continue
            val same = found.firstOrNull { it.path == at }
            if (same != null) {
                kept[id] = same
            } else if (SyncPaths.key(at) !in occupied) {
                val old = found.first()
                folder(SyncPaths.parent(at))
                dav.move(full(old.path), full(at))
                kept[id] = Copy(at, old.mark, old.size)
                left += old.path
            }
        }
        for (c in copies) {
            if (c.edited) {
                setAside(c, taken, occupied + wanted.values.map(SyncPaths::key))
            } else if (kept[c.mark.id]?.path != c.path && c.path !in left) {
                dav.delete(full(c.path), null)
                left += c.path
            }
        }
        removeEmptied(left)

        var whole = true
        for (s in sources) {
            if (kept[s.id]?.mark?.md5 == s.md5) continue
            if (stop()) return
            whole = make(s, wanted.getValue(s.id), drawer) && whole
        }
        if (whole) level = now
    }

    /** Reads the folder: whole copies into [copies], and the names other files hold into [taken]. */
    private fun list(taken: MutableSet<String>, copies: MutableList<Copy>) {
        val todo = ArrayDeque(listOf(""))
        while (todo.isNotEmpty()) {
            val at = todo.removeFirst()
            for (e in dav.find(full(at), children = true) ?: continue) {
                val path = e.path.removePrefix(ROOT).removePrefix("/")
                if (path == at) continue
                val name = SyncPaths.name(path)
                val mark = markOf(e.props[WebDavClient.OF])
                when {
                    e.folder -> todo += path
                    name.startsWith(PART) -> if (System.currentTimeMillis() - e.modified > PART_MAX_AGE_MS) dav.delete(full(path), null)
                    mark == null -> taken += SyncPaths.key(path)
                    else -> copies += Copy(path, mark, e.size)
                }
            }
        }
    }

    /** Makes the copy of [s] at [path]; false when it is to be tried again. */
    private fun make(s: RemoteItem, path: String, drawer: CopyDrawer): Boolean {
        val content = "${s.id} ${s.md5}"
        if ((failures[content] ?: 0) >= MAX_TRIES) return true
        val part = SyncPaths.join(SyncPaths.parent(path), "$PART${UUID.randomUUID()}")
        val drawn = File.createTempFile("copy", ".pdf", work.apply { mkdirs() })
        var placed = false
        try {
            val size = if (DocumentKind.ofName(s.path) == DocumentKind.PDF) {
                folder(SyncPaths.parent(path))
                dav.copy("$NOTES/${s.path}", full(part))
                // Written to since it was listed: the next pass lists it again.
                if (dav.find("$NOTES/${s.path}")?.firstOrNull()?.etag != s.revision) return false
                s.size
            } else {
                when (drawer.draw(s, drawn)) {
                    CopyDrawer.Drawn.NOT_HERE -> return true
                    CopyDrawer.Drawn.FAILED -> {
                        failures.merge(content, 1, Int::plus)
                        return false
                    }
                    CopyDrawer.Drawn.DONE -> Unit
                }
                folder(SyncPaths.parent(path))
                dav.put(full(part), drawn, "application/pdf", null, {}, { false })
                drawn.length()
            }
            dav.mark(full(part), mapOf(WebDavClient.OF to "${s.id} ${s.md5} $size"), null)
            dav.move(full(part), full(path), over = true)
            placed = true
            return true
        } catch (e: DavException) {
            // A name the server will not take, say, must not keep the other copies from being made.
            if (e.code == 401 || e.code == 507 || e.code >= 500) throw e
            Log.w("xnotes.copies", "no copy of a document: $e")
            failures.merge(content, 1, Int::plus)
            return false
        } finally {
            drawn.delete()
            if (!placed) runCatching { dav.delete(full(part), null) }
        }
    }

    /** Gives a copy something wrote on a name of its own, and leaves it to whoever did. */
    private fun setAside(c: Copy, taken: MutableSet<String>, others: Set<String>) {
        val stem = c.path.removeSuffix(PDF)
        val to = numbered("$stem (edited)", taken + others)
        dav.move(full(c.path), full(to))
        dav.mark(full(to), mapOf(WebDavClient.OF to ""), null)
        taken += SyncPaths.key(to)
    }

    /** Removes the folders that [left] paths were the last to leave. */
    private fun removeEmptied(left: Set<String>) {
        for (at in left.flatMapTo(HashSet()) { SyncPaths.ancestors(it) }.sortedByDescending { SyncPaths.depth(it) }) {
            // Seen first, as a lock on a folder another device removed would make a file of its name.
            if (dav.find(full(at), children = true)?.size != 1) continue
            val token = try {
                dav.lock(full(at), folder = true)
            } catch (e: DavException) {
                continue
            }
            var gone = false
            try {
                if (dav.find(full(at), children = true)?.size == 1) {
                    dav.delete(full(at), token, folder = true)
                    gone = true
                }
            } finally {
                if (!gone) dav.unlock(full(at), token, folder = true)
            }
        }
    }

    private fun folder(path: String) {
        for (at in listOf("") + SyncPaths.ancestors("$path/x")) if (at !in made) {
            dav.makeFolder(full(at))
            made += at
        }
    }

    private fun full(path: String): String = SyncPaths.join(ROOT, path).trimEnd('/')

    private fun markOf(text: String?): Mark? {
        val parts = text?.split(' ')?.takeIf { it.size == 3 } ?: return null
        return Mark(parts[0], parts[1], parts[2].toLongOrNull() ?: return null)
    }

    companion object {
        const val ROOT = "xnotes-pdf"
        private const val NOTES = "xnotes"
        private const val PDF = ".pdf"
        private const val PART = ".xnotes-part-"
        private const val PART_MAX_AGE_MS = 24L * 60 * 60 * 1000
        private const val MAX_TRIES = 3

        /**
         * The path of each source's copy, by id. "Trip.xnote" gives "Trip.pdf"; where a note, a canvas and a PDF share a
         * name, the PDF has it and the others say what they are. [taken] names are other files'.
         */
        fun names(sources: List<RemoteItem>, taken: Set<String>): Map<String, String> {
            val used = HashSet(taken)
            val out = LinkedHashMap<String, String>()
            fun rank(s: RemoteItem) = when (DocumentKind.ofName(s.path)) {
                DocumentKind.PDF -> 0
                DocumentKind.NOTE -> 1
                else -> 2
            }
            for (s in sources.sortedWith(compareBy({ rank(it) }, { SyncPaths.key(it.path) }, { it.id }))) {
                val stem = SyncPaths.join(SyncPaths.parent(s.path), DocumentKind.stripSuffix(SyncPaths.name(s.path)))
                val said = when (rank(s)) {
                    0 -> stem
                    1 -> "$stem (note)"
                    else -> "$stem (canvas)"
                }
                val at = "$stem$PDF".takeIf { SyncPaths.key(it) !in used } ?: numbered(said, used)
                used += SyncPaths.key(at)
                out[s.id] = at
            }
            return out
        }

        private fun numbered(stem: String, used: Set<String>): String {
            var n = 1
            while (true) {
                val at = if (n == 1) "$stem$PDF" else "$stem $n$PDF"
                if (SyncPaths.key(at) !in used) return at
                n++
            }
        }
    }
}
