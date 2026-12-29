package com.ventoid.app

import android.Manifest
import android.app.AlertDialog
import android.app.PendingIntent
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.text.format.Formatter
import android.view.View
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.content.edit
import androidx.core.view.WindowCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.updatePadding
import androidx.core.widget.doAfterTextChanged
import com.ventoid.app.copy.IsoBootWarning
import com.ventoid.app.copy.IsoCopyBlockReason
import com.ventoid.app.copy.IsoCopyJob
import com.ventoid.app.copy.IsoCopyOptions
import com.ventoid.app.copy.IsoCopyPreflight
import com.ventoid.app.copy.IsoCopyPreflightResult
import com.ventoid.app.copy.IsoDestination
import com.ventoid.app.copy.IsoSource
import com.ventoid.app.copy.SafDocumentAccess
import com.ventoid.app.install.InstallerAssets
import com.ventoid.app.install.PartitionScheme
import com.ventoid.app.installer.VentoyConstants
import com.ventoid.app.inspect.DriveNote
import com.ventoid.app.inspect.DriveReport
import com.ventoid.app.inspect.PartitionStyle
import com.ventoid.app.installer.UpdateTarget
import com.ventoid.app.operation.ErrorCode
import com.ventoid.app.operation.LastPreparedRecord
import com.ventoid.app.operation.LastPreparedStore
import com.ventoid.app.operation.StatusText
import com.ventoid.app.operation.UsbAction
import com.ventoid.app.operation.UsbOperationService
import com.ventoid.app.operation.UsbOperationState
import com.ventoid.app.operation.UsbOperationStore
import com.ventoid.app.operation.UsbPermissionReceiver
import com.ventoid.app.operation.UsbRequest
import com.ventoid.app.operation.UsbTarget
import com.ventoid.app.usb.UsbDeviceItem
import com.ventoid.app.usb.UsbMassStorageHelper
import com.ventoid.app.util.VentoidFileLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

class MainActivity : AppCompatActivity() {
    companion object {
        private const val PREVIEW_IMAGE_COUNT = 5
        private const val SAVE_DIAGNOSTIC = 41
        private const val PICK_ISO_SOURCE = 43
        private const val PICK_COPY_DESTINATION = 44
        private const val PREF_PARTITION_SCHEME_GPT = "partition_scheme_gpt"
        private const val PREF_RESERVED_SPACE_GIB = "reserved_space_gib"
        @Volatile
        private var cachedSecureBootSupport: InstallerAssets.SecureBootSupport? = null
    }

    private enum class ToolTab { INSPECT, UPDATE, COPY }

    private lateinit var spinnerUsb: Spinner
    private lateinit var spinnerPartitionScheme: Spinner
    private lateinit var textPartitionSchemeHelp: TextView
    private lateinit var editReservedSpace: EditText
    private lateinit var buttonRefresh: Button
    private lateinit var buttonInstall: Button
    private lateinit var buttonInspect: Button
    private lateinit var buttonBrowseImages: Button
    private lateinit var buttonUpdate: Button
    private lateinit var panelPostInstall: View
    private lateinit var buttonOpenFiles: Button
    private lateinit var buttonPostInstallMokGuide: Button
    private lateinit var textLastPrepared: TextView
    private lateinit var tabInspect: TextView
    private lateinit var tabUpdate: TextView
    private lateinit var tabCopy: TextView
    private lateinit var panelInspect: View
    private lateinit var panelUpdate: View
    private lateinit var panelCopy: View
    private lateinit var textInspectResult: TextView
    private lateinit var textUpdateStatus: TextView
    private lateinit var buttonPickIso: Button
    private lateinit var buttonPickDestination: Button
    private lateinit var textCopySource: TextView
    private lateinit var textCopyBootWarning: TextView
    private lateinit var textCopyDestination: TextView
    private lateinit var checkboxVerifyReadback: CheckBox
    private lateinit var editExpectedSha256: EditText
    private lateinit var textCopyStatus: TextView
    private lateinit var buttonStartCopy: Button
    private lateinit var buttonCancelCopy: Button
    private lateinit var textStageTitle: TextView
    private lateinit var textSecureBootStatus: TextView
    private lateinit var installStageLabels: List<TextView>
    private lateinit var installStageStates: List<TextView>

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var stateJob: Job? = null
    private var receiverRegistered = false
    private var lastReport: DriveReport? = null
    private var lastSelectedDeviceName: String? = null
    private var deviceList: List<UsbDeviceItem> = emptyList()
    private var installProgressPresentation = InstallProgressPresenter.idle()
    private var confirmationDialog: AlertDialog? = null
    private var updateDialog: AlertDialog? = null
    private var packagePanel: PackagePanel? = null
    private var imageBrowserDialog: AlertDialog? = null
    private var selectedToolTab = ToolTab.INSPECT
    private var selectedIsoSource: IsoSource? = null
    private var selectedIsoDestination: IsoDestination? = null
    private var isoSourcePickGeneration = 0L
    private var isoDestinationPickGeneration = 0L
    private var lastCopyResultId = 0L
    private var pendingDiagnostic: String? = null
    private var lastPartitionSchemeGpt = false
    private var driveSetupReady = false

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            @Suppress("DEPRECATION")
            val device = intent?.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE)
            if (intent?.action == UsbManager.ACTION_USB_DEVICE_DETACHED && device != null) {
                UsbOperationStore.detached(device.deviceName)
            }
            confirmationDialog?.dismiss()
            confirmationDialog = null
            UsbOperationStore.invalidateReport()
            resetAnalysisState()
            refreshDeviceList()
            renderOperation(UsbOperationStore.state.value)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        configureSystemBars()
        setContentView(R.layout.activity_main)
        applySystemBarInsets()

        spinnerUsb = findViewById(R.id.spinner_usb)
        spinnerPartitionScheme = findViewById(R.id.spinner_partition_scheme)
        textPartitionSchemeHelp = findViewById(R.id.text_partition_scheme_help)
        editReservedSpace = findViewById(R.id.edit_reserved_space)
        buttonRefresh = findViewById(R.id.button_refresh)
        buttonInstall = findViewById(R.id.button_install)
        buttonInspect = findViewById(R.id.button_inspect)
        buttonBrowseImages = findViewById(R.id.button_browse_images)
        buttonUpdate = findViewById(R.id.button_update)
        panelPostInstall = findViewById(R.id.panel_post_install)
        buttonOpenFiles = findViewById(R.id.button_open_files)
        buttonPostInstallMokGuide = findViewById(R.id.button_post_install_mok_guide)
        textLastPrepared = findViewById(R.id.text_last_prepared)
        tabInspect = findViewById(R.id.tab_inspect)
        tabUpdate = findViewById(R.id.tab_update)
        tabCopy = findViewById(R.id.tab_copy)
        panelInspect = findViewById(R.id.panel_inspect)
        panelUpdate = findViewById(R.id.panel_update)
        panelCopy = findViewById(R.id.panel_copy)
        textInspectResult = findViewById(R.id.text_inspect_result)
        textUpdateStatus = findViewById(R.id.text_update_status)
        buttonPickIso = findViewById(R.id.button_pick_iso)
        buttonPickDestination = findViewById(R.id.button_pick_destination)
        textCopySource = findViewById(R.id.text_copy_source)
        textCopyBootWarning = findViewById(R.id.text_copy_boot_warning)
        textCopyDestination = findViewById(R.id.text_copy_destination)
        checkboxVerifyReadback = findViewById(R.id.checkbox_verify_readback)
        editExpectedSha256 = findViewById(R.id.edit_expected_sha256)
        textCopyStatus = findViewById(R.id.text_copy_status)
        buttonStartCopy = findViewById(R.id.button_start_copy)
        buttonCancelCopy = findViewById(R.id.button_cancel_copy)
        textStageTitle = findViewById(R.id.text_stage_title)
        textSecureBootStatus = findViewById(R.id.text_secure_boot_status)
        installStageLabels = listOf(
            findViewById(R.id.text_stage_boot_label),
            findViewById(R.id.text_stage_core_label),
            findViewById(R.id.text_stage_data_label),
            findViewById(R.id.text_stage_efi_label),
            findViewById(R.id.text_stage_verify_label),
        )
        installStageStates = listOf(
            findViewById(R.id.text_stage_boot_state),
            findViewById(R.id.text_stage_core_state),
            findViewById(R.id.text_stage_data_state),
            findViewById(R.id.text_stage_efi_state),
            findViewById(R.id.text_stage_verify_state),
        )
        renderInstallProgress(InstallProgressPresenter.idle())

        setupPartitionSchemeSpinner(savedInstanceState)
        updatePartitionSchemeGuidance()
        packagePanel = InstallerSource.attach(this)
        if (packagePanel == null) refreshSecureBootStatus()
        if (BuildConfig.UPDATE_ONLY) {
            listOf(
                R.id.button_install, R.id.spinner_partition_scheme, R.id.label_partition_scheme,
                R.id.text_partition_scheme_help, R.id.label_reserved_space, R.id.edit_reserved_space,
                R.id.text_reserved_space_help, R.id.tab_copy,
            ).forEach { findViewById<View>(it).visibility = View.GONE }
        }
        refreshLastPrepared()

        buttonRefresh.setOnClickListener { refreshDeviceList() }
        buttonInstall.setOnClickListener { onInstallClicked() }
        buttonInspect.setOnClickListener { onInspectClicked() }
        buttonUpdate.setOnClickListener { onUpdateClicked() }
        tabInspect.setOnClickListener { selectTab(ToolTab.INSPECT) }
        tabUpdate.setOnClickListener { selectTab(ToolTab.UPDATE) }
        tabCopy.setOnClickListener { selectTab(ToolTab.COPY) }
        buttonBrowseImages.setOnClickListener { showImageBrowser() }
        buttonPickIso.setOnClickListener { pickIsoSource() }
        buttonPickDestination.setOnClickListener { pickCopyDestination() }
        buttonStartCopy.setOnClickListener { onStartCopyClicked() }
        buttonCancelCopy.setOnClickListener {
            UsbOperationStore.requestCancel(UsbOperationStore.state.value.id)
        }
        buttonOpenFiles.setOnClickListener { openFilesApp() }
        buttonPostInstallMokGuide.setOnClickListener { showBootHelp(HelpTopic.SECURE_BOOT_MOK) }

        spinnerUsb.onItemSelectedListener = object : android.widget.AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: android.widget.AdapterView<*>?, view: View?, position: Int, id: Long) {
                val name = deviceList.getOrNull(position)?.connectionKey
                if (name != lastSelectedDeviceName) {
                    lastSelectedDeviceName = name
                    resetAnalysisState()
                    renderOperation(UsbOperationStore.state.value)
                }
            }

            override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
        }

        findViewById<Button>(R.id.button_diagnostics).setOnClickListener { showDiagnostics() }
        findViewById<Button>(R.id.button_help).setOnClickListener { showBootHelp() }
        findViewById<Button>(R.id.button_cancel_pending).setOnClickListener {
            UsbOperationStore.cancelPending(UsbOperationStore.state.value.id)
        }
        pendingDiagnostic = savedInstanceState?.getString("pending_diagnostic")
        val restoredTab = savedInstanceState?.getString("selected_tool_tab")
            ?.let { name -> ToolTab.values().firstOrNull { it.name == name } }
            ?: ToolTab.INSPECT
        selectTab(if (BuildConfig.UPDATE_ONLY && restoredTab == ToolTab.COPY) ToolTab.INSPECT else restoredTab)
        refreshDeviceList()
    }

    private fun selectTab(tab: ToolTab) {
        selectedToolTab = tab
        tabInspect.setBackgroundResource(
            if (tab == ToolTab.INSPECT) R.drawable.tab_selected else R.drawable.tab_unselected
        )
        tabUpdate.setBackgroundResource(
            if (tab == ToolTab.UPDATE) R.drawable.tab_selected else R.drawable.tab_unselected
        )
        tabCopy.setBackgroundResource(
            if (tab == ToolTab.COPY) R.drawable.tab_selected else R.drawable.tab_unselected
        )
        tabInspect.setTextColor(
            ContextCompat.getColor(
                this,
                if (tab == ToolTab.INSPECT) R.color.ventoid_primary else R.color.ventoid_text_secondary,
            )
        )
        tabUpdate.setTextColor(
            ContextCompat.getColor(
                this,
                if (tab == ToolTab.UPDATE) R.color.ventoid_primary else R.color.ventoid_text_secondary,
            )
        )
        tabCopy.setTextColor(
            ContextCompat.getColor(
                this,
                if (tab == ToolTab.COPY) R.color.ventoid_primary else R.color.ventoid_text_secondary,
            )
        )
        panelInspect.visibility = if (tab == ToolTab.INSPECT) View.VISIBLE else View.GONE
        panelUpdate.visibility = if (tab == ToolTab.UPDATE) View.VISIBLE else View.GONE
        panelCopy.visibility = if (tab == ToolTab.COPY) View.VISIBLE else View.GONE
    }

    @Suppress("DEPRECATION")
    private fun configureSystemBars() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = ContextCompat.getColor(this, R.color.ventoid_window)
        window.navigationBarColor = ContextCompat.getColor(this, R.color.ventoid_window)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }
    }

    private fun applySystemBarInsets() {
        val root = findViewById<View>(R.id.root_scroll)
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.updatePadding(
                left = systemBars.left,
                top = systemBars.top,
                right = systemBars.right,
                bottom = systemBars.bottom,
            )
            insets
        }
    }

    private fun setupPartitionSchemeSpinner(savedInstanceState: Bundle?) {
        val storedValues = getPreferences(MODE_PRIVATE).all
        val storedGpt = storedValues[PREF_PARTITION_SCHEME_GPT] as? Boolean ?: false
        val storedReservedGiB = (storedValues[PREF_RESERVED_SPACE_GIB] as? Long)
            ?.takeIf { reservedSpaceSectors(it) != null } ?: 0L
        lastPartitionSchemeGpt = storedGpt

        spinnerPartitionScheme.adapter = createSpinnerAdapter(
            listOf(
                getString(R.string.partition_scheme_mbr),
                getString(R.string.partition_scheme_gpt),
            )
        )
        if (savedInstanceState == null) {
            spinnerPartitionScheme.setSelection(if (storedGpt) 1 else 0)
            editReservedSpace.setText(String.format(Locale.ROOT, "%d", storedReservedGiB))
            driveSetupReady = true
        }
        spinnerPartitionScheme.onItemSelectedListener =
            object : android.widget.AdapterView.OnItemSelectedListener {
                override fun onItemSelected(
                    parent: android.widget.AdapterView<*>?,
                    view: View?,
                    position: Int,
                    id: Long,
                ) {
                    updatePartitionSchemeGuidance()
                    if (!driveSetupReady) return
                    val gpt = PartitionScheme.fromSpinnerPosition(position).useGpt
                    if (gpt != lastPartitionSchemeGpt) {
                        lastPartitionSchemeGpt = gpt
                        getPreferences(MODE_PRIVATE).edit {
                            putBoolean(PREF_PARTITION_SCHEME_GPT, gpt)
                        }
                    }
                }

                override fun onNothingSelected(parent: android.widget.AdapterView<*>?) = Unit
            }
        editReservedSpace.doAfterTextChanged { text ->
            if (!driveSetupReady) return@doAfterTextChanged
            val gib = validatedReservedSpaceGiB(text?.toString().orEmpty()) ?: return@doAfterTextChanged
            val storedGiB = getPreferences(MODE_PRIVATE).all[PREF_RESERVED_SPACE_GIB] as? Long
            if (gib != storedGiB) {
                getPreferences(MODE_PRIVATE).edit {
                    putLong(PREF_RESERVED_SPACE_GIB, gib)
                }
            }
        }
    }

    override fun onPostResume() {
        super.onPostResume()
        driveSetupReady = true
        updatePartitionSchemeGuidance()
    }

    private fun updatePartitionSchemeGuidance() {
        if (!::spinnerPartitionScheme.isInitialized || !::textPartitionSchemeHelp.isInitialized) return
        val scheme = selectedPartitionScheme()
        val gptRecommended = lastReport?.gptRecommended == true
        val textRes: Int
        val colorRes: Int
        if (gptRecommended && scheme == PartitionScheme.MBR) {
            textRes = R.string.partition_scheme_help_gpt_recommended
            colorRes = R.color.ventoid_warning
        } else if (scheme == PartitionScheme.GPT) {
            textRes = R.string.partition_scheme_help_gpt
            colorRes = R.color.ventoid_text_secondary
        } else {
            textRes = R.string.partition_scheme_help_mbr
            colorRes = R.color.ventoid_text_secondary
        }
        textPartitionSchemeHelp.setText(textRes)
        textPartitionSchemeHelp.setTextColor(ContextCompat.getColor(this, colorRes))
    }

    private fun refreshSecureBootStatus() {
        cachedSecureBootSupport?.let { cached ->
            renderSecureBootSupport(cached)
            return
        }
        textSecureBootStatus.text = getString(R.string.secure_boot_checking)
        scope.launch {
            runCatching {
                withContext(Dispatchers.IO) { InstallerAssets.inspectSecureBootSupport(applicationContext.assets) }
            }.onSuccess { support ->
                cachedSecureBootSupport = support
                if (!isDestroyed) {
                    renderSecureBootSupport(support)
                }
            }.onFailure { error ->
                if (!isDestroyed) {
                    textSecureBootStatus.text = getString(
                        R.string.secure_boot_check_failed,
                        error.message ?: error.javaClass.simpleName
                    )
                    textSecureBootStatus.setTextColor(
                        ContextCompat.getColor(this@MainActivity, R.color.ventoid_warning)
                    )
                }
            }
        }
    }

    private fun renderSecureBootSupport(support: InstallerAssets.SecureBootSupport) {
        if (support.supported) {
            textSecureBootStatus.text = getString(R.string.secure_boot_verified)
            textSecureBootStatus.setTextColor(
                ContextCompat.getColor(this, R.color.ventoid_text_secondary)
            )
        } else {
            textSecureBootStatus.text = getString(
                R.string.secure_boot_missing,
                support.missingMarkers.joinToString()
            )
            textSecureBootStatus.setTextColor(
                ContextCompat.getColor(this, R.color.ventoid_warning)
            )
        }
    }

    override fun onStart() {
        super.onStart()
        ContextCompat.registerReceiver(this, usbReceiver, IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }, ContextCompat.RECEIVER_EXPORTED)
        receiverRegistered = true
        refreshDeviceList()
        stateJob = scope.launch { UsbOperationStore.state.collect { renderOperation(it) } }
    }

    override fun onStop() {
        stateJob?.cancel()
        if (receiverRegistered) {
            unregisterReceiver(usbReceiver)
            receiverRegistered = false
        }
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("selected_tool_tab", selectedToolTab.name)
        outState.putString("pending_diagnostic", pendingDiagnostic)
        super.onSaveInstanceState(outState)
    }

    override fun onDestroy() {
        confirmationDialog?.dismiss()
        updateDialog?.dismiss()
        packagePanel?.close()
        imageBrowserDialog?.dismiss()
        scope.cancel()
        super.onDestroy()
    }

    private fun resetAnalysisState() {
        lastReport = null
        updateDialog?.dismiss()
        imageBrowserDialog?.dismiss()
        textInspectResult.setText(R.string.inspect_result_placeholder)
        buttonBrowseImages.visibility = View.GONE
        textUpdateStatus.setText(R.string.update_status_none)
        buttonUpdate.setText(R.string.update_run)
        updatePartitionSchemeGuidance()
        updateControls()
    }

    private fun updateControls() {
        val state = UsbOperationStore.state.value
        val idle = !state.busy && state.localPackage.task == null
        val enabled = deviceList.isNotEmpty() && idle
        val ready = !BuildConfig.LOCAL_PACKAGE_ONLY || state.localPackage.ready
        packagePanel?.render(state)
        buttonInstall.isEnabled = enabled && ready && !BuildConfig.UPDATE_ONLY
        buttonInspect.isEnabled = enabled
        buttonUpdate.isEnabled = enabled && ready && canUpdateDrive(lastReport)
        buttonRefresh.isEnabled = idle
        spinnerUsb.isEnabled = enabled
        spinnerPartitionScheme.isEnabled = idle && !BuildConfig.UPDATE_ONLY
        editReservedSpace.isEnabled = idle && !BuildConfig.UPDATE_ONLY
        buttonPickIso.isEnabled = idle && !BuildConfig.UPDATE_ONLY
        buttonPickDestination.isEnabled = idle && !BuildConfig.UPDATE_ONLY
        checkboxVerifyReadback.isEnabled = idle && !BuildConfig.UPDATE_ONLY
        editExpectedSha256.isEnabled = idle && !BuildConfig.UPDATE_ONLY
        buttonStartCopy.isEnabled = idle && !BuildConfig.UPDATE_ONLY &&
            selectedIsoSource != null && selectedIsoDestination != null
        buttonCancelCopy.visibility =
            if (state.busy && state.request?.action == UsbAction.COPY_ISO && !state.cancelRequested) {
                View.VISIBLE
            } else {
                View.GONE
            }
        findViewById<Button>(R.id.button_cancel_pending).visibility =
            if (state.waitingPermission || state.awaitingConfirmation) View.VISIBLE else View.GONE
    }

    private fun refreshDeviceList() {
        val previous = lastSelectedDeviceName
        deviceList = UsbMassStorageHelper.getMassStorageDevices(this)
        val target = UsbOperationStore.state.value.takeIf { it.busy }?.request?.deviceKey ?: previous
        spinnerUsb.adapter = createSpinnerAdapter(deviceList.map { it.displayName }.ifEmpty {
            listOf(getString(R.string.usb_device_placeholder))
        })
        val index = deviceList.indexOfFirst { it.connectionKey == target }.coerceAtLeast(0)
        spinnerUsb.setSelection(index)
        lastSelectedDeviceName = deviceList.getOrNull(index)?.connectionKey
        if (previous != lastSelectedDeviceName) resetAnalysisState()
        updateControls()
        if (deviceList.isEmpty() && !UsbOperationStore.state.value.busy) {
            textStageTitle.setText(R.string.usb_device_none)
        }
    }

    private fun renderOperation(state: UsbOperationState) {
        val request = state.request
        if (BuildConfig.LOCAL_PACKAGE_ONLY) {
            val local = state.localPackage
            val support = local.support.takeIf { local.ready }
            cachedSecureBootSupport = support
            if (support != null) {
                renderSecureBootSupport(support)
            } else {
                textSecureBootStatus.setText(when {
                    local.task != null -> R.string.secure_boot_checking
                    local.present -> R.string.package_status_invalid
                    else -> R.string.secure_boot_not_imported
                })
            }
        }
        val selectedKey = deviceList.getOrNull(spinnerUsb.selectedItemPosition)?.connectionKey
        if (state.busy) {
            val index = deviceList.indexOfFirst { it.connectionKey == request?.deviceKey }
            if (index >= 0 && spinnerUsb.selectedItemPosition != index) spinnerUsb.setSelection(index)
        }
        if (state.report != null && request?.deviceKey == selectedKey && !state.disconnected) {
            renderInspectReport(state.report)
        } else if (state.disconnected || state.busy || (state.report == null && lastReport != null)) {
            resetAnalysisState()
        }
        val showOperation = state.busy || state.disconnected || request?.deviceKey == selectedKey || deviceList.isEmpty()
        panelPostInstall.visibility = if (
            state.showPostInstallActions && showOperation && !state.busy && !state.disconnected
        ) View.VISIBLE else View.GONE
        if (state.id != 0L && showOperation) {
            textStageTitle.text = state.text.render(this)
        } else {
            textStageTitle.setText(if (deviceList.isEmpty()) R.string.usb_device_none else R.string.progress_idle)
        }
        renderInstallProgress(if (showOperation) state.presentation else InstallProgressPresenter.idle())
        if (request?.action == UsbAction.COPY_ISO) {
            val status = state.text.render(this)
            textCopyStatus.text = state.copyResult?.let { result ->
                applyCopyBootWarning(state)
                status + "\n" + getString(R.string.copy_result_source_sha256, result.sourceSha256)
            } ?: status
        }
        if (!state.busy && state.id != 0L) refreshLastPrepared()
        updateControls()
        if (!BuildConfig.UPDATE_ONLY && state.awaitingConfirmation && !state.disconnected && confirmationDialog == null) {
            showInstallConfirmation(state)
        } else if (!state.awaitingConfirmation) {
            confirmationDialog?.dismiss()
            confirmationDialog = null
        }
    }

    private fun onInstallClicked() {
        if (BuildConfig.UPDATE_ONLY || UsbOperationStore.state.value.busy) return
        if (!writePackageReady()) return
        val device = selectedUsbDevice() ?: return
        val reserve = selectedReserveSectors() ?: return
        beginOperation(UsbRequest(UsbAction.PREPARE, device, selectedPartitionScheme(), reserve))
    }

    private fun onInspectClicked() {
        if (UsbOperationStore.state.value.busy) return
        val device = selectedUsbDevice() ?: return
        beginOperation(UsbRequest(UsbAction.INSPECT, device))
    }

    private fun writePackageReady(): Boolean {
        if (!BuildConfig.LOCAL_PACKAGE_ONLY || UsbOperationStore.state.value.localPackage.ready) return true
        toast(R.string.package_required_for_write)
        return false
    }

    private fun canUpdateDrive(report: DriveReport?): Boolean {
        if (report == null || !report.ventoyDetected || DriveNote.NEWER_THAN_BUNDLED in report.notes) return false
        if (!UpdateTarget.safeWriteRegions(report)) return false
        return !BuildConfig.UPDATE_ONLY || UpdateTarget.from(report) != null
    }

    private fun onUpdateClicked() {
        if (UsbOperationStore.state.value.busy || !writePackageReady()) return
        val device = selectedUsbDevice() ?: return
        val report = lastReport ?: return
        if (!canUpdateDrive(report)) return
        if (!BuildConfig.UPDATE_ONLY) {
            confirmUpdate(device.connectionKey, report)
            return
        }
        val affirmative = if (DriveNote.UP_TO_DATE in report.notes) R.string.update_repair else R.string.update_run
        updateDialog?.dismiss()
        updateDialog = AlertDialog.Builder(this)
            .setTitle(R.string.update_confirm_title)
            .setMessage(getString(
                R.string.update_confirm_message, device.displayName, report.ventoyVersion, report.bundledVersion,
            ))
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(affirmative) { _, _ -> confirmUpdate(device.connectionKey, report) }
            .show()
    }

    private fun confirmUpdate(deviceKey: String, report: DriveReport) {
        if (UsbOperationStore.state.value.busy || lastReport !== report || !canUpdateDrive(report)) return
        val device = deviceList.getOrNull(spinnerUsb.selectedItemPosition) ?: return
        if (device.connectionKey != deviceKey) return
        val scheme = if (report.partitionStyle == PartitionStyle.GPT) PartitionScheme.GPT else PartitionScheme.MBR
        val confirmed = if (BuildConfig.UPDATE_ONLY) UpdateTarget.from(report) ?: return else null
        beginOperation(UsbRequest(UsbAction.UPDATE, device, scheme).copy(updateTarget = confirmed))
    }

    private fun selectedUsbDevice(): UsbDeviceItem? {
        val item = deviceList.getOrNull(spinnerUsb.selectedItemPosition)
        if (item == null) toast(R.string.no_usb)
        return item
    }

    private fun beginOperation(request: UsbRequest) {
        val id = UsbOperationStore.reserve(request) ?: return
        updateControls()
        val manager = getSystemService(USB_SERVICE) as UsbManager
        try {
            val device = deviceList.firstOrNull { it.connectionKey == request.deviceKey }
                ?: error(getString(R.string.usb_disconnected))
            if (manager.hasPermission(device.usbDevice)) {
                if (UsbOperationStore.authorize(id)) startServiceWithNotifications(id)
            } else {
                val intent = Intent(this, UsbPermissionReceiver::class.java)
                    .setData(Uri.parse("ventoid://usb-permission/$id"))
                manager.requestPermission(device.usbDevice, PendingIntent.getBroadcast(
                    this, id.toInt(), intent, PendingIntent.FLAG_CANCEL_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                ))
            }
        } catch (error: Exception) {
            VentoidFileLogger.log(error)
            UsbOperationStore.cancelPending(
                id, StatusText(R.string.operation_start_failed, listOf(error.message ?: "")),
                failed = true, errorCode = ErrorCode.E_PERMISSION,
            )
        }
    }

    private fun startServiceWithNotifications(id: Long) {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
            !getPreferences(MODE_PRIVATE).getBoolean("notification_requested", false)
        ) {
            getPreferences(MODE_PRIVATE).edit().putBoolean("notification_requested", true).apply()
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 42)
        }
        UsbOperationService.start(this, id)
    }

    private fun showInstallConfirmation(state: UsbOperationState) {
        val request = state.request ?: return
        val message = getString(
            R.string.install_confirm_message, request.device.displayName,
            formatCapacity(state.capacity ?: 0), request.scheme.toDisplayLabel(),
            request.reserveSectors / VentoyConstants.SECTORS_PER_GIB,
        ).let { base ->
            if (state.autoSwitchedToGpt) {
                base + "\n\n" + getString(R.string.install_confirm_gpt_autoswitched)
            } else {
                base
            }
        }
        confirmationDialog = AlertDialog.Builder(this)
            .setTitle(R.string.install_confirm_title)
            .setMessage(message)
            .setNegativeButton(android.R.string.cancel) { _, _ -> UsbOperationStore.cancelPending(state.id) }
            .setPositiveButton(R.string.install_confirm_erase) { _, _ ->
                if (UsbOperationStore.confirm(state.id)) startServiceWithNotifications(state.id)
            }
            .setOnCancelListener { UsbOperationStore.cancelPending(state.id) }
            .create().also { it.show() }
    }

    private fun renderInspectReport(report: DriveReport) {
        lastReport = report
        updatePartitionSchemeGuidance()
        textInspectResult.text = buildInspectReportText(report)
        buttonBrowseImages.visibility =
            if (report.dataPartition?.bootableImages?.isNotEmpty() == true) View.VISIBLE else View.GONE
        if (report.ventoyDetected) {
            textUpdateStatus.text = getString(
                R.string.update_status_detected,
                report.ventoyVersion ?: getString(R.string.inspect_version_unknown),
                report.bundledVersion ?: getString(R.string.inspect_version_unknown),
            )
            buttonUpdate.setText(if (DriveNote.UP_TO_DATE in report.notes) R.string.update_repair else R.string.update_run)
            if (!UpdateTarget.safeWriteRegions(report)) {
                textUpdateStatus.append("\n" + getString(R.string.update_unsafe_layout))
            } else if (DriveNote.NEWER_THAN_BUNDLED in report.notes) {
                textUpdateStatus.append("\n" + getString(R.string.inspect_note_newer_than_bundled))
            }
        } else {
            textUpdateStatus.setText(R.string.update_status_none)
            buttonUpdate.setText(R.string.update_run)
        }
    }

    private fun refreshLastPrepared() {
        val record = LastPreparedStore.load(this)
        if (record == null) {
            textLastPrepared.text = ""
            textLastPrepared.visibility = View.GONE
        } else {
            textLastPrepared.text = formatLastPreparedLine(record)
            textLastPrepared.visibility = View.VISIBLE
        }
    }

    private fun formatLastPreparedLine(record: LastPreparedRecord): String {
        val scheme = getString(
            if (record.scheme == PartitionScheme.GPT) {
                R.string.partition_scheme_gpt_short
            } else {
                R.string.partition_scheme_mbr_short
            }
        )
        return getString(
            R.string.last_prepared_summary,
            record.ventoyVersion,
            scheme,
            LastPreparedStore.formatTimestamp(record.timestampMillis),
        )
    }

    private fun showBootHelp(initialTopic: HelpTopic = HelpTopic.QUICK_START) {
        val view = View.inflate(this, R.layout.dialog_offline_help, null)
        val content = view.findViewById<TextView>(R.id.text_help_content)
        content.setTextColor(ContextCompat.getColor(this, R.color.ventoid_text_primary))
        val quickStartButton = view.findViewById<Button>(R.id.button_help_topic_quickstart)
        val mokButton = view.findViewById<Button>(R.id.button_help_topic_mok)
        val bootButton = view.findViewById<Button>(R.id.button_help_topic_boot)
        var selectedTopic = initialTopic

        fun renderTopic(topic: HelpTopic) {
            selectedTopic = topic
            content.text = guideText(topic)
            content.scrollTo(0, 0)
            (content.parent as ScrollView).scrollTo(0, 0)
            listOf(
                quickStartButton to HelpTopic.QUICK_START,
                mokButton to HelpTopic.SECURE_BOOT_MOK,
                bootButton to HelpTopic.BOOT_COMPATIBILITY,
            ).forEach { (button, buttonTopic) ->
                val selected = buttonTopic == topic
                button.isSelected = selected
                button.setBackgroundResource(
                    if (selected) R.drawable.button_primary else R.drawable.button_secondary
                )
                button.setTextColor(
                    ContextCompat.getColor(
                        this,
                        if (selected) R.color.ventoid_window else R.color.ventoid_text_primary,
                    )
                )
            }
        }

        quickStartButton.setOnClickListener { renderTopic(HelpTopic.QUICK_START) }
        mokButton.setOnClickListener { renderTopic(HelpTopic.SECURE_BOOT_MOK) }
        bootButton.setOnClickListener { renderTopic(HelpTopic.BOOT_COMPATIBILITY) }
        renderTopic(initialTopic)

        AlertDialog.Builder(this)
            .setTitle(R.string.help_title)
            .setView(view)
            .setPositiveButton(android.R.string.ok, null)
            .setNeutralButton(R.string.help_share_guide) { _, _ -> shareGuide(selectedTopic) }
            .show()
    }

    private fun guideText(topic: HelpTopic): String {
        val body = getString(OfflineGuides.bodyRes(topic))
        if (topic != HelpTopic.QUICK_START) return body
        val trust = getString(
            R.string.help_trust_section, BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE,
            cachedSecureBootSupport?.ventoyDiskSha256 ?: if (BuildConfig.LOCAL_PACKAGE_ONLY) {
                getString(R.string.secure_boot_not_imported)
            } else getString(R.string.secure_boot_checking),
        )
        return "$body\n\n$trust"
    }

    private fun shareGuide(topic: HelpTopic) {
        val title = getString(OfflineGuides.titleRes(topic))
        val summary = OfflineGuides.buildShareableSummary(
            "Ventoid ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})",
            title,
            guideText(topic),
        )
        try {
            startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, title)
                putExtra(Intent.EXTRA_TEXT, summary)
            }, getString(R.string.help_share_guide)))
        } catch (_: ActivityNotFoundException) {
            toast(R.string.help_share_unavailable)
        }
    }

    private fun showDiagnostics() {
        scope.launch {
            val state = UsbOperationStore.state.value
            val device = deviceList.getOrNull(spinnerUsb.selectedItemPosition)
            val report = lastReport
            val exportStatus = if (state.request?.action == UsbAction.COPY_ISO) {
                when {
                    state.busy -> "COPY_ISO in progress (details omitted)"
                    state.failed -> "COPY_ISO failed (details omitted)"
                    state.copyResult != null -> "COPY_ISO completed (details omitted)"
                    else -> "COPY_ISO stopped (details omitted)"
                }
            } else {
                state.text.render(this@MainActivity)
            }
            val header = getString(
                R.string.diagnostics_header, BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE,
                "${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})", "${Build.MANUFACTURER} ${Build.MODEL}",
                device?.displayName ?: getString(R.string.usb_device_placeholder),
                state.request?.action?.name ?: "-", exportStatus,
            )
            val lastPreparedLine = LastPreparedStore.load(applicationContext)?.let { formatLastPreparedLine(it) }
            val compatibilityTemplate = getString(R.string.diagnostics_compat_template)
            val errorCodeLineFormatter: (ErrorCode) -> String = { code ->
                getString(R.string.diagnostics_error_code_line, code.code)
            }
            val content = withContext(Dispatchers.IO) {
                DiagnosticsReportBuilder.build(
                    header = header,
                    lastErrorCode = state.lastErrorCode,
                    lastPreparedLine = lastPreparedLine,
                    driveSummary = report?.let {
                        "Capacity: ${it.capacityBytes}; Ventoy: ${it.ventoyVersion}; layout: ${it.partitionStyle}"
                    },
                    usbTransport = UsbMassStorageHelper.lastUsbSessionDiagnostic?.formatSummary(),
                    compatibilityTemplate = compatibilityTemplate,
                    logTail = VentoidFileLogger.readTail(applicationContext),
                    errorCodeLineFormatter = errorCodeLineFormatter,
                )
            }
            // Keep export actions outside the scrollable report. The platform button bar
            // can clip stacked actions when a long message fills a narrow dialog.
            val preview = View.inflate(this@MainActivity, R.layout.dialog_diagnostics, null)
            preview.findViewById<TextView>(R.id.diagnostic_content).text = content
            val dialog = AlertDialog.Builder(this@MainActivity)
                .setTitle(R.string.diagnostics_title)
                .setView(preview)
                .setNegativeButton(android.R.string.cancel, null)
                .show()
            preview.findViewById<Button>(R.id.button_share_report).setOnClickListener {
                dialog.dismiss()
                shareDiagnostics(content)
            }
            preview.findViewById<Button>(R.id.button_save_report).setOnClickListener {
                dialog.dismiss()
                pendingDiagnostic = content
                @Suppress("DEPRECATION")
                startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TITLE, "ventoid-diagnostics.txt")
                }, SAVE_DIAGNOSTIC)
            }
        }
    }

    private fun shareDiagnostics(content: String) {
        try {
            val directory = File(cacheDir, "diagnostics").apply { mkdirs() }
            val file = File(directory, "ventoid-diagnostics.txt").apply { writeText(content) }
            val uri = FileProvider.getUriForFile(this, "$packageName.diagnostics", file)
            startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_STREAM, uri)
                clipData = ClipData.newRawUri("Ventoid diagnostics", uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }, getString(R.string.diagnostics_share)))
        } catch (error: Exception) {
            Toast.makeText(this, getString(R.string.diagnostics_failed, error.message ?: ""), Toast.LENGTH_LONG).show()
        }
    }

    @Suppress("DEPRECATION")
    private fun pickIsoSource() {
        if (UsbOperationStore.state.value.busy) return
        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }, PICK_ISO_SOURCE)
    }

    @Suppress("DEPRECATION")
    private fun pickCopyDestination() {
        if (UsbOperationStore.state.value.busy) return
        startActivityForResult(
            Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
                addFlags(
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        Intent.FLAG_GRANT_WRITE_URI_PERMISSION or
                        Intent.FLAG_GRANT_PREFIX_URI_PERMISSION,
                )
            },
            PICK_COPY_DESTINATION,
        )
    }

    @Deprecated("Uses platform document pickers for diagnostics export and ISO copy selection")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        when (requestCode) {
            SAVE_DIAGNOSTIC -> handleDiagnosticSaved(resultCode, data)
            PICK_ISO_SOURCE -> handleIsoSourcePicked(resultCode, data)
            PICK_COPY_DESTINATION -> handleCopyDestinationPicked(resultCode, data)
        }
    }

    private fun handleDiagnosticSaved(resultCode: Int, data: Intent?) {
        val content = pendingDiagnostic
        pendingDiagnostic = null
        val uri = data?.data
        if (resultCode != RESULT_OK || uri == null || content == null) return
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val stream = contentResolver.openOutputStream(uri, "wt") ?: error("Document could not be opened")
                    stream.bufferedWriter(Charsets.UTF_8).use { it.write(content) }
                }
                toast(R.string.diagnostics_saved)
            } catch (error: Exception) {
                Toast.makeText(this@MainActivity, getString(R.string.diagnostics_failed, error.message ?: ""), Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun handleIsoSourcePicked(resultCode: Int, data: Intent?) {
        if (resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        val generation = ++isoSourcePickGeneration
        selectedIsoSource = null
        textCopySource.setText(R.string.copy_source_checking)
        showCopyBootWarning(null)
        updateControls()
        scope.launch {
            runCatching {
                withContext(Dispatchers.IO) { SafDocumentAccess.inspectSource(applicationContext, uri) }
            }.onSuccess { source ->
                if (isDestroyed || generation != isoSourcePickGeneration) return@onSuccess
                selectedIsoSource = source
                showCopyBootWarning(source.bootWarning)
                textCopySource.text = getString(
                    R.string.copy_source_selected,
                    source.displayName,
                    Formatter.formatFileSize(this@MainActivity, source.sizeBytes),
                )
                updateControls()
            }.onFailure { error ->
                if (isDestroyed || generation != isoSourcePickGeneration) return@onFailure
                selectedIsoSource = null
                textCopySource.setText(R.string.copy_source_none)
                updateControls()
                Toast.makeText(
                    this@MainActivity,
                    getString(
                        R.string.copy_source_failed,
                        error.message ?: error.javaClass.simpleName,
                    ),
                    Toast.LENGTH_LONG,
                ).show()
            }
        }
    }

    private fun applyCopyBootWarning(state: UsbOperationState) {
        val result = state.copyResult ?: return
        // A resumed activity can receive the last result again after a new file was selected.
        if (lastCopyResultId == state.id) return
        lastCopyResultId = state.id
        val source = selectedIsoSource
        if (source != null && source.uri != state.request?.isoCopy?.sourceUri) return
        if (source == null && isoSourcePickGeneration > 0) return
        val warning = IsoBootWarning.identify(result.bytesCopied, result.sourceSha256)
        selectedIsoSource = source?.copy(bootWarning = warning)
        showCopyBootWarning(warning)
    }

    private fun showCopyBootWarning(warning: IsoBootWarning?) {
        textCopyBootWarning.text = warning?.let(::copyBootWarningText)
        textCopyBootWarning.visibility = if (warning == null) View.GONE else View.VISIBLE
    }

    private fun copyBootWarningText(warning: IsoBootWarning): String = when (warning) {
        IsoBootWarning.MEMTEST_9_20_X86_64_LEGACY_BIOS -> getString(R.string.copy_memtest_920_bios_warning)
    }

    private fun handleCopyDestinationPicked(resultCode: Int, data: Intent?) {
        if (resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        val generation = ++isoDestinationPickGeneration
        scope.launch {
            runCatching {
                withContext(Dispatchers.IO) { SafDocumentAccess.inspectDestination(applicationContext, uri) }
            }.onSuccess { destination ->
                if (isDestroyed || generation != isoDestinationPickGeneration) return@onSuccess
                selectedIsoDestination = destination
                val available = destination.availableBytes?.let { formatCapacity(it) }
                    ?: getString(R.string.copy_destination_size_unknown)
                textCopyDestination.text = getString(
                    R.string.copy_destination_selected,
                    destination.label,
                    available,
                )
                updateControls()
            }.onFailure { error ->
                if (isDestroyed || generation != isoDestinationPickGeneration) return@onFailure
                selectedIsoDestination = null
                textCopyDestination.setText(R.string.copy_destination_none)
                updateControls()
                Toast.makeText(
                    this@MainActivity,
                    getString(
                        R.string.copy_destination_failed,
                        error.message ?: error.javaClass.simpleName,
                    ),
                    Toast.LENGTH_LONG,
                ).show()
            }
        }
    }

    private fun onStartCopyClicked() {
        if (UsbOperationStore.state.value.busy) return
        val source = selectedIsoSource ?: return
        val destination = selectedIsoDestination ?: return
        val options = IsoCopyOptions(
            verifyReadback = checkboxVerifyReadback.isChecked,
            expectedSha256 = editExpectedSha256.text?.toString()?.trim()?.ifEmpty { null },
        )
        when (val preflight = IsoCopyPreflight.validate(source, destination, options)) {
            is IsoCopyPreflightResult.Blocked -> {
                val message = copyBlockReasonText(preflight, source)
                textCopyStatus.text = message
                Toast.makeText(this, message, Toast.LENGTH_LONG).show()
            }
            is IsoCopyPreflightResult.Ready -> showCopyConfirmation(
                source,
                destination,
                preflight,
                options,
            )
        }
    }

    private fun copyBlockReasonText(
        blocked: IsoCopyPreflightResult.Blocked,
        source: IsoSource,
    ): String {
        return when (blocked.reason) {
            IsoCopyBlockReason.INVALID_SOURCE_NAME -> getString(R.string.copy_block_invalid_source_name)
            IsoCopyBlockReason.EMPTY_SOURCE -> getString(R.string.copy_block_empty_source)
            IsoCopyBlockReason.VTOYEFI_TARGET -> getString(R.string.copy_block_vtoyefi_target)
            IsoCopyBlockReason.INSUFFICIENT_SPACE -> getString(
                R.string.copy_block_insufficient_space,
                formatCapacity(blocked.requiredBytes ?: 0L),
                formatCapacity(blocked.availableBytes ?: 0L),
            )
            IsoCopyBlockReason.FILE_ALREADY_EXISTS ->
                getString(R.string.copy_block_file_exists, source.displayName)
            IsoCopyBlockReason.INVALID_EXPECTED_SHA256 ->
                getString(R.string.copy_block_invalid_sha256)
        }
    }

    private fun showCopyConfirmation(
        source: IsoSource,
        destination: IsoDestination,
        preflight: IsoCopyPreflightResult.Ready,
        options: IsoCopyOptions,
    ) {
        val message = buildString {
            appendLine(getString(R.string.copy_confirm_source, source.displayName))
            appendLine(getString(R.string.copy_confirm_size, Formatter.formatFileSize(this@MainActivity, source.sizeBytes)))
            appendLine(getString(R.string.copy_confirm_destination, destination.label))
            appendLine(getString(
                R.string.copy_confirm_readback,
                getString(if (options.verifyReadback) R.string.copy_verify_on else R.string.copy_verify_off),
            ))
            if (preflight.nonBootableExtensionWarning) {
                appendLine(getString(R.string.copy_confirm_non_bootable))
            }
            source.bootWarning?.let { warning ->
                appendLine()
                append(copyBootWarningText(warning))
            }
        }.trimEnd()
        AlertDialog.Builder(this)
            .setTitle(R.string.copy_confirm_title)
            .setMessage(message)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.copy_confirm_start) { _, _ ->
                val job = IsoCopyJob(
                    sourceUri = source.uri,
                    sourceName = source.displayName,
                    sourceSizeBytes = source.sizeBytes,
                    treeUri = destination.treeUri,
                    destinationLabel = destination.label,
                    verifyReadback = options.verifyReadback,
                    expectedSha256 = preflight.normalizedExpectedSha256,
                )
                val request = UsbRequest(
                    action = UsbAction.COPY_ISO,
                    device = UsbTarget("saf:${destination.treeUri}", destination.label, "saf"),
                    isoCopy = job,
                )
                val id = UsbOperationStore.reserve(request) ?: return@setPositiveButton
                if (UsbOperationStore.authorize(id)) startServiceWithNotifications(id)
                updateControls()
            }
            .show()
    }

    private fun toast(resource: Int) {
        Toast.makeText(this, resource, Toast.LENGTH_SHORT).show()
    }

    private fun openFilesApp() {
        val primary = Intent(Intent.ACTION_VIEW).apply {
            type = "vnd.android.document/root"
            addCategory(Intent.CATEGORY_DEFAULT)
        }
        val fallback = Intent(Intent.ACTION_GET_CONTENT).apply {
            type = "*/*"
            addCategory(Intent.CATEGORY_OPENABLE)
        }
        try {
            startActivity(primary)
        } catch (_: ActivityNotFoundException) {
            try {
                startActivity(fallback)
            } catch (_: ActivityNotFoundException) {
                toast(R.string.open_files_unavailable)
            }
        }
    }

    private fun buildInspectReportText(report: DriveReport): String {
        val lines = mutableListOf<String>()
        lines += getString(R.string.inspect_line_capacity, formatCapacity(report.capacityBytes))
        lines += getString(
            R.string.inspect_line_style,
            when (report.partitionStyle) {
                PartitionStyle.MBR -> getString(R.string.partition_scheme_mbr_short)
                PartitionStyle.GPT -> getString(R.string.partition_scheme_gpt_short)
                PartitionStyle.NONE -> getString(R.string.inspect_style_none)
            },
        )
        if (report.ventoyDetected) {
            lines += getString(
                R.string.inspect_line_ventoy_present,
                report.ventoyVersion ?: getString(R.string.inspect_version_unknown),
            )
            lines += getString(
                R.string.inspect_line_bundled,
                report.bundledVersion ?: getString(R.string.inspect_version_unknown),
            )
        } else {
            lines += getString(R.string.inspect_line_ventoy_absent)
        }
        report.dataPartition?.let { info ->
            lines += getString(R.string.inspect_line_files, info.fileCount, info.bootableCount)
            if (info.bootableImages.isNotEmpty()) {
                val previewNames = info.bootableImages.take(PREVIEW_IMAGE_COUNT).map { it.name }
                lines += getString(R.string.inspect_line_iso_names, previewNames.joinToString(", "))
                if (info.bootableCount > previewNames.size) {
                    lines += getString(R.string.inspect_images_preview_count, previewNames.size, info.bootableCount)
                }
            }
            if (info.scanLimited) lines += imageScanLimitText()
            if (info.emptyImageCount > 0) {
                var names = info.emptyImageNames.joinToString(", ")
                if (info.emptyImageCount > info.emptyImageNames.size) {
                    names += " …"
                }
                lines += getString(
                    R.string.inspect_line_empty_images,
                    info.emptyImageCount,
                    names,
                )
            }
            if (info.freeBytes >= 0) {
                lines += getString(R.string.inspect_line_free, formatCapacity(info.freeBytes))
            }
        }
        report.notes.forEach { note ->
            lines += getString(
                when (note) {
                    DriveNote.DISK_EMPTY -> R.string.inspect_note_empty
                    DriveNote.NOT_VENTOY -> R.string.inspect_note_not_ventoy
                    DriveNote.VERSION_UNREADABLE -> R.string.inspect_note_version_unreadable
                    DriveNote.GPT_RECOMMENDED_OVER_2TB -> R.string.inspect_note_gpt_recommended
                    DriveNote.UPDATE_AVAILABLE -> R.string.inspect_note_update_available
                    DriveNote.UP_TO_DATE -> R.string.inspect_note_up_to_date
                    DriveNote.NEWER_THAN_BUNDLED -> R.string.inspect_note_newer_than_bundled
                },
            )
        }
        return lines.joinToString("\n")
    }

    private fun showImageBrowser() {
        val info = lastReport?.dataPartition ?: return
        if (info.bootableImages.isEmpty() || imageBrowserDialog?.isShowing == true) return
        val dialog = createBootImageBrowser(this, info)
        dialog.setOnDismissListener {
            if (imageBrowserDialog === dialog) imageBrowserDialog = null
        }
        imageBrowserDialog = dialog
        dialog.show()
    }

    private fun formatCapacity(bytes: Long): String {
        val gib = bytes.toDouble() / (1024.0 * 1024.0 * 1024.0)
        return if (gib >= 1024.0) {
            String.format(Locale.US, "%.2f TiB", gib / 1024.0)
        } else {
            String.format(Locale.US, "%.1f GiB", gib)
        }
    }

    private fun renderInstallProgress(presentation: InstallProgressPresentation) {
        installProgressPresentation = presentation
        presentation.stageStates.forEachIndexed { index, state ->
            installStageLabels[index].setTextColor(
                ContextCompat.getColor(this, state.labelColorRes())
            )
            installStageStates[index].apply {
                text = getString(state.textRes())
                setTextColor(ContextCompat.getColor(this@MainActivity, state.stateColorRes()))
            }
        }
        renderInstallAction(presentation)
    }

    private fun renderInstallAction(presentation: InstallProgressPresentation) {
        when (presentation.actionState) {
            InstallActionState.IDLE,
            InstallActionState.SUCCESS -> {
                buttonInstall.setBackgroundResource(R.drawable.button_primary)
                buttonInstall.setText(R.string.install_ventoy)
            }
            InstallActionState.FLASHING,
            InstallActionState.VERIFYING -> {
                buttonInstall.setBackgroundResource(R.drawable.button_install_progress)
                buttonInstall.background.level = presentation.overallPercent * 100
                buttonInstall.text = getString(
                    when {
                        presentation.actionState == InstallActionState.VERIFYING ->
                            R.string.install_verifying_progress
                        UsbOperationStore.state.value.request?.action == UsbAction.UPDATE ->
                            R.string.update_progress
                        else ->
                            R.string.install_flashing_progress
                    },
                    presentation.overallPercent,
                )
            }
            InstallActionState.FAILED -> {
                buttonInstall.setBackgroundResource(R.drawable.button_primary)
                buttonInstall.setText(R.string.install_retry)
            }
        }
    }

    private fun InstallUiStageState.textRes(): Int {
        return when (this) {
            InstallUiStageState.PENDING -> R.string.progress_state_pending
            InstallUiStageState.ACTIVE -> R.string.progress_state_active
            InstallUiStageState.COMPLETE -> R.string.progress_state_complete
            InstallUiStageState.FAILED -> R.string.progress_state_failed
        }
    }

    private fun InstallUiStageState.labelColorRes(): Int {
        return when (this) {
            InstallUiStageState.PENDING -> R.color.ventoid_text_secondary
            InstallUiStageState.ACTIVE -> R.color.ventoid_primary
            InstallUiStageState.COMPLETE -> R.color.ventoid_text_primary
            InstallUiStageState.FAILED -> R.color.ventoid_error
        }
    }

    private fun InstallUiStageState.stateColorRes(): Int {
        return when (this) {
            InstallUiStageState.PENDING -> R.color.ventoid_text_secondary
            InstallUiStageState.ACTIVE -> R.color.ventoid_primary
            InstallUiStageState.COMPLETE -> R.color.ventoid_success
            InstallUiStageState.FAILED -> R.color.ventoid_error
        }
    }

    private fun selectedReserveSectors(): Long? {
        val reservedSpaceGiB = parseReservedSpaceGiB(editReservedSpace.text?.toString().orEmpty())
        if (reservedSpaceGiB == null) {
            toast(R.string.reserved_space_invalid)
            return null
        }

        return reservedSpaceSectors(reservedSpaceGiB) ?: run {
            toast(R.string.reserved_space_too_large)
            null
        }
    }

    private fun reservedSpaceSectors(gib: Long): Long? {
        if (gib < 0L) return null
        return try {
            Math.multiplyExact(gib, VentoyConstants.SECTORS_PER_GIB)
        } catch (_: ArithmeticException) {
            null
        }
    }

    private fun parseReservedSpaceGiB(rawValue: String): Long? {
        val trimmed = rawValue.trim()
        if (trimmed.isEmpty()) return 0L
        val gib = trimmed.toLongOrNull() ?: return null
        return if (gib < 0L) null else gib
    }

    private fun validatedReservedSpaceGiB(rawValue: String): Long? {
        val gib = parseReservedSpaceGiB(rawValue) ?: return null
        return if (reservedSpaceSectors(gib) != null) gib else null
    }

    private fun selectedPartitionScheme(): PartitionScheme {
        return PartitionScheme.fromSpinnerPosition(spinnerPartitionScheme.selectedItemPosition)
    }

    private fun createSpinnerAdapter(items: List<String>): ArrayAdapter<String> {
        return ArrayAdapter(
            this,
            R.layout.item_spinner_selected,
            items,
        ).apply {
            setDropDownViewResource(R.layout.item_spinner_dropdown)
        }
    }

    private fun PartitionScheme.toDisplayLabel(): String {
        return getString(
            if (this == PartitionScheme.GPT) {
                R.string.partition_scheme_gpt_short
            } else {
                R.string.partition_scheme_mbr_short
            }
        )
    }

}
