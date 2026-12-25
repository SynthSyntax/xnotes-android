package com.xnotes.platform.sync

import com.xnotes.core.sync.Cloud
import com.xnotes.core.sync.RemoteItem

/** A [Cloud] as [SyncEngine] sets one up and asks more of it than a pass does: Google Drive, or a WebDAV server. */
internal interface CloudService : Cloud {

    /**
     * Finds the app's folder, or makes it; [check] asks that the one known is still there. True when
     * it is not the one the records were made against, so they say nothing about it.
     */
    fun ensureAppFolder(check: Boolean): Boolean

    /** The cover kept for the file [id], as image bytes, or null when none is. */
    fun cover(id: String): ByteArray?

    /** The storage used and its limit in bytes, or null when the cloud does not say. */
    fun space(): Pair<Long, Long>?

    /** Brings the readable copies kept beside the notes level with [items], where the cloud has any; see [PdfCopies.bring]. */
    fun copies(items: List<RemoteItem>, here: (String) -> Boolean, drawer: CopyDrawer, stop: () -> Boolean) = Unit

    /** Forgets what the cloud held, as after signing out. */
    fun forget()

    /** Signed out: whatever is still running against it stops at its next request. */
    fun close()
}
