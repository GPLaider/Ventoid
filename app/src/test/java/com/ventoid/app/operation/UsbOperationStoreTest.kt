package com.ventoid.app.operation

import com.ventoid.app.InstallActionState
import com.ventoid.app.InstallProgressPresenter
import com.ventoid.app.InstallUiStage
import com.ventoid.app.InstallUiStageState
import com.ventoid.app.R
import com.ventoid.app.copy.IsoCopyJob
import com.ventoid.app.copy.IsoCopyResult
import com.ventoid.app.install.InstallStage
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
