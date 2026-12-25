package com.xnotes.platform.sync

import java.io.File
import java.io.InputStream
import java.security.MessageDigest

/**
 * The web page that shows the PDF copies with their folders and previews, kept on the server for any browser.
 *
 * It has a folder of its own beside the copies: a web server answers for a folder holding an index.html with that page,
 * and Apache then refuses to list the folder, which [PdfCopies] and the page itself both need of theirs.
 *
 * The page has a version of its own, as `tools/page.py` also publishes it between releases of the app. It is kept in a
 * property, so a page already there is only replaced by a newer one. One without the property is somebody else's and is
 * left alone.
 */
internal class NotesPage(
    private val dav: WebDavClient,
    private val work: File,
    /** Opens one of [FILES], or [VERSION], as shipped with the app. */
    private val open: (String) -> InputStream,
) {
    private var done = false

    /** Puts the page on the server unless one as new is there. */
    fun bring() {
        if (done) return
        val version = open(VERSION).use { it.reader().readText().trim().toLong() }
        val there = dav.find(INDEX)?.firstOrNull()
        if (there != null) {
            val said = there.props[WebDavClient.OF]?.split(' ')?.takeIf { it.size == 3 && it[0] == MARK }
            if (said == null || (said[1].toLongOrNull() ?: 0L) >= version) {
                done = true
                return
            }
        }
        dav.makeFolder(ROOT)
        // The page goes last and whole, so it is never there without what it loads.
        for (name in FILES) if (name != PAGE) put(name, "$ROOT/$name")
        put(PAGE, PART)
        dav.mark(PART, mapOf(WebDavClient.OF to "$MARK $version ${sum()}"), null)
        dav.move(PART, INDEX, over = true)
        done = true
    }

    private fun put(name: String, to: String) {
        val file = File.createTempFile("page", ".tmp", work.apply { mkdirs() })
        try {
            open(name).use { from -> file.outputStream().use { from.copyTo(it) } }
            dav.put(to, file, "application/octet-stream", null, {}, { false })
        } finally {
            file.delete()
        }
    }

    /** What the shipped files hold, taken together. */
    private fun sum(): String {
        val digest = MessageDigest.getInstance("MD5")
        for (name in FILES) open(name).use { digest.update(it.readBytes()) }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    companion object {
        const val ROOT = "xnotes-view"
        private const val PAGE = "index.html"
        private const val INDEX = "$ROOT/$PAGE"
        private const val PART = "$ROOT/.xnotes-part-page"
        private const val MARK = "page"

        /** Where the files are among the app's assets. */
        const val ASSETS = "viewer"
        const val VERSION = "VERSION"
        val FILES = listOf(PAGE, "pdf.js", "pdf.worker.js", "openjpeg.wasm", "jbig2.wasm", "LICENSES.txt")
    }
}
