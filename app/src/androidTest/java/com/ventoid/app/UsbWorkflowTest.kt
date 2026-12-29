package com.ventoid.app

import android.app.AlertDialog
import android.app.LocaleManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Rect
import android.os.Build
import android.os.LocaleList
import android.os.SystemClock
import android.text.format.Formatter
import android.view.View
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ListView
import android.widget.Spinner
import android.widget.TextView
import android.view.accessibility.AccessibilityNodeInfo
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.ventoid.app.copy.IsoCopyResult
import com.ventoid.app.install.InstallStage
import com.ventoid.app.inspect.BootableImage
import com.ventoid.app.inspect.DataPartitionInfo
import com.ventoid.app.inspect.DriveNote
import com.ventoid.app.inspect.DriveReport
import com.ventoid.app.inspect.PartitionStyle
import com.ventoid.app.install.PartitionScheme
import com.ventoid.app.operation.LastPreparedRecord
import com.ventoid.app.operation.LastPreparedStore
import com.ventoid.app.operation.StatusText
import com.ventoid.app.operation.UsbAction
import com.ventoid.app.operation.UsbOperationStore
import com.ventoid.app.operation.UsbOperationService
import com.ventoid.app.operation.UsbRequest
import com.ventoid.app.operation.UsbTarget
import com.ventoid.app.util.VentoidFileLogger
import java.io.File
import java.io.RandomAccessFile
import org.junit.After
import org.junit.Before
import org.junit.Assert.*
import org.junit.Test

/** Screen/lifecycle checks use a synthetic target; these tests never open or write a USB device. */
class UsbWorkflowTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val target = UsbTarget("test-only", "Test USB", "/test/usb")
    private val diagnosticVersionLine = "Ventoid ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})"

    @Before
    fun useEnglishForDefaultAssertions() {
        if (Build.VERSION.SDK_INT >= 33) {
            instrumentation.targetContext.getSystemService(LocaleManager::class.java).applicationLocales = LocaleList.forLanguageTags("en-US")
        }
    }

    @After
    fun cleanup() {
        UsbOperationStore.finish(UsbOperationStore.state.value.id, StatusText(R.string.operation_cancelled))
        if (Build.VERSION.SDK_INT >= 33) {
            instrumentation.targetContext.getSystemService(LocaleManager::class.java).applicationLocales = LocaleList.getEmptyLocaleList()
        }
    }

    @Test
    fun rotationKeepsProgressAndLocksAllOperationControls() {
        val id = UsbOperationStore.reserve(UsbRequest(UsbAction.UPDATE, target))!!
        UsbOperationStore.authorize(id)
        UsbOperationStore.claim(id)
        val presentation = InstallProgressPresenter.forStep(InstallStage.VENTOY, 42)
        UsbOperationStore.progress(id, StatusText(R.string.progress_ventoy), presentation)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.recreate()
            scenario.onActivity { activity ->
                assertFalse(activity.findViewById<Button>(R.id.button_refresh).isEnabled)
                assertFalse(activity.findViewById<Button>(R.id.button_install).isEnabled)
                assertFalse(activity.findViewById<Spinner>(R.id.spinner_partition_scheme).isEnabled)
                assertEquals(activity.getString(R.string.progress_ventoy), activity.findViewById<TextView>(R.id.text_stage_title).text.toString())
                assertEquals(id, UsbOperationStore.state.value.id)
                assertEquals(presentation, UsbOperationStore.state.value.presentation)
                assertNull(UsbOperationStore.reserve(UsbRequest(UsbAction.PREPARE, target)))
            }
        }
        assertTrue("Destroying the screen must not cancel the operation", UsbOperationStore.state.value.busy)
    }

    @Test
    fun confirmationSurvivesRecreationAndCancelCannotStartAWriter() {
        val id = UsbOperationStore.reserve(UsbRequest(UsbAction.PREPARE, target))!!
        UsbOperationStore.authorize(id)
        UsbOperationStore.claim(id)
        UsbOperationStore.awaitConfirmation(id, 32L * 1024 * 1024 * 1024)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.recreate()
            scenario.onActivity { activity ->
                val field = MainActivity::class.java.getDeclaredField("confirmationDialog").apply { isAccessible = true }
                val dialog = field.get(activity) as AlertDialog
                assertTrue(dialog.isShowing)
                val message = dialog.findViewById<TextView>(android.R.id.message).text.toString()
                assertTrue(message.contains("Test USB"))
                assertTrue(message.contains("32.0 GiB"))
                dialog.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
            }
            instrumentation.waitForIdleSync()
            scenario.onActivity {
                assertFalse(UsbOperationStore.state.value.busy)
                assertNull(UsbOperationStore.claim(id))
            }
        }
    }

    @Test
    fun koreanLocaleLoadsTranslatedControlsAndOfflineHelp() {
        if (Build.VERSION.SDK_INT < 33) return
        instrumentation.targetContext.getSystemService(LocaleManager::class.java).applicationLocales = LocaleList.forLanguageTags("ko")
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                assertEquals("USB 준비", activity.findViewById<Button>(R.id.button_install).text.toString())
                assertEquals("진단 보고서", activity.findViewById<Button>(R.id.button_diagnostics).text.toString())
                val help = activity.getString(R.string.help_body)
                assertTrue(help.contains("ISO 파일 복사"))
                assertTrue(help.contains("ENROLL_THIS_KEY_IN_MOKMANAGER.cer"))
                assertTrue(activity.findViewById<Button>(R.id.button_help).performClick())
            }
        }
    }

    @Test
    fun imageBrowserSearchesAllScannedPathsAndShowsSizesAndLimits() {
        val rootImage = BootableImage("/ubuntu.iso", 1_500_000_000L)
        val nestedImage = BootableImage("/Rescue/ubuntu.iso", 4_000_000_000L)
        val images = (1..103).map { BootableImage("/Archive/image$it.iso", 1234) } +
            listOf(rootImage, nestedImage)
        val report = DriveReport(
            capacityBytes = 64L * 1024 * 1024 * 1024,
            blockSize = 512,
            partitionStyle = PartitionStyle.GPT,
            ventoyDetected = true,
            ventoyLayout = null,
            ventoyVersion = "1.1.19",
            bundledVersion = "1.1.19",
            updateAvailable = false,
            gptRecommended = false,
            notes = emptyList(),
            dataPartition = DataPartitionInfo(
                totalBytes = 63L * 1024 * 1024 * 1024,
                freeBytes = 32L * 1024 * 1024 * 1024,
                fileCount = images.size,
                bootableImages = images,
                scanLimited = true,
            ),
        )

        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var dialog: AlertDialog
            lateinit var sizeText: String
            scenario.onActivity { activity ->
                val browse = activity.findViewById<Button>(R.id.button_browse_images)
                assertEquals(View.GONE, browse.visibility)
                MainActivity::class.java.getDeclaredMethod("renderInspectReport", DriveReport::class.java)
                    .apply { isAccessible = true }.invoke(activity, report)
                assertEquals(View.VISIBLE, browse.visibility)
                val summary = activity.findViewById<TextView>(R.id.text_inspect_result).text.toString()
                assertTrue(summary.contains(activity.imageScanLimitText()))
                assertTrue(summary.contains(activity.getString(R.string.inspect_images_preview_count, 5, images.size)))
                assertTrue(browse.performClick())
                dialog = MainActivity::class.java.getDeclaredField("imageBrowserDialog")
                    .apply { isAccessible = true }.get(activity) as AlertDialog
                assertEquals(images.size, dialog.findViewById<ListView>(R.id.image_list).count)
                assertEquals(View.VISIBLE, dialog.findViewById<TextView>(R.id.image_scan_notice).visibility)
                dialog.findViewById<EditText>(R.id.image_search).setText(" UBUNTU.ISO ")
                assertEquals(2, dialog.findViewById<ListView>(R.id.image_list).count)
                dialog.findViewById<EditText>(R.id.image_search).setText("rescue/")
                assertEquals(1, dialog.findViewById<ListView>(R.id.image_list).count)
                sizeText = Formatter.formatShortFileSize(activity, nestedImage.sizeBytes)
            }
            waitForText(nestedImage.path)
            waitForText(sizeText)
            scenario.onActivity {
                dialog.findViewById<EditText>(R.id.image_search).setText("missing.iso")
                assertEquals(View.VISIBLE, dialog.findViewById<TextView>(R.id.image_no_results).visibility)
            }
        }
    }

    @Test
    fun missingDriveFailsWithoutLeavingAReplayableServiceRequest() {
        val id = UsbOperationStore.reserve(UsbRequest(UsbAction.UPDATE, target))!!
        UsbOperationStore.authorize(id)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { UsbOperationService.start(it, id) }
            val deadline = System.currentTimeMillis() + 5000
            while (UsbOperationStore.state.value.busy && System.currentTimeMillis() < deadline) {
                instrumentation.waitForIdleSync()
                Thread.sleep(25)
            }
            assertFalse(UsbOperationStore.state.value.busy)
            assertNull(UsbOperationStore.claim(id))
            assertTrue(UsbOperationStore.state.value.text.resource in listOf(
                R.string.operation_start_failed, R.string.update_failed_with_reason,
            ))
            val next = UsbOperationStore.reserve(UsbRequest(UsbAction.INSPECT, target))!!
            scenario.onActivity { UsbOperationService.start(it, id) }
            instrumentation.waitForIdleSync()
            assertEquals(next, UsbOperationStore.state.value.id)
            assertTrue(UsbOperationStore.state.value.waitingPermission)
        }
    }

    @Test
    fun diagnosticsAreReviewedBeforeSharingAndProviderIsLimitedToReports() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                VentoidFileLogger.log("diagnostic-share-test")
                activity.findViewById<Button>(R.id.button_diagnostics).performClick()
            }
            waitForText(diagnosticVersionLine)
            val share = waitForVisibleAction("Share report")
            assertTrue(share.performAction(AccessibilityNodeInfo.ACTION_CLICK))
            instrumentation.waitForIdleSync()
            val context = instrumentation.targetContext
            val report = File(context.cacheDir, "diagnostics/ventoid-diagnostics.txt")
            assertTrue(report.readText().contains("diagnostic-share-test"))
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.diagnostics", report)
            assertTrue(context.contentResolver.openInputStream(uri)!!.bufferedReader().use {
                it.readText().contains(diagnosticVersionLine)
            })
            try {
                FileProvider.getUriForFile(context, "${context.packageName}.diagnostics", File(context.cacheDir, "unrelated.txt"))
                fail("Provider must not expose unrelated cache files")
            } catch (_: IllegalArgumentException) {
                // Expected: the provider exposes only the diagnostics directory.
            }
        }
    }

    @Test
    fun saveUsesTheDocumentChosenByTheUser() {
        val context = instrumentation.targetContext
        val directory = File(context.cacheDir, "diagnostics").apply { mkdirs() }
        val destination = File.createTempFile("saved-report-", ".txt", directory)
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.diagnostics", destination)
        val monitor = instrumentation.addMonitor(
            IntentFilter(Intent.ACTION_CREATE_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                addDataType("text/plain")
            },
            android.app.Instrumentation.ActivityResult(android.app.Activity.RESULT_OK, Intent().setData(uri)), true,
        )
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity -> activity.findViewById<Button>(R.id.button_diagnostics).performClick() }
                val save = waitForVisibleAction("Save report")
                assertTrue(save.performAction(AccessibilityNodeInfo.ACTION_CLICK))
                val deadline = System.currentTimeMillis() + 5000
                while ((!destination.isFile || destination.length() == 0L) && System.currentTimeMillis() < deadline) {
                    instrumentation.waitForIdleSync()
                    Thread.sleep(25)
                }
                assertTrue(destination.readText().contains(diagnosticVersionLine))
            }
        } finally {
            instrumentation.removeMonitor(monitor)
            destination.delete()
        }
    }

    @Test
    fun partitionSchemeGuidanceSwitchesAndWarnsOnOversizedDrive() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            instrumentation.waitForIdleSync()
            scenario.onActivity { activity ->
                activity.findViewById<Spinner>(R.id.spinner_partition_scheme).setSelection(0)
            }
            instrumentation.waitForIdleSync()
            scenario.onActivity { activity ->
                val help = activity.findViewById<TextView>(R.id.text_partition_scheme_help)
                assertEquals(activity.getString(R.string.partition_scheme_help_mbr), help.text.toString())
                activity.findViewById<Spinner>(R.id.spinner_partition_scheme).setSelection(1)
            }
            instrumentation.waitForIdleSync()
            scenario.onActivity { activity ->
                val help = activity.findViewById<TextView>(R.id.text_partition_scheme_help)
                assertEquals(activity.getString(R.string.partition_scheme_help_gpt), help.text.toString())
                activity.findViewById<Spinner>(R.id.spinner_partition_scheme).setSelection(0)
            }
            instrumentation.waitForIdleSync()
            scenario.onActivity { activity ->
                val spinner = activity.findViewById<Spinner>(R.id.spinner_partition_scheme)
                val help = activity.findViewById<TextView>(R.id.text_partition_scheme_help)
                assertEquals(0, spinner.selectedItemPosition)
                val report = DriveReport(
                    capacityBytes = 3L * 1024 * 1024 * 1024 * 1024,
                    blockSize = 512,
                    partitionStyle = PartitionStyle.MBR,
                    ventoyDetected = false,
                    ventoyLayout = null,
                    ventoyVersion = null,
                    bundledVersion = "1.1.19",
                    updateAvailable = false,
                    gptRecommended = true,
                    notes = listOf(DriveNote.GPT_RECOMMENDED_OVER_2TB),
                )
                MainActivity::class.java.getDeclaredMethod("renderInspectReport", DriveReport::class.java)
                    .apply { isAccessible = true }.invoke(activity, report)
                assertEquals(0, spinner.selectedItemPosition)
                assertEquals(
                    activity.getString(R.string.partition_scheme_help_gpt_recommended),
                    help.text.toString(),
                )
                assertEquals(
                    ContextCompat.getColor(activity, R.color.ventoid_warning),
                    help.currentTextColor,
                )
                spinner.setSelection(1)
            }
            instrumentation.waitForIdleSync()
            scenario.onActivity { activity ->
                val help = activity.findViewById<TextView>(R.id.text_partition_scheme_help)
                assertEquals(activity.getString(R.string.partition_scheme_help_gpt), help.text.toString())
            }
        }
    }

    @Test
    fun helpDialogShowsTrustAndVerificationSection() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            lateinit var heading: String
            val versionLabel = "Ventoid ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})"
            scenario.onActivity { activity ->
                val trust = activity.getString(
                    R.string.help_trust_section,
                    BuildConfig.VERSION_NAME,
                    BuildConfig.VERSION_CODE,
                    activity.getString(R.string.secure_boot_checking),
                )
                heading = trust.substringBefore('\n')
                activity.findViewById<Button>(R.id.button_help).performClick()
            }
            instrumentation.waitForIdleSync()
            waitForText(heading)
            waitForText(versionLabel)
        }
    }

    @Test
    fun copyIsoTabDefaultsReadbackOffLocksControlsAndSupportsCancel() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.findViewById<TextView>(R.id.tab_copy).performClick()
                assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.panel_copy).visibility)
                assertEquals(View.GONE, activity.findViewById<View>(R.id.panel_inspect).visibility)
                assertFalse(activity.findViewById<CheckBox>(R.id.checkbox_verify_readback).isChecked)
                assertFalse(activity.findViewById<Button>(R.id.button_start_copy).isEnabled)
                assertEquals(View.GONE, activity.findViewById<Button>(R.id.button_cancel_copy).visibility)
                val prefs = activity.getPreferences(Context.MODE_PRIVATE)
                assertTrue(prefs.all.keys.none { key ->
                    listOf("copy", "iso", "uri", "tree", "source", "destination")
                        .any { key.contains(it, ignoreCase = true) }
                })
                assertTrue(prefs.all.values.none { value ->
                    value is String && value.contains("content://")
                })
            }

            val id = UsbOperationStore.reserve(UsbRequest(
                UsbAction.COPY_ISO,
                UsbTarget("saf:content://tree/test", "Test folder", "saf"),
            ))!!
            UsbOperationStore.authorize(id)

            val deadline = System.currentTimeMillis() + 5000
            var cancelVisible = false
            while (!cancelVisible && System.currentTimeMillis() < deadline) {
                instrumentation.waitForIdleSync()
                scenario.onActivity { activity ->
                    cancelVisible = activity.findViewById<Button>(R.id.button_cancel_copy).visibility == View.VISIBLE
                }
                if (!cancelVisible) Thread.sleep(25)
            }
            scenario.onActivity { activity ->
                assertEquals(View.VISIBLE, activity.findViewById<Button>(R.id.button_cancel_copy).visibility)
                assertFalse(activity.findViewById<Button>(R.id.button_install).isEnabled)
                assertFalse(activity.findViewById<Button>(R.id.button_refresh).isEnabled)
                assertFalse(activity.findViewById<Spinner>(R.id.spinner_partition_scheme).isEnabled)
                assertFalse(activity.findViewById<Button>(R.id.button_pick_iso).isEnabled)
                assertFalse(activity.findViewById<Button>(R.id.button_start_copy).isEnabled)
                activity.findViewById<Button>(R.id.button_cancel_copy).performClick()
            }
            assertTrue(UsbOperationStore.state.value.cancelRequested)
        }
    }

    private val memtestSha256 = "7AE9DA32C9BF42BC9EB6FE53C5137E3619D9E2618D42A11F601EA4AF25C7E555"

    private fun finishCopy(bytes: Long, hash: String) {
        val id = UsbOperationStore.reserve(UsbRequest(UsbAction.COPY_ISO, target))!!
        assertTrue(UsbOperationStore.authorize(id))
        assertNotNull(UsbOperationStore.claim(id))
        UsbOperationStore.finish(
            id,
            StatusText(R.string.copy_success_verified, listOf("renamed.iso")),
            copyResult = IsoCopyResult("renamed.iso", bytes, hash, true, null),
        )
    }

    @Test
    fun copyResultRestoresBiosAdviceOnlyForTheAffectedImage() {
        finishCopy(6_256_640L, memtestSha256)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.recreate()
            instrumentation.waitForIdleSync()
            scenario.onActivity { activity ->
                activity.findViewById<TextView>(R.id.tab_copy).performClick()
                val warning = activity.findViewById<TextView>(R.id.text_copy_boot_warning)
                assertEquals(View.VISIBLE, warning.visibility)
                assertEquals(activity.getString(R.string.copy_memtest_920_bios_warning), warning.text.toString())
                assertTrue(warning.text.contains("grub-memtest.iso"))
                assertTrue(activity.findViewById<TextView>(R.id.text_copy_status).text.contains(memtestSha256))
                assertFalse(UsbOperationStore.state.value.failed)
            }

            finishCopy(20_295_680L, "8A8E257B37CF5983C913006A268EDE5B0ED144FE356E7BF807398C7B2BEA8390")
            instrumentation.waitForIdleSync()
            scenario.onActivity { activity ->
                assertEquals(View.GONE, activity.findViewById<View>(R.id.text_copy_boot_warning).visibility)
            }
        }
    }

    @Test
    fun pickingAnotherFileOfTheSameSizeClearsThePreviousWarningEvenAfterResume() {
        val context = instrumentation.targetContext
        val directory = File(context.cacheDir, "diagnostics").apply { mkdirs() }
        val file = File.createTempFile("memtest", ".iso", directory)
        RandomAccessFile(file, "rw").use { it.setLength(6_256_640L) }
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.diagnostics", file)
        val monitor = instrumentation.addMonitor(
            IntentFilter(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                addDataType("*/*")
            },
            android.app.Instrumentation.ActivityResult(android.app.Activity.RESULT_OK, Intent().setData(uri)), true,
        )
        try {
            finishCopy(file.length(), memtestSha256)
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    activity.findViewById<TextView>(R.id.tab_copy).performClick()
                    assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.text_copy_boot_warning).visibility)
                    activity.findViewById<Button>(R.id.button_pick_iso).performClick()
                }
                val deadline = System.currentTimeMillis() + 5000
                var selected = false
                while (!selected && System.currentTimeMillis() < deadline) {
                    instrumentation.waitForIdleSync()
                    scenario.onActivity { activity ->
                        val label = activity.findViewById<TextView>(R.id.text_copy_source).text
                        selected = label.contains(file.name) && label.contains(Formatter.formatFileSize(activity, file.length()))
                    }
                    if (!selected) Thread.sleep(25)
                }
                assertTrue("The document picker did not load the selected file", selected)
                scenario.moveToState(Lifecycle.State.CREATED).moveToState(Lifecycle.State.RESUMED)
                instrumentation.waitForIdleSync()
                scenario.onActivity { activity ->
                    assertEquals(View.GONE, activity.findViewById<View>(R.id.text_copy_boot_warning).visibility)
                }
            }
        } finally {
            instrumentation.removeMonitor(monitor)
            file.delete()
        }
    }

    @Test
    fun over2TiBConfirmationAutoSwitchesMbrToGptAndSurvivesRecreation() {
        val prefs = instrumentation.targetContext.getSharedPreferences("MainActivity", Context.MODE_PRIVATE)
        prefs.edit().putBoolean("partition_scheme_gpt", false).commit()
        val id = UsbOperationStore.reserve(UsbRequest(UsbAction.PREPARE, target, PartitionScheme.MBR))!!
        UsbOperationStore.authorize(id)
        UsbOperationStore.claim(id)
        UsbOperationStore.awaitConfirmation(id, 3L * 1024 * 1024 * 1024 * 1024)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.recreate()
            scenario.onActivity { activity ->
                val field = MainActivity::class.java.getDeclaredField("confirmationDialog").apply { isAccessible = true }
                val dialog = field.get(activity) as AlertDialog
                assertTrue(dialog.isShowing)
                val message = dialog.findViewById<TextView>(android.R.id.message).text.toString()
                assertTrue(message.contains(activity.getString(R.string.partition_scheme_gpt_short)))
                assertTrue(message.contains(activity.getString(R.string.install_confirm_gpt_autoswitched)))
                // Automatic GPT applies only to the confirmed request.
                assertEquals(0, activity.findViewById<Spinner>(R.id.spinner_partition_scheme).selectedItemPosition)
                assertEquals(PartitionScheme.GPT, UsbOperationStore.state.value.request?.scheme)
                assertTrue(UsbOperationStore.state.value.autoSwitchedToGpt)
                dialog.getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
            }
            instrumentation.waitForIdleSync()
            assertFalse(prefs.getBoolean("partition_scheme_gpt", true))
            scenario.onActivity {
                assertFalse(UsbOperationStore.state.value.busy)
                assertNull(UsbOperationStore.claim(id))
            }
        }
    }

    @Test
    fun completedInstallShowsPostInstallRemountGuideAndOpenFilesButton() {
        val id = UsbOperationStore.reserve(UsbRequest(UsbAction.PREPARE, target, PartitionScheme.MBR))!!
        UsbOperationStore.authorize(id)
        UsbOperationStore.claim(id)
        UsbOperationStore.awaitConfirmation(id, 32L * 1024 * 1024 * 1024)
        assertTrue(UsbOperationStore.confirm(id))
        UsbOperationStore.claim(id)
        UsbOperationStore.finish(id, StatusText(R.string.install_success_confirmed, listOf("1.1.19")))
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.panel_post_install).visibility)
                assertEquals(View.VISIBLE, activity.findViewById<Button>(R.id.button_open_files).visibility)
                val guide = activity.findViewById<TextView>(R.id.text_post_install_guide).text.toString()
                assertTrue(guide.isNotBlank())
                assertTrue(guide.contains("exFAT"))
            }
        }
    }

    @Test
    fun helpDialogSwitchesBetweenMokAndBootCompatibilityGuides() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                assertTrue(activity.findViewById<Button>(R.id.button_help).performClick())
            }
            val mokTab = waitForText("Secure Boot / MOK")
            assertTrue(mokTab.performAction(AccessibilityNodeInfo.ACTION_CLICK))
            instrumentation.waitForIdleSync()
            waitForText("ENROLL_THIS_KEY_IN_MOKMANAGER.cer")
            waitForText("VTOY_SECURE_BOOT_POLICY")
            val bootTab = waitForText("Boot compatibility")
            assertTrue(bootTab.performAction(AccessibilityNodeInfo.ACTION_CLICK))
            instrumentation.waitForIdleSync()
            waitForText("Ctrl+R")
            waitForText("F5")
            waitForText("Share guide")
        }
    }

    @Test
    fun diagnosticsReportIncludesCompatibilityTemplateAndLastPreparedRecord() {
        val context = instrumentation.targetContext
        LastPreparedStore.save(
            context,
            LastPreparedRecord(
                ventoyVersion = "9.9.9-test",
                scheme = PartitionScheme.GPT,
                action = UsbAction.INSTALL,
                timestampMillis = 1_700_000_000_000L,
            ),
        )
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                scenario.onActivity { activity ->
                    val lastPrepared = activity.findViewById<TextView>(R.id.text_last_prepared)
                    assertEquals(View.VISIBLE, lastPrepared.visibility)
                    assertTrue(lastPrepared.text.toString().contains("9.9.9-test"))
                    activity.findViewById<Button>(R.id.button_diagnostics).performClick()
                }
                waitForText(diagnosticVersionLine)
                waitForText("Compatibility report template")
            }
        } finally {
            LastPreparedStore.clear(context)
        }
    }

    @Test
    fun longKoreanReportKeepsBothExportActionsOnScreen() {
        if (Build.VERSION.SDK_INT < 33) return
        instrumentation.targetContext.getSystemService(LocaleManager::class.java).applicationLocales =
            LocaleList.forLanguageTags("ko")
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                VentoidFileLogger.log("diagnostic-preview-test\n".repeat(80))
                assertTrue(activity.findViewById<Button>(R.id.button_diagnostics).performClick())
            }
            assertTrue(waitForText("저장하거나 공유하기 전에").isVisibleToUser)
            waitForVisibleAction("보고서 저장")
            waitForVisibleAction("보고서 공유")
        }
    }

    private fun waitForVisibleAction(text: String): AccessibilityNodeInfo {
        val action = waitForText(text)
        val bounds = Rect().also(action::getBoundsInScreen)
        val window = Rect()
        instrumentation.uiAutomation.rootInActiveWindow?.getBoundsInScreen(window)
        assertTrue(
            "Action '$text' is outside the dialog. Button $bounds, window $window",
            action.isVisibleToUser && action.isEnabled && action.isClickable &&
                !bounds.isEmpty && window.contains(bounds.centerX(), bounds.centerY()),
        )
        return action
    }

    private fun waitForText(text: String): AccessibilityNodeInfo {
        val deadline = SystemClock.elapsedRealtime() + 5000
        val automation = instrumentation.uiAutomation
        do {
            instrumentation.waitForIdleSync()
            val root = automation.rootInActiveWindow
            root?.findAccessibilityNodeInfosByText(text)?.firstOrNull()?.let { return it }
            if (SystemClock.elapsedRealtime() >= deadline) {
                throw AssertionError("Missing '$text' in active window ${root?.packageName}/${root?.className}")
            }
            Thread.sleep(25)
        } while (true)
    }
}
