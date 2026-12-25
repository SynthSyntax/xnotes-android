package com.xnotes.platform.sync

import com.xnotes.core.sync.RemoteItem
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException

/** The readable copies over a real WebDAV server; skipped without one, as [WebDavCloudTest] is. */
class PdfCopiesTest {

    private val work = kotlin.io.path.createTempDirectory("copies").toFile()
    private val url = System.getenv("XNOTES_DAV_URL").orEmpty()
    private val space = "copies-${System.nanoTime()}"
    private fun client(at: String) = WebDavClient("$url/$at".toHttpUrl(), System.getenv("XNOTES_DAV_USER").orEmpty(), System.getenv("XNOTES_DAV_PASSWORD").orEmpty())
    private val dav by lazy { client("$space/") }

    /** A device: what it drew, in order, and what it holds. */
    private inner class Device {
        val copies = PdfCopies(dav, File(work, "w${System.nanoTime()}"))
        val drew = ArrayList<String>()
        var holds: (String) -> Boolean = { true }
        var answer = CopyDrawer.Drawn.DONE
        var stop: () -> Boolean = { false }

        fun bring(vararg items: RemoteItem) {
            drew.clear()
            copies.bring(items.toList(), holds, { s, to ->
                drew += s.path
                if (!holds(s.path)) CopyDrawer.Drawn.NOT_HERE else answer.also { if (it == CopyDrawer.Drawn.DONE) to.writeText("drawn ${s.id} ${s.md5}") }
            }, stop)
        }
    }

    private val one = Device()

    @Before fun begin() {
        assumeTrue(url.isNotEmpty())
        client("").makeFolder(space)
        dav.makeFolder("xnotes")
    }

    @After fun clean() {
        if (url.isNotEmpty()) runCatching { client("").run { delete(space, lock(space, true), true) } }
        work.deleteRecursively()
    }

    private fun item(id: String, path: String, md5: String = "a") = RemoteItem(id, path, false, md5, "rev", 5)
    private fun put(path: String, text: String) = dav.put(path, File.createTempFile("text", "", work).apply { writeText(text) }, "application/pdf", null, {}, { false })
    private fun text(path: String) = ByteArrayOutputStream().also { dav.get("xnotes-pdf/$path", it) }.toString("UTF-8")

    /** A real PDF among the notes, as the listing gives it. */
    private fun pdf(id: String, path: String, text: String): RemoteItem {
        put("xnotes/$path", text)
        return RemoteItem(id, path, false, "md5of${text.length}", dav.find("xnotes/$path")!!.first().etag, text.length.toLong())
    }

    private fun all(at: String = "xnotes-pdf"): List<String> = dav.find(at, children = true).orEmpty().filter { it.path != at }
        .flatMap { if (it.folder) listOf(it.path.removePrefix("xnotes-pdf/") + "/") + all(it.path) else listOf(it.path.removePrefix("xnotes-pdf/")) }.sorted()

    @Test fun `notes canvases and pdfs all get a copy in their folders`() {
        one.bring(item("1", "Trip.xnote"), item("2", "Maths/Week 1/Übung + 50%.xcanvas"), pdf("3", "Paper.pdf", "%PDF paper"), RemoteItem("d", "Maths", true), item("4", ".xnote/pins.json"))
        assertEquals(listOf("Maths/", "Maths/Week 1/", "Maths/Week 1/Übung + 50%.pdf", "Paper.pdf", "Trip.pdf"), all())
        assertEquals("drawn 1 a", text("Trip.pdf"))
        assertEquals("%PDF paper", text("Paper.pdf"))
        assertEquals(listOf("Maths/Week 1/Übung + 50%.xcanvas", "Trip.xnote"), one.drew)
    }

    @Test fun `only what changed is made again`() {
        one.bring(item("1", "A.xnote"), item("2", "B.xnote"))
        one.bring(item("1", "A.xnote"), item("2", "B.xnote", "b"))
        assertEquals(listOf("B.xnote"), one.drew)
        assertEquals("drawn 2 b", text("B.pdf"))
        val other = Device()
        other.bring(item("1", "A.xnote"), item("2", "B.xnote", "b"))
        assertEquals(emptyList<String>(), other.drew)
    }

    @Test fun `a rename moves the copy and a delete removes it with its folder`() {
        one.bring(item("1", "Old/A.xnote"), item("2", "B.xnote"))
        one.bring(item("1", "New/C.xnote"), item("2", "B.xnote"))
        assertEquals(emptyList<String>(), one.drew)
        assertEquals(listOf("B.pdf", "New/", "New/C.pdf"), all())
        one.bring(item("2", "B.xnote"))
        assertEquals(listOf("B.pdf"), all())
    }

    @Test fun `two notes that swap names keep their own copies`() {
        one.bring(item("1", "A.xnote"), item("2", "B.xnote"))
        one.bring(item("1", "B.xnote"), item("2", "A.xnote"))
        assertEquals("drawn 1 a", text("B.pdf"))
        assertEquals("drawn 2 a", text("A.pdf"))
    }

    @Test fun `documents sharing a name say what they are`() {
        one.bring(item("1", "A.xnote"), item("2", "A.xcanvas"), pdf("3", "A.pdf", "%PDF a"))
        assertEquals(listOf("A (canvas).pdf", "A (note).pdf", "A.pdf"), all())
        assertEquals("%PDF a", text("A.pdf"))
    }

    @Test fun `files of others are left alone`() {
        dav.makeFolder("xnotes-pdf")
        dav.makeFolder("xnotes-pdf/Mine")
        put("xnotes-pdf/A.pdf", "somebody's")
        put("xnotes-pdf/Mine/list.txt", "somebody's")
        one.bring(item("1", "A.xnote"), item("2", "Mine/B.xnote"))
        assertEquals("somebody's", text("A.pdf"))
        assertEquals("drawn 1 a", text("A (note).pdf"))
        one.bring()
        assertEquals(listOf("A.pdf", "Mine/", "Mine/list.txt"), all())
    }

    @Test fun `a copy somebody wrote on is set aside`() {
        one.bring(item("1", "A.xnote"))
        put("xnotes-pdf/A.pdf", "drawn 1 a and my remarks")
        one.bring(item("1", "A.xnote", "b"))
        assertEquals("drawn 1 b", text("A.pdf"))
        assertEquals("drawn 1 a and my remarks", text("A (edited).pdf"))
        one.bring()
        assertEquals(listOf("A (edited).pdf"), all())
    }

    @Test fun `a device without the note leaves it to one that has it`() {
        one.holds = { it != "A.xnote" }
        one.bring(item("1", "A.xnote"), item("2", "B.xnote"))
        assertEquals(listOf("B.pdf"), all())
        one.holds = { true }
        one.bring(item("1", "A.xnote"), item("2", "B.xnote"))
        assertEquals(listOf("A.pdf", "B.pdf"), all())
    }

    @Test fun `a note that will not draw is given up on and stops no other`() {
        one.answer = CopyDrawer.Drawn.FAILED
        repeat(5) { one.bring(item("1", "A.xnote"), pdf("3", "Z.pdf", "%PDF z")) }
        assertEquals(emptyList<String>(), one.drew)
        assertEquals(listOf("Z.pdf"), all())
    }

    @Test fun `stopping leaves the rest for the next time`() {
        one.stop = { one.drew.isNotEmpty() }
        one.bring(item("1", "A.xnote"), item("2", "B.xnote"))
        assertEquals(listOf("A.pdf"), all())
        one.stop = { false }
        one.bring(item("1", "A.xnote"), item("2", "B.xnote"))
        assertEquals(listOf("B.xnote"), one.drew)
        assertEquals(listOf("A.pdf", "B.pdf"), all())
    }

    @Test fun `a server out of reach cuts it short`() {
        val lost = PdfCopies(WebDavClient("http://127.0.0.1:1/".toHttpUrl(), "", ""), work)
        assertThrows(IOException::class.java) { lost.bring(listOf(item("1", "A.xnote")), { true }, { _, _ -> CopyDrawer.Drawn.DONE }, { false }) }
    }
}
