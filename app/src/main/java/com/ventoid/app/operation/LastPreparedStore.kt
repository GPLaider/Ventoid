package com.ventoid.app.operation

import android.content.Context
import com.ventoid.app.install.PartitionScheme
import com.ventoid.app.inspect.DriveReport
import com.ventoid.app.inspect.PartitionStyle
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

internal data class LastPreparedRecord(
    val ventoyVersion: String,
    val scheme: PartitionScheme,
    val action: UsbAction,
    val timestampMillis: Long,
)

internal object LastPreparedStore {
    private const val PREFS_NAME = "ventoid_last_prepared"
    private const val KEY_VERSION = "ventoy_version"
    private const val KEY_SCHEME = "scheme"
    private const val KEY_ACTION = "action"
    private const val KEY_TIMESTAMP = "timestamp_millis"

    fun saveVerified(context: Context, report: DriveReport, action: UsbAction) {
        if (action != UsbAction.INSTALL && action != UsbAction.UPDATE) return
        val version = report.ventoyVersion ?: return
        if (!report.ventoyDetected || version != report.bundledVersion) return
        val scheme = when (report.partitionStyle) {
            PartitionStyle.GPT -> PartitionScheme.GPT
            PartitionStyle.MBR -> PartitionScheme.MBR
            PartitionStyle.NONE -> return
        }
        save(context, LastPreparedRecord(version, scheme, action, System.currentTimeMillis()))
    }

    fun save(context: Context, record: LastPreparedRecord) {
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .putString(KEY_VERSION, record.ventoyVersion)
            .putString(KEY_SCHEME, record.scheme.name)
            .putString(KEY_ACTION, record.action.name)
            .putLong(KEY_TIMESTAMP, record.timestampMillis)
            .apply()
    }

    fun load(context: Context): LastPreparedRecord? {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val values = prefs.all
        val version = values[KEY_VERSION] as? String ?: return null
        val schemeName = values[KEY_SCHEME] as? String ?: return null
        val actionName = values[KEY_ACTION] as? String ?: return null
        val scheme = runCatching { PartitionScheme.valueOf(schemeName) }.getOrNull() ?: return null
        val action = runCatching { UsbAction.valueOf(actionName) }.getOrNull() ?: return null
        if (action != UsbAction.INSTALL && action != UsbAction.UPDATE) return null
        val timestamp = values[KEY_TIMESTAMP] as? Long ?: return null
        if (timestamp <= 0L) return null
        return LastPreparedRecord(
            ventoyVersion = version,
            scheme = scheme,
            action = action,
            timestampMillis = timestamp,
        )
    }

    fun clear(context: Context) {
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .clear()
            .apply()
    }

    /** Pure formatting helper so timestamp rendering can be unit tested with a fixed time zone. */
    fun formatTimestamp(timestampMillis: Long, zone: TimeZone = TimeZone.getDefault()): String {
        val format = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
        format.timeZone = zone
        return format.format(Date(timestampMillis))
    }
}
