package com.ventoid.app.copy

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.system.ErrnoException
import android.system.Os
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.Locale

/**
 * SAF adapter using only platform API 21+ document APIs.
 * It never takes persistable URI permissions; callers supply temporary grants.
 */
object SafDocumentAccess {
    private const val MIME_TYPE = "application/octet-stream"

    fun inspectSource(context: Context, uri: Uri): IsoSource {
        val resolver = context.contentResolver
        var displayName: String? = null
        var size = -1L
        try {
            resolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                null,
                null,
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (nameIndex >= 0 && !cursor.isNull(nameIndex)) {
                        displayName = cursor.getString(nameIndex)
                    }
                    val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (sizeIndex >= 0 && !cursor.isNull(sizeIndex)) {
                        size = cursor.getLong(sizeIndex)
                    }
                }
            }
        } catch (error: Exception) {
            throw IOException("Could not read source metadata", error)
        }
        if (size < 0L) {
            size = runCatching {
                resolver.openAssetFileDescriptor(uri, "r")?.use { descriptor ->
                    descriptor.length.takeIf { it >= 0L } ?: -1L
                } ?: -1L
            }.getOrDefault(-1L)
        }
        val name = displayName?.takeIf { it.isNotBlank() } ?: fallbackName(uri)
        return IsoSource(
            uri = uri.toString(),
            displayName = name,
            sizeBytes = size.coerceAtLeast(0L),
            bootWarning = IsoBootWarning.inspect(size) { resolver.openInputStream(uri) },
        )
    }

    fun inspectDestination(context: Context, treeUri: Uri): IsoDestination {
        val resolver = context.contentResolver
        val treeDocumentId = try {
            DocumentsContract.getTreeDocumentId(treeUri)
        } catch (error: Exception) {
            throw IOException("Invalid destination folder URI", error)
        }
        val rootDocumentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, treeDocumentId)
        val label = queryDisplayName(resolver, rootDocumentUri)
            ?.takeIf { it.isNotBlank() }
            ?: fallbackName(treeUri)
        val children = queryChildren(resolver, treeUri, treeDocumentId)
        val lowerNames = children.mapTo(HashSet()) { it.lowercase(Locale.US) }
        val looksLikeVtoyEfi =
            label.trim().equals("VTOYEFI", ignoreCase = true) ||
                ("efi" in lowerNames && ("ventoy" in lowerNames || "grub" in lowerNames))
        val stats = fileSystemStats(resolver, rootDocumentUri)
        return IsoDestination(
            treeUri = treeUri.toString(),
            label = label,
            availableBytes = stats?.second,
            totalBytes = stats?.first,
            existingNames = children.toSet(),
            looksLikeVtoyEfi = looksLikeVtoyEfi,
        )
    }

    fun createCopyTarget(context: Context, treeUri: Uri, finalFileName: String): IsoCopyTarget {
        val resolver = context.contentResolver
        val treeDocumentId = try {
            DocumentsContract.getTreeDocumentId(treeUri)
        } catch (error: Exception) {
            throw IOException("Invalid destination folder URI", error)
        }
        val parentDocumentUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, treeDocumentId)
        val tempName = tempFileName(finalFileName)
        val tempDocumentUri = try {
            DocumentsContract.createDocument(resolver, parentDocumentUri, MIME_TYPE, tempName)
        } catch (error: Exception) {
            throw IOException("Could not create temporary copy file", error)
        } ?: throw IOException("Could not create temporary copy file")
        val queriedName = queryDisplayName(resolver, tempDocumentUri)?.takeIf { it.isNotBlank() }
        return SafCopyTarget(
            context,
            tempDocumentUri,
            tempFileName = queriedName ?: tempName,
            tempFileNameConfirmed = queriedName != null,
        )
    }

    private fun queryDisplayName(resolver: ContentResolver, documentUri: Uri): String? {
        return try {
            resolver.query(
                documentUri,
                arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                null,
                null,
                null,
            )?.use { cursor ->
                if (!cursor.moveToFirst()) {
                    null
                } else {
                    val index = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                    if (index >= 0 && !cursor.isNull(index)) cursor.getString(index) else null
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun queryChildren(
        resolver: ContentResolver,
        treeUri: Uri,
        treeDocumentId: String,
    ): List<String> {
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, treeDocumentId)
        val names = mutableListOf<String>()
        try {
            resolver.query(
                childrenUri,
                arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                null,
                null,
                null,
            )?.use { cursor ->
                val index = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                if (index >= 0) {
                    while (cursor.moveToNext()) {
                        if (!cursor.isNull(index)) {
                            cursor.getString(index)?.let { names += it }
                        }
                    }
                }
            }
        } catch (_: Exception) {
            // Providers that cannot list children may still allow file creation.
        }
        return names
    }

    private fun fileSystemStats(
        resolver: ContentResolver,
        documentUri: Uri,
    ): Pair<Long, Long>? {
        return try {
            resolver.openFileDescriptor(documentUri, "r")?.use { descriptor ->
                val stats = Os.fstatvfs(descriptor.fileDescriptor)
                val unit = if (stats.f_frsize > 0L) stats.f_frsize else stats.f_bsize
                if (unit <= 0L) {
                    null
                } else {
                    val total = safeMultiply(stats.f_blocks, unit)
                    val available = safeMultiply(stats.f_bavail.coerceAtLeast(0L), unit)
                    if (total == null || available == null) null else total to available
                }
            }
        } catch (_: ErrnoException) {
            null
        } catch (_: Exception) {
            null
        }
    }

    private fun safeMultiply(left: Long, right: Long): Long? {
        return try {
            Math.multiplyExact(left, right)
        } catch (_: ArithmeticException) {
            null
        }
    }

    private fun fallbackName(uri: Uri): String {
        val segment = uri.lastPathSegment
            ?.substringAfterLast('/')
            ?.substringAfterLast(':')
            ?.trim()
        return segment?.takeIf { it.isNotEmpty() } ?: "source.iso"
    }

    private class SafCopyTarget(
        private val context: Context,
        private val tempDocumentUri: Uri,
        override val tempFileName: String,
        override val tempFileNameConfirmed: Boolean,
    ) : IsoCopyTarget {
        private val resolver: ContentResolver
            get() = context.contentResolver

        override fun openOutput(): OutputStream {
            val descriptor = resolver.openFileDescriptor(tempDocumentUri, "w")
                ?: throw IOException("Could not open temporary file for writing")
            val delegate = ParcelFileDescriptor.AutoCloseOutputStream(descriptor)
            return object : OutputStream() {
                private var closed = false

                override fun write(byte: Int) = delegate.write(byte)

                override fun write(bytes: ByteArray) = delegate.write(bytes)

                override fun write(bytes: ByteArray, offset: Int, length: Int) =
                    delegate.write(bytes, offset, length)

                override fun flush() = delegate.flush()

                override fun close() {
                    if (closed) return
                    closed = true
                    try {
                        delegate.flush()
                        descriptor.fileDescriptor.sync()
                    } finally {
                        delegate.close()
                    }
                }
            }
        }

        override fun openReadbackInput(): InputStream {
            val descriptor = resolver.openFileDescriptor(tempDocumentUri, "r")
                ?: throw IOException("Could not open temporary file for readback")
            return ParcelFileDescriptor.AutoCloseInputStream(descriptor)
        }

        override fun commitRename(finalFileName: String): Boolean {
            return try {
                DocumentsContract.renameDocument(resolver, tempDocumentUri, finalFileName) != null
            } catch (_: Exception) {
                false
            }
        }

        override fun deleteTemp(): Boolean {
            return try {
                DocumentsContract.deleteDocument(resolver, tempDocumentUri)
            } catch (_: Exception) {
                false
            }
        }
    }
}
