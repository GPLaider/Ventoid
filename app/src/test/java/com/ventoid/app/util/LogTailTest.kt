package com.ventoid.app.util

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class LogTailTest {
    @TempDir lateinit var directory: File

    @Test
    fun `large unicode histories export only complete recent lines within the byte budget`() {
        val file = File(directory, "log.txt")
        val line = "USB 로그: 기록 완료\n"
        file.writeText(line.repeat(5000))
        val result = readLogTail(file, 1024)
        assertTrue(result.toByteArray(Charsets.UTF_8).size <= 1024)
        assertTrue(result.isNotEmpty())
        assertFalse(result.contains('\uFFFD'))
        assertTrue(result.lines().filter { it.isNotEmpty() }.all { "$it\n" == line })
    }

    @Test
    fun `missing and short logs are safe to preview`() {
        val file = File(directory, "log.txt")
        assertEquals("", readLogTail(file))
        file.writeText("USB ready\n")
        assertEquals("USB ready\n", readLogTail(file))
    }

    @Test
    fun `legacy copy iso logs redact source filename and tree uri`() {
        val line = "Operation 3: COPY_ISO, source=secret-work.iso, size=4096, " +
            "tree=content://com.android.externalstorage.documents/tree/ABCD-1234%3A, verify=true"
        val result = redactSensitiveLogLines(line)
        assertFalse(result.contains("secret-work.iso"))
        assertFalse(result.contains("content://"))
        assertTrue(result.contains("size=4096"))
        assertTrue(result.contains("verify=true"))
    }

    @Test
    fun `legacy saf copy errors redact private filenames and uris`() {
        val lines = listOf(
            "Could not open source file: private.iso",
            "Could not create temporary file private.iso.ventoid-part",
            "Could not open private.iso.ventoid-part for writing",
            "Could not finalize private.iso; partial file private.iso.ventoid-part may remain",
            "Could not read source metadata for content://provider/doc/1",
        )
        val result = redactSensitiveLogLines(lines.joinToString("\n"))
        assertFalse(result.contains("private.iso"))
        assertFalse(result.contains("content://"))
    }

    @Test
    fun `multiline legacy copy record redacts filename across continuation lines`() {
        val text = "2026-12-27 12:00:00.000 | Operation 3: COPY_ISO, source=private\n" +
            "backup.iso, size=4096, tree=content://provider/tree/1, verify=true"
        val result = redactSensitiveLogLines(text)
        assertFalse(result.contains("private"))
        assertFalse(result.contains("backup.iso"))
        assertFalse(result.contains("content://"))
        assertTrue(result.contains("2026-12-27 12:00:00.000 | "))
        assertTrue(result.contains("size=4096"))
        assertTrue(result.contains("verify=true"))
    }

    @Test
    fun `filename containing size marker cannot spoof parsed fields`() {
        val text = "2026-12-27 12:00:00.000 | Operation 4: COPY_ISO, " +
            "source=evil, size=999.iso, size=4096, tree=content://provider/tree/1, verify=false"
        val result = redactSensitiveLogLines(text)
        assertFalse(result.contains("evil"))
        assertFalse(result.contains("999.iso"))
        assertFalse(result.contains("content://"))
        assertTrue(result.contains("size=4096"))
        assertTrue(result.contains("verify=false"))
    }

    @Test
    fun `truncated legacy copy record is fully redacted`() {
        val text = "2026-12-27 12:00:00.000 | Operation 5: COPY_ISO, source=secret.iso"
        val result = redactSensitiveLogLines(text)
        assertFalse(result.contains("secret.iso"))
        assertTrue(result.contains("2026-12-27 12:00:00.000 | "))
        assertTrue(result.contains("<redacted legacy copy record>"))
    }

    @Test
    fun `normal usb and ventoy diagnostics stay untouched`() {
        val text = "USB ready\n" +
            "Analysis: capacity=32000000000, style=GPT, version=1.1.19, notes=[]"
        assertEquals(text, redactSensitiveLogLines(text))
    }

    @Test
    fun `legacy cancellation with spaces in filename fully redacts record`() {
        val text = "2026-12-27 12:00:00.000 | Copy cancelled; " +
            "partial file secret project.iso.ventoid-part may remain"
        val result = redactSensitiveLogLines(text)
        assertFalse(result.contains("secret"))
        assertFalse(result.contains("project.iso"))
        assertFalse(result.contains(".ventoid-part"))
        assertTrue(result.contains("2026-12-27 12:00:00.000 | "))
    }

    @Test
    fun `timestamped tail beginning inside a multiline source name redacts orphan prefix`() {
        val text = "middle of secret name\n" +
            "backup.iso, size=4096, tree=content://provider/tree/1, verify=true\n" +
            "2026-12-27 12:00:01.000 | USB ready"
        val result = redactSensitiveLogLines(text)
        assertFalse(result.contains("middle"))
        assertFalse(result.contains("secret"))
        assertFalse(result.contains("backup.iso"))
        assertFalse(result.contains("content://"))
        assertTrue(result.contains("2026-12-27 12:00:01.000 | USB ready"))
    }

    @Test
    fun `untimestamped orphan continuation redacts prefix through marker line`() {
        val text = "middle of secret name\n" +
            "backup.iso, size=4096, tree=content://provider/tree/1, verify=true\n" +
            "USB ready"
        val result = redactSensitiveLogLines(text)
        assertFalse(result.contains("middle"))
        assertFalse(result.contains("secret"))
        assertFalse(result.contains("backup.iso"))
        assertFalse(result.contains("content://"))
        assertTrue(result.contains("USB ready"))
    }

    @Test
    fun `bounded redacted tail starting inside a source name leaks no fragments`() {
        val file = File(directory, "log.txt")
        val head = "2026-12-27 12:00:00.000 | Operation 3: COPY_ISO, source=top secret\n"
        val middle = "middle of secret name\n"
        val tail = "backup.iso, size=4096, tree=content://provider/tree/1, verify=true\n"
        file.writeText(head + middle + tail)
        val maxBytes = middle.length + tail.length - 5
        val result = readRedactedLogTail(file, maxBytes)
        assertFalse(result.contains("middle"))
        assertFalse(result.contains("secret"))
        assertFalse(result.contains("backup.iso"))
        assertFalse(result.contains("content://"))
    }
}
