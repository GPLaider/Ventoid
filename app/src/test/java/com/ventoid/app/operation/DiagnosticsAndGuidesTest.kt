package com.ventoid.app.operation

import com.ventoid.app.DiagnosticsReportBuilder
import com.ventoid.app.OfflineGuides
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.util.TimeZone

class DiagnosticsAndGuidesTest {
    @Test
    fun `shareable summary includes version topic and body`() {
        val summary = OfflineGuides.buildShareableSummary(
            "Ventoid 1.0.1 (20)",
            "Secure Boot / MOK",
            "Step 1\nStep 2",
        )
        assertTrue(summary.startsWith("Ventoid 1.0.1 (20)\n"))
        assertTrue(summary.contains("Secure Boot / MOK"))
        assertTrue(summary.contains("Step 1\nStep 2"))
        assertFalse(summary.endsWith("\n"))
    }

    @Test
    fun `format timestamp uses fixed pattern and time zone`() {
        val utc = TimeZone.getTimeZone("UTC")
        assertEquals("1970-01-01 00:00", LastPreparedStore.formatTimestamp(0L, utc))
        assertEquals("2023-11-14 22:13", LastPreparedStore.formatTimestamp(1_700_000_000_000L, utc))
    }

    @Test
    fun `diagnostics report keeps header first and includes optional blocks`() {
        val header = "Ventoid 1.0.1 (20)\nAndroid: 15 (API 35)"
        val report = DiagnosticsReportBuilder.build(
            header = header,
            lastErrorCode = ErrorCode.E_CAPACITY,
            lastPreparedLine = "Last prepared: Ventoy 1.1.19 · GPT · 2023-11-14 22:13",
            driveSummary = "Capacity: 64; Ventoy: 1.1.19; layout: GPT",
            compatibilityTemplate = "Compatibility report template:",
            logTail = "log-line",
            usbTransport = "USB: blockSize=512",
        )
        assertEquals("Ventoid 1.0.1 (20)", report.lineSequence().first())
        assertTrue(report.contains("Error code: E_CAPACITY"))
        assertTrue(report.contains("Last prepared: Ventoy 1.1.19"))
        assertTrue(report.contains("Capacity: 64"))
        assertTrue(report.contains("USB: blockSize=512"))
        assertTrue(report.contains("Compatibility report template:"))
        assertTrue(report.endsWith("log-line"))
    }

    @Test
    fun `diagnostics report omits absent optional blocks and uses custom formatter`() {
        val report = DiagnosticsReportBuilder.build(
            header = "Header",
            lastErrorCode = ErrorCode.E_DISCONNECTED,
            lastPreparedLine = null,
            driveSummary = null,
            compatibilityTemplate = "Template",
            logTail = "",
            errorCodeLineFormatter = { "코드: ${it.code}" },
        )
        assertTrue(report.startsWith("Header\n\n코드: E_DISCONNECTED"))
        assertFalse(report.contains("Error code"))
        assertFalse(report.contains("Last prepared"))
        assertTrue(report.endsWith("Template"))
    }
}
