package com.xnotes.platform

import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Before
import org.junit.Test
import java.io.File
import java.io.IOException
import java.security.MessageDigest

/** Updates from a stand-in for a GitHub releases page, which redirects each download as GitHub does. */
class AppUpdateTest {

    private val work = kotlin.io.path.createTempDirectory("update").toFile()
    private val to = File(work, "got/xnotes.apk")
    private val apk = ByteArray(300_000) { (it * 31).toByte() }
    private val files = HashMap<String, ByteArray>()
    private val github = MockWebServer()
    private val update by lazy { AppUpdate(github.url("/me/app/releases")) }

    @Before fun begin() {
        github.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.path!!
                if (path.startsWith("/kept/")) return MockResponse().setBody(Buffer().write(files.getValue(path.removePrefix("/kept/"))))
                val name = path.removePrefix("/me/app/releases/")
                if (name !in files) return MockResponse().setResponseCode(404)
                return MockResponse().setResponseCode(302).setHeader("Location", github.url("/kept/$name"))
            }
        }
        github.start()
    }

    @After fun clean() {
        github.shutdown()
        work.deleteRecursively()
    }

    private fun publish(bytes: ByteArray = apk) {
        files["latest/download/newest.properties"] = about().toByteArray()
        files["download/v0.9.14-dav2/xnotes-dav-0.9.14-dav2.apk"] = bytes
    }

    private fun about(sha: String = sha(apk), version: String = "0.9.14-dav2", size: Int = apk.size, code: String = "76") =
        "code=$code\nversion=$version\nsha256=$sha\nsize=$size\nnotes=Faster: 100% of notes = synced\n"

    private fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    @Test fun `a release is found and comes whole`() {
        publish()
        val r = update.newest()!!
        assertEquals(76L, r.code)
        assertEquals("Faster: 100% of notes = synced", r.notes)
        var last = 0L
        update.download(r, to) { last = it }
        assertArrayEquals(apk, to.readBytes())
        assertEquals(apk.size.toLong(), last)
    }

    @Test fun `nothing published is no update`() = assertNull(update.newest())

    @Test fun `a refusal is not taken for no update`() {
        github.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest) = MockResponse().setResponseCode(503)
        }
        assertThrows(AppUpdate.Refused::class.java) { update.newest() }
    }

    @Test fun `a damaged download is refused and removed`() {
        publish(apk.copyOf().also { it[1000] = 0x55 })
        assertThrows(IOException::class.java) { update.download(update.newest()!!, to) {} }
        assertFalse(to.exists())
    }

    @Test fun `a download larger than its release is refused and removed`() {
        publish()
        assertThrows(IOException::class.java) { update.download(AppUpdate.read(about(size = 1000)), to) {} }
        assertFalse(to.exists())
    }

    @Test fun `a release without its APK is refused`() {
        assertThrows(IOException::class.java) { update.download(AppUpdate.read(about()), to) {} }
        assertFalse(to.exists())
    }

    @Test fun `an unreadable or unsafe release is refused`() {
        for (bad in listOf("", "<html></html>", about(sha = "abc"), about(version = "../other/app"), about(version = ""), about(code = "-1"), about(size = 0))) {
            assertThrows(bad, IOException::class.java) { AppUpdate.read(bad) }
        }
    }
}
