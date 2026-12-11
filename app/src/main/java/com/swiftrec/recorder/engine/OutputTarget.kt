package com.swiftrec.recorder.engine

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import androidx.documentfile.provider.DocumentFile
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class OutputHandle(
    val uri: Uri,
    val pfd: ParcelFileDescriptor,
    val displayName: String,
    val isMediaStorePending: Boolean
)

object OutputTargetFactory {

    fun create(context: Context, customTreeUriString: String?): OutputHandle {
        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val fileName = "SwiftRec_$timestamp.mp4"

        if (!customTreeUriString.isNullOrBlank()) {
            val treeUri = Uri.parse(customTreeUriString)
            val dir = DocumentFile.fromTreeUri(context, treeUri)
            if (dir != null && dir.canWrite()) {
                val created = dir.createFile("video/mp4", fileName)
                if (created != null) {
                    val pfd = context.contentResolver.openFileDescriptor(created.uri, "rw")
                    if (pfd != null) {
                        return OutputHandle(
                            uri = created.uri,
                            pfd = pfd,
                            displayName = fileName,
                            isMediaStorePending = false
                        )
                    }
                }
            }
        }

        // Default fallback: Movies/SwiftRec via MediaStore (scoped storage compliant)
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "${Environment.DIRECTORY_MOVIES}/SwiftRec")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("Failed to create MediaStore video entry")

        val pfd = resolver.openFileDescriptor(uri, "rw")
            ?: throw IOException("Failed to open output file descriptor")

        return OutputHandle(
            uri = uri,
            pfd = pfd,
            displayName = fileName,
            isMediaStorePending = true
        )
    }

    fun finalizeOutput(context: Context, handle: OutputHandle, success: Boolean) {
        runCatching { handle.pfd.close() }
        if (handle.isMediaStorePending) {
            if (success) {
                val values = ContentValues().apply {
                    put(MediaStore.Video.Media.IS_PENDING, 0)
                }
                runCatching { context.contentResolver.update(handle.uri, values, null, null) }
            } else {
                runCatching { context.contentResolver.delete(handle.uri, null, null) }
            }
        } else if (!success) {
            runCatching { DocumentFile.fromSingleUri(context, handle.uri)?.delete() }
        }
    }
}
