package com.xnotes.platform.sync

import com.xnotes.core.sync.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * Whole passes between two devices over a real WebDAV server, in a folder of each test's own. They run when
 * XNOTES_DAV_URL names one (with XNOTES_DAV_USER and XNOTES_DAV_PASSWORD), and are skipped without it.
 */
class WebDavCloudTest {

    private val work = kotlin.io.path.createTempDirectory("dav").toFile()
    private val url = System.getenv("XNOTES_DAV_URL").orEmpty()
    private val user = System.getenv("XNOTES_DAV_USER").orEmpty()
    private val password = System.getenv("XNOTES_DAV_PASSWORD").orEmpty()
    private val space = "test-${System.nanoTime()}"

    /** The server as something other than xnotes uses it, such as a file manager. */
    private val other by lazy { WebDavClient("$url/$space/".toHttpUrl(), user, password) }

    @Before fun begin() {
        assumeTrue(url.isNotEmpty())
        WebDavClient("$url/".toHttpUrl(), user, password).makeFolder(space)
    }

    @After fun clean() {
        if (url.isNotEmpty()) runCatching { WebDavClient("$url/".toHttpUrl(), user, password).run { delete(space, lock(space, true), true) } }
        work.deleteRecursively()
    }

    private fun put(path: String, text: String) = other.put(path, file(text), "application/octet-stream", null, {}, { false })
    private fun file(text: String) = File.createTempFile("text", "", work).apply { writeText(text) }
    private fun text(path: String) = ByteArrayOutputStream().also { other.get("xnotes/$path", it) }.toString("UTF-8")
    private fun there(path: String) = other.find("xnotes/$path") != null

    /** A device's folder, on this computer's disk. */
    private inner class DiskFolder(val top: File) : Folder {
        val trash = ArrayList<Pair<String, String>>()
        private fun at(path: String) = File(top, path)
        private fun item(f: File) = LocalItem(f.relativeTo(top).path, f.isDirectory, if (f.isDirectory) 0 else f.length(), f.lastModified())
        override fun scan() = top.walk().filter { it != top }.map(::item).toList().let { Folder.Scan(it, empty = it.isEmpty()) }
        override fun md5(path: String) = at(path).takeIf { it.exists() }?.let(Syncer::md5)
        override fun stamp(path: String) = at(path).takeIf { it.isFile }?.let(::item)
        override fun snapshot(path: String, to: File): Folder.Snap? {
            val f = at(path).takeIf { it.isFile } ?: return null
            f.copyTo(to, overwrite = true)
            return Folder.Snap(Syncer.md5(to), to.length(), f.lastModified())
        }
        override fun readText(path: String) = at(path).takeIf { it.isFile }?.readText()
        override fun create(path: String, from: File): Boolean {
            if (at(path).exists()) return false
            at(path).parentFile!!.mkdirs()
            from.copyTo(at(path))
            return true
        }
        override fun overwrite(path: String, from: File) = at(path).exists().also { if (it) from.copyTo(at(path), overwrite = true) }
        override fun move(from: String, to: String): Boolean {
            if (at(to).exists()) return false
            at(to).parentFile!!.mkdirs()
            return at(from).renameTo(at(to))
        }
        override fun delete(path: String) = at(path).delete()
        override fun removeIfEmpty(path: String) = at(path).walk().none { it.isFile } && at(path).deleteRecursively()
        override fun trash(path: String): Boolean {
            if (!at(path).exists()) return false
            for (f in at(path).walk().filter { it.isFile }) trash += f.relativeTo(top).path to f.readText()
            return at(path).deleteRecursively()
        }
        override fun keepInTrash(file: File, path: String) = trash.add(path to file.readText())
        override fun cover(path: String, modified: Long): ByteArray? = null
    }

    private class MemoryRecords : RecordStore {
        val map = LinkedHashMap<String, SyncRecord>()
        override fun all() = map.values.toList()
        override fun get(path: String) = map[SyncPaths.key(path)]
        override fun put(r: SyncRecord) { map[SyncPaths.key(r.path)] = r }
        override fun remove(path: String) { map.remove(SyncPaths.key(path)) }
        override fun removeWithin(path: String) { map.keys.removeAll { SyncPaths.within(it, SyncPaths.key(path)) } }
        override fun save() {}
    }

    private inner class Device(val name: String) {
        val folder = DiskFolder(File(work, name).apply { mkdirs() })
        val records = MemoryRecords()
        var appFolder: String? = null
        val cloud = WebDavCloud(WebDavClient("$url/$space".toHttpUrl(), user, password), { appFolder }, { appFolder = it })
        var beforeUpload: (() -> Unit)? = null
        private val events = object : SyncEvents {
            override fun progress(path: String, up: Boolean, done: Long, total: Long) {
                if (up && done == 0L) beforeUpload?.let { beforeUpload = null; it() }
            }
        }
        val syncer = Syncer(cloud, folder, records, File(work, "$name-tmp"), name, events)

        fun sync(joining: Boolean = false): Outcome {
            if (cloud.ensureAppFolder(false)) { records.map.clear(); syncer.forget() }
            syncer.refresh(false)
            return syncer.pass(Direction.SYNC, Holds(), Options(fetchAll = true, joining = joining, trustEmpty = true))
        }
        private var clock = 1_700_000_000_000L
        fun write(path: String, text: String) {
            clock += 5_000L
            File(folder.top, path).apply { parentFile!!.mkdirs(); writeText(text); setLastModified(clock) }
        }
        fun read(path: String) = folder.readText(path)
        fun level() = assertTrue(name, sync().status.steps.isEmpty())
    }

    private val a by lazy { Device("Tablet") }
    private val b by lazy { Device("Phone") }

    private fun synced(path: String, text: String = "1") {
        a.write(path, text); a.sync(); b.sync()
        assertEquals(text, b.read(path))
    }

    @Test fun aNoteGoesAcrossAndBothAreLevel() {
        synced("a.xnote")
        a.level(); b.level()
        assertEquals("1", text("a.xnote"))
    }

    @Test fun namesOfEveryKindGoAcross() {
        val names = listOf("Lecture 1+2 & 50% #3?.xnote", "Übung/é ü 日本.pdf", "it's [a] (b);c=d,e@f!.xnote", "deep/er/est/100%25.xnote")
        for (n in names) a.write(n, n)
        a.sync(); b.sync()
        for (n in names) assertEquals(n, b.read(n))
        a.level(); b.level()
    }

    @Test fun editsGoBothWaysOneRightAfterAnother() {
        synced("a.xnote")
        for (i in 1..3) {
            a.write("a.xnote", "a$i"); a.sync(); b.sync()
            assertEquals("a$i", b.read("a.xnote"))
            b.write("a.xnote", "b$i"); b.sync(); a.sync()
            assertEquals("b$i", a.read("a.xnote"))
        }
        a.level(); b.level()
    }

    @Test fun aRenameIsAMoveAndKeepsItsId() {
        synced("a.xnote")
        val id = a.records["a.xnote"]!!.id
        assertTrue(a.folder.move("a.xnote", "Maths/é b.xnote"))
        assertTrue(a.sync().status.steps.isEmpty())
        assertEquals(id, a.records["Maths/é b.xnote"]!!.id)
        b.sync()
        assertEquals("1", b.read("Maths/é b.xnote"))
        assertNull(b.read("a.xnote"))
        assertTrue(b.folder.trash.isEmpty())
        b.level()
    }

    @Test fun aDeleteGoesToTrashThereAndItsFolderGoes() {
        synced("Maths/a.xnote")
        a.folder.trash("Maths"); a.sync()
        assertFalse(there("Maths"))
        b.sync()
        assertNull(b.read("Maths/a.xnote"))
        assertEquals(listOf("Maths/a.xnote" to "1"), b.folder.trash)
    }

    @Test fun aFolderHoldingAnotherProgramsFileStays() {
        synced("Maths/a.xnote")
        put("xnotes/Maths/readme.txt", "keep me")
        a.folder.trash("Maths"); a.sync()
        assertEquals("keep me", text("Maths/readme.txt"))
    }

    @Test fun editsOnBothSidesAskAndLoseNeither() {
        synced("a.xnote")
        a.write("a.xnote", "mine"); b.write("a.xnote", "theirs")
        b.sync(); a.sync()
        assertEquals(Question.CONFLICT, a.records["a.xnote"]?.question)
        assertEquals("theirs", text("a.xnote"))
        assertEquals("mine", a.read("a.xnote"))
        assertTrue(a.syncer.answer("a.xnote", Answer.BOTH))
        a.sync(); b.sync()
        assertEquals("mine", b.read("a.xnote"))
        assertEquals("theirs", b.read("a (Phone).xnote"))
    }

    @Test fun mineAndTheirsEachWin() {
        for (answer in listOf(Answer.MINE, Answer.THEIRS)) {
            val n = "$answer.xnote"
            synced(n)
            a.write(n, "mine"); b.write(n, "theirs"); b.sync(); a.sync()
            assertTrue(a.syncer.answer(n, answer))
            a.sync(); b.sync()
            assertEquals(if (answer == Answer.MINE) "mine" else "theirs", b.read(n))
            assertEquals(b.read(n), a.read(n))
        }
    }

    /** The race a WebDAV server alone would lose: the other device's edit lands after ours was checked, before it is sent. */
    @Test fun anEditThatLandsMidwayIsNotOverwritten() {
        synced("a.xnote")
        a.write("a.xnote", "mine"); b.write("a.xnote", "theirs")
        a.beforeUpload = { b.sync() }
        a.sync()
        assertEquals("theirs", text("a.xnote"))
        a.sync()
        assertEquals(Question.CONFLICT, a.records["a.xnote"]?.question)
        assertEquals("mine", a.read("a.xnote"))
    }

    @Test fun twoNewNotesAtOnePathBothLive() {
        b.sync()
        a.write("n.xnote", "A"); b.write("n.xnote", "B")
        a.beforeUpload = { b.sync() }
        a.sync(); a.sync(); b.sync(); a.sync()
        assertEquals(setOf("A", "B"), setOf(a.read("n.xnote"), a.read("n_1.xnote")))
        assertEquals(setOf("A", "B"), setOf(b.read("n.xnote"), b.read("n_1.xnote")))
    }

    @Test fun aDeleteDoesNotTakeAnEditWithIt() {
        synced("a.xnote")
        a.syncer.refresh(true)
        b.write("a.xnote", "new"); b.sync()
        assertThrows(CloudException::class.java) { a.cloud.delete(a.records["a.xnote"]!!.id) }
        assertEquals("new", text("a.xnote"))
    }

    @Test fun filesOtherProgramsPutThereComeIn() {
        a.sync()
        put("xnotes/added.pdf", "from the laptop")
        a.sync(); b.sync()
        assertEquals("from the laptop", a.read("added.pdf"))
        put("xnotes/added.pdf", "changed there")
        a.sync(); b.sync()
        assertEquals("changed there", a.read("added.pdf"))
        assertEquals("changed there", b.read("added.pdf"))
        a.level(); b.level()
    }

    @Test fun aNoteBeingSentByAnotherDeviceWaits() {
        synced("a.xnote")
        val token = other.lock("xnotes/a.xnote")
        a.write("a.xnote", "2")
        a.sync()
        assertEquals("1", text("a.xnote"))
        other.unlock("xnotes/a.xnote", token)
        a.sync()
        assertEquals("2", text("a.xnote"))
    }

    /** The server's folder gone or swapped is not every note deleted. */
    @Test fun aLostServerFolderIsFilledAgain() {
        synced("a.xnote")
        other.delete("xnotes", other.lock("xnotes", true), true)
        a.sync()
        assertEquals("1", a.read("a.xnote"))
        assertTrue(a.folder.trash.isEmpty())
        assertEquals("1", text("a.xnote"))
        b.sync()
        assertEquals("1", b.read("a.xnote"))
        assertTrue(b.folder.trash.isEmpty())
    }

    @Test fun aLargeNoteGoesAcrossWhole() {
        val big = "x0123456789abcdef".repeat(1_500_000)
        a.write("big.pdf", big); a.sync(); b.sync()
        assertTrue(big == b.read("big.pdf"))
    }

    @Test fun nothingOutsideItsFolderIsTouched() {
        put("zotero.zip", "keep")
        synced("a.xnote")
        a.folder.trash("a.xnote"); a.sync()
        assertEquals("keep", ByteArrayOutputStream().also { other.get("zotero.zip", it) }.toString("UTF-8"))
    }

    @Test fun aWrongPasswordIsToldApart() {
        val c = WebDavCloud(WebDavClient("$url/$space".toHttpUrl(), user, "wrong"), { null }, {})
        assertEquals(CloudException.Kind.SIGNED_OUT, assertThrows(CloudException::class.java) { c.ensureAppFolder(true) }.kind)
        a.cloud.ensureAppFolder(true)
        a.cloud.checkLocks()
    }

    @Test fun signingOutStopsWhatStillRuns() {
        a.sync()
        a.cloud.close()
        assertEquals(CloudException.Kind.SIGNED_OUT, assertThrows(CloudException::class.java) { a.cloud.list() }.kind)
    }
}
