package com.ventoid.app.util

import java.io.File
import java.io.RandomAccessFile

/** Read a bounded tail without loading the entire installation history into memory or a Bundle. */
internal fun readLogTail(file: File, maxBytes: Int = 64 * 1024): String {
    require(maxBytes > 0)
    if (!file.isFile) return ""
    return RandomAccessFile(file, "r").use { input ->
        val offset = (input.length() - maxBytes).coerceAtLeast(0)
        input.seek(offset)
        val bytes = ByteArray((input.length() - offset).toInt())
        input.readFully(bytes)
        val text = bytes.toString(Charsets.UTF_8)
        if (offset == 0L) text else text.substringAfter('\n', "")
    }
}

private val CONTENT_URI_PATTERN = Regex("content://[^\\s,;)\\]]+")
private val COPY_SOURCE_PATTERN = Regex("source=.*?(?=, size=)")
private val COPY_TREE_PATTERN = Regex("tree=.*?(?=, verify=)")
private val OPEN_SOURCE_FAILURE_PATTERN = Regex("Could not open source file: .*")
private val CREATE_TEMP_FAILURE_PATTERN = Regex("Could not create temporary file .*")
private val OPEN_TEMP_FAILURE_PATTERN = Regex("Could not open .*? for (writing|readback)")
private val FINALIZE_FAILURE_PATTERN = Regex("Could not finalize .*?; partial file .*")
private val PARTIAL_NAME_PATTERN = Regex("[^\\s/:;,\\[\\]()]*\\.ventoid-part[^\\s,;)\\]]*")

/** Redacts legacy copy log details before the on-device tail leaves the app. */
internal fun redactSensitiveLogLines(text: String): String {
    if (text.isEmpty()) return text
    return text.splitToSequence('\n').joinToString("\n") { line ->
        var redacted = line
        if (redacted.contains("COPY_ISO")) {
            redacted = COPY_SOURCE_PATTERN.replace(redacted, "source=<redacted>")
            redacted = COPY_TREE_PATTERN.replace(redacted, "tree=<redacted>")
        }
        redacted = CONTENT_URI_PATTERN.replace(redacted, "<redacted-uri>")
        redacted = OPEN_SOURCE_FAILURE_PATTERN.replace(redacted, "Could not open source file: <redacted>")
        redacted = CREATE_TEMP_FAILURE_PATTERN.replace(redacted, "Could not create temporary file <redacted>")
        redacted = OPEN_TEMP_FAILURE_PATTERN.replace(redacted, "Could not open <redacted> for $1")
        redacted = FINALIZE_FAILURE_PATTERN.replace(
            redacted,
            "Could not finalize <redacted>; partial file <redacted>",
        )
        PARTIAL_NAME_PATTERN.replace(redacted, "<redacted-partial>")
    }
}
