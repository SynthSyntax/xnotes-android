package com.xnotes.platform

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.io.StringReader
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.Properties
import java.util.concurrent.TimeUnit

/**
 * New versions of this build, as `tools/release.sh` publishes them on its GitHub [releases] page: each holds an APK and
 * a small file saying which version it is. Nothing of the user's is sent, and no account is needed.
 *
 * What is downloaded is only offered to Android, which itself refuses an APK not signed with the key of the app installed.
 */
internal class AppUpdate(private val releases: HttpUrl = PAGE.toHttpUrl()) {

    private val http = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        // GitHub answers a download with a redirect to where the file is kept; never one from https to plain http.
        .followSslRedirects(false)
        .build()

    class Release(val code: Long, val version: String, val sha256: String, val size: Long, val notes: String) {
        val file: String get() = "xnotes-dav-$version.apk"
    }

    /** The newest version published, or null when there is none yet. */
    fun newest(): Release? {
        val out = Capped(MAX_ABOUT)
        if (!get("latest/download/$NEWEST", out) {}) return null
        return read(out.text())
    }

    /** Downloads [release] into [to], and leaves nothing there unless it came whole. */
    fun download(release: Release, to: File, progress: (Long) -> Unit) {
        to.parentFile?.mkdirs()
        val digest = MessageDigest.getInstance("SHA-256")
        var whole = false
        try {
            DigestOutputStream(to.outputStream().buffered(), digest).use { out ->
                val found = get("download/v${release.version}/${release.file}", out) { got ->
                    if (got > release.size) throw IOException("the download is larger than the release")
                    progress(got)
                }
                if (!found) throw IOException("the release has no APK")
            }
            val sum = digest.digest().joinToString("") { "%02x".format(it) }
            if (sum != release.sha256) throw IOException("the download does not match the release")
            whole = true
        } finally {
            if (!whole) to.delete()
        }
    }

    /** Reads the file at [path] into [out], telling [progress] the bytes so far; false when there is none. */
    private fun get(path: String, out: OutputStream, progress: (Long) -> Unit): Boolean {
        val request = Request.Builder().url(releases.newBuilder().addPathSegments(path).build()).build()
        return http.newCall(request).execute().use { r ->
            if (r.code == 404) return@use false
            if (r.code != 200) throw Refused(r.code)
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
            true
        }
    }

    /** GitHub answered, but not with the file. */
    class Refused(code: Int) : IOException("HTTP $code")

    /** Takes at most [max] bytes, as the file read into it is only ever small. */
    private class Capped(private val max: Int) : OutputStream() {
        private val held = ByteArrayOutputStream()
        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
        override fun write(b: ByteArray, off: Int, len: Int) {
            if (held.size() + len > max) throw IOException("$NEWEST is too large")
            held.write(b, off, len)
        }
        fun text(): String = held.toString("UTF-8")
    }

    companion object {
        private const val PAGE = "https://github.com/SynthSyntax/xnotes-android/releases"
        const val NEWEST = "newest.properties"
        private const val MAX_ABOUT = 16 * 1024

        /** A version is part of a file name, so it may hold nothing that leads elsewhere. */
        private val VERSION = Regex("[0-9]+(\\.[0-9]+)*(-[A-Za-z0-9]+)*")
        private val SHA256 = Regex("[0-9a-f]{64}")

        fun read(text: String): Release {
            val p = runCatching { Properties().apply { load(StringReader(text)) } }.getOrElse { throw IOException("$NEWEST cannot be read", it) }
            fun value(name: String) = p.getProperty(name)?.trim().orEmpty()
            return Release(
                code = value("code").toLongOrNull()?.takeIf { it > 0 } ?: throw IOException("$NEWEST has no build number"),
                version = value("version").takeIf(VERSION::matches) ?: throw IOException("$NEWEST has no version"),
                sha256 = value("sha256").lowercase().takeIf(SHA256::matches) ?: throw IOException("$NEWEST has no checksum"),
                size = value("size").toLongOrNull()?.takeIf { it > 0 } ?: throw IOException("$NEWEST has no size"),
                notes = value("notes"),
            )
        }
    }
}
