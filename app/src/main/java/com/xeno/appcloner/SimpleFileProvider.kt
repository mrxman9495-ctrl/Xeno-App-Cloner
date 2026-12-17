package com.xeno.appcloner

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import java.io.File
import java.io.FileNotFoundException

class SimpleFileProvider : ContentProvider() {
    companion object {
        const val AUTHORITY = "com.xeno.appcloner.fileprovider"
        fun uriFor(file: File): Uri =
            Uri.parse("content://$AUTHORITY/" + Uri.encode(file.absolutePath))
    }

    private fun fileFrom(uri: Uri): File {
        val path = Uri.decode(uri.path ?: "").removePrefix("/")
        // path was encoded as a whole, so it is the absolute path without leading slash handling:
        val f = if (path.startsWith("/")) File(path) else File("/$path")
        val ctx = context ?: throw FileNotFoundException("no context")
        val allowed = listOfNotNull(ctx.cacheDir, ctx.filesDir, ctx.getExternalFilesDir(null))
            .map { it.canonicalPath }
        val canon = f.canonicalPath
        if (allowed.none { canon.startsWith(it) }) throw FileNotFoundException("not allowed")
        return f
    }

    override fun onCreate(): Boolean = true
    override fun getType(uri: Uri): String = "application/vnd.android.package-archive"
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        val f = fileFrom(uri)
        if (!f.exists()) throw FileNotFoundException(f.path)
        return ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)
    }
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?): Cursor {
        val f = try { fileFrom(uri) } catch (e: Exception) { null }
        val cursor = MatrixCursor(arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE))
        if (f != null) cursor.addRow(arrayOf(f.name, f.length()))
        return cursor
    }
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, args: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?): Int = 0
}
