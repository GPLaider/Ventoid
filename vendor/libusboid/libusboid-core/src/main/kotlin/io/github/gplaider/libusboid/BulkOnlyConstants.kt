package io.github.gplaider.libusboid

object BulkOnlyConstants {
    const val CBW_SIGNATURE = 0x43425355
    const val CSW_SIGNATURE = 0x53425355
    const val CBW_SIZE = 31
    const val CSW_SIZE = 13
    const val FLAG_IN = 0x80
    const val FLAG_OUT = 0x00
    const val CSW_STATUS_PASSED = 0x00
    const val CSW_STATUS_FAILED = 0x01
    const val CSW_STATUS_PHASE_ERROR = 0x02
    const val GET_MAX_LUN = 0xfe
    const val MASS_STORAGE_RESET = 0xff

    // Standard USB control request bitmasks (mirrors Android UsbConstants without Android dependency).
    const val USB_DIR_IN = 0x80
    const val USB_DIR_OUT = 0x00
    const val USB_TYPE_STANDARD = 0x00
    const val USB_TYPE_CLASS = 0x20
    const val USB_RECIP_INTERFACE = 0x01
    const val USB_RECIP_ENDPOINT = 0x02
    const val USB_REQ_CLEAR_FEATURE = 0x01
    const val USB_FEATURE_ENDPOINT_HALT = 0x00

    const val MIN_BLOCK_SIZE = 512
    const val MAX_BLOCK_SIZE = 65_536
}
