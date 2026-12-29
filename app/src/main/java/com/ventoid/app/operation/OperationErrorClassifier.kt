package com.ventoid.app.operation

import io.github.gplaider.libusboid.CacheSyncUnsupportedException
import java.util.Collections
import java.util.IdentityHashMap

internal enum class ErrorCode(val code: String) {
    E_CACHE_SYNC("E_CACHE_SYNC"),
    E_SECTOR_SIZE("E_SECTOR_SIZE"),
    E_DISCONNECTED("E_DISCONNECTED"),
    E_CAPACITY("E_CAPACITY"),
    E_VERIFICATION("E_VERIFICATION"),
    E_PERMISSION("E_PERMISSION"),
    E_UNKNOWN("E_UNKNOWN"),
}

internal data class ClassifiedError(
    val code: ErrorCode,
    val sectorSizeBytes: Int? = null,
    val rawMessage: String,
)

internal object OperationErrorClassifier {
    private const val MAX_CAUSE_DEPTH = 8

    private val DISCONNECTED_PATTERNS = listOf("disconnect", "detached", "usb_disconnected")
    private val VERIFICATION_PATTERNS = listOf(
        "verification", "readback", "read-back", "digest", "checksum", "integrity", "could not confirm",
    )
    private val CAPACITY_PATTERN = Regex("""\b(?:too small|reserved|capacity|space|sectors)\b""")
    private val PERMISSION_PATTERNS = listOf("permission", "open usb", "claim interface")

    fun classify(error: Throwable): ClassifiedError {
        val rawMessage = error.message ?: error.javaClass.simpleName
        val chain = collectChain(error)

        chain.filterIsInstance<CacheSyncUnsupportedException>().firstOrNull()?.let {
            return ClassifiedError(ErrorCode.E_CACHE_SYNC, rawMessage = rawMessage)
        }
        chain.filterIsInstance<UnsupportedSectorSizeException>().firstOrNull()?.let {
            return ClassifiedError(
                ErrorCode.E_SECTOR_SIZE,
                sectorSizeBytes = it.sectorSizeBytes,
                rawMessage = rawMessage,
            )
        }

        if (chain.any { it is SecurityException }) {
            return ClassifiedError(ErrorCode.E_PERMISSION, rawMessage = rawMessage)
        }
        // UsbDeviceOpener appends the device label here. Its words are not failure reasons.
        val combinedMessages = chain.mapNotNull { it.message?.substringBefore("Failed to open ") }
            .joinToString("\n").lowercase()
        if (DISCONNECTED_PATTERNS.any { combinedMessages.contains(it) }) {
            return ClassifiedError(ErrorCode.E_DISCONNECTED, rawMessage = rawMessage)
        }
        if (VERIFICATION_PATTERNS.any { combinedMessages.contains(it) }) {
            return ClassifiedError(ErrorCode.E_VERIFICATION, rawMessage = rawMessage)
        }
        if (CAPACITY_PATTERN.containsMatchIn(combinedMessages)) {
            return ClassifiedError(ErrorCode.E_CAPACITY, rawMessage = rawMessage)
        }
        if (PERMISSION_PATTERNS.any { combinedMessages.contains(it) }) {
            return ClassifiedError(ErrorCode.E_PERMISSION, rawMessage = rawMessage)
        }
        return ClassifiedError(ErrorCode.E_UNKNOWN, rawMessage = rawMessage)
    }

    fun formatDetail(classified: ClassifiedError, detail: String, recoveryHint: String): String {
        val base = "[${classified.code.code}] $detail"
        return if (recoveryHint.isNotBlank()) "$base\n$recoveryHint" else base
    }

    private fun collectChain(error: Throwable): List<Throwable> {
        val chain = mutableListOf<Throwable>()
        val seen = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
        var current: Throwable? = error
        var depth = 0
        while (current != null && depth < MAX_CAUSE_DEPTH) {
            if (!seen.add(current)) break
            chain += current
            current = current.cause
            depth++
        }
        return chain
    }
}
