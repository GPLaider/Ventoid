package com.ventoid.app.operation

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.ventoid.app.BuildConfig
import com.ventoid.app.InstallProgressPresenter
import com.ventoid.app.MainActivity
import com.ventoid.app.R
import com.ventoid.app.copy.IsoCopyCancelledException
import com.ventoid.app.copy.IsoCopyEngine
import com.ventoid.app.copy.IsoCopyIOException
import com.ventoid.app.copy.IsoCopyJob
import com.ventoid.app.copy.IsoCopyOptions
import com.ventoid.app.copy.IsoCopyPhase
import com.ventoid.app.copy.IsoCopyPreflight
import com.ventoid.app.copy.IsoCopyPreflightResult
import com.ventoid.app.copy.IsoCopyProgress
import com.ventoid.app.copy.IsoCopyResult
import com.ventoid.app.copy.IsoCopyVerificationException
import com.ventoid.app.copy.IsoSource
import com.ventoid.app.copy.SafDocumentAccess
import com.ventoid.app.install.InstallMessage
import com.ventoid.app.install.InstallProgress
import com.ventoid.app.install.InstallStage
import com.ventoid.app.install.InstallerAssets
import com.ventoid.app.install.TransferMeter
import com.ventoid.app.install.VentoyInstallCoordinator
import com.ventoid.app.inspect.DriveInspector
import com.ventoid.app.inspect.DriveReport
import com.ventoid.app.usb.ConnectedBlockDevice
import com.ventoid.app.usb.UsbMassStorageHelper
import com.ventoid.app.util.VentoidFileLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.Locale

/** Owns USB sessions independently of any Activity; killed processes never replay destructive work. */
class UsbOperationService : Service() {
    companion object {
        private const val CHANNEL = "usb_operations"
        private const val NOTIFICATION = 41
        private const val POST_INSTALL_NOTIFICATION = NOTIFICATION + 1
        private const val EXTRA_ID = "operation_id"
        private const val ACTION_ATTACH_SOURCE_GRANT = "com.ventoid.app.action.ATTACH_SOURCE_GRANT"

        internal fun buildStartIntent(context: Context, id: Long, request: UsbRequest?): Intent {
            val intent = Intent(context, UsbOperationService::class.java).putExtra(EXTRA_ID, id)
            val job = request?.isoCopy
            if (request?.action == UsbAction.COPY_ISO && job != null) {
                // Carry the destination tree grant with the service start so it stays valid even
                // if the Activity finishes or recreates while the copy runs in the background.
                // Prefix access covers descendant document URIs created below the tree.
                // The source document is read-only, so its grant travels separately; AMS validates
                // every URI in a clip against all grant flags and would reject a write grant on it.
                val treeUri = Uri.parse(job.treeUri)
                intent.clipData = ClipData.newRawUri("iso-copy-destination", treeUri)
                intent.addFlags(
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                        Intent.FLAG_GRANT_PREFIX_URI_PERMISSION,
                )
            }
            return intent
        }

        internal fun buildSourceReadGrantIntent(context: Context, id: Long, job: IsoCopyJob): Intent {
            val intent = Intent(context, UsbOperationService::class.java)
                .setAction(ACTION_ATTACH_SOURCE_GRANT)
                .putExtra(EXTRA_ID, id)
            intent.clipData = ClipData.newRawUri("iso-copy-source", Uri.parse(job.sourceUri))
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            return intent
        }

        internal fun mapFailureDetail(
            error: Throwable,
            onCacheSyncUnsupported: () -> String,
            onUnsupportedSectorSize: (Int) -> String,
            recoveryHint: (ErrorCode) -> String = { "" },
        ): String {
            val classified = OperationErrorClassifier.classify(error)
            val detail = when (classified.code) {
                ErrorCode.E_CACHE_SYNC -> onCacheSyncUnsupported()
                ErrorCode.E_SECTOR_SIZE -> onUnsupportedSectorSize(classified.sectorSizeBytes ?: 0)
                else -> classified.rawMessage
            }
            return OperationErrorClassifier.formatDetail(classified, detail, recoveryHint(classified.code))
        }

        private fun recoveryHintRes(code: ErrorCode): Int = when (code) {
            ErrorCode.E_CACHE_SYNC -> R.string.error_hint_cache_sync
            ErrorCode.E_SECTOR_SIZE -> R.string.error_hint_sector_size
            ErrorCode.E_DISCONNECTED -> R.string.error_hint_disconnected
            ErrorCode.E_CAPACITY -> R.string.error_hint_capacity
            ErrorCode.E_VERIFICATION -> R.string.error_hint_verification
            ErrorCode.E_PERMISSION -> R.string.error_hint_permission
            ErrorCode.E_UNKNOWN -> R.string.error_hint_unknown
        }

        internal fun start(context: Context, id: Long) {
            val state = UsbOperationStore.state.value
            if (state.id != id || !state.busy || state.waitingPermission || state.awaitingConfirmation) return
            var sourceGrantSent = false
            try {
                // UI/USB-permission-dialog initiated only. Promote before opening USB. Using
                // startService lets a failed promotion stop cleanly (including a detach race)
                // rather than leaving Android waiting for an impossible startForeground call.
                // Background-start restrictions fail the pending request; they never replay it.
                val request = state.request
                val sourceJob = request?.takeIf { it.action == UsbAction.COPY_ISO }?.isoCopy
                if (sourceJob != null) {
                    context.startService(buildSourceReadGrantIntent(context, id, sourceJob))
                    sourceGrantSent = true
                }
                context.startService(buildStartIntent(context, id, request))
            } catch (error: Exception) {
                if (state.request?.action == UsbAction.COPY_ISO) {
                    VentoidFileLogger.log("Operation $id: COPY_ISO start failed: ${sanitizedCopyFailure(error)}")
                } else {
                    VentoidFileLogger.log(error)
                }
                UsbOperationStore.cancelPending(
                    id,
                    StatusText(R.string.operation_start_failed, listOf(error.message ?: error.javaClass.simpleName)),
                    failed = true,
                    errorCode = OperationErrorClassifier.classify(error).code,
                )
                if (sourceGrantSent) {
                    runCatching { context.stopService(Intent(context, UsbOperationService::class.java)) }
                }
            }
        }

        private fun sanitizedCopyFailure(error: Throwable): String {
            val classes = mutableListOf<String>()
            var current: Throwable? = error
            var depth = 0
            while (current != null && depth < 8) {
                classes += current.javaClass.simpleName
                current = current.cause
                depth++
            }
            val outcome = when (error) {
                is IsoCopyCancelledException -> "cancelled, partialCleaned=${error.partialCleaned}"
                is IsoCopyVerificationException -> "verification, partialCleaned=${error.partialCleaned}"
                is IsoCopyIOException -> "copy-io, partialCleaned=${error.partialCleaned}"
                else -> "other"
            }
            return "error=${classes.joinToString("<")}, outcome=$outcome"
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var wakeLock: PowerManager.WakeLock? = null
    private var activeId: Long? = null
    private var lastNotificationAt = 0L
    private val detachReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            @Suppress("DEPRECATION")
            val device = intent?.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE) ?: return
            UsbOperationStore.detached(device.deviceName)
        }
    }

    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= 26) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL, getString(R.string.operation_channel), NotificationManager.IMPORTANCE_LOW),
            )
        }
        ContextCompat.registerReceiver(
            this, detachReceiver, IntentFilter(UsbManager.ACTION_USB_DEVICE_DETACHED),
            ContextCompat.RECEIVER_EXPORTED,
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val id = intent?.getLongExtra(EXTRA_ID, -1) ?: -1
        if (intent?.action == ACTION_ATTACH_SOURCE_GRANT) {
            val current = UsbOperationStore.state.value
            if (activeId == null && (!current.busy || current.id != id)) {
                stopSelfResult(startId)
            }
            return START_NOT_STICKY
        }
        val request = UsbOperationStore.claim(id)
        if (request == null) {
            if (activeId == null) stopSelfResult(startId)
            return START_NOT_STICKY
        }
        if (BuildConfig.UPDATE_ONLY && request.action != UsbAction.INSPECT &&
            (request.action != UsbAction.UPDATE || request.updateTarget == null)
        ) {
            UsbOperationStore.finish(id, StatusText(R.string.update_only_unsupported), failed = true)
            stopSelfResult(startId)
            return START_NOT_STICKY
        }
        activeId = id
        try {
            val foregroundType = if (Build.VERSION.SDK_INT >= 29) {
                if (request.action == UsbAction.COPY_ISO) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
                } else {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
                }
            } else {
                0
            }
            ServiceCompat.startForeground(
                this, NOTIFICATION, notification(UsbOperationStore.state.value), foregroundType,
            )
            wakeLock = (getSystemService(POWER_SERVICE) as PowerManager)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Ventoid:UsbOperation").apply {
                    setReferenceCounted(false)
                    acquire(30 * 60 * 1000L)
                }
        } catch (error: Exception) {
            releaseForeground()
            UsbOperationStore.finish(
                id,
                StatusText(R.string.operation_start_failed, listOf(error.message ?: "")),
                failed = true,
                errorCode = OperationErrorClassifier.classify(error).code,
            )
            return START_NOT_STICKY
        }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            var report: DriveReport? = null
            var capacity: Long? = null
            var failure: Exception? = null
            var copyResult: IsoCopyResult? = null
            try {
                withContext(Dispatchers.IO) {
                    if (request.action == UsbAction.COPY_ISO) {
                        copyResult = copyIso(id, request)
                    } else {
                        val device = ensureDevicePresent(id, request)
                        VentoidFileLogger.log("Operation $id: ${request.action}, device=${request.deviceKey}, scheme=${request.scheme}, reserve=${request.reserveSectors}")
                        when (request.action) {
                            UsbAction.PREPARE -> {
                                UsbOperationStore.progress(id, StatusText(R.string.install_preflight))
                                val session = UsbMassStorageHelper.openBlockDevice(applicationContext, device)
                                try {
                                    capacity = checkedCapacityBytes(session.blockDevice.blocks, session.blockDevice.blockSize)
                                } finally {
                                    session.close()
                                }
                            }
                            UsbAction.INSPECT -> {
                                UsbOperationStore.progress(id, StatusText(R.string.inspect_progress))
                                report = inspect(id, request)
                            }
                            UsbAction.INSTALL, UsbAction.UPDATE -> {
                                val coordinator = VentoyInstallCoordinator(applicationContext)
                                val meter = TransferMeter()
                                val progress: (InstallProgress) -> Unit = { onProgress(id, it, meter) }
                                if (request.action == UsbAction.INSTALL) {
                                    coordinator.install(
                                        device = device, partitionScheme = request.scheme,
                                        reserveSectors = request.reserveSectors, expectedCapacity = request.expectedCapacity,
                                        isConnected = { UsbOperationStore.isConnected(id) }, onProgress = progress,
                                    )
                                } else {
                                    coordinator.update(
                                        device = device, confirmedTarget = request.updateTarget,
                                        isConnected = { UsbOperationStore.isConnected(id) },
                                        onProgress = progress,
                                    )
                                }
                                // Keep the reservation until readback analysis and session closure have finished.
                                report = inspect(id, request)
                                if (report?.ventoyDetected != true || report?.ventoyVersion == null ||
                                    report?.ventoyVersion != report?.bundledVersion
                                ) {
                                    throw IOException("Final analysis could not confirm the bundled Ventoy version")
                                }
                            }
                            UsbAction.COPY_ISO -> Unit
                        }
                        ensureDevicePresent(id, request)
                    }
                }
            } catch (error: Exception) {
                failure = error
                if (request.action == UsbAction.COPY_ISO) {
                    VentoidFileLogger.log("Operation $id: COPY_ISO failed: ${sanitizedCopyFailure(error)}")
                } else {
                    VentoidFileLogger.log(error)
                }
            }
            // Publish the result only after all USB sessions and service resources have been released.
            releaseForeground()
            val error = failure
            when {
                error is IsoCopyCancelledException -> UsbOperationStore.finish(
                    id,
                    when {
                        error.partialCleaned -> StatusText(R.string.copy_cancelled_cleaned)
                        error.partialName.isNotBlank() ->
                            StatusText(R.string.copy_cancelled_leftover, listOf(error.partialName))
                        else -> StatusText(R.string.copy_cancelled_leftover_unknown)
                    },
                    failed = !error.partialCleaned,
                    copyResult = copyResult,
                )
                error is IsoCopyVerificationException -> finishCopyFailure(
                    id, error, error.partialCleaned, error.partialName,
                )
                error is IsoCopyIOException -> finishCopyFailure(
                    id, error, error.partialCleaned, error.partialName,
                )
                error != null -> UsbOperationStore.finish(
                    id, StatusText(
                        when (request.action) {
                            UsbAction.PREPARE -> R.string.install_preflight_failed_with_reason
                            UsbAction.INSTALL -> R.string.install_failed_with_reason
                            UsbAction.INSPECT -> R.string.inspect_failed_with_reason
                            UsbAction.UPDATE -> R.string.update_failed_with_reason
                            UsbAction.COPY_ISO -> R.string.copy_failed_with_reason
                        }, listOf(if (request.action == UsbAction.COPY_ISO) copyFailureDetail(error) else failureDetail(error)),
                    ), failed = true,
                    errorCode = OperationErrorClassifier.classify(error).code,
                )
                request.action == UsbAction.COPY_ISO -> {
                    val result = copyResult
                    if (result == null) {
                        UsbOperationStore.finish(
                            id,
                            StatusText(R.string.copy_failed_with_reason, listOf("missing copy result")),
                            failed = true,
                        )
                    } else {
                        UsbOperationStore.finish(
                            id,
                            StatusText(
                                if (result.readbackVerified) R.string.copy_success_verified else R.string.copy_success,
                                listOf(result.finalFileName),
                            ),
                            copyResult = result,
                        )
                    }
                }
                capacity != null -> UsbOperationStore.awaitConfirmation(id, capacity!!)
                else -> {
                    val successText = StatusText(
                        when (request.action) {
                            UsbAction.INSTALL -> R.string.install_success_confirmed
                            UsbAction.UPDATE -> R.string.update_success_log
                            else -> R.string.inspect_done
                        }, if (request.action == UsbAction.INSTALL) listOf(report?.ventoyVersion ?: getString(R.string.inspect_version_unknown)) else emptyList(),
                    )
                    // Preference and notification errors must not turn a verified write into a failure.
                    if (UsbOperationStore.isConnected(id) &&
                        (request.action == UsbAction.INSTALL || request.action == UsbAction.UPDATE)
                    ) {
                        report?.let { verified ->
                            runCatching { LastPreparedStore.saveVerified(applicationContext, verified, request.action) }
                                .onFailure { VentoidFileLogger.log("Could not save the last preparation summary") }
                        }
                    }
                    UsbOperationStore.finish(id, successText, report)
                    val completed = UsbOperationStore.state.value
                    if (completed.id == id && completed.showPostInstallActions) {
                        runCatching {
                            notifyPostInstall(
                                successText.render(this@UsbOperationService) + " " +
                                    getString(R.string.post_install_notification_text)
                            )
                        }.onFailure { VentoidFileLogger.log("Could not display completion notification") }
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    private fun finishCopyFailure(
        id: Long,
        error: Throwable,
        partialCleaned: Boolean,
        partialName: String,
    ) {
        val text = if (!partialCleaned) {
            if (partialName.isNotBlank()) {
                StatusText(R.string.copy_failed_leftover, listOf(copyFailureDetail(error), partialName))
            } else {
                StatusText(R.string.copy_failed_leftover_unknown, listOf(copyFailureDetail(error)))
            }
        } else {
            StatusText(R.string.copy_failed_with_reason, listOf(copyFailureDetail(error)))
        }
        UsbOperationStore.finish(
            id, text, failed = true, errorCode = if (error is IsoCopyVerificationException) {
                ErrorCode.E_VERIFICATION
            } else {
                OperationErrorClassifier.classify(error).code
            },
        )
    }

    // Document provider errors need the copy-specific messages, without USB recovery hints.
    private fun copyFailureDetail(error: Throwable): String = error.message ?: error.javaClass.simpleName

    private fun failureDetail(error: Throwable): String = mapFailureDetail(
        error,
        { getString(R.string.cache_sync_unsupported_reason) },
        { getString(R.string.unsupported_sector_size_reason, it) },
        { code -> getString(recoveryHintRes(code)) },
    )

    private fun ensureDevicePresent(id: Long, request: UsbRequest): com.ventoid.app.usb.UsbDeviceItem {
        val device = UsbMassStorageHelper.getMassStorageDevices(this).firstOrNull { it.connectionKey == request.deviceKey }
        if (!UsbOperationStore.isConnected(id) || device == null) throw IOException(getString(R.string.usb_disconnected))
        return device
    }

    private fun inspect(id: Long, request: UsbRequest): DriveReport {
        val image = if (BuildConfig.LOCAL_PACKAGE_ONLY && request.action == UsbAction.INSPECT) {
            // A drive can be inspected before importing, or after a cache verification failure.
            runCatching { InstallerAssets.load(applicationContext).ventoyDiskImg }.getOrNull()
        } else {
            InstallerAssets.load(applicationContext).ventoyDiskImg
        }
        val session = UsbMassStorageHelper.openBlockDevice(applicationContext, ensureDevicePresent(id, request))
        try {
            checkedCapacityBytes(session.blockDevice.blocks, session.blockDevice.blockSize)
            val report = DriveInspector(ConnectedBlockDevice(session.blockDevice) { UsbOperationStore.isConnected(id) })
                .inspect(image)
            VentoidFileLogger.log("Analysis: capacity=${report.capacityBytes}, style=${report.partitionStyle}, version=${report.ventoyVersion}, notes=${report.notes}")
            return report
        } finally {
            session.close()
        }
    }

    private fun copyIso(id: Long, request: UsbRequest): IsoCopyResult {
        val job = request.isoCopy ?: throw IOException("Copy request is missing ISO details")
        UsbOperationStore.progress(id, StatusText(R.string.copy_starting))
        VentoidFileLogger.log(
            "Operation $id: COPY_ISO, size=${job.sourceSizeBytes}, verify=${job.verifyReadback}, " +
                "expectedSha256=${!job.expectedSha256.isNullOrBlank()}",
        )
        val sourceUri = Uri.parse(job.sourceUri)
        val treeUri = Uri.parse(job.treeUri)
        val destination = SafDocumentAccess.inspectDestination(applicationContext, treeUri)
        val source = IsoSource(job.sourceUri, job.sourceName, job.sourceSizeBytes)
        val options = IsoCopyOptions(
            verifyReadback = job.verifyReadback,
            expectedSha256 = job.expectedSha256,
        )
        val normalizedOptions = when (val preflight = IsoCopyPreflight.validate(source, destination, options)) {
            is IsoCopyPreflightResult.Blocked ->
                throw IOException("Copy blocked: ${preflight.reason.name}")
            is IsoCopyPreflightResult.Ready ->
                options.copy(expectedSha256 = preflight.normalizedExpectedSha256)
        }
        val target = SafDocumentAccess.createCopyTarget(applicationContext, treeUri, job.sourceName)
        val resolver = applicationContext.contentResolver
        val copyMeter = TransferMeter()
        val verifyMeter = TransferMeter()
        return IsoCopyEngine.copy(
            sourceName = job.sourceName,
            sourceSizeBytes = job.sourceSizeBytes,
            openSource = {
                val stream = try {
                    resolver.openInputStream(sourceUri)
                } catch (error: Exception) {
                    throw IOException("Could not open source file", error)
                }
                stream ?: throw IOException("Could not open source file")
            },
            target = target,
            options = normalizedOptions,
            isCancelled = { UsbOperationStore.isCancelRequested(id) },
            onProgress = { progress ->
                onCopyProgress(id, job.sourceName, progress, copyMeter, verifyMeter)
            },
        )
    }

    private fun onCopyProgress(
        id: Long,
        sourceName: String,
        progress: IsoCopyProgress,
        copyMeter: TransferMeter,
        verifyMeter: TransferMeter,
    ) {
        val percent = if (progress.totalBytes > 0L) {
            ((progress.bytesProcessed * 100L) / progress.totalBytes).toInt().coerceIn(0, 100)
        } else {
            0
        }
        val resource = when (progress.phase) {
            IsoCopyPhase.COPYING -> R.string.copy_progress
            IsoCopyPhase.VERIFYING -> R.string.copy_verifying
        }
        val meter = if (progress.phase == IsoCopyPhase.VERIFYING) verifyMeter else copyMeter
        var text = StatusText(resource, listOf(sourceName, percent))
        meter.onProgress(progress.bytesProcessed, progress.totalBytes)?.let { estimate ->
            val rate = String.format(Locale.getDefault(), "%.1f MB/s", estimate.bytesPerSecond / 1_000_000)
            val remaining = estimate.remainingSeconds.toLong().coerceAtLeast(1)
            val eta = if (remaining < 90) getString(R.string.transfer_eta_seconds, remaining)
            else getString(R.string.transfer_eta_minutes, (remaining + 30) / 60)
            text = StatusText(
                R.string.operation_transfer,
                listOf(getString(resource, sourceName, percent), rate, eta),
            )
        }
        UsbOperationStore.progress(id, text)
        notifyThrottled()
    }

    private fun notifyThrottled() {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastNotificationAt < 500) return
        lastNotificationAt = now
        val state = UsbOperationStore.state.value
        val manager = androidx.core.app.NotificationManagerCompat.from(this)
        if (manager.areNotificationsEnabled()) {
            @Suppress("MissingPermission")
            manager.notify(NOTIFICATION, notification(state))
        }
    }

    private fun onProgress(id: Long, progress: InstallProgress, meter: TransferMeter) {
        when (progress) {
            is InstallProgress.Log -> {
                val resource = when (progress.message) {
                    InstallMessage.Starting -> R.string.install_started
                    InstallMessage.UpdateStarting -> R.string.update_starting
                    InstallMessage.Success, InstallMessage.UpdateSuccess -> R.string.progress_verify
                    InstallMessage.WriteProtectTip -> R.string.write_protect_tip
                    InstallMessage.SecureBootVerified -> R.string.secure_boot_log
                    InstallMessage.SecureBootUnavailable -> R.string.secure_boot_limited_log
                }
                VentoidFileLogger.log(getString(resource))
                UsbOperationStore.progress(id, StatusText(resource))
            }
            is InstallProgress.Step -> {
                val percent = if (progress.total > 0) ((progress.current * 100) / progress.total).toInt() else 0
                val presentation = InstallProgressPresenter.forStep(progress.stage, percent)
                val stage = when (progress.stage) {
                    InstallStage.MBR -> if (UsbOperationStore.state.value.request?.scheme?.useGpt == true) R.string.progress_gpt else R.string.progress_mbr
                    InstallStage.CORE -> R.string.progress_core
                    InstallStage.PARTITION_1 -> R.string.progress_part1
                    InstallStage.VENTOY -> R.string.progress_ventoy
                    InstallStage.VERIFY -> R.string.progress_verify
                    InstallStage.UNKNOWN -> R.string.progress_unknown
                }
                var text = StatusText(stage)
                if (progress.stage == InstallStage.VENTOY && progress.total > 0) {
                    meter.onProgress(progress.current * 512, progress.total * 512)?.let { estimate ->
                        val rate = String.format(Locale.getDefault(), "%.1f MB/s", estimate.bytesPerSecond / 1_000_000)
                        val remaining = estimate.remainingSeconds.toLong().coerceAtLeast(1)
                        val eta = if (remaining < 90) getString(R.string.transfer_eta_seconds, remaining)
                        else getString(R.string.transfer_eta_minutes, (remaining + 30) / 60)
                        text = StatusText(R.string.operation_transfer, listOf(getString(stage), rate, eta))
                    }
                }
                UsbOperationStore.progress(id, text, presentation)
            }
            is InstallProgress.Failure -> VentoidFileLogger.log(progress.error)
        }
        notifyThrottled()
    }

    private fun notification(state: UsbOperationState): Notification {
        val openApp = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_usb)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(state.text.render(this))
            .setContentIntent(openApp).setOngoing(true).setOnlyAlertOnce(true)
            .setProgress(100, state.presentation.overallPercent, state.presentation.overallPercent == 0)
            .build()
    }

    private fun notifyPostInstall(text: String) {
        val manager = androidx.core.app.NotificationManagerCompat.from(this)
        if (!manager.areNotificationsEnabled()) return
        val openApp = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val completion = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_usb)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setContentIntent(openApp)
            .setOngoing(false)
            .setAutoCancel(true)
            .build()
        @Suppress("MissingPermission")
        manager.notify(POST_INSTALL_NOTIFICATION, completion)
    }

    private fun releaseForeground() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        activeId = null
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        // Duplicate start intents must not keep an otherwise completed service alive.
        stopSelf()
    }

    override fun onDestroy() {
        unregisterReceiver(detachReceiver)
        activeId?.let { id ->
            UsbOperationStore.state.value.request?.takeIf { UsbOperationStore.state.value.id == id }
                ?.let { UsbOperationStore.detached(it.device.deviceName) }
        }
        scope.cancel()
        wakeLock?.let { if (it.isHeld) it.release() }
        // The worker releases its reservation after its finally blocks close the USB session.
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
