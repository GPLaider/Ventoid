package com.ventoid.app.copy

import java.util.Locale

const val PARTIAL_SUFFIX = ".ventoid-part"
const val FREE_SPACE_MARGIN_BYTES = 4L * 1024L * 1024L
const val VTOYEFI_MAX_BYTES = 64L * 1024L * 1024L

val SUPPORTED_BOOT_EXTENSIONS = setOf("iso", "wim", "img", "vhd", "vhdx", "efi")

private val SHA256_PATTERN = Regex("^[0-9a-fA-F]{64}$")

fun tempFileName(finalName: String): String = "$finalName$PARTIAL_SUFFIX"

fun validate(
    source: IsoSource,
    destination: IsoDestination,
    options: IsoCopyOptions,
): IsoCopyPreflightResult = validatePreflight(source, destination, options)

private fun validatePreflight(
    source: IsoSource,
    destination: IsoDestination,
    options: IsoCopyOptions,
): IsoCopyPreflightResult {
    val name = source.displayName
    if (name.isBlank() || name == "." || name == ".." ||
        name.contains('/') || name.contains('\\')
    ) {
        return IsoCopyPreflightResult.Blocked(IsoCopyBlockReason.INVALID_SOURCE_NAME)
    }

    if (source.sizeBytes <= 0L) {
        return IsoCopyPreflightResult.Blocked(IsoCopyBlockReason.EMPTY_SOURCE)
    }

    val label = destination.label.trim()
    val smallTotal = destination.totalBytes != null &&
        destination.totalBytes in 1L..VTOYEFI_MAX_BYTES
    if (destination.looksLikeVtoyEfi ||
        label.equals("VTOYEFI", ignoreCase = true) ||
        smallTotal
    ) {
        return IsoCopyPreflightResult.Blocked(IsoCopyBlockReason.VTOYEFI_TARGET)
    }

    val available = destination.availableBytes
    if (available != null) {
        val required = try {
            Math.addExact(source.sizeBytes, FREE_SPACE_MARGIN_BYTES)
        } catch (_: ArithmeticException) {
            Long.MAX_VALUE
        }
        if (required > available) {
            return IsoCopyPreflightResult.Blocked(
                IsoCopyBlockReason.INSUFFICIENT_SPACE,
                requiredBytes = required,
                availableBytes = available,
            )
        }
    }

    if (destination.existingNames.any { it.equals(name, ignoreCase = true) }) {
        return IsoCopyPreflightResult.Blocked(IsoCopyBlockReason.FILE_ALREADY_EXISTS)
    }

    val rawExpected = options.expectedSha256?.trim()
    val normalizedExpected = if (rawExpected.isNullOrEmpty()) {
        null
    } else {
        if (!SHA256_PATTERN.matches(rawExpected)) {
            return IsoCopyPreflightResult.Blocked(IsoCopyBlockReason.INVALID_EXPECTED_SHA256)
        }
        rawExpected.uppercase(Locale.US)
    }

    val extension = name.substringAfterLast('.', "").lowercase(Locale.US)
    val nonBootableExtensionWarning = extension !in SUPPORTED_BOOT_EXTENSIONS

    return IsoCopyPreflightResult.Ready(
        normalizedExpectedSha256 = normalizedExpected,
        nonBootableExtensionWarning = nonBootableExtensionWarning,
    )
}

/** Object-style access for callers that prefer a qualified name. */
object IsoCopyPreflight {
    const val PARTIAL_SUFFIX = ".ventoid-part"
    const val FREE_SPACE_MARGIN_BYTES = 4L * 1024L * 1024L
    const val VTOYEFI_MAX_BYTES = 64L * 1024L * 1024L
    val SUPPORTED_BOOT_EXTENSIONS = setOf("iso", "wim", "img", "vhd", "vhdx", "efi")

    fun tempFileName(finalName: String): String = "$finalName$PARTIAL_SUFFIX"

    fun validate(
        source: IsoSource,
        destination: IsoDestination,
        options: IsoCopyOptions,
    ): IsoCopyPreflightResult = validatePreflight(source, destination, options)
}
