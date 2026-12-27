package com.ventoid.app

import android.content.Context
import android.content.SharedPreferences
import android.util.Xml
import android.widget.Button
import android.widget.EditText
import android.widget.Spinner
import androidx.core.content.edit
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import com.ventoid.app.installer.VentoyConstants
import com.ventoid.app.operation.UsbOperationStore
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.xmlpull.v1.XmlPullParser

/** UI/preferences checks only; these tests never open or write a USB device. */
class DriveSetupPreferencesTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val preferencesName =
        MainActivity::class.java.name.removePrefix("${context.packageName}.")
    private val preferences: SharedPreferences
        get() = context.getSharedPreferences(preferencesName, Context.MODE_PRIVATE)
    private val trackedPreferences = listOf(PREF_PARTITION_SCHEME_GPT, PREF_RESERVED_SPACE_GIB)
    private var savedPreferences: Map<String, Any?> = emptyMap()

    @Before
    fun isolatePreferences() {
        savedPreferences = trackedPreferences
            .filter { preferences.contains(it) }
            .associateWith { preferences.all[it] }
        preferences.edit {
            trackedPreferences.forEach { remove(it) }
        }
    }

    @After
    fun restorePreferences() {
        preferences.edit {
            trackedPreferences.forEach { remove(it) }
            savedPreferences.forEach { (key, value) ->
                when (value) {
                    is Boolean -> putBoolean(key, value)
                    is Long -> putLong(key, value)
                    is Int -> putInt(key, value)
                    is Float -> putFloat(key, value)
                    is String -> putString(key, value)
                    is Set<*> -> {
                        @Suppress("UNCHECKED_CAST")
                        putStringSet(key, value as Set<String>)
                    }
                    else -> Unit
                }
            }
        }
    }

    @Test
    fun driveSetupRestoresGptAndReservedSpaceAfterFreshLaunch() {
        val initialOperation = UsbOperationStore.state.value
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            instrumentation.waitForIdleSync()
            scenario.onActivity { activity ->
                assertEquals(0, activity.findViewById<Spinner>(R.id.spinner_partition_scheme).selectedItemPosition)
                assertEquals("0", activity.findViewById<EditText>(R.id.edit_reserved_space).text.toString())
                activity.findViewById<Spinner>(R.id.spinner_partition_scheme).setSelection(1)
                activity.findViewById<EditText>(R.id.edit_reserved_space).setText("8")
            }
            waitFor("Drive setup preferences were not written promptly") {
                preferences.getBoolean(PREF_PARTITION_SCHEME_GPT, false) &&
                    preferences.getLong(PREF_RESERVED_SPACE_GIB, -1L) == 8L
            }
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            instrumentation.waitForIdleSync()
            scenario.onActivity { activity ->
                assertEquals(1, activity.findViewById<Spinner>(R.id.spinner_partition_scheme).selectedItemPosition)
                assertEquals("8", activity.findViewById<EditText>(R.id.edit_reserved_space).text.toString())
            }
        }
        assertTrue(preferences.getBoolean(PREF_PARTITION_SCHEME_GPT, false))
        assertEquals(8L, preferences.getLong(PREF_RESERVED_SPACE_GIB, -1L))
        waitFor("Drive setup preferences were not flushed to the SharedPreferences XML file") {
            val entries = readOnDiskPreferences()
            entries != null &&
                entries[PREF_PARTITION_SCHEME_GPT] == StoredPreference("boolean", "true") &&
                entries[PREF_RESERVED_SPACE_GIB] == StoredPreference("long", "8") &&
                entries.keys.all { it in ALLOWED_PREFERENCE_KEYS }
        }
        val onDisk = readOnDiskPreferences()
        assertTrue("SharedPreferences XML file should exist on disk", onDisk != null)
        assertEquals(StoredPreference("boolean", "true"), onDisk!![PREF_PARTITION_SCHEME_GPT])
        assertEquals(StoredPreference("long", "8"), onDisk[PREF_RESERVED_SPACE_GIB])
        assertTrue(
            "SharedPreferences XML should contain only setup keys: ${onDisk.keys}",
            onDisk.keys.all { it in ALLOWED_PREFERENCE_KEYS },
        )
        assertNoPendingOperation(initialOperation.id)
    }

    @Test
    fun restoredDriveSetupNeverRestoresUsbPermissionOrOperation() {
        val initialOperation = UsbOperationStore.state.value
        preferences.edit {
            putBoolean(PREF_PARTITION_SCHEME_GPT, true)
            putLong(PREF_RESERVED_SPACE_GIB, 8L)
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            instrumentation.waitForIdleSync()
            scenario.onActivity { activity ->
                assertEquals(1, activity.findViewById<Spinner>(R.id.spinner_partition_scheme).selectedItemPosition)
                assertEquals("8", activity.findViewById<EditText>(R.id.edit_reserved_space).text.toString())

                val state = UsbOperationStore.state.value
                assertFalse(state.busy)
                assertFalse(state.waitingPermission)
                assertFalse(state.awaitingConfirmation)
                assertNull(state.request)

                val dialogField = MainActivity::class.java
                    .getDeclaredField("confirmationDialog")
                    .apply { isAccessible = true }
                assertNull(dialogField.get(activity))

                assertFalse(activity.findViewById<Button>(R.id.button_install).isEnabled)
                assertFalse(activity.findViewById<Button>(R.id.button_inspect).isEnabled)
                assertFalse(activity.findViewById<Button>(R.id.button_update).isEnabled)

                assertTrue(
                    "Preferences should contain only setup keys: ${preferences.all.keys}",
                    preferences.all.keys.all { it in ALLOWED_PREFERENCE_KEYS },
                )
            }
        }
        assertNoPendingOperation(initialOperation.id)
    }

    @Test
    fun explicitResetToDefaultsSurvivesFreshLaunch() {
        val initialOperation = UsbOperationStore.state.value
        preferences.edit {
            putBoolean(PREF_PARTITION_SCHEME_GPT, true)
            putLong(PREF_RESERVED_SPACE_GIB, 8L)
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            instrumentation.waitForIdleSync()
            scenario.onActivity { activity ->
                assertEquals(1, activity.findViewById<Spinner>(R.id.spinner_partition_scheme).selectedItemPosition)
                assertEquals("8", activity.findViewById<EditText>(R.id.edit_reserved_space).text.toString())
                activity.findViewById<Spinner>(R.id.spinner_partition_scheme).setSelection(0)
                activity.findViewById<EditText>(R.id.edit_reserved_space).setText("0")
            }
            waitFor("Explicit drive setup defaults were not written") {
                preferences.contains(PREF_PARTITION_SCHEME_GPT) &&
                    !preferences.getBoolean(PREF_PARTITION_SCHEME_GPT, true) &&
                    preferences.contains(PREF_RESERVED_SPACE_GIB) &&
                    preferences.getLong(PREF_RESERVED_SPACE_GIB, -1L) == 0L
            }
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            instrumentation.waitForIdleSync()
            scenario.onActivity { activity ->
                assertEquals(0, activity.findViewById<Spinner>(R.id.spinner_partition_scheme).selectedItemPosition)
                assertEquals("0", activity.findViewById<EditText>(R.id.edit_reserved_space).text.toString())
            }
        }
        assertFalse(preferences.getBoolean(PREF_PARTITION_SCHEME_GPT, true))
        assertEquals(0L, preferences.getLong(PREF_RESERVED_SPACE_GIB, -1L))
        assertNoPendingOperation(initialOperation.id)
    }

    @Test
    fun recreationKeepsEditedDriveSetupAndSavedViewState() {
        val initialOperation = UsbOperationStore.state.value
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            instrumentation.waitForIdleSync()
            scenario.onActivity { activity ->
                activity.findViewById<Spinner>(R.id.spinner_partition_scheme).setSelection(1)
                activity.findViewById<EditText>(R.id.edit_reserved_space).setText("8")
            }
            waitFor("Drive setup preferences were not written promptly") {
                preferences.getBoolean(PREF_PARTITION_SCHEME_GPT, false) &&
                    preferences.getLong(PREF_RESERVED_SPACE_GIB, -1L) == 8L
            }
            scenario.recreate()
            instrumentation.waitForIdleSync()
            scenario.onActivity { activity ->
                assertEquals(1, activity.findViewById<Spinner>(R.id.spinner_partition_scheme).selectedItemPosition)
                assertEquals("8", activity.findViewById<EditText>(R.id.edit_reserved_space).text.toString())
                activity.findViewById<EditText>(R.id.edit_reserved_space).setText(INVALID_RESERVED_SPACE)
            }
            instrumentation.waitForIdleSync()
            assertEquals(8L, preferences.getLong(PREF_RESERVED_SPACE_GIB, -1L))
            scenario.recreate()
            instrumentation.waitForIdleSync()
            scenario.onActivity { activity ->
                assertEquals(1, activity.findViewById<Spinner>(R.id.spinner_partition_scheme).selectedItemPosition)
                assertEquals(
                    INVALID_RESERVED_SPACE,
                    activity.findViewById<EditText>(R.id.edit_reserved_space).text.toString(),
                )
            }
        }
        assertTrue(preferences.getBoolean(PREF_PARTITION_SCHEME_GPT, false))
        assertEquals(8L, preferences.getLong(PREF_RESERVED_SPACE_GIB, -1L))
        assertNoPendingOperation(initialOperation.id)
    }

    @Test
    fun invalidAndOverflowEditsDoNotOverwriteValidPreference() {
        val initialOperation = UsbOperationStore.state.value
        preferences.edit {
            putBoolean(PREF_PARTITION_SCHEME_GPT, true)
            putLong(PREF_RESERVED_SPACE_GIB, 8L)
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            instrumentation.waitForIdleSync()
            val field = { activity: MainActivity ->
                activity.findViewById<EditText>(R.id.edit_reserved_space)
            }
            scenario.onActivity { activity -> field(activity).setText(INVALID_RESERVED_SPACE) }
            instrumentation.waitForIdleSync()
            assertEquals(8L, preferences.getLong(PREF_RESERVED_SPACE_GIB, -1L))
            scenario.onActivity { activity -> field(activity).setText("-1") }
            instrumentation.waitForIdleSync()
            assertEquals(8L, preferences.getLong(PREF_RESERVED_SPACE_GIB, -1L))
            scenario.onActivity { activity -> field(activity).setText("abc") }
            instrumentation.waitForIdleSync()
            assertEquals(8L, preferences.getLong(PREF_RESERVED_SPACE_GIB, -1L))
            assertEquals(4398046511103L, MAX_RESERVED_SPACE_GIB)
            scenario.onActivity { activity -> field(activity).setText(MAX_RESERVED_SPACE_GIB.toString()) }
            waitFor("Maximum valid reserved space should persist") {
                preferences.getLong(PREF_RESERVED_SPACE_GIB, -1L) == MAX_RESERVED_SPACE_GIB
            }
            // 2^42 GiB fits in a Long but overflows when multiplied by SECTORS_PER_GIB.
            scenario.onActivity { activity -> field(activity).setText((MAX_RESERVED_SPACE_GIB + 1L).toString()) }
            instrumentation.waitForIdleSync()
            assertEquals(MAX_RESERVED_SPACE_GIB, preferences.getLong(PREF_RESERVED_SPACE_GIB, -1L))
            scenario.onActivity { activity -> field(activity).setText(Long.MAX_VALUE.toString()) }
            instrumentation.waitForIdleSync()
            assertEquals(MAX_RESERVED_SPACE_GIB, preferences.getLong(PREF_RESERVED_SPACE_GIB, -1L))
            scenario.onActivity { activity -> field(activity).setText("") }
            waitFor("Blank reserved space should persist as zero") {
                preferences.getLong(PREF_RESERVED_SPACE_GIB, -1L) == 0L
            }
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            instrumentation.waitForIdleSync()
            scenario.onActivity { activity ->
                assertEquals(1, activity.findViewById<Spinner>(R.id.spinner_partition_scheme).selectedItemPosition)
                assertEquals("0", activity.findViewById<EditText>(R.id.edit_reserved_space).text.toString())
            }
        }
        assertTrue(preferences.getBoolean(PREF_PARTITION_SCHEME_GPT, false))
        assertEquals(0L, preferences.getLong(PREF_RESERVED_SPACE_GIB, -1L))
        assertNoPendingOperation(initialOperation.id)
    }

    @Test
    fun explicitEditOverwritesPreferenceChangedByAnotherInstance() {
        val initialOperation = UsbOperationStore.state.value
        preferences.edit {
            putBoolean(PREF_PARTITION_SCHEME_GPT, true)
            putLong(PREF_RESERVED_SPACE_GIB, 8L)
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            instrumentation.waitForIdleSync()
            val field = { activity: MainActivity ->
                activity.findViewById<EditText>(R.id.edit_reserved_space)
            }
            scenario.onActivity { activity -> field(activity).setText(INVALID_RESERVED_SPACE) }
            instrumentation.waitForIdleSync()
            assertEquals(8L, preferences.getLong(PREF_RESERVED_SPACE_GIB, -1L))
            // Simulate a different instance updating the stored value while this activity is alive.
            preferences.edit { putLong(PREF_RESERVED_SPACE_GIB, 16L) }
            scenario.onActivity { activity -> field(activity).setText("8") }
            waitFor("Explicit reserved space edit should persist over a newer stored value") {
                preferences.getLong(PREF_RESERVED_SPACE_GIB, -1L) == 8L
            }
        }
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            instrumentation.waitForIdleSync()
            scenario.onActivity { activity ->
                assertEquals("8", activity.findViewById<EditText>(R.id.edit_reserved_space).text.toString())
            }
        }
        assertTrue(preferences.getBoolean(PREF_PARTITION_SCHEME_GPT, true))
        assertEquals(8L, preferences.getLong(PREF_RESERVED_SPACE_GIB, -1L))
        assertNoPendingOperation(initialOperation.id)
    }

    @Test
    fun malformedStoredPreferencesFallBackToDefaults() {
        val initialOperation = UsbOperationStore.state.value
        preferences.edit {
            putString(PREF_PARTITION_SCHEME_GPT, "true")
            putString(PREF_RESERVED_SPACE_GIB, "8")
        }
        assertRestoredAfterFreshLaunch(0, "0")

        preferences.edit {
            putInt(PREF_PARTITION_SCHEME_GPT, 1)
            putLong(PREF_RESERVED_SPACE_GIB, Long.MAX_VALUE)
        }
        assertRestoredAfterFreshLaunch(0, "0")

        preferences.edit {
            putBoolean(PREF_PARTITION_SCHEME_GPT, true)
            putLong(PREF_RESERVED_SPACE_GIB, -5L)
        }
        assertRestoredAfterFreshLaunch(1, "0")

        preferences.edit {
            putString(PREF_PARTITION_SCHEME_GPT, "true")
            putLong(PREF_RESERVED_SPACE_GIB, 8L)
        }
        assertRestoredAfterFreshLaunch(0, "8")

        assertNoPendingOperation(initialOperation.id)
    }

    private fun readOnDiskPreferences(): Map<String, StoredPreference>? {
        val file = File(context.applicationInfo.dataDir, "shared_prefs/$preferencesName.xml")
        if (!file.isFile) return null
        return try {
            val parser = Xml.newPullParser()
            file.inputStream().use { stream ->
                parser.setInput(stream, "UTF-8")
                val entries = mutableMapOf<String, StoredPreference>()
                var event = parser.eventType
                while (event != XmlPullParser.END_DOCUMENT) {
                    if (event == XmlPullParser.START_TAG && parser.name != "map") {
                        val name = parser.getAttributeValue(null, "name")
                        if (name != null) {
                            entries[name] = StoredPreference(
                                parser.name,
                                parser.getAttributeValue(null, "value"),
                            )
                        }
                    }
                    event = parser.next()
                }
                entries
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun assertRestoredAfterFreshLaunch(expectedScheme: Int, expectedReservedGiB: String) {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            instrumentation.waitForIdleSync()
            scenario.onActivity { activity ->
                assertEquals(expectedScheme, activity.findViewById<Spinner>(R.id.spinner_partition_scheme).selectedItemPosition)
                assertEquals(expectedReservedGiB, activity.findViewById<EditText>(R.id.edit_reserved_space).text.toString())
            }
        }
    }

    private fun assertNoPendingOperation(initialId: Long) {
        assertFalse(UsbOperationStore.state.value.busy)
        assertEquals(initialId, UsbOperationStore.state.value.id)
    }

    private fun waitFor(message: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5000
        do {
            instrumentation.waitForIdleSync()
            if (condition()) return
            Thread.sleep(25)
        } while (System.currentTimeMillis() < deadline)
        fail(message)
    }

    private data class StoredPreference(val tag: String, val value: String?)

    private companion object {
        const val PREF_PARTITION_SCHEME_GPT = "partition_scheme_gpt"
        const val PREF_RESERVED_SPACE_GIB = "reserved_space_gib"
        val MAX_RESERVED_SPACE_GIB = Long.MAX_VALUE / VentoyConstants.SECTORS_PER_GIB
        val ALLOWED_PREFERENCE_KEYS = setOf(
            PREF_PARTITION_SCHEME_GPT,
            PREF_RESERVED_SPACE_GIB,
            "notification_requested",
        )
        // Exceeds Long.MAX_VALUE while remaining a digits-only, number-inputType-safe value.
        const val INVALID_RESERVED_SPACE = "99999999999999999999"
    }
}
