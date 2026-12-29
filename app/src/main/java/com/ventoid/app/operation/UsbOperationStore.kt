package com.ventoid.app.operation

import android.content.Context
import com.ventoid.app.BuildConfig
import com.ventoid.app.InstallProgressPresentation
import com.ventoid.app.InstallProgressPresenter
import com.ventoid.app.R
import com.ventoid.app.copy.IsoCopyJob
import com.ventoid.app.copy.IsoCopyResult
import com.ventoid.app.install.PartitionScheme
import com.ventoid.app.installer.UpdateTarget
import com.ventoid.app.inspect.DriveInspector
import com.ventoid.app.inspect.DriveReport
import com.ventoid.app.usb.UsbDeviceItem
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

internal enum class UsbAction { PREPARE, INSTALL, INSPECT, UPDATE, COPY_ISO }

internal data class StatusText(val resource: Int, val args: List<Any> = emptyList()) {
    fun render(context: Context): String = context.getString(resource, *args.toTypedArray())
}

internal data class UsbRequest(
    val action: UsbAction,
    val device: UsbTarget,
    val scheme: PartitionScheme = PartitionScheme.MBR,
    val reserveSectors: Long = 0L,
    val expectedCapacity: Long? = null,
    val isoCopy: IsoCopyJob? = null,
    val updateTarget: UpdateTarget? = null,
) {
    val deviceKey: String get() = device.connectionKey

    constructor(
        action: UsbAction, device: UsbDeviceItem, scheme: PartitionScheme = PartitionScheme.MBR,
        reserveSectors: Long = 0L,
    ) : this(action, UsbTarget(device.connectionKey, device.displayName, device.usbDevice.deviceName), scheme, reserveSectors)
}

internal data class UsbTarget(val connectionKey: String, val displayName: String, val deviceName: String)

internal data class UsbOperationState(
    val id: Long = 0L,
    val request: UsbRequest? = null,
    val busy: Boolean = false,
    val waitingPermission: Boolean = false,
    val awaitingConfirmation: Boolean = false,
    val disconnected: Boolean = false,
    val capacity: Long? = null,
    val report: DriveReport? = null,
    val copyResult: IsoCopyResult? = null,
    val cancelRequested: Boolean = false,
    val failed: Boolean = false,
    val text: StatusText = StatusText(R.string.progress_idle),
    val presentation: InstallProgressPresentation = InstallProgressPresenter.idle(),
    val autoSwitchedToGpt: Boolean = false,
    val showPostInstallActions: Boolean = false,
    val lastErrorCode: ErrorCode? = null,
    val localPackage: PackageState = PackageState(),
)

/** Process-local state survives Activity recreation. Requests are deliberately never persisted/replayed. */
internal object UsbOperationStore : UsbOperationQueue(
    updateOnly = BuildConfig.UPDATE_ONLY,
    localPackageOnly = BuildConfig.LOCAL_PACKAGE_ONLY,
)

internal open class UsbOperationQueue(
    private val updateOnly: Boolean = false,
    private val localPackageOnly: Boolean = false,
) {
    private val gate = OperationGate()
    private val mutableState = MutableStateFlow(UsbOperationState())
    val state = mutableState.asStateFlow()

    // Package replacement and USB reservations must be mutually exclusive, including
    // the permission and confirmation windows between service invocations.
    @Synchronized
    fun beginPackageTask(task: PackageTask): Boolean {
        val current = mutableState.value
        if (!localPackageOnly || current.busy || current.localPackage.task != null) return false
        mutableState.value = current.copy(
            report = if (task == PackageTask.CHECK) current.report else null,
            localPackage = current.localPackage.copy(task = task, notice = null),
        )
        return true
    }

    @Synchronized
    fun finishPackageTask(result: PackageState) {
        val current = mutableState.value
        if (current.localPackage.task == null) return
        mutableState.value = current.copy(localPackage = result)
    }

    @Synchronized
    fun reserve(request: UsbRequest): Long? {
        // INSTALL can only be produced by confirming a completed capacity probe.
        if (request.action == UsbAction.INSTALL) return null
        if (updateOnly) {
            when (request.action) {
                UsbAction.INSPECT -> Unit
                UsbAction.UPDATE -> {
                    val current = mutableState.value
                    val inspected = current.report?.let(UpdateTarget::from) ?: return null
                    if (current.request?.deviceKey != request.deviceKey || inspected != request.updateTarget) return null
                }
                else -> return null
            }
        }
        val local = mutableState.value.localPackage
        if (local.task != null) return null
        if (localPackageOnly && !local.ready &&
            (request.action == UsbAction.PREPARE || request.action == UsbAction.UPDATE)
        ) return null
        val id = gate.reserve() ?: return null
        mutableState.value = UsbOperationState(
            id = id, request = request, busy = true, waitingPermission = true, localPackage = local,
            text = StatusText(R.string.operation_waiting_permission),
        )
        return id
    }

    @Synchronized
    fun claim(id: Long): UsbRequest? {
        if (mutableState.value.waitingPermission) return null
        if (!gate.claim(id)) return null
        return mutableState.value.request
    }

    @Synchronized
    fun authorize(id: Long): Boolean {
        val current = mutableState.value
        if (current.id != id || !current.busy || !current.waitingPermission || current.disconnected) return false
        mutableState.value = current.copy(waitingPermission = false)
        return true
    }

    @Synchronized
    fun progress(id: Long, text: StatusText, presentation: InstallProgressPresentation? = null) {
        val current = mutableState.value
        if (current.id != id || !current.busy) return
        mutableState.value = current.copy(text = text, presentation = presentation ?: current.presentation)
    }

    @Synchronized
    fun awaitConfirmation(id: Long, capacity: Long) {
        val current = mutableState.value
        if (current.id != id || current.request?.action != UsbAction.PREPARE) return
        if (current.disconnected) {
            finish(id, StatusText(R.string.usb_disconnected), failed = true)
            return
        }
        if (!gate.awaitConfirmation(id)) return
        if (capacity <= 0L) {
            finish(id, StatusText(R.string.error_hint_capacity), failed = true, errorCode = ErrorCode.E_CAPACITY)
            return
        }
        val autoSwitch = current.request.scheme == PartitionScheme.MBR &&
            DriveInspector.isGptRecommended(capacity)
        mutableState.value = current.copy(
            awaitingConfirmation = true, capacity = capacity,
            request = if (autoSwitch) current.request.copy(scheme = PartitionScheme.GPT) else current.request,
            autoSwitchedToGpt = autoSwitch,
            text = StatusText(R.string.install_confirm_title),
        )
    }

    @Synchronized
    fun confirm(id: Long): Boolean {
        val current = mutableState.value
        if (current.id != id || current.disconnected || current.request?.action != UsbAction.PREPARE ||
            current.capacity == null || !gate.confirm(id)
        ) return false
        mutableState.value = current.copy(
            request = current.request.copy(action = UsbAction.INSTALL, expectedCapacity = current.capacity),
            awaitingConfirmation = false, text = StatusText(R.string.install_started),
        )
        return true
    }

    @Synchronized
    fun finish(
        id: Long,
        text: StatusText,
        report: DriveReport? = null,
        failed: Boolean = false,
        copyResult: IsoCopyResult? = null,
        errorCode: ErrorCode? = null,
    ) {
        if (!gate.release(id)) return
        val current = mutableState.value
        mutableState.value = current.copy(
            busy = false, waitingPermission = false, awaitingConfirmation = false,
            cancelRequested = false,
            failed = failed || current.disconnected,
            text = if (current.disconnected) StatusText(R.string.usb_disconnected) else text,
            report = if (current.disconnected) null else report,
            copyResult = copyResult,
            autoSwitchedToGpt = false,
            lastErrorCode = when {
                current.disconnected -> ErrorCode.E_DISCONNECTED
                failed -> errorCode
                else -> null
            },
            showPostInstallActions = !failed && !current.disconnected &&
                current.request?.action in listOf(UsbAction.INSTALL, UsbAction.UPDATE),
            presentation = when {
                failed || current.disconnected -> InstallProgressPresenter.failure(current.presentation)
                current.request?.action in listOf(UsbAction.INSTALL, UsbAction.UPDATE) ->
                    InstallProgressPresenter.success()
                else -> current.presentation
            },
        )
    }

    @Synchronized
    fun cancelPending(
        id: Long,
        text: StatusText = StatusText(R.string.operation_cancelled),
        failed: Boolean = false,
        errorCode: ErrorCode? = null,
    ) {
        // Permission/confirmation cancellation only. A running writer must finish closing its session.
        if (!gate.cancelPending(id)) return
        val current = mutableState.value
        mutableState.value = current.copy(
            busy = false, waitingPermission = false, awaitingConfirmation = false,
            cancelRequested = false,
            failed = failed || current.disconnected,
            lastErrorCode = if (current.disconnected) ErrorCode.E_DISCONNECTED else errorCode,
            text = if (current.disconnected) StatusText(R.string.usb_disconnected) else text,
            autoSwitchedToGpt = false, showPostInstallActions = false,
        )
    }

    @Synchronized
    fun requestCancel(id: Long): Boolean {
        val current = mutableState.value
        if (current.id != id || !current.busy || current.request?.action != UsbAction.COPY_ISO) {
            return false
        }
        mutableState.value = current.copy(cancelRequested = true)
        return true
    }

    fun isCancelRequested(id: Long): Boolean {
        val current = state.value
        return current.id == id && current.cancelRequested
    }

    @Synchronized
    fun detached(deviceName: String) {
        val current = mutableState.value
        if (current.request?.device?.deviceName != deviceName) return
        mutableState.value = current.copy(
            disconnected = true, report = null,
            autoSwitchedToGpt = false, showPostInstallActions = false,
            text = if (current.busy) current.text else StatusText(R.string.usb_disconnected),
        )
        cancelPending(current.id, StatusText(R.string.usb_disconnected))
    }

    fun isConnected(id: Long): Boolean {
        val current = state.value
        return current.id == id && current.busy && !current.disconnected
    }

    @Synchronized
    fun invalidateReport() {
        mutableState.value = mutableState.value.copy(report = null)
    }
}
