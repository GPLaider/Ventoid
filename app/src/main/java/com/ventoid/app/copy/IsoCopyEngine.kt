package com.ventoid.app.copy

import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.Locale

interface IsoCopyTarget {
    val tempFileName: String
    val tempFileNameConfirmed: Boolean get() = true
    fun openOutput(): OutputStream
    fun openReadbackInput(): InputStream
    fun commitRename(finalFileName: String): Boolean
    fun deleteTemp(): Boolean
}

/** Pure JVM streaming copier with optional readback verification and cancel cleanup. */
object IsoCopyEngine {
    const val DEFAULT_CHUNK_SIZE_BYTES = 1024 * 1024

    fun copy(
        sourceName: String,
        sourceSizeBytes: Long,
        openSource: () -> InputStream,
        target: IsoCopyTarget,
        options: IsoCopyOptions = IsoCopyOptions(),
        chunkSizeBytes: Int = DEFAULT_CHUNK_SIZE_BYTES,
        isCancelled: () -> Boolean = { false },
        onProgress: (IsoCopyProgress) -> Unit = {},
    ): IsoCopyResult {
        require(chunkSizeBytes > 0) { "chunkSizeBytes must be positive: $chunkSizeBytes" }

        val digest = MessageDigest.getInstance("SHA-256")
        var input: InputStream? = null
        var output: OutputStream? = null
        var readback: InputStream? = null

        fun closeStreams() {
            runCatching { readback?.close() }
            readback = null
            runCatching { output?.close() }
            output = null
            runCatching { input?.close() }
            input = null
        }

        fun cleanup(): Boolean {
            closeStreams()
            return runCatching { target.deleteTemp() }.getOrDefault(false)
        }

        fun throwCancelled(): Nothing {
            val cleaned = cleanup()
            throw IsoCopyCancelledException(cleaned, disclosedPartialName(target))
        }

        fun throwVerification(message: String): Nothing {
            val cleaned = cleanup()
            throw IsoCopyVerificationException(message, cleaned, disclosedPartialName(target))
        }

        try {
            if (isCancelled()) throwCancelled()

            val activeInput = openSource()
            input = activeInput
            val activeOutput = target.openOutput()
            output = activeOutput

            val buffer = ByteArray(chunkSizeBytes)
            var copied = 0L
            while (true) {
                if (isCancelled()) throwCancelled()
                val read = activeInput.read(buffer)
                if (read < 0) break
                if (read == 0) continue
                activeOutput.write(buffer, 0, read)
                digest.update(buffer, 0, read)
                copied += read
                onProgress(IsoCopyProgress(IsoCopyPhase.COPYING, copied, sourceSizeBytes))
            }
            activeInput.close()
            input = null
            activeOutput.close()
            output = null

            val sourceSha256 = formatDigest(digest.digest())
            if (copied != sourceSizeBytes) {
                throwVerification("Copied $copied bytes but expected $sourceSizeBytes bytes")
            }

            val expected = options.expectedSha256?.trim()?.takeIf { it.isNotEmpty() }
            var expectedSha256Matched: Boolean? = null
            if (expected != null) {
                val matched = sourceSha256.equals(expected, ignoreCase = true)
                expectedSha256Matched = matched
                if (!matched) {
                    throwVerification(
                        "SHA-256 mismatch: expected $expected but source was $sourceSha256",
                    )
                }
            }

            var readbackVerified = false
            if (options.verifyReadback) {
                val verifyDigest = MessageDigest.getInstance("SHA-256")
                var verified = 0L
                val activeReadback = target.openReadbackInput()
                readback = activeReadback
                while (true) {
                    if (isCancelled()) throwCancelled()
                    val read = activeReadback.read(buffer)
                    if (read < 0) break
                    if (read == 0) continue
                    verifyDigest.update(buffer, 0, read)
                    verified += read
                    onProgress(IsoCopyProgress(IsoCopyPhase.VERIFYING, verified, sourceSizeBytes))
                    if (verified > sourceSizeBytes) {
                        throwVerification(
                            "Readback returned more than the expected $sourceSizeBytes bytes",
                        )
                    }
                }
                runCatching { activeReadback.close() }
                readback = null
                if (verified != sourceSizeBytes) {
                    throwVerification(
                        "Readback returned $verified bytes but expected $sourceSizeBytes bytes",
                    )
                }
                val readbackSha256 = formatDigest(verifyDigest.digest())
                if (!readbackSha256.equals(sourceSha256, ignoreCase = true)) {
                    throwVerification(
                        "Readback SHA-256 $readbackSha256 did not match source $sourceSha256",
                    )
                }
                readbackVerified = true
            }

            if (!target.commitRename(sourceName)) {
                val cleaned = cleanup()
                throw IsoCopyIOException(
                    "Could not finalize destination file",
                    cleaned,
                    disclosedPartialName(target),
                )
            }

            return IsoCopyResult(
                finalFileName = sourceName,
                bytesCopied = copied,
                sourceSha256 = sourceSha256,
                readbackVerified = readbackVerified,
                expectedSha256Matched = expectedSha256Matched,
            )
        } catch (error: IsoCopyCancelledException) {
            throw error
        } catch (error: IsoCopyVerificationException) {
            throw error
        } catch (error: IsoCopyIOException) {
            throw error
        } catch (error: Exception) {
            val cleaned = cleanup()
            throw IsoCopyIOException(
                error.message ?: error.javaClass.simpleName,
                cleaned,
                disclosedPartialName(target),
                error,
            )
        }
    }

    private fun disclosedPartialName(target: IsoCopyTarget): String =
        if (target.tempFileNameConfirmed) target.tempFileName else ""

    internal fun formatDigest(digest: ByteArray): String =
        digest.joinToString(separator = "") { byte -> "%02x".format(Locale.US, byte) }
            .uppercase(Locale.US)
}
