package com.ventoid.app.copy

import java.io.IOException

data class IsoSource(
    val uri: String,
    val displayName: String,
    val sizeBytes: Long,
    val bootWarning: IsoBootWarning? = null,
)

data class IsoDestination(
    val treeUri: String,
    val label: String,
    val availableBytes: Long?,
    val totalBytes: Long?,
    val existingNames: Set<String> = emptySet(),
    val looksLikeVtoyEfi: Boolean = false,
)

data class IsoCopyOptions(
    val verifyReadback: Boolean = false,
    val expectedSha256: String? = null,
)

enum class IsoCopyPhase { COPYING, VERIFYING }

data class IsoCopyProgress(
    val phase: IsoCopyPhase,
    val bytesProcessed: Long,
    val totalBytes: Long,
)

data class IsoCopyResult(
    val finalFileName: String,
    val bytesCopied: Long,
    val sourceSha256: String,
    val readbackVerified: Boolean,
    val expectedSha256Matched: Boolean?,
)

enum class IsoCopyBlockReason {
    INVALID_SOURCE_NAME,
    EMPTY_SOURCE,
    VTOYEFI_TARGET,
    INSUFFICIENT_SPACE,
    FILE_ALREADY_EXISTS,
    INVALID_EXPECTED_SHA256,
}

sealed interface IsoCopyPreflightResult {
    data class Ready(
        val normalizedExpectedSha256: String?,
        val nonBootableExtensionWarning: Boolean,
    ) : IsoCopyPreflightResult

    data class Blocked(
        val reason: IsoCopyBlockReason,
        val requiredBytes: Long? = null,
        val availableBytes: Long? = null,
    ) : IsoCopyPreflightResult
}

class IsoCopyCancelledException(
    val partialCleaned: Boolean,
    val partialName: String,
) : IOException(
    if (partialCleaned) {
        "Copy cancelled; partial file $partialName was removed"
    } else {
        "Copy cancelled; partial file $partialName may remain"
    },
)

class IsoCopyVerificationException(
    message: String,
    val partialCleaned: Boolean,
    val partialName: String,
) : IOException(message)

class IsoCopyIOException(
    message: String,
    val partialCleaned: Boolean,
    val partialName: String,
    cause: Throwable? = null,
) : IOException(message, cause)

data class IsoCopyJob(
    val sourceUri: String,
    val sourceName: String,
    val sourceSizeBytes: Long,
    val treeUri: String,
    val destinationLabel: String,
    val verifyReadback: Boolean = false,
    val expectedSha256: String? = null,
)
