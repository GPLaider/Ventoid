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

private val TIMESTAMP_PREFIX = Regex(
    "^[0-9]{4}-[0-9]{2}-[0-9]{2} [0-9]{2}:[0-9]{2}:[0-9]{2}\\.[0-9]{3} \\| ",
)
private const val LEGACY_COPY_REDACTED = "<redacted legacy copy record>"
private const val COPY_SIZE_MARKER = ", size="
private const val COPY_TREE_MARKER = ", tree="
private const val COPY_VERIFY_MARKER = ", verify="
private const val CONTENT_URI_PREFIX = "content://"
private const val OPEN_MARKER = "Could not open "
private const val OPEN_SOURCE_MARKER = "Could not open source file: "
private const val CREATE_TEMP_MARKER = "Could not create temporary file "
private const val OPEN_FOR_WRITING = " for writing"
private const val OPEN_FOR_READBACK = " for readback"
private const val PARTIAL_FILE_MARKER = "; partial file "
private const val PARTIAL_FILE_TEXT = "partial file "
private const val PARTIAL_NAME_MARKER = ".ventoid-part"
private const val COPY_SOURCE_MARKER = "source="
private const val VERIFY_TRUE_MARKER = ", verify=true"
private const val VERIFY_FALSE_MARKER = ", verify=false"

/**
 * Reads a bounded tail and redacts legacy copy details before it leaves the app.
 * Unlike [readLogTail], this remembers that a mid-file tail has no known record boundary.
 */
internal fun readRedactedLogTail(file: File, maxBytes: Int = 64 * 1024): String {
    require(maxBytes > 0)
    if (!file.isFile) return ""
    return RandomAccessFile(file, "r").use { input ->
        val offset = (input.length() - maxBytes).coerceAtLeast(0)
        input.seek(offset)
        val bytes = ByteArray((input.length() - offset).toInt())
        input.readFully(bytes)
        val text = bytes.toString(Charsets.UTF_8)
        val tail = if (offset == 0L) text else text.substringAfter('\n', "")
        redactSensitiveLogLines(tail, truncatedHead = offset > 0L)
    }
}

/** Redacts legacy copy log details before the on-device tail leaves the app. */
internal fun redactSensitiveLogLines(text: String, truncatedHead: Boolean = false): String {
    if (text.isEmpty()) return text
    val trailingNewline = text.endsWith('\n')
    val rawLines = text.split('\n')
    val lines = if (trailingNewline) rawLines.dropLast(1) else rawLines
    val redacted = if (lines.any(::isTimestampLine)) {
        redactTimestampedLines(lines)
    } else {
        redactUntimestampedLines(lines, truncatedHead)
    }
    return if (trailingNewline) redacted + "\n" else redacted
}

private fun redactTimestampedLines(lines: List<String>): String {
    val firstTimestamp = lines.indexOfFirst(::isTimestampLine)
    val records = splitLogRecords(lines.drop(firstTimestamp)).map(::redactRecord)
    return if (firstTimestamp > 0) {
        (listOf(LEGACY_COPY_REDACTED) + records).joinToString("\n")
    } else {
        records.joinToString("\n")
    }
}

private fun redactUntimestampedLines(lines: List<String>, truncatedHead: Boolean): String {
    if (truncatedHead) return LEGACY_COPY_REDACTED
    val orphanEnd = orphanLegacyPrefixEnd(lines)
    val remaining = if (orphanEnd >= 0) lines.drop(orphanEnd + 1) else lines
    val records = splitLogRecords(remaining).map(::redactRecord)
    return if (orphanEnd >= 0) {
        (listOf(LEGACY_COPY_REDACTED) + records).joinToString("\n")
    } else {
        records.joinToString("\n")
    }
}

/**
 * Finds the end of a leading legacy copy fragment whose record start is unknown.
 * Only lines before a real `COPY_ISO` record start are considered.
 */
private fun orphanLegacyPrefixEnd(lines: List<String>): Int {
    var lastMarker = -1
    for ((index, line) in lines.withIndex()) {
        if (line.contains("COPY_ISO") &&
            (line.contains(COPY_SOURCE_MARKER) || line.contains("tree="))
        ) {
            break
        }
        if (line.contains(COPY_TREE_MARKER) ||
            line.contains(VERIFY_TRUE_MARKER) ||
            line.contains(VERIFY_FALSE_MARKER) ||
            line.contains(COPY_SOURCE_MARKER)
        ) {
            lastMarker = index
        }
    }
    return lastMarker
}

private fun isTimestampLine(line: String): Boolean =
    line.length >= 26 && TIMESTAMP_PREFIX.containsMatchIn(line)

private fun timestampPrefixOf(record: String): String =
    TIMESTAMP_PREFIX.find(record)?.takeIf { it.range.first == 0 }?.value ?: ""

private fun splitLogRecords(lines: List<String>): List<String> {
    val timestamped = lines.any(::isTimestampLine)
    val records = mutableListOf<String>()
    var current: StringBuilder? = null

    fun flush() {
        current?.let { records.add(it.toString()) }
        current = null
    }

    fun endsLegacyCopy(line: String): Boolean =
        line.contains(", verify=true") || line.contains(", verify=false")

    for (line in lines) {
        if (timestamped) {
            if (isTimestampLine(line)) {
                flush()
                current = StringBuilder(line)
            } else {
                val active = current
                if (active == null) {
                    current = StringBuilder(line)
                } else {
                    active.append('\n').append(line)
                }
            }
        } else {
            val active = current
            if (active != null) {
                active.append('\n').append(line)
                if (endsLegacyCopy(line)) flush()
            } else if (line.contains("COPY_ISO") &&
                (line.contains("source=") || line.contains("tree="))
            ) {
                if (endsLegacyCopy(line)) {
                    records.add(line)
                } else {
                    current = StringBuilder(line)
                }
            } else {
                records.add(line)
            }
        }
    }
    flush()
    return records
}

private fun redactRecord(record: String): String {
    if (record.contains(PARTIAL_NAME_MARKER) ||
        record.contains(PARTIAL_FILE_MARKER) ||
        record.contains(PARTIAL_FILE_TEXT)
    ) {
        return timestampPrefixOf(record) + LEGACY_COPY_REDACTED
    }
    if (record.contains("COPY_ISO") &&
        (record.contains(COPY_SOURCE_MARKER) || record.contains("tree="))
    ) {
        return rewriteLegacyCopyRecord(record)
            ?: (timestampPrefixOf(record) + LEGACY_COPY_REDACTED)
    }
    var redacted = redactContentUris(record)
    redacted = redactOpenSourceFailure(redacted)
    redacted = redactCreateTempFailure(redacted)
    redacted = redactOpenTempFailure(redacted)
    return redacted
}

private fun rewriteLegacyCopyRecord(record: String): String? {
    val copyIndex = record.indexOf("COPY_ISO")
    if (copyIndex < 0) return null
    val verifyIndex = record.lastIndexOf(COPY_VERIFY_MARKER)
    if (verifyIndex <= copyIndex) return null
    val verifyRaw = record.substring(verifyIndex + COPY_VERIFY_MARKER.length)
    val verify = verifyRaw.trim()
    if (verify != "true" && verify != "false") return null
    val sizeIndex = record.lastIndexOf(COPY_SIZE_MARKER, verifyIndex)
    if (sizeIndex <= copyIndex) return null
    val digitsStart = sizeIndex + COPY_SIZE_MARKER.length
    var digitsEnd = digitsStart
    while (digitsEnd < verifyIndex && record[digitsEnd] in '0'..'9') digitsEnd++
    if (digitsEnd == digitsStart) return null
    if (!record.startsWith(COPY_TREE_MARKER, digitsEnd)) return null
    val treeStart = digitsEnd + COPY_TREE_MARKER.length
    if (treeStart > verifyIndex) return null
    val trailing = verifyRaw.takeLastWhile { it.isWhitespace() }
    val prefix = record.substring(0, copyIndex)
    val digits = record.substring(digitsStart, digitsEnd)
    return prefix +
        "COPY_ISO, source=<redacted>, size=$digits, tree=<redacted>, verify=$verify$trailing"
}

private fun isUriDelimiter(character: Char): Boolean =
    character.isWhitespace() || character == ',' || character == ';' ||
        character == ')' || character == ']'

private fun redactContentUris(text: String): String {
    var index = text.indexOf(CONTENT_URI_PREFIX)
    if (index < 0) return text
    val out = StringBuilder(text.length)
    var cursor = 0
    while (index >= 0) {
        out.append(text, cursor, index)
        out.append("<redacted-uri>")
        var end = index + CONTENT_URI_PREFIX.length
        while (end < text.length && !isUriDelimiter(text[end])) end++
        cursor = end
        index = text.indexOf(CONTENT_URI_PREFIX, cursor)
    }
    out.append(text, cursor, text.length)
    return out.toString()
}

private fun redactOpenSourceFailure(text: String): String {
    val index = text.indexOf(OPEN_SOURCE_MARKER)
    if (index < 0) return text
    return text.substring(0, index) + OPEN_SOURCE_MARKER + "<redacted>"
}

private fun redactCreateTempFailure(text: String): String {
    val index = text.indexOf(CREATE_TEMP_MARKER)
    if (index < 0) return text
    return text.substring(0, index) + CREATE_TEMP_MARKER + "<redacted>"
}

private fun redactOpenTempFailure(text: String): String {
    if (!text.contains(OPEN_MARKER)) return text
    val out = StringBuilder(text.length)
    var index = 0
    var pending = -1
    var copyFrom = 0
    while (index < text.length) {
        if (pending >= 0) {
            val suffix = when {
                text.startsWith(OPEN_FOR_WRITING, index) -> OPEN_FOR_WRITING
                text.startsWith(OPEN_FOR_READBACK, index) -> OPEN_FOR_READBACK
                else -> null
            }
            if (suffix != null) {
                out.append(text, copyFrom, pending)
                out.append(OPEN_MARKER).append("<redacted>").append(suffix)
                index += suffix.length
                copyFrom = index
                pending = -1
                continue
            }
        }
        if (text.startsWith(OPEN_MARKER, index)) {
            if (pending < 0) pending = index
            index += OPEN_MARKER.length
            continue
        }
        index++
    }
    out.append(text, copyFrom, text.length)
    return out.toString()
}
