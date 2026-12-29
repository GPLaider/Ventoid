package com.ventoid.app

import com.ventoid.app.operation.ErrorCode

internal object DiagnosticsReportBuilder {
    /** Pure helper that keeps the version header at line 1 and appends optional report blocks. */
    fun build(
        header: String,
        lastErrorCode: ErrorCode?,
        lastPreparedLine: String?,
        driveSummary: String?,
        compatibilityTemplate: String,
        logTail: String,
        usbTransport: String? = null,
        errorCodeLineFormatter: (ErrorCode) -> String = { "Error code: ${it.code}" },
    ): String {
        val sections = mutableListOf<String>()
        sections += header.trimEnd()
        lastErrorCode?.let { sections += errorCodeLineFormatter(it) }
        lastPreparedLine?.takeIf { it.isNotBlank() }?.let { sections += it.trim() }
        driveSummary?.takeIf { it.isNotBlank() }?.let { sections += it.trimEnd() }
        usbTransport?.takeIf { it.isNotBlank() }?.let { sections += it.trim() }
        if (compatibilityTemplate.isNotBlank()) sections += compatibilityTemplate.trim()
        if (logTail.isNotBlank()) sections += logTail.trimEnd()
        return sections.joinToString("\n\n")
    }
}
