package com.ventoid.app

import com.ventoid.app.operation.UsbOperationState

internal interface PackagePanel {
    fun render(state: UsbOperationState)
    fun close()
}
