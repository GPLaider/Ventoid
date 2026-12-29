package com.ventoid.app

import android.app.LocaleManager
import android.content.Intent
import android.os.Build
import android.os.LocaleList
import android.view.View
import android.widget.Button
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.ventoid.app.inspect.DriveInspector
import com.ventoid.app.inspect.DriveNote
import com.ventoid.app.inspect.DriveReport
import com.ventoid.app.inspect.PartitionStyle
import com.ventoid.app.inspect.VentoyLayoutInfo
import com.ventoid.app.installer.UpdateTarget
import com.ventoid.app.operation.StatusText
import com.ventoid.app.operation.UsbAction
import com.ventoid.app.operation.UsbOperationService
import com.ventoid.app.operation.UsbOperationStore
import com.ventoid.app.operation.UsbRequest
import com.ventoid.app.operation.UsbTarget
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

/** Update-trial safety checks use synthetic targets and reports; these tests never touch a USB device. */
class UpdateTrialSafetyTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val target = UsbTarget("test-only", "Test USB", "/test/usb")

    @Before
    fun useEnglishForDefaultAssertions() {
        releaseAnyOperation()
        if (Build.VERSION.SDK_INT >= 33) {
            instrumentation.targetContext.getSystemService(LocaleManager::class.java).applicationLocales = LocaleList.forLanguageTags("en-US")
        }
    }

    @After
    fun cleanup() {
        releaseAnyOperation()
        if (Build.VERSION.SDK_INT >= 33) {
            instrumentation.targetContext.getSystemService(LocaleManager::class.java).applicationLocales = LocaleList.getEmptyLocaleList()
        }
    }

    @Test
    fun trialBuildUsesDedicatedApplicationId() {
        assertEquals("com.ventoid.app.updatetrial", BuildConfig.APPLICATION_ID)
        assertEquals("com.ventoid.app.updatetrial", instrumentation.targetContext.packageName)
    }

    @Test
    fun onlyInspectionAndConfirmedUpdatesAreAvailableAcrossRecreation() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            assertInstallButtonUnavailable(scenario)
            scenario.recreate()
            assertInstallButtonUnavailable(scenario)
            scenario.onActivity { activity ->
                assertEquals(View.GONE, activity.findViewById<View>(R.id.tab_copy).visibility)
                assertEquals(View.GONE, activity.findViewById<View>(R.id.edit_reserved_space).visibility)
                assertEquals(View.GONE, activity.findViewById<View>(R.id.spinner_partition_scheme).visibility)
            }
            for (action in listOf(UsbAction.PREPARE, UsbAction.INSTALL, UsbAction.COPY_ISO, UsbAction.UPDATE)) {
                assertNull(UsbOperationStore.reserve(UsbRequest(action, target)))
            }
        }
    }

    @Test
    fun confirmedUpdateRequiresMatchingDeviceAndInspectedLayout() {
        val report = ventoyReport()
        val request = UsbRequest(UsbAction.UPDATE, target, updateTarget = UpdateTarget.from(report))
        UsbOperationStore.invalidateReport()
        assertNull(UsbOperationStore.reserve(request))
        val inspect = UsbOperationStore.reserve(UsbRequest(UsbAction.INSPECT, target))!!
        assertTrue(UsbOperationStore.authorize(inspect))
        assertNotNull(UsbOperationStore.claim(inspect))
        UsbOperationStore.finish(inspect, StatusText(R.string.inspect_done), report)
        assertNull(UsbOperationStore.reserve(request.copy(device = target.copy(connectionKey = "replacement"))))
        assertNull(UsbOperationStore.reserve(request.copy(updateTarget = request.updateTarget!!.copy(capacity = 512))))
        val id = UsbOperationStore.reserve(request)!!
        assertTrue(UsbOperationStore.authorize(id))
        assertEquals(request, UsbOperationStore.claim(id))
        assertNull(UsbOperationStore.claim(id))
        releaseAnyOperation()
    }

    @Test
    fun staleServiceIntentCannotRestartOrReplaceWork() {
        val stale = UsbOperationStore.reserve(UsbRequest(UsbAction.INSPECT, target))!!
        UsbOperationStore.cancelPending(stale)
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            val next = UsbOperationStore.reserve(UsbRequest(UsbAction.INSPECT, target))!!
            repeat(2) {
                scenario.onActivity { activity ->
                    activity.startService(
                        Intent(activity, UsbOperationService::class.java).putExtra("operation_id", stale),
                    )
                }
                instrumentation.waitForIdleSync()
                assertEquals(next, UsbOperationStore.state.value.id)
                assertTrue(UsbOperationStore.state.value.waitingPermission)
                assertNull(UsbOperationStore.claim(stale))
                assertNull(UsbOperationStore.claim(next))
            }
        }
    }

    @Test
    fun canUpdateDriveAcceptsOnlyKnownSupportedVentoyLayouts() {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                val method = MainActivity::class.java
                    .getDeclaredMethod("canUpdateDrive", DriveReport::class.java)
                    .apply { isAccessible = true }
                fun canUpdate(report: DriveReport?): Boolean = method.invoke(activity, report) as Boolean

                assertTrue(canUpdate(ventoyReport(
                    ventoyVersion = "1.1.18",
                    notes = listOf(DriveNote.UPDATE_AVAILABLE),
                )))
                assertTrue(canUpdate(ventoyReport(
                    ventoyVersion = "1.1.19",
                    notes = listOf(DriveNote.UP_TO_DATE),
                )))
                assertFalse(canUpdate(ventoyReport(
                    ventoyVersion = null,
                    notes = listOf(DriveNote.VERSION_UNREADABLE),
                )))
                assertFalse(canUpdate(ventoyReport(bundledVersion = null)))
                assertFalse(canUpdate(ventoyReport(
                    ventoyVersion = "1.2.0",
                    notes = listOf(DriveNote.NEWER_THAN_BUNDLED),
                )))
                assertFalse(canUpdate(ventoyReport(
                    ventoyDetected = false,
                    ventoyLayout = null,
                    ventoyVersion = null,
                    notes = listOf(DriveNote.NOT_VENTOY),
                )))
                assertFalse(canUpdate(ventoyReport(ventoyLayout = null)))
                assertFalse(canUpdate(ventoyReport(
                    partitionStyle = PartitionStyle.NONE,
                    ventoyVersion = "1.1.18",
                )))
                assertFalse(canUpdate(ventoyReport(ventoyVersion = "unreadable")))
                assertFalse(canUpdate(ventoyReport(ventoyLayout = VentoyLayoutInfo(2048, 65536, 34, 32768))))
                assertFalse(canUpdate(null))
            }
        }
    }

    private fun assertInstallButtonUnavailable(scenario: ActivityScenario<MainActivity>) {
        scenario.onActivity { activity ->
            val button = activity.findViewById<Button>(R.id.button_install)
            assertEquals(View.GONE, button.visibility)
            assertFalse(button.isEnabled)
        }
    }

    private fun ventoyReport(
        partitionStyle: PartitionStyle = PartitionStyle.MBR,
        ventoyDetected: Boolean = true,
        ventoyLayout: VentoyLayoutInfo? = VentoyLayoutInfo(2048, 65536, 67584, 65536),
        ventoyVersion: String? = "1.1.18",
        bundledVersion: String? = "1.1.19",
        notes: List<DriveNote> = emptyList(),
    ): DriveReport {
        val comparison = if (ventoyVersion != null && bundledVersion != null) {
            DriveInspector.compareVersions(ventoyVersion, bundledVersion)
        } else {
            null
        }
        return DriveReport(
            capacityBytes = 32L * 1024 * 1024 * 1024,
            blockSize = 512,
            partitionStyle = partitionStyle,
            ventoyDetected = ventoyDetected,
            ventoyLayout = ventoyLayout,
            ventoyVersion = ventoyVersion,
            bundledVersion = bundledVersion,
            updateAvailable = comparison != null && comparison < 0,
            gptRecommended = false,
            notes = notes,
        )
    }

    private fun releaseAnyOperation() {
        UsbOperationStore.finish(UsbOperationStore.state.value.id, StatusText(R.string.operation_cancelled))
    }
}
