package org.randomcoder.udroid.ui

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.webkit.MimeTypeMap
import java.io.File
import java.io.FileNotFoundException

class WaylandClipboardProvider : ContentProvider() {
    override fun onCreate(): Boolean = true

    override fun getType(uri: Uri): String = mimeForName(uri.lastPathSegment.orEmpty())

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        require(mode == "r") { "Wayland clipboard provider is read-only" }
        val context = requireNotNull(context)
        val name = uri.lastPathSegment.orEmpty()
        require(name.isNotEmpty() && !name.contains('/') && !name.contains("..")) {
            "Invalid clipboard file name"
        }
        val file = File(File(context.cacheDir, DIRECTORY), name)
        if (!file.isFile) throw FileNotFoundException(file.absolutePath)
        return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor? = null

    override fun insert(uri: Uri, values: ContentValues?): Uri? = null

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0

    override fun update(
        uri: Uri,
        values: ContentValues?,
        selection: String?,
        selectionArgs: Array<out String>?,
    ): Int = 0

    companion object {
        const val DIRECTORY = "wayland-clipboard"

        fun authority(context: android.content.Context): String =
            context.packageName + ".waylandclipboard"

        fun uriFor(context: android.content.Context, fileName: String): Uri =
            Uri.parse("content://${authority(context)}/$fileName")

        fun mimeForName(name: String): String {
            val extension = name.substringAfterLast('.', "").lowercase()
            val known =
                when (extension) {
                    "png" -> "image/png"
                    "jpg", "jpeg" -> "image/jpeg"
                    "webp" -> "image/webp"
                    "gif" -> "image/gif"
                    "bmp" -> "image/bmp"
                    "svg" -> "image/svg+xml"
                    "txt", "log" -> "text/plain"
                    "md", "markdown" -> "text/markdown"
                    "html", "htm" -> "text/html"
                    "css" -> "text/css"
                    "json" -> "application/json"
                    "pdf" -> "application/pdf"
                    "zip" -> "application/zip"
                    "epub" -> "application/epub+zip"
                    else -> null
                }
            if (known != null) return known
            return MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension)
                ?: "application/octet-stream"
        }

        fun extensionForMime(mime: String?): String =
            when (mime?.lowercase()) {
                "image/png" -> "png"
                "image/jpeg", "image/jpg" -> "jpg"
                "image/webp" -> "webp"
                "image/gif" -> "gif"
                "image/bmp" -> "bmp"
                "image/svg+xml" -> "svg"
                else -> "bin"
            }
    }
}
