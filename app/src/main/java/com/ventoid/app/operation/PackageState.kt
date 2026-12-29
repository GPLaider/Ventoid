package com.ventoid.app.operation

import com.ventoid.app.install.InstallerAssets

internal enum class PackageTask { CHECK, IMPORT, REMOVE }

internal data class PackageState(
    val task: PackageTask? = null,
    val present: Boolean = false,
    val support: InstallerAssets.SecureBootSupport? = null,
    val notice: Int? = null,
) {
    val ready: Boolean get() = task == null && present && support != null
}
