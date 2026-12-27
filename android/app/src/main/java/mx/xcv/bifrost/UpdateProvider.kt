package mx.xcv.bifrost

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import java.io.File
import java.io.FileNotFoundException

/**
 * Serves downloaded update APKs from the app's cache to the system
 * installer. A hand-rolled provider keeps the app free of the
 * AndroidX dependency for this one job. Only files directly inside
 * cacheDir/updates are served, read-only, and the provider is not
 * exported; the installer gets a per-URI read grant from the intent.
 */
class UpdateProvider : ContentProvider() {

    companion object {
        const val AUTHORITY = "mx.xcv.bifrost.updates"
    }

    private fun fileFor(uri: Uri): File {
        val ctx = context ?: throw FileNotFoundException("no context")
        val dir = File(ctx.cacheDir, "updates")
        val name = uri.lastPathSegment ?: throw FileNotFoundException("no name")
        val file = File(dir, name)
        // Only direct children of the updates directory are served.
        if (file.canonicalFile.parentFile?.canonicalPath !=
            dir.canonicalPath
        ) {
            throw FileNotFoundException("outside updates dir")
        }
        if (!file.isFile) throw FileNotFoundException("not a file")
        return file
    }

    override fun onCreate(): Boolean = true

    override fun getType(uri: Uri): String =
        "application/vnd.android.package-archive"

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        if (mode != "r" || uri.authority != AUTHORITY || uri.pathSegments.size != 1) {
            throw FileNotFoundException("invalid update URI or mode")
        }
        return ParcelFileDescriptor.open(
            fileFor(uri), ParcelFileDescriptor.MODE_READ_ONLY
        )
    }

    override fun query(
        uri: Uri, projection: Array<out String>?, selection: String?,
        selectionArgs: Array<out String>?, sortOrder: String?
    ): Cursor? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(
        uri: Uri, selection: String?, selectionArgs: Array<out String>?
    ): Int = 0

    override fun update(
        uri: Uri, values: ContentValues?, selection: String?,
        selectionArgs: Array<out String>?
    ): Int = 0
}
