package com.ventoid.app

import android.app.Activity
import android.app.LocaleManager
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.LocaleList
import android.os.PatternMatcher
import android.view.View
import android.widget.Button
import android.widget.TextView
import androidx.core.content.FileProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.ventoid.app.install.InstallerAssets
import com.ventoid.app.install.LocalVentoyPackage
import com.ventoid.app.install.VentoyArchive
import com.ventoid.app.operation.UsbAction
import com.ventoid.app.operation.UsbOperationStore
import com.ventoid.app.operation.UsbRequest
import com.ventoid.app.operation.UsbTarget
import java.io.File
import java.io.RandomAccessFile
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class LocalPackageWorkflowTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    @Before
    fun setup() {
        assertEquals("com.ventoid.app.localpackage", context.packageName)
        if (Build.VERSION.SDK_INT >= 33) {
            context.getSystemService(LocaleManager::class.java).applicationLocales = LocaleList.forLanguageTags("en-US")
        }
        LocalVentoyPackage.clear(context)
    }

    @After
    fun cleanup() {
        if (context.packageName == "com.ventoid.app.localpackage") LocalVentoyPackage.clear(context)
        if (Build.VERSION.SDK_INT >= 33) {
            context.getSystemService(LocaleManager::class.java).applicationLocales = LocaleList.getEmptyLocaleList()
        }
    }

    @Test
    fun noBundledPayloadOrUnverifiedWriter() {
        for (path in listOf("boot/boot.img", "boot/core.img", "ventoy/ventoy.disk.img", "ventoy/ventoy.disk.img.sha256")) {
            assertTrue(runCatching { context.assets.open(path).close() }.isFailure)
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            waitForPackageStatus(scenario, R.string.package_status_missing)
            val target = UsbTarget("fake", "Fake USB", "/test/fake")
            assertNull(UsbOperationStore.reserve(UsbRequest(UsbAction.PREPARE, target)))
            assertNull(UsbOperationStore.reserve(UsbRequest(UsbAction.UPDATE, target)))
            val id = UsbOperationStore.reserve(UsbRequest(UsbAction.INSPECT, target))!!
            UsbOperationStore.cancelPending(id)
        }
    }

    @Test
    fun missingLocalPackageShowsImportGuidanceWithoutUsb() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            waitForPackageStatus(scenario, R.string.package_status_missing)
            scenario.onActivity { activity ->
                assertEquals(
                    activity.getString(R.string.package_status_missing),
                    activity.findViewById<TextView>(R.id.text_package_status).text.toString(),
                )
                val importButton = activity.findViewById<Button>(R.id.button_import_package)
                assertTrue(importButton.isEnabled)
                assertEquals(activity.getString(R.string.package_import_button), importButton.text.toString())
                assertEquals(View.GONE, activity.findViewById<Button>(R.id.button_remove_package).visibility)
                assertEquals(
                    activity.getString(R.string.secure_boot_not_imported),
                    activity.findViewById<TextView>(R.id.text_secure_boot_status).text.toString(),
                )
                val explanation = activity.findViewById<TextView>(R.id.text_package_explanation).text.toString()
                assertTrue(explanation.contains("WinPE"))
                assertTrue(explanation.contains("WIMBOOT"))
                assertFalse(activity.findViewById<Button>(R.id.button_install).isEnabled)
                assertTrue(activity.findViewById<Button>(R.id.button_diagnostics).isEnabled)
                assertTrue(activity.findViewById<Button>(R.id.button_help).isEnabled)
                assertTrue(activity.findViewById<Button>(R.id.button_package_source).isEnabled)
            }
        }
    }

    @Test
    fun packageImportPickerUsesOpenDocumentAndCancelKeepsMissingState() {
        val monitor = instrumentation.addMonitor(
            IntentFilter(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                addDataType("*/*")
            },
            android.app.Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null),
            true,
        )
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                waitForPackageStatus(scenario, R.string.package_status_missing)
                scenario.onActivity { activity ->
                    assertTrue(activity.findViewById<Button>(R.id.button_import_package).performClick())
                }
                instrumentation.waitForIdleSync()
                assertEquals(1, monitor.hits)
                waitForPackageStatus(scenario, R.string.package_status_missing)
                scenario.onActivity { activity ->
                    val importButton = activity.findViewById<Button>(R.id.button_import_package)
                    assertTrue(importButton.isEnabled)
                    assertEquals(activity.getString(R.string.package_import_button), importButton.text.toString())
                    assertEquals(View.GONE, activity.findViewById<Button>(R.id.button_remove_package).visibility)
                    assertEquals(View.GONE, activity.findViewById<TextView>(R.id.text_package_notice).visibility)
                }
            }
        } finally {
            instrumentation.removeMonitor(monitor)
        }
    }

    @Test
    fun invalidPackageImportFailsSafelyAndKeepsMissingState() {
        val context = instrumentation.targetContext
        val directory = File(context.cacheDir, "diagnostics").apply { mkdirs() }
        val invalid = File.createTempFile("invalid-ventoy-", ".bin", directory)
        invalid.writeText("not a Ventoy package")
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.diagnostics", invalid)
        val monitor = instrumentation.addMonitor(
            IntentFilter(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                addDataType("*/*")
            },
            android.app.Instrumentation.ActivityResult(Activity.RESULT_OK, Intent().setData(uri)),
            true,
        )
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                waitForPackageStatus(scenario, R.string.package_status_missing)
                scenario.onActivity { activity ->
                    assertTrue(activity.findViewById<Button>(R.id.button_import_package).performClick())
                }
                instrumentation.waitForIdleSync()
                assertEquals(1, monitor.hits)
                waitForPackageNotice(scenario, R.string.package_import_failed)
                scenario.onActivity { activity ->
                    val notice = activity.findViewById<TextView>(R.id.text_package_notice)
                    assertEquals(View.VISIBLE, notice.visibility)
                    assertEquals(activity.getString(R.string.package_import_failed), notice.text.toString())
                    assertFalse(notice.text.toString().contains("Exception"))
                    assertFalse(notice.text.toString().contains(invalid.name))
                    assertEquals(
                        activity.getString(R.string.package_status_missing),
                        activity.findViewById<TextView>(R.id.text_package_status).text.toString(),
                    )
                    val importButton = activity.findViewById<Button>(R.id.button_import_package)
                    assertTrue(importButton.isEnabled)
                    assertEquals(activity.getString(R.string.package_import_button), importButton.text.toString())
                    assertEquals(View.GONE, activity.findViewById<Button>(R.id.button_remove_package).visibility)
                }
            }
        } finally {
            instrumentation.removeMonitor(monitor)
            invalid.delete()
        }
    }

    @Test
    fun packageSourceButtonTargetsOnlyTheOfficialVentoyRelease() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            waitForPackageStatus(scenario, R.string.package_status_missing)
            val monitor = instrumentation.addMonitor(
                IntentFilter(Intent.ACTION_VIEW).apply {
                    addDataScheme("https")
                    addDataAuthority("github.com", null)
                    addDataPath("/ventoy/Ventoy/releases/tag/v1.1.19", PatternMatcher.PATTERN_LITERAL)
                },
                android.app.Instrumentation.ActivityResult(Activity.RESULT_CANCELED, null),
                true,
            )
            try {
                scenario.onActivity { activity ->
                    assertTrue(activity.findViewById<Button>(R.id.button_package_source).performClick())
                }
                instrumentation.waitForIdleSync()
                assertEquals(1, monitor.hits)
            } finally {
                instrumentation.removeMonitor(monitor)
            }
        }
    }

    private fun waitForPackageStatus(scenario: ActivityScenario<MainActivity>, statusRes: Int) {
        val deadline = System.currentTimeMillis() + 30000
        do {
            instrumentation.waitForIdleSync()
            var matched = false
            scenario.onActivity { activity ->
                matched = activity.findViewById<TextView>(R.id.text_package_status).text.toString() ==
                    activity.getString(statusRes)
            }
            if (matched) return
            Thread.sleep(25)
        } while (System.currentTimeMillis() < deadline)
        fail("Package status did not reach ${instrumentation.targetContext.getString(statusRes)}")
    }

    private fun waitForPackageNotice(scenario: ActivityScenario<MainActivity>, noticeRes: Int) {
        val deadline = System.currentTimeMillis() + 30000
        do {
            instrumentation.waitForIdleSync()
            var matched = false
            scenario.onActivity { activity ->
                val notice = activity.findViewById<TextView>(R.id.text_package_notice)
                matched = notice.visibility == View.VISIBLE &&
                    notice.text.toString() == activity.getString(noticeRes)
            }
            if (matched) return
            Thread.sleep(25)
        } while (System.currentTimeMillis() < deadline)
        fail("Package notice did not appear: ${instrumentation.targetContext.getString(noticeRes)}")
    }

    /** Optional real, pinned fixture staged with run-as in the isolated test app. */
    @Test
    fun verifiedImportSurvivesRotationAndBadReplacementButNotCorruption() {
        val archiveName = InstrumentationRegistry.getArguments().getString("ventoidArchive")
        org.junit.Assume.assumeTrue(archiveName in listOf("linux.tar.gz", "windows.zip"))
        val folder = File(context.cacheDir, "diagnostics")
        val archive = File(folder, requireNotNull(archiveName))
        assertTrue("Missing QA archive", archive.isFile)
        val invalid = File.createTempFile("broken", ".zip", folder).apply { writeText("invalid") }
        try {
            ActivityScenario.launch(MainActivity::class.java).use { scenario ->
                waitForPackageStatus(scenario, R.string.package_status_missing)
                selectFile(scenario, archive)
                scenario.recreate()
                waitForPackageStatus(scenario, R.string.package_status_ready)
                val support = LocalVentoyPackage.inspect(context)
                assertTrue(support.supported)
                assertEquals(VentoyArchive.EFI_CLEAN_SHA256, support.ventoyDiskSha256?.lowercase())
                assertEquals(VentoyArchive.CORE_SIZE, InstallerAssets.load(context).coreImg.size)
                selectFile(scenario, invalid)
                waitForPackageNotice(scenario, R.string.package_import_failed)
                waitForPackageStatus(scenario, R.string.package_status_ready)
                assertEquals(support, LocalVentoyPackage.inspect(context))

                RandomAccessFile(File(context.noBackupFilesDir, "ventoy-package.bin"), "rw").use {
                    it.seek(5)
                    val previous = it.read()
                    it.seek(5)
                    it.write(previous xor 1)
                }
                assertTrue(runCatching { InstallerAssets.load(context) }.isFailure)
                scenario.recreate()
                waitForPackageStatus(scenario, R.string.package_status_invalid)
                scenario.onActivity { activity ->
                    assertFalse(activity.findViewById<Button>(R.id.button_install).isEnabled)
                    assertTrue(activity.findViewById<Button>(R.id.button_remove_package).performClick())
                }
                instrumentation.waitForIdleSync()
                val confirm = context.getString(R.string.package_remove_confirm_action)
                val deadline = android.os.SystemClock.elapsedRealtime() + 5000
                var clicked = false
                while (!clicked && android.os.SystemClock.elapsedRealtime() < deadline) {
                    val window = instrumentation.uiAutomation.rootInActiveWindow
                    val node = window?.findAccessibilityNodeInfosByText(confirm)
                        ?.firstOrNull { it.isClickable && it.text.toString().equals(confirm, true) }
                    clicked = node?.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK) == true
                    if (!clicked) Thread.sleep(50)
                }
                assertTrue("The removal confirmation button was not accessible", clicked)
                waitForPackageStatus(scenario, R.string.package_status_missing)
                assertFalse(LocalVentoyPackage.isPresent(context))
            }
        } finally {
            invalid.delete()
        }
    }

    private fun selectFile(scenario: ActivityScenario<MainActivity>, file: File) {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.diagnostics", file)
        val monitor = instrumentation.addMonitor(
            IntentFilter(Intent.ACTION_OPEN_DOCUMENT).apply { addDataType("*/*") },
            android.app.Instrumentation.ActivityResult(Activity.RESULT_OK, Intent().setData(uri)),
            true,
        )
        try {
            scenario.onActivity { activity ->
                assertTrue(activity.findViewById<Button>(R.id.button_import_package).performClick())
            }
            instrumentation.waitForIdleSync()
            assertEquals(1, monitor.hits)
        } finally {
            instrumentation.removeMonitor(monitor)
        }
    }
}
