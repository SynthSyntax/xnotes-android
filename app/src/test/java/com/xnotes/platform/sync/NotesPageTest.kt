package com.xnotes.platform.sync

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File

/** The page over a real WebDAV server; skipped without one, as [WebDavCloudTest] is. */
class NotesPageTest {

    private val work = kotlin.io.path.createTempDirectory("page").toFile()
    private val url = System.getenv("XNOTES_DAV_URL").orEmpty()
    private val space = "page-${System.nanoTime()}"
    private fun client(at: String) = WebDavClient("$url/$at".toHttpUrl(), System.getenv("XNOTES_DAV_USER").orEmpty(), System.getenv("XNOTES_DAV_PASSWORD").orEmpty())
    private val dav by lazy { client("$space/") }
    private var opened = 0

    private fun page(version: Long, text: String) = NotesPage(dav, work) {
        if (it == NotesPage.VERSION) "$version\n".byteInputStream() else "$text $it".byteInputStream().also { opened++ }
    }
    private fun text(name: String) = ByteArrayOutputStream().also { dav.get("xnotes-view/$name", it) }.toString("UTF-8")

    @Before fun begin() {
        assumeTrue(url.isNotEmpty())
        client("").makeFolder(space)
    }

    @After fun clean() {
        if (url.isNotEmpty()) runCatching { client("").run { delete(space, lock(space, true), true) } }
        work.deleteRecursively()
    }

    @Test fun `the page is put there whole and once`() {
        val one = page(1, "first")
        one.bring()
        for (name in NotesPage.FILES) assertEquals("first $name", text(name))
        opened = 0
        one.bring()
        page(1, "first").bring()
        assertEquals("nothing is read or sent again", 0, opened)
    }

    @Test fun `a newer page replaces it and an older one does not`() {
        page(2, "second").bring()
        page(1, "first").bring()
        assertEquals("second index.html", text("index.html"))
        page(3, "third").bring()
        assertEquals("third index.html", text("index.html"))
        assertEquals("third pdf.js", text("pdf.js"))
    }

    @Test fun `a page somebody else put there is left alone`() {
        dav.makeFolder("xnotes-view")
        dav.put("xnotes-view/index.html", File(work, "own").apply { writeText("mine") }, "text/html", null, {}, { false })
        page(9, "ours").bring()
        assertEquals("mine", text("index.html"))
    }

    @Test fun `the folders beside it can still be listed`() {
        dav.makeFolder(PdfCopies.ROOT)
        page(1, "first").bring()
        assertNotNull(dav.find(PdfCopies.ROOT, children = true))
    }

    @Test fun `every file is shipped with the app`() {
        // Builds up to 78 marked the page with the app's build number, which any version must be above.
        assertTrue(File("src/main/assets/${NotesPage.ASSETS}/${NotesPage.VERSION}").readText().trim().toLong() > 2026_00_00_00L)
        for (name in NotesPage.FILES) assertTrue(name, File("src/main/assets/${NotesPage.ASSETS}/$name").length() > 0)
    }
}
