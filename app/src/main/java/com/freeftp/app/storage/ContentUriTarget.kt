package com.freeftp.app.storage

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.freeftp.core.transfer.LocalTarget
import java.io.InputStream
import java.io.OutputStream

/**
 * An upload source backed by a document the user picked.
 *
 * The bytes are streamed straight out of the content provider rather than copied into
 * the cache first. Copying was tolerable for one file at a time; for a bulk upload it
 * would mean duplicating the whole selection on disk before a single byte left the
 * device — select two gigabytes of photos and the upload fails for want of cache space,
 * having done nothing useful.
 *
 * The read grant from the picker lasts as long as the activity, which outlives the
 * queue: neither survives the process being killed, so there is nothing to persist.
 */
class ContentUriTarget(
    private val context: Context,
    private val uri: Uri,
    /** Resolved once at pick time, while the cursor is cheap to read. */
    override val name: String,
    private val knownSize: Long,
) : LocalTarget {

    override val identifier: String get() = uri.toString()

    override fun exists(): Boolean = knownSize >= 0

    override fun size(): Long = knownSize.coerceAtLeast(0)

    /** Never called: a picked document is only ever a source. */
    override fun openWrite(startAt: Long): OutputStream =
        throw UnsupportedOperationException("$name was picked for upload and cannot be written to")

    override fun openRead(): InputStream =
        context.contentResolver.openInputStream(uri)
            ?: error("Could not read $name")

    override fun toString(): String = "ContentUriTarget($name)"

    companion object {
        /**
         * Reads the display name and size the provider advertises. Both come from one
         * cursor, so a selection of many files costs one query each rather than two.
         */
        fun of(context: Context, uri: Uri): ContentUriTarget {
            var name: String? = null
            var size = -1L
            context.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        .takeIf { it >= 0 }
                        ?.let { name = cursor.getString(it) }
                    cursor.getColumnIndex(OpenableColumns.SIZE)
                        .takeIf { it >= 0 && !cursor.isNull(it) }
                        ?.let { size = cursor.getLong(it) }
                }
            }
            val resolved = name?.takeIf { it.isNotBlank() }
                ?: uri.lastPathSegment?.substringAfterLast('/')
                ?: "upload.bin"
            return ContentUriTarget(context, uri, resolved, size)
        }
    }
}
