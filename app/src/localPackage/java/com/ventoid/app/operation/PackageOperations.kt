package com.ventoid.app.operation

import android.content.Context
import android.net.Uri
import com.ventoid.app.R
import com.ventoid.app.install.LocalVentoyPackage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.IOException

/** Keep verification off the main thread and independent of activity recreation. */
internal object PackageOperations {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun start(context: Context, task: PackageTask, uri: Uri? = null): Boolean {
        val app = context.applicationContext
        if (!UsbOperationStore.beginPackageTask(task)) return false
        scope.launch {
            // Store neither the URI nor provider exceptions in status, reports or logs.
            val success = try {
                when (task) {
                    PackageTask.CHECK -> Unit
                    PackageTask.IMPORT -> {
                        require(uri?.scheme == "content")
                        val stream = app.contentResolver.openInputStream(requireNotNull(uri))
                            ?: throw IOException("Cannot open the selected file")
                        stream.use { LocalVentoyPackage.importFrom(app, it) }
                    }
                    PackageTask.REMOVE -> LocalVentoyPackage.clear(app)
                }
                true
            } catch (_: Exception) {
                false
            }
            // Verify the committed bytes. An invalid replacement may leave a valid package in place.
            val present = runCatching { LocalVentoyPackage.isPresent(app) }.getOrDefault(true)
            val support = if (present) runCatching { LocalVentoyPackage.inspect(app) }.getOrNull() else null
            val notice = when (task) {
                PackageTask.CHECK -> null
                PackageTask.IMPORT ->
                    if (success && support != null) R.string.package_import_success else R.string.package_import_failed
                PackageTask.REMOVE ->
                    if (success && !present) R.string.package_clear_success else R.string.package_clear_failed
            }
            UsbOperationStore.finishPackageTask(PackageState(present = present, support = support, notice = notice))
        }
        return true
    }
}
