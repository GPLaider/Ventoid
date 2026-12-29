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
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class UsbOperationStoreTest {
    private val target = UsbTarget("device-1:interface-0", "USB drive", "/dev/bus/usb/001/002")

    @AfterEach
    fun releaseReservation() {
        UsbOperationStore.finish(UsbOperationStore.state.value.id, StatusText(R.string.operation_cancelled))
    }

    @Test
    fun `install requires explicit confirmation of a successful prepare probe`() {
        assertNull(UsbOperationStore.reserve(UsbRequest(UsbAction.INSTALL, target, expectedCapacity = 4096)))
        val inspect = UsbOperationStore.reserve(UsbRequest(UsbAction.INSPECT, target))!!
        assertTrue(UsbOperationStore.authorize(inspect))
        assertNotNull(UsbOperationStore.claim(inspect))
        UsbOperationStore.awaitConfirmation(inspect, 4096)
        assertFalse(UsbOperationStore.confirm(inspect))
        assertFalse(UsbOperationStore.state.value.awaitingConfirmation)
        UsbOperationStore.finish(inspect, StatusText(R.string.inspect_done))

        val id = UsbOperationStore.reserve(UsbRequest(UsbAction.PREPARE, target))!!
        assertTrue(UsbOperationStore.authorize(id))
        assertNotNull(UsbOperationStore.claim(id))
        UsbOperationStore.awaitConfirmation(id, 0)
        assertFalse(UsbOperationStore.confirm(id))
        assertFalse(UsbOperationStore.state.value.busy)
        assertEquals(ErrorCode.E_CAPACITY, UsbOperationStore.state.value.lastErrorCode)
    }

    @Test
    fun `permission is required before a service can claim a request`() {
        val id = UsbOperationStore.reserve(UsbRequest(UsbAction.INSPECT, target))!!
        assertNull(UsbOperationStore.claim(id))
        assertTrue(UsbOperationStore.authorize(id))
        assertFalse(UsbOperationStore.authorize(id))
        assertNotNull(UsbOperationStore.claim(id))
        assertNull(UsbOperationStore.claim(id))
    }

    @Test
    fun `progress remains available to a replacement screen without releasing the writer`() {
        val id = UsbOperationStore.reserve(UsbRequest(UsbAction.UPDATE, target))!!
        UsbOperationStore.authorize(id)
        UsbOperationStore.claim(id)
        val presentation = InstallProgressPresenter.forStep(InstallStage.VENTOY, 42)
        UsbOperationStore.progress(id, StatusText(R.string.progress_ventoy), presentation)
        val replacementScreen = UsbOperationStore.state.value
        assertTrue(replacementScreen.busy)
        assertEquals(presentation, replacementScreen.presentation)
        UsbOperationStore.cancelPending(id)
        assertTrue(UsbOperationStore.state.value.busy)
        assertNull(UsbOperationStore.reserve(UsbRequest(UsbAction.INSTALL, target)))
    }

    @Test
    fun `confirmation binds the write request to the capacity read during preflight`() {
        val id = UsbOperationStore.reserve(UsbRequest(UsbAction.PREPARE, target))!!
        UsbOperationStore.authorize(id)
        UsbOperationStore.claim(id)
        UsbOperationStore.awaitConfirmation(id, 32L * 1024 * 1024 * 1024)
        assertTrue(UsbOperationStore.state.value.awaitingConfirmation)
        assertTrue(UsbOperationStore.confirm(id))
        val write = UsbOperationStore.claim(id)!!
        assertEquals(UsbAction.INSTALL, write.action)
        assertEquals(32L * 1024 * 1024 * 1024, write.expectedCapacity)
    }

    @Test
    fun `failed preflight leaves stages pending and cannot be confirmed`() {
        val id = UsbOperationStore.reserve(UsbRequest(UsbAction.PREPARE, target))!!
        assertTrue(UsbOperationStore.authorize(id))
        assertNotNull(UsbOperationStore.claim(id))
        UsbOperationStore.finish(
            id,
            StatusText(R.string.install_preflight_failed_with_reason, listOf("open failed")),
            failed = true,
        )
        val state = UsbOperationStore.state.value
        assertFalse(state.busy)
        assertFalse(state.awaitingConfirmation)
        assertFalse(UsbOperationStore.confirm(id))
        assertEquals(
            List(InstallUiStage.entries.size) { InstallUiStageState.PENDING },
            state.presentation.stageStates,
        )
        assertEquals(InstallActionState.FAILED, state.presentation.actionState)
        assertEquals(R.string.install_preflight_failed_with_reason, state.text.resource)
    }

    @Test
    fun `detach during preflight cannot leave a confirmable write request`() {
        val id = UsbOperationStore.reserve(UsbRequest(UsbAction.PREPARE, target))!!
        UsbOperationStore.authorize(id)
        UsbOperationStore.claim(id)
        UsbOperationStore.detached(target.deviceName)
        assertTrue(UsbOperationStore.state.value.busy, "Session must close before unlocking")
        UsbOperationStore.awaitConfirmation(id, 1024)
        assertFalse(UsbOperationStore.state.value.busy)
        assertFalse(UsbOperationStore.confirm(id))
    }

    @Test
    fun `over 2 TiB prepare auto-switches MBR to GPT and keeps GPT after confirmation`() {
        val id = UsbOperationStore.reserve(
            UsbRequest(UsbAction.PREPARE, target, PartitionScheme.MBR)
        )!!
        UsbOperationStore.authorize(id)
        UsbOperationStore.claim(id)
        val capacity = 3L * 1024 * 1024 * 1024 * 1024
        UsbOperationStore.awaitConfirmation(id, capacity)

        assertTrue(UsbOperationStore.state.value.awaitingConfirmation)
        assertTrue(UsbOperationStore.state.value.autoSwitchedToGpt)
        assertEquals(PartitionScheme.GPT, UsbOperationStore.state.value.request?.scheme)
        assertTrue(UsbOperationStore.confirm(id))
        assertEquals(PartitionScheme.GPT, UsbOperationStore.state.value.request?.scheme)
        assertEquals(capacity, UsbOperationStore.state.value.request?.expectedCapacity)
        val write = UsbOperationStore.claim(id)!!
        assertEquals(UsbAction.INSTALL, write.action)
        assertEquals(PartitionScheme.GPT, write.scheme)
    }

    @Test
    fun `at most 2 TiB prepare keeps MBR without auto-switch`() {
        val id = UsbOperationStore.reserve(
            UsbRequest(UsbAction.PREPARE, target, PartitionScheme.MBR)
        )!!
        UsbOperationStore.authorize(id)
        UsbOperationStore.claim(id)
        UsbOperationStore.awaitConfirmation(id, DriveInspector.MBR_MAX_ADDRESSABLE_BYTES)

        assertFalse(UsbOperationStore.state.value.autoSwitchedToGpt)
        assertEquals(PartitionScheme.MBR, UsbOperationStore.state.value.request?.scheme)
        assertTrue(UsbOperationStore.confirm(id))
        assertEquals(PartitionScheme.MBR, UsbOperationStore.state.value.request?.scheme)
    }

    @Test
    fun `over 2 TiB prepare already using GPT does not report an auto-switch`() {
        val id = UsbOperationStore.reserve(
            UsbRequest(UsbAction.PREPARE, target, PartitionScheme.GPT)
        )!!
        UsbOperationStore.authorize(id)
        UsbOperationStore.claim(id)
        UsbOperationStore.awaitConfirmation(id, 3L * 1024 * 1024 * 1024 * 1024)

        assertFalse(UsbOperationStore.state.value.autoSwitchedToGpt)
        assertEquals(PartitionScheme.GPT, UsbOperationStore.state.value.request?.scheme)
    }

    @Test
    fun `post-install actions appear only after a successful install or update`() {
        val id = UsbOperationStore.reserve(
            UsbRequest(UsbAction.PREPARE, target, PartitionScheme.MBR)
        )!!
        UsbOperationStore.authorize(id)
        UsbOperationStore.claim(id)
        UsbOperationStore.awaitConfirmation(id, 32L * 1024 * 1024 * 1024)
        assertTrue(UsbOperationStore.confirm(id))
        UsbOperationStore.claim(id)
        UsbOperationStore.finish(id, StatusText(R.string.install_success_confirmed, listOf("1.1.19")))

        assertFalse(UsbOperationStore.state.value.autoSwitchedToGpt)
        assertTrue(UsbOperationStore.state.value.showPostInstallActions)
        UsbOperationStore.detached(target.deviceName)
        assertFalse(UsbOperationStore.state.value.showPostInstallActions)
        assertFalse(UsbOperationStore.state.value.autoSwitchedToGpt)
    }

    @Test
    fun `failed install and inspect never show post-install actions`() {
        val failedInstall = UsbOperationStore.reserve(
            UsbRequest(UsbAction.PREPARE, target, PartitionScheme.MBR)
        )!!
        UsbOperationStore.authorize(failedInstall)
        UsbOperationStore.claim(failedInstall)
        UsbOperationStore.awaitConfirmation(failedInstall, 32L * 1024 * 1024 * 1024)
        assertTrue(UsbOperationStore.confirm(failedInstall))
        UsbOperationStore.finish(
            failedInstall,
            StatusText(R.string.install_failed_with_reason, listOf("failed")),
            failed = true,
        )
        assertFalse(UsbOperationStore.state.value.showPostInstallActions)

        val inspect = UsbOperationStore.reserve(UsbRequest(UsbAction.INSPECT, target))!!
        UsbOperationStore.authorize(inspect)
        UsbOperationStore.claim(inspect)
        UsbOperationStore.finish(inspect, StatusText(R.string.inspect_done))
        assertFalse(UsbOperationStore.state.value.showPostInstallActions)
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
        val failedId = UsbOperationStore.reserve(UsbRequest(UsbAction.INSPECT, target))!!
        UsbOperationStore.authorize(failedId)
        UsbOperationStore.claim(failedId)
        UsbOperationStore.finish(
            failedId,
            StatusText(R.string.inspect_failed_with_reason, listOf("readback failed")),
            failed = true,
            errorCode = ErrorCode.E_VERIFICATION,
        )
        assertEquals(ErrorCode.E_VERIFICATION, UsbOperationStore.state.value.lastErrorCode)

        val nextId = UsbOperationStore.reserve(UsbRequest(UsbAction.INSPECT, target))!!
        assertEquals(nextId, UsbOperationStore.state.value.id)
        assertNull(UsbOperationStore.state.value.lastErrorCode)

        UsbOperationStore.authorize(nextId)
        UsbOperationStore.claim(nextId)
        UsbOperationStore.finish(nextId, StatusText(R.string.inspect_done))
        assertNull(UsbOperationStore.state.value.lastErrorCode)
    }

    @Test
    fun `detach is permanent for the current operation and an unrelated device does not affect it`() {
        val id = UsbOperationStore.reserve(UsbRequest(UsbAction.UPDATE, target))!!
        UsbOperationStore.authorize(id)
        UsbOperationStore.claim(id)
        UsbOperationStore.detached("another-device")
        assertTrue(UsbOperationStore.isConnected(id))
        UsbOperationStore.detached(target.deviceName)
        assertFalse(UsbOperationStore.isConnected(id))
        UsbOperationStore.finish(id, StatusText(R.string.update_success_log))
        assertEquals(R.string.usb_disconnected, UsbOperationStore.state.value.text.resource)
        assertNull(UsbOperationStore.state.value.report)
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
        val id = UsbOperationStore.reserve(copyRequest())!!
        assertTrue(UsbOperationStore.authorize(id))
        assertNotNull(UsbOperationStore.claim(id))
        assertEquals(UsbAction.COPY_ISO, UsbOperationStore.state.value.request?.action)
        assertEquals(isoCopyJob(), UsbOperationStore.state.value.request?.isoCopy)

        assertNull(UsbOperationStore.reserve(UsbRequest(UsbAction.PREPARE, target)))
        assertNull(UsbOperationStore.reserve(UsbRequest(UsbAction.UPDATE, target)))
        assertNull(UsbOperationStore.reserve(UsbRequest(UsbAction.INSPECT, target)))
        assertNull(UsbOperationStore.reserve(copyRequest()))

        val result = IsoCopyResult("test.iso", 1024L, "A".repeat(64), true, null)
        UsbOperationStore.finish(
            id,
            StatusText(R.string.copy_success_verified, listOf("test.iso")),
            copyResult = result,
        )
        assertFalse(UsbOperationStore.state.value.busy)
        assertEquals(result, UsbOperationStore.state.value.copyResult)

        val next = UsbOperationStore.reserve(copyRequest())
        assertNotNull(next)
        assertTrue(UsbOperationStore.state.value.busy)
        assertEquals(UsbAction.COPY_ISO, UsbOperationStore.state.value.request?.action)
    }

    @Test
    fun `COPY_ISO is blocked by every other active operation`() {
        for (action in listOf(UsbAction.PREPARE, UsbAction.UPDATE, UsbAction.INSPECT)) {
            val id = UsbOperationStore.reserve(UsbRequest(action, target))!!
            assertNotNull(id)
            assertNull(
                UsbOperationStore.reserve(copyRequest()),
                "COPY_ISO must be blocked while $action is active",
            )
            UsbOperationStore.finish(id, StatusText(R.string.operation_cancelled))
            assertFalse(UsbOperationStore.state.value.busy)
        }
    }

    @Test
    fun `requestCancel is accepted only for COPY_ISO`() {
        for (action in listOf(UsbAction.PREPARE, UsbAction.UPDATE, UsbAction.INSPECT)) {
            val id = UsbOperationStore.reserve(UsbRequest(action, target))!!
            UsbOperationStore.authorize(id)
            UsbOperationStore.claim(id)
            assertFalse(UsbOperationStore.requestCancel(id), "Expected cancel rejected for $action")
            assertFalse(UsbOperationStore.isCancelRequested(id))
            assertFalse(UsbOperationStore.state.value.cancelRequested)
            UsbOperationStore.finish(id, StatusText(R.string.operation_cancelled))
        }

        val id = UsbOperationStore.reserve(copyRequest())!!
        UsbOperationStore.authorize(id)
        UsbOperationStore.claim(id)

        assertFalse(UsbOperationStore.requestCancel(id + 1L))
        assertFalse(UsbOperationStore.isCancelRequested(id + 1L))
        assertFalse(UsbOperationStore.state.value.cancelRequested)

        assertTrue(UsbOperationStore.requestCancel(id))
        assertTrue(UsbOperationStore.isCancelRequested(id))
        assertTrue(UsbOperationStore.state.value.cancelRequested)
        assertTrue(UsbOperationStore.state.value.busy)
        assertNull(UsbOperationStore.reserve(UsbRequest(UsbAction.INSPECT, target)))

        UsbOperationStore.finish(
            id,
            StatusText(R.string.copy_cancelled_cleaned),
            copyResult = null,
        )
        assertFalse(UsbOperationStore.state.value.cancelRequested)
        assertFalse(UsbOperationStore.isCancelRequested(id))
        assertFalse(UsbOperationStore.requestCancel(id))
    }

    @Test
    fun `finish stores the copy result and clears a pending cancel request`() {
        val id = UsbOperationStore.reserve(copyRequest())!!
        UsbOperationStore.authorize(id)
        UsbOperationStore.claim(id)
        assertTrue(UsbOperationStore.requestCancel(id))

        val result = IsoCopyResult(
            finalFileName = "test.iso",
            bytesCopied = 1024L,
            sourceSha256 = "B".repeat(64),
            readbackVerified = false,
            expectedSha256Matched = true,
        )
        UsbOperationStore.finish(
            id,
            StatusText(R.string.copy_success, listOf("test.iso")),
            copyResult = result,
        )

        val state = UsbOperationStore.state.value
        assertFalse(state.busy)
        assertFalse(state.cancelRequested)
        assertEquals(result, state.copyResult)
        assertEquals(R.string.copy_success, state.text.resource)
        assertFalse(UsbOperationStore.requestCancel(id))
    }
}
