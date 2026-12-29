package com.ventoid.app.install

import android.content.Context
import com.ventoid.app.BuildConfig
import com.ventoid.app.installer.UpdateTarget
import com.ventoid.app.installer.VentoyInstaller
import com.ventoid.app.installer.VentoyUpdateResult
import com.ventoid.app.installer.VentoyUpdater
import com.ventoid.app.operation.checkedCapacityBytes
import com.ventoid.app.usb.UsbDeviceItem
import com.ventoid.app.usb.UsbMassStorageHelper
import com.ventoid.app.usb.ConnectedBlockDevice
import java.io.IOException

class VentoyInstallCoordinator(
    private val context: Context,
) {
    suspend fun install(
        device: UsbDeviceItem,
        partitionScheme: PartitionScheme,
        reserveSectors: Long = 0L,
        expectedCapacity: Long? = null,
        isConnected: () -> Boolean = { true },
        onProgress: (InstallProgress) -> Unit,
    ) {
        check(!BuildConfig.UPDATE_ONLY) { "Fresh installation is disabled in this build" }
        onProgress(InstallProgress.Log(InstallMessage.Starting))

        try {
            val assets = InstallerAssets.load(context)
            if (assets.secureBootSupport.supported) {
                onProgress(InstallProgress.Log(InstallMessage.SecureBootVerified))
            } else {
                onProgress(InstallProgress.Log(InstallMessage.SecureBootUnavailable))
            }
            UsbMassStorageHelper.openBlockDevice(context, device).use { session ->
                val blockDevice = ConnectedBlockDevice(session.blockDevice, isConnected)
                val capacity = checkedCapacityBytes(blockDevice.blocks, blockDevice.blockSize)
                if (expectedCapacity != null && expectedCapacity != capacity) {
                    throw IOException("Drive capacity changed after confirmation")
                }
                VentoyInstaller(blockDevice).install(
                    bootImg = assets.bootImg,
                    coreImg = assets.coreImg,
                    ventoyDiskImg = assets.ventoyDiskImg,
                    useGpt = partitionScheme.useGpt,
                    reserveSectors = reserveSectors,
                ) { step, current, total ->
                    onProgress(
                        InstallProgress.Step(
                            stage = InstallStage.fromInstallerStep(step),
                            current = current,
                            total = total,
                        )
                    )
                }
            }
            if (!isConnected()) throw IOException("Drive disconnected")
            onProgress(InstallProgress.Step(InstallStage.VERIFY, 1, 1))
            onProgress(InstallProgress.Log(InstallMessage.WriteProtectTip))
            onProgress(InstallProgress.Log(InstallMessage.Success))
        } catch (e: IOException) {
            onProgress(InstallProgress.Failure(e))
            throw e
        } catch (e: SecurityException) {
            onProgress(InstallProgress.Failure(e))
            throw e
        } catch (e: Exception) {
            onProgress(InstallProgress.Failure(e))
            throw e
        }
    }

    /**
     * Non-destructive update: rewrites only the boot code, core image, and VTOYEFI
     * payload. The data partition with the user's ISO files stays untouched.
     */
    suspend fun update(
        device: UsbDeviceItem,
        confirmedTarget: UpdateTarget? = null,
        isConnected: () -> Boolean = { true },
        onProgress: (InstallProgress) -> Unit,
    ): VentoyUpdateResult {
        check(!BuildConfig.UPDATE_ONLY || confirmedTarget != null) { "Update confirmation is required" }
        onProgress(InstallProgress.Log(InstallMessage.UpdateStarting))

        try {
            val assets = InstallerAssets.load(context)
            if (assets.secureBootSupport.supported) {
                onProgress(InstallProgress.Log(InstallMessage.SecureBootVerified))
            } else {
                onProgress(InstallProgress.Log(InstallMessage.SecureBootUnavailable))
            }
            val result = UsbMassStorageHelper.openBlockDevice(context, device).use { session ->
                checkedCapacityBytes(session.blockDevice.blocks, session.blockDevice.blockSize)
                val updateResult = VentoyUpdater(
                    ConnectedBlockDevice(session.blockDevice, isConnected), confirmedTarget,
                ).update(
                    bootImg = assets.bootImg,
                    coreImg = assets.coreImg,
                    ventoyDiskImg = assets.ventoyDiskImg,
                ) { step, current, total ->
                    onProgress(
                        InstallProgress.Step(
                            stage = InstallStage.fromInstallerStep(step),
                            current = current,
                            total = total,
                        )
                    )
                }
                updateResult
            }
            if (!isConnected()) throw IOException("Drive disconnected")
            onProgress(InstallProgress.Step(InstallStage.VERIFY, 1, 1))
            onProgress(InstallProgress.Log(InstallMessage.UpdateSuccess))
            return result
        } catch (e: IOException) {
            onProgress(InstallProgress.Failure(e))
            throw e
        } catch (e: SecurityException) {
            onProgress(InstallProgress.Failure(e))
            throw e
        } catch (e: Exception) {
            onProgress(InstallProgress.Failure(e))
            throw e
        }
    }
}

sealed interface InstallProgress {
    data class Log(val message: InstallMessage) : InstallProgress
    data class Step(val stage: InstallStage, val current: Long, val total: Long) : InstallProgress
    data class Failure(val error: Throwable) : InstallProgress
}

enum class InstallStage {
    MBR,
    CORE,
    PARTITION_1,
    VENTOY,
    VERIFY,
    UNKNOWN,
    ;

    companion object {
        fun fromInstallerStep(step: String): InstallStage {
            return when (step.lowercase()) {
                "mbr" -> MBR
                "core" -> CORE
                "part1" -> PARTITION_1
                "ventoy" -> VENTOY
                "verify" -> VERIFY
                else -> UNKNOWN
            }
        }
    }
}

enum class InstallMessage {
    Starting,
    UpdateStarting,
    Success,
    UpdateSuccess,
    WriteProtectTip,
    SecureBootVerified,
    SecureBootUnavailable,
}
