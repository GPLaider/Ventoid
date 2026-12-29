package com.ventoid.app.install

import java.io.IOException
import java.security.MessageDigest

/**
 * Offline, image-specific cleanup for the FAT16 VTOYEFI partition shipped in the official
 * Ventoy 1.1.19 release.
 *
 * This is intentionally NOT a generic FAT implementation. It accepts only one exact
 * 33,554,432-byte partition whose SHA-256 matches [EXPECTED_INPUT_SHA256], performs a fixed
 * mapping of filesystem and data mutations validated for that image, and only reports success
 * once the cleaned bytes match [EXPECTED_OUTPUT_SHA256]. It never accesses storage, USB, the
 * network, or application state; all work happens in the caller-owned byte array.
 *
 * Exact 1.1.19 mapping:
 * - Geometry: little-endian 16-bit FAT tables at byte offsets 512 and 130,560; sectors and
 *   clusters are 512 bytes; first data cluster (#2) starts at byte offset 276,992; data clusters
 *   are inclusive 2..64,996; cluster n starts at 276,992 + (n - 2) * 512.
 * - Both FAT copies: cluster 2 points to cluster 4; cluster 180 is end-of-chain (0xFFFF); the
 *   inclusive ranges 181..183, 16,105..17,969, 18,645..19,274, 19,277..20,202, and
 *   20,380..20,431 are freed (0). These cover the old grub.cfg tail and the removed 7z,
 *   common_bootmgr.xz/common_bcd.xz, imdisk, and memdisk files.
 * - Every FAT entry that is free after those updates is cleared by zeroing its 512-byte data
 *   cluster (12,300 free clusters in total), leaving allocated clusters intact.
 * - The original 91,801-byte grub.cfg (contiguous from cluster 4 at offset 278,016) has bytes
 *   [40,574, 41,599) replaced with the ASCII text that removes only the nonstandard WinPE
 *   WIMBOOT fallback branch. The 90,881-byte result has its first 512 bytes placed in cluster 2
 *   and the remaining 90,369 bytes placed from cluster 4 onward, leaving the original slack in
 *   the final allocated cluster unchanged. The original file is buffered before any overwrite
 *   because its old tail overlaps clusters that are later cleared.
 * - The long-name directory entry at offset 277,568 is replaced with a canonical 32-byte FAT
 *   short entry for "GRUB    CFG" (archive attribute, 2025-01-01 00:00 UTC, start cluster 2,
 *   size 90,881 bytes).
 * - Exactly the listed 12 directory entries have their first byte marked deleted (0xE5).
 */
internal object VentoyImageFilter {
    private const val EXPECTED_IMAGE_SIZE = 33_554_432
    private const val EXPECTED_INPUT_SHA256 =
        "3fa7895d8128cd9965e674c8eeb01737d20e3271ee3f9888e2715840139b6d4f"
    private const val EXPECTED_OUTPUT_SHA256 =
        "2d5497ef9b0d3858cf1c8bd0152f7c07d64fb6a743f5a4e38056b3b09865fa7d"

    private const val CLUSTER_SIZE = 512
    private const val FAT_TABLE_1_OFFSET = 512
    private const val FAT_TABLE_2_OFFSET = 130_560
    private const val FIRST_DATA_CLUSTER = 2
    private const val LAST_DATA_CLUSTER = 64_996
    private const val DATA_START_OFFSET = 276_992

    private const val FAT_CHAIN_CLUSTER_2 = 4
    private const val FAT_END_OF_CHAIN = 0xFFFF
    private const val GRUB_CFG_START_CLUSTER = 4
    private const val GRUB_HEAD_CLUSTER = 2
    private const val GRUB_TAIL_END_CLUSTER = 180
    private val FREED_CLUSTER_RANGES = arrayOf(
        181..183,       // grub.cfg tail
        16_105..17_969, // 7z
        18_645..19_274, // common_bootmgr.xz / common_bcd.xz
        19_277..20_202, // imdisk
        20_380..20_431, // memdisk
    )

    private const val GRUB_CFG_ORIGINAL_OFFSET = 278_016 // cluster 4
    private const val GRUB_CFG_ORIGINAL_SIZE = 91_801
    private const val GRUB_CFG_REPLACE_START = 40_574
    private const val GRUB_CFG_REPLACE_END = 41_599
    private const val GRUB_CFG_CLEAN_SIZE = 90_881
    private const val GRUB_HEAD_SIZE = 512
    private const val GRUB_TAIL_SIZE = GRUB_CFG_CLEAN_SIZE - GRUB_HEAD_SIZE

    // No leading spaces before echo; newline, then eight spaces before sleep; no trailing newline.
    private const val GRUB_REPLACEMENT_TEXT =
        "echo \"Ventoy WinPE WIMBOOT fallback is disabled in this build, continuing standard boot.\"\n        sleep 2"

    private const val SHORT_DIRECTORY_ENTRY_OFFSET = 277_568
    private const val SHORT_DIRECTORY_ENTRY_SIZE = 32
    private const val FAT_DATE_2025_01_01 = 0x5A21 // 2025-01-01 in FAT date encoding
    private val GRUB_CFG_SHORT_NAME =
        "GRUB    CFG".toByteArray(Charsets.US_ASCII) // 8.3 uppercase name, space padded

    private val DELETED_ENTRY_OFFSETS = intArrayOf(
        277_600,
        8_350_080,
        8_350_112,
        9_476_640,
        9_476_672,
        9_476_704,
        9_476_832,
        9_476_864,
        9_476_896,
        9_476_928,
        9_477_088,
        10_710_016
    )

    private const val DELETED_MARKER = 0xE5
    private const val HEX_DIGITS = "0123456789abcdef"

    /**
     * Cleans the supplied official Ventoy 1.1.19 VTOYEFI FAT16 partition in place.
     *
     * The size and full input digest are verified before any byte is changed. Success is
     * reported only after the exact postcondition digest is verified.
     *
     * @throws IOException if the array is not exactly 33,554,432 bytes, is not the verified
     *     Ventoy 1.1.19 VTOYEFI image, or does not reach the expected cleaned digest.
     */
    @Throws(IOException::class)
    internal fun cleanInPlace(efi: ByteArray) {
        if (efi.size != EXPECTED_IMAGE_SIZE) {
            throw IOException(
                "Unexpected VTOYEFI partition size: ${efi.size} bytes " +
                    "(expected $EXPECTED_IMAGE_SIZE)."
            )
        }
        val inputDigest = sha256Hex(efi)
        if (!inputDigest.equals(EXPECTED_INPUT_SHA256, ignoreCase = true)) {
            throw IOException(
                "Unsupported VTOYEFI partition SHA-256: $inputDigest " +
                    "(expected $EXPECTED_INPUT_SHA256)."
            )
        }

        // Read and transform the original 91,801-byte grub.cfg before overwriting anything.
        // Its old tail lives in clusters 181..183, which are freed and cleared below.
        val grub = ByteArray(GRUB_CFG_ORIGINAL_SIZE)
        System.arraycopy(efi, GRUB_CFG_ORIGINAL_OFFSET, grub, 0, GRUB_CFG_ORIGINAL_SIZE)
        val replacement = GRUB_REPLACEMENT_TEXT.toByteArray(Charsets.US_ASCII)
        val tailLength = GRUB_CFG_ORIGINAL_SIZE - GRUB_CFG_REPLACE_END
        System.arraycopy(
            grub,
            GRUB_CFG_REPLACE_END,
            grub,
            GRUB_CFG_REPLACE_START + replacement.size,
            tailLength
        )
        System.arraycopy(replacement, 0, grub, GRUB_CFG_REPLACE_START, replacement.size)

        // Update both FAT copies with the exact 1.1.19 allocation changes.
        for (tableOffset in intArrayOf(FAT_TABLE_1_OFFSET, FAT_TABLE_2_OFFSET)) {
            writeFatEntry(efi, tableOffset, 2, FAT_CHAIN_CLUSTER_2)
            writeFatEntry(efi, tableOffset, GRUB_TAIL_END_CLUSTER, FAT_END_OF_CHAIN)
            for (range in FREED_CLUSTER_RANGES) {
                for (cluster in range) {
                    writeFatEntry(efi, tableOffset, cluster, 0)
                }
            }
        }

        // Zero every cluster that is free after the FAT updates, preserving allocated clusters.
        for (cluster in FIRST_DATA_CLUSTER..LAST_DATA_CLUSTER) {
            if (readFatEntry(efi, FAT_TABLE_1_OFFSET, cluster) == 0) {
                val start = clusterOffset(cluster)
                java.util.Arrays.fill(efi, start, start + CLUSTER_SIZE, 0.toByte())
            }
        }

        // Place the cleaned grub.cfg chain: first 512 bytes in cluster 2, rest from cluster 4.
        System.arraycopy(grub, 0, efi, clusterOffset(GRUB_HEAD_CLUSTER), GRUB_HEAD_SIZE)
        System.arraycopy(
            grub,
            GRUB_HEAD_SIZE,
            efi,
            clusterOffset(GRUB_CFG_START_CLUSTER),
            GRUB_TAIL_SIZE
        )

        writeShortDirectoryEntry(efi)

        for (offset in DELETED_ENTRY_OFFSETS) {
            efi[offset] = DELETED_MARKER.toByte()
        }

        val outputDigest = sha256Hex(efi)
        if (!outputDigest.equals(EXPECTED_OUTPUT_SHA256, ignoreCase = true)) {
            throw IOException(
                "Unexpected cleaned VTOYEFI SHA-256: $outputDigest " +
                    "(expected $EXPECTED_OUTPUT_SHA256)."
            )
        }
    }

    private fun clusterOffset(cluster: Int): Int =
        DATA_START_OFFSET + (cluster - FIRST_DATA_CLUSTER) * CLUSTER_SIZE

    private fun readFatEntry(efi: ByteArray, tableOffset: Int, cluster: Int): Int {
        val offset = tableOffset + cluster * 2
        val low = efi[offset].toInt() and 0xFF
        val high = efi[offset + 1].toInt() and 0xFF
        return low or (high shl 8)
    }

    private fun writeFatEntry(efi: ByteArray, tableOffset: Int, cluster: Int, value: Int) {
        putLe16(efi, tableOffset + cluster * 2, value)
    }

    private fun writeShortDirectoryEntry(efi: ByteArray) {
        val entry = ByteArray(SHORT_DIRECTORY_ENTRY_SIZE)
        // 8.3 name "GRUB    CFG" in bytes 0..10.
        System.arraycopy(GRUB_CFG_SHORT_NAME, 0, entry, 0, GRUB_CFG_SHORT_NAME.size)
        entry[11] = 0x20.toByte() // archive attribute
        entry[12] = 0x18.toByte() // NTRes byte fixed by the validated 1.1.19 repack
        // Creation time tenths (13), creation time (14..15), and write time (22..23) stay 0.
        putLe16(entry, 16, FAT_DATE_2025_01_01) // creation date
        putLe16(entry, 18, FAT_DATE_2025_01_01) // last access date
        putLe16(entry, 20, 0) // first cluster high
        putLe16(entry, 24, FAT_DATE_2025_01_01) // write date
        putLe16(entry, 26, GRUB_HEAD_CLUSTER) // first cluster low = 2
        putLe32(entry, 28, GRUB_CFG_CLEAN_SIZE) // 90,881-byte file size
        System.arraycopy(entry, 0, efi, SHORT_DIRECTORY_ENTRY_OFFSET, entry.size)
    }

    private fun putLe16(target: ByteArray, offset: Int, value: Int) {
        target[offset] = (value and 0xFF).toByte()
        target[offset + 1] = ((value ushr 8) and 0xFF).toByte()
    }

    private fun putLe32(target: ByteArray, offset: Int, value: Int) {
        target[offset] = (value and 0xFF).toByte()
        target[offset + 1] = ((value ushr 8) and 0xFF).toByte()
        target[offset + 2] = ((value ushr 16) and 0xFF).toByte()
        target[offset + 3] = ((value ushr 24) and 0xFF).toByte()
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        val builder = StringBuilder(digest.size * 2)
        for (byte in digest) {
            val value = byte.toInt() and 0xFF
            builder.append(HEX_DIGITS[value ushr 4])
            builder.append(HEX_DIGITS[value and 0x0F])
        }
        return builder.toString()
    }
}
