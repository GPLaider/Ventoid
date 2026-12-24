package io.github.gplaider.libusboid

import java.io.IOException

/**
 * The drive rejected SCSI SYNCHRONIZE CACHE, so libusboid cannot confirm that
 * written data reached the media.
 *
 * Thrown by [ScsiBlockDevice.requireCacheSyncSupported] before any data write.
 * A verified write synchronizes after overwriting data, so such a drive would
 * report the same rejection only after bytes had already changed.
 */
class CacheSyncUnsupportedException(
    message: String,
    cause: Throwable? = null,
) : IOException(message, cause)
