package com.ventoid.app.copy

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class IsoCopyPreflightTest {
    private fun source(
        name: String = "ubuntu-24.04.iso",
        size: Long = 8L * 1024L * 1024L,
    ) = IsoSource("content://source/1", name, size)

    private fun destination(
        label: String = "USB drive",
        availableBytes: Long? = 1024L * 1024L * 1024L,
        totalBytes: Long? = 32L * 1024L * 1024L * 1024L,
        existingNames: Set<String> = emptySet(),
        looksLikeVtoyEfi: Boolean = false,
    ) = IsoDestination(
        treeUri = "content://tree/1",
        label = label,
        availableBytes = availableBytes,
        totalBytes = totalBytes,
        existingNames = existingNames,
        looksLikeVtoyEfi = looksLikeVtoyEfi,
    )

    @Test
    fun `supported boot image is ready without warning`() {
        val result = validate(source("Ubuntu.ISO"), destination(), IsoCopyOptions())
        val ready = result as IsoCopyPreflightResult.Ready
        assertNull(ready.normalizedExpectedSha256)
        assertFalse(ready.nonBootableExtensionWarning)
    }

    @Test
    fun `non bootable extension warns for unknown or missing extensions`() {
        val text = validate(source("notes.txt"), destination(), IsoCopyOptions()) as IsoCopyPreflightResult.Ready
        assertTrue(text.nonBootableExtensionWarning)

        val noExtension = validate(source("payload"), destination(), IsoCopyOptions()) as IsoCopyPreflightResult.Ready
        assertTrue(noExtension.nonBootableExtensionWarning)

        for (extension in listOf("iso", "wim", "img", "vhd", "vhdx", "efi", "EFI")) {
            val ready = validate(source("image.$extension"), destination(), IsoCopyOptions()) as IsoCopyPreflightResult.Ready
            assertFalse(ready.nonBootableExtensionWarning, "Expected bootable extension $extension")
        }
    }

    @Test
    fun `invalid source names are blocked`() {
        for (name in listOf("", "   ", ".", "..", "dir/file.iso", "dir\\file.iso")) {
            val result = validate(source(name), destination(), IsoCopyOptions())
            assertEquals(
                IsoCopyPreflightResult.Blocked(IsoCopyBlockReason.INVALID_SOURCE_NAME),
                result,
                "Expected blocked for name '$name'",
            )
        }
    }

    @Test
    fun `empty or negative sources are blocked`() {
        assertEquals(
            IsoCopyPreflightResult.Blocked(IsoCopyBlockReason.EMPTY_SOURCE),
            validate(source(size = 0L), destination(), IsoCopyOptions()),
        )
        assertEquals(
            IsoCopyPreflightResult.Blocked(IsoCopyBlockReason.EMPTY_SOURCE),
            validate(source(size = -1L), destination(), IsoCopyOptions()),
        )
    }

    @Test
    fun `vtoyefi targets are blocked by flag label or total size`() {
        assertEquals(
            IsoCopyPreflightResult.Blocked(IsoCopyBlockReason.VTOYEFI_TARGET),
            validate(source(), destination(looksLikeVtoyEfi = true), IsoCopyOptions()),
        )
        assertEquals(
            IsoCopyPreflightResult.Blocked(IsoCopyBlockReason.VTOYEFI_TARGET),
            validate(source(), destination(label = "vtoyefi"), IsoCopyOptions()),
        )
        assertEquals(
            IsoCopyPreflightResult.Blocked(IsoCopyBlockReason.VTOYEFI_TARGET),
            validate(source(), destination(label = "  VTOYEFI  "), IsoCopyOptions()),
        )
        assertEquals(
            IsoCopyPreflightResult.Blocked(IsoCopyBlockReason.VTOYEFI_TARGET),
            validate(source(), destination(totalBytes = VTOYEFI_MAX_BYTES), IsoCopyOptions()),
        )
        val larger = validate(source(), destination(totalBytes = VTOYEFI_MAX_BYTES + 1L), IsoCopyOptions())
        assertTrue(larger is IsoCopyPreflightResult.Ready)
        val zeroTotal = validate(source(), destination(totalBytes = 0L), IsoCopyOptions())
        assertTrue(zeroTotal is IsoCopyPreflightResult.Ready)
    }

    @Test
    fun `space requirement includes the margin and ignores unknown availability`() {
        val size = 10L
        val required = size + FREE_SPACE_MARGIN_BYTES
        val blocked = validate(
            source(size = size),
            destination(availableBytes = required - 1L),
            IsoCopyOptions(),
        )
        assertEquals(
            IsoCopyPreflightResult.Blocked(
                IsoCopyBlockReason.INSUFFICIENT_SPACE,
                requiredBytes = required,
                availableBytes = required - 1L,
            ),
            blocked,
        )
        assertTrue(
            validate(source(size = size), destination(availableBytes = required), IsoCopyOptions())
                is IsoCopyPreflightResult.Ready,
        )
        assertTrue(
            validate(source(size = size), destination(availableBytes = null), IsoCopyOptions())
                is IsoCopyPreflightResult.Ready,
        )
    }

    @Test
    fun `overflowing space requirement blocks when capacity is known`() {
        val blocked = validate(
            source(size = Long.MAX_VALUE),
            destination(availableBytes = Long.MAX_VALUE - 1L),
            IsoCopyOptions(),
        )
        assertEquals(
            IsoCopyPreflightResult.Blocked(
                IsoCopyBlockReason.INSUFFICIENT_SPACE,
                requiredBytes = Long.MAX_VALUE,
                availableBytes = Long.MAX_VALUE - 1L,
            ),
            blocked,
        )
    }

    @Test
    fun `existing names are compared case insensitively but temp suffix is not a conflict`() {
        assertEquals(
            IsoCopyPreflightResult.Blocked(IsoCopyBlockReason.FILE_ALREADY_EXISTS),
            validate(source("Ubuntu.iso"), destination(existingNames = setOf("UBUNTU.ISO")), IsoCopyOptions()),
        )
        assertTrue(
            validate(
                source("Ubuntu.iso"),
                destination(existingNames = setOf(tempFileName("Ubuntu.iso"), "other.iso")),
                IsoCopyOptions(),
            ) is IsoCopyPreflightResult.Ready,
        )
    }

    @Test
    fun `expected sha256 is normalized or rejected`() {
        val digest = "a".repeat(64)
        val ready = validate(
            source(),
            destination(),
            IsoCopyOptions(expectedSha256 = "  $digest  "),
        ) as IsoCopyPreflightResult.Ready
        assertEquals(digest.uppercase(), ready.normalizedExpectedSha256)

        val blank = validate(
            source(),
            destination(),
            IsoCopyOptions(expectedSha256 = "   "),
        ) as IsoCopyPreflightResult.Ready
        assertNull(blank.normalizedExpectedSha256)

        for (invalid in listOf("a".repeat(63), "a".repeat(65), "g".repeat(64), "sha256:${"a".repeat(64)}")) {
            assertEquals(
                IsoCopyPreflightResult.Blocked(IsoCopyBlockReason.INVALID_EXPECTED_SHA256),
                validate(source(), destination(), IsoCopyOptions(expectedSha256 = invalid)),
                "Expected invalid digest '$invalid'",
            )
        }
    }

    @Test
    fun `temp file name appends the partial suffix`() {
        assertEquals(".ventoid-part", PARTIAL_SUFFIX)
        assertEquals("linux.iso.ventoid-part", tempFileName("linux.iso"))
        assertEquals(tempFileName("linux.iso"), IsoCopyPreflight.tempFileName("linux.iso"))
    }
}
