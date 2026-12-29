package com.ventoid.app

import com.ventoid.app.install.VentoyArchive
import com.ventoid.app.installer.VentoyConstants
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.Locale

/**
 * Shared source for boot.img, core.img and ventoy.disk.img in tests.
 *
 * The default is the checked-in image. VENTOID_TEST_ARCHIVE runs the same tests
 * on the verified import path. VENTOID_TEST_SYNTHETIC=true uses a small
 * nonbootable fixture for offline parser and layout tests only.
 *
 * The returned arrays are cached and must be treated as read-only; copy them
 * before patching (the tests that simulate older versions already do).
 */
object TestBootAssets {
    const val BOOT_IMG_PATH = "boot/boot.img"
    const val CORE_IMG_PATH = "boot/core.img"
    const val VENTOY_DISK_IMG_PATH = "ventoy/ventoy.disk.img"

    private const val ENV_ARCHIVE = "VENTOID_TEST_ARCHIVE"

    private class Assets(
        val bootImg: ByteArray,
        val coreImg: ByteArray,
        val ventoyDiskImg: ByteArray,
    )

    private val assets: Assets by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
        load()
    }

    fun read(relativePath: String): ByteArray {
        val loaded = assets
        return when (relativePath.replace('\\', '/').removePrefix("./")) {
            BOOT_IMG_PATH -> loaded.bootImg
            CORE_IMG_PATH -> loaded.coreImg
            VENTOY_DISK_IMG_PATH -> loaded.ventoyDiskImg
            else -> throw IllegalArgumentException("Unknown test boot asset: $relativePath")
        }
    }

    private val synthetic = System.getenv("VENTOID_TEST_SYNTHETIC")?.toBooleanStrict() ?: false

    fun requireBootableAssets() {
        check(!synthetic) { "A synthetic fixture cannot be used for boot image output" }
        assets // Validate before creating the output file.
    }

    private fun load(): Assets {
        val archivePath = System.getenv(ENV_ARCHIVE)
        if (synthetic) {
            check(archivePath.isNullOrBlank()) { "Choose either a synthetic fixture or an official archive" }
            return SyntheticFixture.build()
        }
        if (!archivePath.isNullOrBlank()) {
            return File(archivePath).inputStream().use { input ->
                val archive = VentoyArchive.read(input)
                Assets(archive.bootImg, archive.coreImg, archive.ventoyDiskImg)
            }
        }
        val root = listOf("src/main/assets", "app/src/main/assets", "../app/src/main/assets")
            .map(::File).firstOrNull { File(it, BOOT_IMG_PATH).isFile }
            ?: error("Cannot locate the bundled Ventoy images")
        return Assets(
            File(root, BOOT_IMG_PATH).readBytes(),
            File(root, CORE_IMG_PATH).readBytes(),
            File(root, VENTOY_DISK_IMG_PATH).readBytes(),
        )
    }

    private object SyntheticFixture {
        private const val SECTOR_SIZE = 512
        private const val BOOT_IMG_BYTES = 512
        private const val CORE_IMG_BYTES = 2047 * SECTOR_SIZE // 1,048,064
        private const val EFI_IMAGE_BYTES = 32 * 1024 * 1024
        private const val EFI_IMAGE_SECTORS = EFI_IMAGE_BYTES / SECTOR_SIZE // 65,536

        private const val FAT_COUNT = 2
        private const val RESERVED_SECTORS = 1
        private const val SECTORS_PER_CLUSTER = 1
        private const val FAT_SECTORS = 254
        private const val ROOT_ENTRY_COUNT = 512
        private const val DIR_ENTRY_BYTES = 32
        private const val ROOT_SECTORS = ROOT_ENTRY_COUNT * DIR_ENTRY_BYTES / SECTOR_SIZE // 32
        private const val FAT_START_SECTOR = RESERVED_SECTORS // 1
        private const val ROOT_START_SECTOR = FAT_START_SECTOR + FAT_COUNT * FAT_SECTORS // 509
        private const val DATA_START_SECTOR = ROOT_START_SECTOR + ROOT_SECTORS // 541

        private const val FAT16_EOC = 0xFFFF
        private const val GRUB_DIR_CLUSTER = 2
        private const val GRUB_CFG_CLUSTER = 3

        private const val ATTR_VOLUME_ID = 0x08
        private const val ATTR_DIRECTORY = 0x10
        private const val ATTR_ARCHIVE = 0x20

        private const val SYNTHETIC_VERSION = "1.1.19"

        fun build(): Assets {
            return Assets(
                bootImg = buildBootImg(),
                coreImg = buildCoreImg(),
                ventoyDiskImg = buildVentoyDiskImg(),
            )
        }

        private fun buildBootImg(): ByteArray {
            val boot = ByteArray(BOOT_IMG_BYTES)
            for (index in 0 until BOOT_IMG_BYTES - 2) {
                boot[index] = ((index * 37 + 11) and 0xFF).toByte()
            }
            putAscii(boot, 0, "VTOY-SYNTHETIC-BOOT")
            // GRUB i386-pc boot.img field: MBR layout puts core.img at LBA 1.
            putLe64(
                boot,
                VentoyConstants.BOOT_IMG_KERNEL_SECTOR_OFFSET,
                VentoyConstants.CORE_IMG_OFFSET_SECTOR_MBR,
            )
            boot[510] = VentoyConstants.MBR_SIGNATURE_55
            boot[511] = VentoyConstants.MBR_SIGNATURE_AA
            return boot
        }

        private fun buildCoreImg(): ByteArray {
            val core = ByteArray(CORE_IMG_BYTES)
            for (index in core.indices) {
                core[index] = ((index * 29 + 23) and 0xFF).toByte()
            }
            putAscii(core, 0, "VTOY-SYNTHETIC-CORE")
            // GRUB i386-pc diskboot block-list: data after LBA 1 diskboot starts at LBA 2.
            putLe64(
                core,
                VentoyConstants.CORE_IMG_BLOCKLIST_OFFSET,
                VentoyConstants.CORE_IMG_OFFSET_SECTOR_MBR + 1L,
            )
            return core
        }

        private fun buildVentoyDiskImg(): ByteArray {
            val image = ByteArray(EFI_IMAGE_BYTES)
            writeFat16BootSector(image)
            writeFat(image, fatIndex = 0)
            writeFat(image, fatIndex = 1)
            writeRootDirectory(image)
            writeGrubDirectory(image)
            writeGrubCfg(image)
            return image
        }

        private fun writeFat16BootSector(image: ByteArray) {
            image[0] = 0xEB.toByte()
            image[1] = 0x3C.toByte()
            image[2] = 0x90.toByte()
            putAscii(image, 3, "VTOYFAT ")
            putLe16(image, 11, SECTOR_SIZE)
            image[13] = SECTORS_PER_CLUSTER.toByte()
            putLe16(image, 14, RESERVED_SECTORS)
            image[16] = FAT_COUNT.toByte()
            putLe16(image, 17, ROOT_ENTRY_COUNT)
            putLe16(image, 19, 0) // 65,536 sectors needs the 32-bit total field.
            image[21] = 0xF8.toByte()
            putLe16(image, 22, FAT_SECTORS)
            putLe16(image, 24, 63)
            putLe16(image, 26, 255)
            putLe32(image, 28, 0)
            putLe32(image, 32, EFI_IMAGE_SECTORS)
            image[36] = 0x29.toByte()
            putLe32(image, 39, 0x56544F59) // "VTOY"
            fatShortName("VTOYEFI").copyInto(image, 43)
            putAscii(image, 54, "FAT16   ")
            putAscii(image, 62, "VTOY SYNTHETIC FAT16")
            image[510] = VentoyConstants.MBR_SIGNATURE_55
            image[511] = VentoyConstants.MBR_SIGNATURE_AA
        }

        private fun writeFat(image: ByteArray, fatIndex: Int) {
            val fatOffset = (FAT_START_SECTOR + fatIndex * FAT_SECTORS) * SECTOR_SIZE
            putLe16(image, fatOffset + 0 * 2, 0xFFF8)
            putLe16(image, fatOffset + 1 * 2, FAT16_EOC)
            putLe16(image, fatOffset + GRUB_DIR_CLUSTER * 2, FAT16_EOC)
            putLe16(image, fatOffset + GRUB_CFG_CLUSTER * 2, FAT16_EOC)
        }

        private fun writeRootDirectory(image: ByteArray) {
            val rootOffset = ROOT_START_SECTOR * SECTOR_SIZE
            writeDirectoryEntry(
                image = image,
                offset = rootOffset,
                shortName = fatShortName("VTOYEFI"),
                attributes = ATTR_VOLUME_ID,
                firstCluster = 0,
                fileSize = 0,
            )
            writeDirectoryEntry(
                image = image,
                offset = rootOffset + DIR_ENTRY_BYTES,
                shortName = fatShortName("GRUB"),
                attributes = ATTR_DIRECTORY,
                firstCluster = GRUB_DIR_CLUSTER,
                fileSize = 0,
            )
        }

        private fun writeGrubDirectory(image: ByteArray) {
            val cfg = grubCfgBytes()
            writeDirectoryEntry(
                image = image,
                offset = clusterOffset(GRUB_DIR_CLUSTER),
                shortName = fatShortName("GRUB", "CFG"),
                attributes = ATTR_ARCHIVE,
                firstCluster = GRUB_CFG_CLUSTER,
                fileSize = cfg.size,
            )
        }

        private fun writeGrubCfg(image: ByteArray) {
            val cfg = grubCfgBytes()
            cfg.copyInto(image, clusterOffset(GRUB_CFG_CLUSTER))
        }

        private fun grubCfgBytes(): ByteArray {
            return "set VENTOY_VERSION=\"$SYNTHETIC_VERSION\"\n".toByteArray(StandardCharsets.US_ASCII)
        }

        private fun writeDirectoryEntry(
            image: ByteArray,
            offset: Int,
            shortName: ByteArray,
            attributes: Int,
            firstCluster: Int,
            fileSize: Int,
        ) {
            require(shortName.size == 11) { "FAT short name must be 11 bytes" }
            shortName.copyInto(image, offset)
            image[offset + 11] = attributes.toByte()
            putLe16(image, offset + 26, firstCluster)
            putLe32(image, offset + 28, fileSize)
        }

        private fun clusterOffset(cluster: Int): Int {
            return (DATA_START_SECTOR + (cluster - 2) * SECTORS_PER_CLUSTER) * SECTOR_SIZE
        }

        private fun fatShortName(base: String, extension: String = ""): ByteArray {
            val shortName = base.uppercase(Locale.US).take(8).padEnd(8, ' ') +
                extension.uppercase(Locale.US).take(3).padEnd(3, ' ')
            return shortName.toByteArray(StandardCharsets.US_ASCII)
        }

        private fun putAscii(target: ByteArray, offset: Int, text: String) {
            val bytes = text.toByteArray(StandardCharsets.US_ASCII)
            bytes.copyInto(target, offset, 0, minOf(bytes.size, target.size - offset))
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

        private fun putLe64(target: ByteArray, offset: Int, value: Long) {
            for (index in 0 until 8) {
                target[offset + index] = ((value ushr (index * 8)) and 0xFF).toByte()
            }
        }
    }
}
