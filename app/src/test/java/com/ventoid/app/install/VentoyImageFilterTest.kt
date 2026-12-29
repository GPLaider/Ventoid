package com.ventoid.app.install

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Paths
import java.security.MessageDigest

class VentoyImageFilterTest {
    @Test
    fun rejectsWrongSizesBeforeMutation() {
        val wrongSizes = intArrayOf(0, 1, 512, 1_024, IMAGE_SIZE - 1, IMAGE_SIZE + 1)
        for (size in wrongSizes) {
            val image = ByteArray(size)
            fillPattern(image)
            val before = sha256Hex(image)
            assertThrows(IOException::class.java) {
                VentoyImageFilter.cleanInPlace(image)
            }
            assertEquals(before, sha256Hex(image), "Image mutated before size rejection for size $size")
        }
    }

    @Test
    fun rejectsEqualSizedGarbageBeforeMutation() {
        val image = ByteArray(IMAGE_SIZE)
        fillPattern(image)
        val before = sha256Hex(image)
        assertThrows(IOException::class.java) {
            VentoyImageFilter.cleanInPlace(image)
        }
        assertEquals(before, sha256Hex(image), "Equal-sized garbage was mutated before rejection")
    }

    /**
     * Optional verification against a real official Ventoy 1.1.19 VTOYEFI partition supplied
     * outside the repository via VENTOID_TEST_RAW_EFI. No raw image is checked in.
     */
    @Test
    fun optionalRawEfiPartition() {
        val rawPath = System.getenv("VENTOID_TEST_RAW_EFI") ?: ""
        if (rawPath.isBlank()) {
            assumeTrue(false, "VENTOID_TEST_RAW_EFI is not set")
            return
        }

        val efi = Files.readAllBytes(Paths.get(rawPath))
        assertEquals(IMAGE_SIZE, efi.size, "External VTOYEFI partition has unexpected size")
        assertEquals(
            EXPECTED_INPUT_SHA256,
            sha256Hex(efi),
            "External VTOYEFI partition is not the verified Ventoy 1.1.19 image"
        )

        // Determine the free-cluster set expected after the fixed FAT updates, without copying
        // the partition. Clusters 2 and 180 become allocated; the listed ranges become free.
        val freeAfter = BooleanArray(LAST_CLUSTER + 1)
        for (cluster in FIRST_CLUSTER..LAST_CLUSTER) {
            freeAfter[cluster] = readFat(efi, FAT_TABLE_1_OFFSET, cluster) == 0
        }
        freeAfter[GRUB_HEAD_CLUSTER] = false
        freeAfter[GRUB_TAIL_END_CLUSTER] = false
        for (range in FREED_CLUSTER_RANGES) {
            for (cluster in range) {
                freeAfter[cluster] = true
            }
        }

        var expectedFreeCount = 0
        for (cluster in FIRST_CLUSTER..LAST_CLUSTER) {
            if (freeAfter[cluster]) {
                expectedFreeCount++
            }
        }
        assertEquals(
            EXPECTED_FREE_CLUSTERS,
            expectedFreeCount,
            "External image has an unexpected number of free clusters"
        )

        // Exclude every byte range that cleanInPlace is allowed to change. Everything else must
        // be identical before and after cleaning; hashes avoid a whole-partition copy.
        val excluded = mutableListOf<IntRange>()
        var cluster = FIRST_CLUSTER
        while (cluster <= LAST_CLUSTER) {
            if (freeAfter[cluster]) {
                val startCluster = cluster
                while (cluster <= LAST_CLUSTER && freeAfter[cluster]) {
                    cluster++
                }
                val endCluster = cluster - 1
                excluded += clusterOffset(startCluster)..(clusterOffset(endCluster) + CLUSTER_SIZE - 1)
            } else {
                cluster++
            }
        }
        val headStart = clusterOffset(GRUB_HEAD_CLUSTER)
        excluded += headStart..(headStart + GRUB_HEAD_SIZE - 1)
        val tailStart = clusterOffset(GRUB_CFG_START_CLUSTER)
        val tailLength = GRUB_CFG_CLEAN_SIZE - GRUB_HEAD_SIZE
        excluded += tailStart..(tailStart + tailLength - 1)
        val shortEntryEnd =
            SHORT_DIRECTORY_ENTRY_OFFSET + SHORT_DIRECTORY_ENTRY_SIZE - 1
        excluded += SHORT_DIRECTORY_ENTRY_OFFSET..shortEntryEnd
        for (offset in DELETED_ENTRY_OFFSETS) {
            excluded += offset..offset
        }
        for (table in intArrayOf(FAT_TABLE_1_OFFSET, FAT_TABLE_2_OFFSET)) {
            val headEntry = table + GRUB_HEAD_CLUSTER * 2
            excluded += headEntry..(headEntry + 1)
            val tailEntry = table + GRUB_TAIL_END_CLUSTER * 2
            excluded += tailEntry..(tailEntry + 1)
            for (range in FREED_CLUSTER_RANGES) {
                excluded += (table + range.first * 2)..(table + range.last * 2 + 1)
            }
        }
        val preservedExclusions = mergeRanges(excluded)
        val preservedBefore = digestOutside(efi, preservedExclusions)

        VentoyImageFilter.cleanInPlace(efi)

        assertEquals(EXPECTED_OUTPUT_SHA256, sha256Hex(efi), "Cleaned partition SHA-256 mismatch")
        assertEquals(
            preservedBefore,
            digestOutside(efi, preservedExclusions),
            "Bytes outside the fixed cleanup mapping were modified"
        )

        assertFatCopiesMatch(efi)
        for (table in intArrayOf(FAT_TABLE_1_OFFSET, FAT_TABLE_2_OFFSET)) {
            assertEquals(4, readFat(efi, table, GRUB_HEAD_CLUSTER), "Cluster 2 link in FAT at $table")
            assertEquals(
                0xFFFF,
                readFat(efi, table, GRUB_TAIL_END_CLUSTER),
                "Cluster 180 EOC in FAT at $table"
            )
            for (range in FREED_CLUSTER_RANGES) {
                for (c in range) {
                    assertEquals(0, readFat(efi, table, c), "Cluster $c not freed in FAT at $table")
                }
            }
        }

        var freeCountAfter = 0
        for (c in FIRST_CLUSTER..LAST_CLUSTER) {
            if (readFat(efi, FAT_TABLE_1_OFFSET, c) == 0) {
                freeCountAfter++
                assertTrue(
                    isZero(efi, clusterOffset(c), CLUSTER_SIZE),
                    "Free cluster $c was not completely zeroed"
                )
            }
        }
        assertEquals(
            EXPECTED_FREE_CLUSTERS,
            freeCountAfter,
            "Cleaned image has an unexpected number of free clusters"
        )

        for (offset in DELETED_ENTRY_OFFSETS) {
            assertEquals(0xE5, efi[offset].toInt() and 0xFF, "Entry at $offset was not marked deleted")
        }

        val digestAfterFirst = sha256Hex(efi)
        assertThrows(IOException::class.java) {
            VentoyImageFilter.cleanInPlace(efi)
        }
        assertEquals(digestAfterFirst, sha256Hex(efi), "Repeat filtering mutated the cleaned image")
    }

    private fun assertFatCopiesMatch(efi: ByteArray) {
        for (index in 0 until FAT_TABLE_SIZE) {
            val first = efi[FAT_TABLE_1_OFFSET + index]
            val second = efi[FAT_TABLE_2_OFFSET + index]
            if (first != second) {
                assertEquals(
                    first,
                    second,
                    "FAT copies differ at table byte $index"
                )
            }
        }
    }

    private fun fillPattern(bytes: ByteArray) {
        for (index in bytes.indices) {
            bytes[index] = ((index * 31 + 7) and 0xFF).toByte()
        }
    }

    private fun readFat(efi: ByteArray, tableOffset: Int, cluster: Int): Int {
        val offset = tableOffset + cluster * 2
        val low = efi[offset].toInt() and 0xFF
        val high = efi[offset + 1].toInt() and 0xFF
        return low or (high shl 8)
    }

    private fun clusterOffset(cluster: Int): Int =
        DATA_START_OFFSET + (cluster - FIRST_CLUSTER) * CLUSTER_SIZE

    private fun isZero(bytes: ByteArray, start: Int, length: Int): Boolean {
        val end = start + length
        for (index in start until end) {
            if (bytes[index] != 0.toByte()) {
                return false
            }
        }
        return true
    }

    private fun mergeRanges(ranges: List<IntRange>): List<IntRange> {
        if (ranges.isEmpty()) {
            return emptyList()
        }
        val sorted = ranges.sortedWith(compareBy<IntRange> { it.first }.thenBy { it.last })
        val merged = ArrayList<IntRange>(sorted.size)
        var start = sorted[0].first
        var end = sorted[0].last
        for (index in 1 until sorted.size) {
            val range = sorted[index]
            if (range.first <= end + 1) {
                if (range.last > end) {
                    end = range.last
                }
            } else {
                merged.add(start..end)
                start = range.first
                end = range.last
            }
        }
        merged.add(start..end)
        return merged
    }

    private fun digestOutside(bytes: ByteArray, excluded: List<IntRange>): String {
        val digest = MessageDigest.getInstance("SHA-256")
        var position = 0
        for (range in excluded) {
            if (range.first > position) {
                digest.update(bytes, position, range.first - position)
            }
            val endExclusive = range.last + 1
            if (endExclusive > position) {
                position = endExclusive
            }
        }
        if (position < bytes.size) {
            digest.update(bytes, position, bytes.size - position)
        }
        return hex(digest.digest())
    }

    private fun sha256Hex(bytes: ByteArray): String =
        hex(MessageDigest.getInstance("SHA-256").digest(bytes))

    private fun hex(bytes: ByteArray): String {
        val builder = StringBuilder(bytes.size * 2)
        for (byte in bytes) {
            val value = byte.toInt() and 0xFF
            builder.append(HEX_DIGITS[value ushr 4])
            builder.append(HEX_DIGITS[value and 0x0F])
        }
        return builder.toString()
    }

    private companion object {
        const val IMAGE_SIZE = 33_554_432
        const val EXPECTED_INPUT_SHA256 =
            "3fa7895d8128cd9965e674c8eeb01737d20e3271ee3f9888e2715840139b6d4f"
        const val EXPECTED_OUTPUT_SHA256 =
            "2d5497ef9b0d3858cf1c8bd0152f7c07d64fb6a743f5a4e38056b3b09865fa7d"
        const val CLUSTER_SIZE = 512
        const val FAT_TABLE_1_OFFSET = 512
        const val FAT_TABLE_2_OFFSET = 130_560
        const val FAT_TABLE_SIZE = 130_048
        const val FIRST_CLUSTER = 2
        const val LAST_CLUSTER = 64_996
        const val DATA_START_OFFSET = 276_992
        const val GRUB_CFG_START_CLUSTER = 4
        const val GRUB_HEAD_CLUSTER = 2
        const val GRUB_TAIL_END_CLUSTER = 180
        const val GRUB_HEAD_SIZE = 512
        const val GRUB_CFG_CLEAN_SIZE = 90_881
        const val SHORT_DIRECTORY_ENTRY_OFFSET = 277_568
        const val SHORT_DIRECTORY_ENTRY_SIZE = 32
        const val EXPECTED_FREE_CLUSTERS = 12_300
        const val HEX_DIGITS = "0123456789abcdef"
        val FREED_CLUSTER_RANGES = arrayOf(
            181..183,
            16_105..17_969,
            18_645..19_274,
            19_277..20_202,
            20_380..20_431
        )
        val DELETED_ENTRY_OFFSETS = intArrayOf(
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
    }
}
