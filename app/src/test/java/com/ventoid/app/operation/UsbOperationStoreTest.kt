package com.ventoid.app.operation

import com.ventoid.app.InstallActionState
import com.ventoid.app.InstallProgressPresenter
import com.ventoid.app.InstallUiStage
import com.ventoid.app.InstallUiStageState
import com.ventoid.app.R
import com.ventoid.app.copy.IsoCopyJob
import com.ventoid.app.copy.IsoCopyResult
import com.ventoid.app.install.InstallStage
import com.ventoid.app.install.PartitionScheme
import com.ventoid.app.inspect.DriveInspector
import io.github.gplaider.libusboid.CacheSyncUnsupportedException
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class UsbOperationStoreTest {
    private val target = UsbTarget("device-1:interface-0", "USB drive", "/dev/bus/usb/001/002")

    private val queue = UsbOperationQueue()

    @Test
    fun `package changes and USB work cannot overlap even during permission or erase confirmation`() {
        val queue = UsbOperationQueue(localPackageOnly = true)
        val verified = com.ventoid.app.install.InstallerAssets.SecureBootSupport(emptyList(), emptyList(), "verified")
        val saved = PackageState(present = true, support = verified)
        assertNull(queue.reserve(UsbRequest(UsbAction.PREPARE, target)))
        assertNull(queue.reserve(UsbRequest(UsbAction.UPDATE, target)))
        assertTrue(queue.beginPackageTask(PackageTask.IMPORT))
        try {
            assertFalse(queue.beginPackageTask(PackageTask.REMOVE))
            for (action in UsbAction.entries) {
                assertNull(queue.reserve(UsbRequest(action, target)))
            }
        } finally {
            queue.finishPackageTask(saved)
        }
        val id = queue.reserve(UsbRequest(UsbAction.PREPARE, target))!!
        assertFalse(queue.beginPackageTask(PackageTask.REMOVE))
        assertTrue(queue.authorize(id))
        assertNotNull(queue.claim(id))
        assertFalse(queue.beginPackageTask(PackageTask.IMPORT))
        queue.awaitConfirmation(id, 4096)
        assertFalse(queue.beginPackageTask(PackageTask.REMOVE))
        queue.cancelPending(id)
        assertTrue(queue.beginPackageTask(PackageTask.CHECK))
        queue.finishPackageTask(saved)
    }

    @Test
    fun `update trial rejects every unconfirmed write before taking a reservation`() {
        val trial = UsbOperationQueue(updateOnly = true)
        assertFalse(trial.beginPackageTask(PackageTask.IMPORT))
        for (action in UsbAction.entries.filter { it != UsbAction.INSPECT }) {
            assertNull(trial.reserve(UsbRequest(action, target)))
        }
        assertFalse(trial.state.value.busy)
        assertNotNull(trial.reserve(UsbRequest(UsbAction.INSPECT, target)))
    }

    @Test
    fun `install requires explicit confirmation of a successful prepare probe`() {
        assertNull(queue.reserve(UsbRequest(UsbAction.INSTALL, target, expectedCapacity = 4096)))
        val inspect = queue.reserve(UsbRequest(UsbAction.INSPECT, target))!!
        assertTrue(queue.authorize(inspect))
        assertNotNull(queue.claim(inspect))
        queue.awaitConfirmation(inspect, 4096)
        assertFalse(queue.confirm(inspect))
        assertFalse(queue.state.value.awaitingConfirmation)
        queue.finish(inspect, StatusText(R.string.inspect_done))

        val id = queue.reserve(UsbRequest(UsbAction.PREPARE, target))!!
        assertTrue(queue.authorize(id))
        assertNotNull(queue.claim(id))
        queue.awaitConfirmation(id, 0)
        assertFalse(queue.confirm(id))
        assertFalse(queue.state.value.busy)
        assertEquals(ErrorCode.E_CAPACITY, queue.state.value.lastErrorCode)
    }

    @Test
    fun `permission is required before a service can claim a request`() {
        val id = queue.reserve(UsbRequest(UsbAction.INSPECT, target))!!
        assertNull(queue.claim(id))
        assertTrue(queue.authorize(id))
        assertFalse(queue.authorize(id))
        assertNotNull(queue.claim(id))
        assertNull(queue.claim(id))
    }

    @Test
    fun `progress remains available to a replacement screen without releasing the writer`() {
        val id = queue.reserve(UsbRequest(UsbAction.UPDATE, target))!!
        queue.authorize(id)
        queue.claim(id)
        val presentation = InstallProgressPresenter.forStep(InstallStage.VENTOY, 42)
        queue.progress(id, StatusText(R.string.progress_ventoy), presentation)
        val replacementScreen = queue.state.value
        assertTrue(replacementScreen.busy)
        assertEquals(presentation, replacementScreen.presentation)
        queue.cancelPending(id)
        assertTrue(queue.state.value.busy)
        assertNull(queue.reserve(UsbRequest(UsbAction.INSTALL, target)))
    }

    @Test
    fun `confirmation binds the write request to the capacity read during preflight`() {
        val id = queue.reserve(UsbRequest(UsbAction.PREPARE, target))!!
        queue.authorize(id)
        queue.claim(id)
        queue.awaitConfirmation(id, 32L * 1024 * 1024 * 1024)
        assertTrue(queue.state.value.awaitingConfirmation)
        assertTrue(queue.confirm(id))
        val write = queue.claim(id)!!
        assertEquals(UsbAction.INSTALL, write.action)
        assertEquals(32L * 1024 * 1024 * 1024, write.expectedCapacity)
    }

    @Test
    fun `failed preflight leaves stages pending and cannot be confirmed`() {
        val id = queue.reserve(UsbRequest(UsbAction.PREPARE, target))!!
        assertTrue(queue.authorize(id))
        assertNotNull(queue.claim(id))
        queue.finish(
            id,
            StatusText(R.string.install_preflight_failed_with_reason, listOf("open failed")),
            failed = true,
        )
        val state = queue.state.value
        assertFalse(state.busy)
        assertFalse(state.awaitingConfirmation)
        assertFalse(queue.confirm(id))
        assertEquals(
            List(InstallUiStage.entries.size) { InstallUiStageState.PENDING },
            state.presentation.stageStates,
        )
        assertEquals(InstallActionState.FAILED, state.presentation.actionState)
        assertEquals(R.string.install_preflight_failed_with_reason, state.text.resource)
    }

    @Test
    fun `detach during preflight cannot leave a confirmable write request`() {
        val id = queue.reserve(UsbRequest(UsbAction.PREPARE, target))!!
        queue.authorize(id)
        queue.claim(id)
        queue.detached(target.deviceName)
        assertTrue(queue.state.value.busy, "Session must close before unlocking")
        queue.awaitConfirmation(id, 1024)
        assertFalse(queue.state.value.busy)
        assertFalse(queue.confirm(id))
    }

    @Test
    fun `over 2 TiB prepare auto-switches MBR to GPT and keeps GPT after confirmation`() {
        val id = queue.reserve(
            UsbRequest(UsbAction.PREPARE, target, PartitionScheme.MBR)
        )!!
        queue.authorize(id)
        queue.claim(id)
        val capacity = 3L * 1024 * 1024 * 1024 * 1024
        queue.awaitConfirmation(id, capacity)

        assertTrue(queue.state.value.awaitingConfirmation)
        assertTrue(queue.state.value.autoSwitchedToGpt)
        assertEquals(PartitionScheme.GPT, queue.state.value.request?.scheme)
        assertTrue(queue.confirm(id))
        assertEquals(PartitionScheme.GPT, queue.state.value.request?.scheme)
        assertEquals(capacity, queue.state.value.request?.expectedCapacity)
        val write = queue.claim(id)!!
        assertEquals(UsbAction.INSTALL, write.action)
        assertEquals(PartitionScheme.GPT, write.scheme)
    }

    @Test
    fun `at most 2 TiB prepare keeps MBR without auto-switch`() {
        val id = queue.reserve(
            UsbRequest(UsbAction.PREPARE, target, PartitionScheme.MBR)
        )!!
        queue.authorize(id)
        queue.claim(id)
        queue.awaitConfirmation(id, DriveInspector.MBR_MAX_ADDRESSABLE_BYTES)

        assertFalse(queue.state.value.autoSwitchedToGpt)
        assertEquals(PartitionScheme.MBR, queue.state.value.request?.scheme)
        assertTrue(queue.confirm(id))
        assertEquals(PartitionScheme.MBR, queue.state.value.request?.scheme)
    }

    @Test
    fun `over 2 TiB prepare already using GPT does not report an auto-switch`() {
        val id = queue.reserve(
            UsbRequest(UsbAction.PREPARE, target, PartitionScheme.GPT)
        )!!
        queue.authorize(id)
        queue.claim(id)
        queue.awaitConfirmation(id, 3L * 1024 * 1024 * 1024 * 1024)

        assertFalse(queue.state.value.autoSwitchedToGpt)
        assertEquals(PartitionScheme.GPT, queue.state.value.request?.scheme)
    }

    @Test
    fun `post-install actions appear only after a successful install or update`() {
        val id = queue.reserve(
            UsbRequest(UsbAction.PREPARE, target, PartitionScheme.MBR)
        )!!
        queue.authorize(id)
        queue.claim(id)
        queue.awaitConfirmation(id, 32L * 1024 * 1024 * 1024)
        assertTrue(queue.confirm(id))
        queue.claim(id)
        queue.finish(id, StatusText(R.string.install_success_confirmed, listOf("1.1.19")))

        assertFalse(queue.state.value.autoSwitchedToGpt)
        assertTrue(queue.state.value.showPostInstallActions)
        queue.detached(target.deviceName)
        assertFalse(queue.state.value.showPostInstallActions)
        assertFalse(queue.state.value.autoSwitchedToGpt)
    }

    @Test
    fun `failed install and inspect never show post-install actions`() {
        val failedInstall = queue.reserve(
            UsbRequest(UsbAction.PREPARE, target, PartitionScheme.MBR)
        )!!
        queue.authorize(failedInstall)
        queue.claim(failedInstall)
        queue.awaitConfirmation(failedInstall, 32L * 1024 * 1024 * 1024)
        assertTrue(queue.confirm(failedInstall))
        queue.finish(
            failedInstall,
            StatusText(R.string.install_failed_with_reason, listOf("failed")),
            failed = true,
        )
        assertFalse(queue.state.value.showPostInstallActions)

        val inspect = queue.reserve(UsbRequest(UsbAction.INSPECT, target))!!
        queue.authorize(inspect)
        queue.claim(inspect)
        queue.finish(inspect, StatusText(R.string.inspect_done))
        assertFalse(queue.state.value.showPostInstallActions)
    }

    @Test
    fun `failure detail unwraps unsupported sector size and cache sync exceptions with structured codes`() {
        val direct = UsbOperationService.mapFailureDetail(
            UnsupportedSectorSizeException(4096),
            { "cache-message" },
            { "sector-$it" },
        )
        assertEquals("[E_SECTOR_SIZE] sector-4096", direct)

        val wrapped = IllegalStateException("outer", UnsupportedSectorSizeException(4096))
        assertEquals(
            "[E_SECTOR_SIZE] sector-4096",
            UsbOperationService.mapFailureDetail(wrapped, { "cache-message" }, { "sector-$it" }),
        )

        val cacheWrapped = IllegalStateException("outer", CacheSyncUnsupportedException("rejected"))
        assertEquals(
            "[E_CACHE_SYNC] cache-message",
            UsbOperationService.mapFailureDetail(cacheWrapped, { "cache-message" }, { "sector-$it" }),
        )

        assertEquals(
            "[E_UNKNOWN] plain",
            UsbOperationService.mapFailureDetail(IllegalStateException("plain"), { "cache-message" }, { "sector-$it" }),
        )

        assertEquals(
            "[E_DISCONNECTED] USB detached\nReconnect the drive",
            UsbOperationService.mapFailureDetail(
                IllegalStateException("USB detached"),
                { "cache-message" },
                { "sector-$it" },
                { "Reconnect the drive" },
            ),
        )
    }

    @Test
    fun `last error code is recorded on failure and cleared by next reserve or success`() {
        val failedId = queue.reserve(UsbRequest(UsbAction.INSPECT, target))!!
        queue.authorize(failedId)
        queue.claim(failedId)
        queue.finish(
            failedId,
            StatusText(R.string.inspect_failed_with_reason, listOf("readback failed")),
            failed = true,
            errorCode = ErrorCode.E_VERIFICATION,
        )
        assertEquals(ErrorCode.E_VERIFICATION, queue.state.value.lastErrorCode)

        val nextId = queue.reserve(UsbRequest(UsbAction.INSPECT, target))!!
        assertEquals(nextId, queue.state.value.id)
        assertNull(queue.state.value.lastErrorCode)

        queue.authorize(nextId)
        queue.claim(nextId)
        queue.finish(nextId, StatusText(R.string.inspect_done))
        assertNull(queue.state.value.lastErrorCode)
    }

    @Test
    fun `detach is permanent for the current operation and an unrelated device does not affect it`() {
        val id = queue.reserve(UsbRequest(UsbAction.UPDATE, target))!!
        queue.authorize(id)
        queue.claim(id)
        queue.detached("another-device")
        assertTrue(queue.isConnected(id))
        queue.detached(target.deviceName)
        assertFalse(queue.isConnected(id))
        queue.finish(id, StatusText(R.string.update_success_log))
        assertEquals(R.string.usb_disconnected, queue.state.value.text.resource)
        assertNull(queue.state.value.report)
    }

    private fun isoCopyJob() = IsoCopyJob(
        sourceUri = "content://source/test.iso",
        sourceName = "test.iso",
        sourceSizeBytes = 1024L,
        treeUri = "content://tree/root",
        destinationLabel = "USB drive",
    )

    private fun copyRequest() = UsbRequest(
        UsbAction.COPY_ISO,
        target,
        isoCopy = isoCopyJob(),
    )

    @Test
    fun `COPY_ISO excludes prepare update inspect and another copy while running`() {
        val id = queue.reserve(copyRequest())!!
        assertTrue(queue.authorize(id))
        assertNotNull(queue.claim(id))
        assertEquals(UsbAction.COPY_ISO, queue.state.value.request?.action)
        assertEquals(isoCopyJob(), queue.state.value.request?.isoCopy)

        assertNull(queue.reserve(UsbRequest(UsbAction.PREPARE, target)))
        assertNull(queue.reserve(UsbRequest(UsbAction.UPDATE, target)))
        assertNull(queue.reserve(UsbRequest(UsbAction.INSPECT, target)))
        assertNull(queue.reserve(copyRequest()))

        val result = IsoCopyResult("test.iso", 1024L, "A".repeat(64), true, null)
        queue.finish(
            id,
            StatusText(R.string.copy_success_verified, listOf("test.iso")),
            copyResult = result,
        )
        assertFalse(queue.state.value.busy)
        assertEquals(result, queue.state.value.copyResult)

        val next = queue.reserve(copyRequest())
        assertNotNull(next)
        assertTrue(queue.state.value.busy)
        assertEquals(UsbAction.COPY_ISO, queue.state.value.request?.action)
    }

    @Test
    fun `COPY_ISO is blocked by every other active operation`() {
        for (action in listOf(UsbAction.PREPARE, UsbAction.UPDATE, UsbAction.INSPECT)) {
            val id = queue.reserve(UsbRequest(action, target))!!
            assertNotNull(id)
            assertNull(
                queue.reserve(copyRequest()),
                "COPY_ISO must be blocked while $action is active",
            )
            queue.finish(id, StatusText(R.string.operation_cancelled))
            assertFalse(queue.state.value.busy)
        }
    }

    @Test
    fun `requestCancel is accepted only for COPY_ISO`() {
        for (action in listOf(UsbAction.PREPARE, UsbAction.UPDATE, UsbAction.INSPECT)) {
            val id = queue.reserve(UsbRequest(action, target))!!
            queue.authorize(id)
            queue.claim(id)
            assertFalse(queue.requestCancel(id), "Expected cancel rejected for $action")
            assertFalse(queue.isCancelRequested(id))
            assertFalse(queue.state.value.cancelRequested)
            queue.finish(id, StatusText(R.string.operation_cancelled))
        }

        val id = queue.reserve(copyRequest())!!
        queue.authorize(id)
        queue.claim(id)

        assertFalse(queue.requestCancel(id + 1L))
        assertFalse(queue.isCancelRequested(id + 1L))
        assertFalse(queue.state.value.cancelRequested)

        assertTrue(queue.requestCancel(id))
        assertTrue(queue.isCancelRequested(id))
        assertTrue(queue.state.value.cancelRequested)
        assertTrue(queue.state.value.busy)
        assertNull(queue.reserve(UsbRequest(UsbAction.INSPECT, target)))

        queue.finish(
            id,
            StatusText(R.string.copy_cancelled_cleaned),
            copyResult = null,
        )
        assertFalse(queue.state.value.cancelRequested)
        assertFalse(queue.isCancelRequested(id))
        assertFalse(queue.requestCancel(id))
    }

    @Test
    fun `finish stores the copy result and clears a pending cancel request`() {
        val id = queue.reserve(copyRequest())!!
        queue.authorize(id)
        queue.claim(id)
        assertTrue(queue.requestCancel(id))

        val result = IsoCopyResult(
            finalFileName = "test.iso",
            bytesCopied = 1024L,
            sourceSha256 = "B".repeat(64),
            readbackVerified = false,
            expectedSha256Matched = true,
        )
        queue.finish(
            id,
            StatusText(R.string.copy_success, listOf("test.iso")),
            copyResult = result,
        )

        val state = queue.state.value
        assertFalse(state.busy)
        assertFalse(state.cancelRequested)
        assertEquals(result, state.copyResult)
        assertEquals(R.string.copy_success, state.text.resource)
        assertFalse(queue.requestCancel(id))
    }
}
