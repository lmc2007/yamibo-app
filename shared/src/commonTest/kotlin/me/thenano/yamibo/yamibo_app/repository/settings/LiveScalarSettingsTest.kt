package me.thenano.yamibo.yamibo_app.repository.settings

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.thenano.yamibo.yamibo_app.repository.settings.core.BoolSetting
import me.thenano.yamibo.yamibo_app.repository.settings.core.EnumSetting
import me.thenano.yamibo.yamibo_app.repository.settings.core.IntSetting
import me.thenano.yamibo.yamibo_app.store.settings.SettingsStore
import me.thenano.yamibo.yamibo_app.store.settings.SettingsStoreChangeSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LiveScalarSettingsTest {
    @Test
    fun existingStateFlowFollowsProjectedValuesAndDeletion() = runBlocking {
        val store = ProjectingStore()
        val key = "app.theme"
        store.putString(key, Theme.Light.name)
        val setting = EnumSetting("", "", Theme.System, key, store, Theme.entries.toTypedArray())
        val state: StateFlow<Theme> = setting.stateFlow
        val values = Channel<Theme>(Channel.UNLIMITED)
        val collector = launch(start = CoroutineStart.UNDISPATCHED) {
            state.collect { values.send(it) }
        }
        try {
            assertEquals(Theme.Light, withTimeout(2_000) { values.receive() })

            store.project(key, Theme.Dark.name)
            assertEquals(Theme.Dark, setting.getValue())
            assertEquals(listOf(Theme.Dark), state.replayCache)
            assertEquals(Theme.Dark, withTimeout(2_000) { values.receive() })

            assertTrue(setting.setValue(Theme.Light))
            assertEquals(Theme.Light, withTimeout(2_000) { values.receive() })

            store.project(key, Theme.Dark.name)
            assertEquals(Theme.Dark, withTimeout(2_000) { values.receive() })

            store.remove(key)
            assertEquals(Theme.System, state.value)
            assertEquals(Theme.System, withTimeout(2_000) { values.receive() })
        } finally {
            collector.cancel()
        }
    }

    @Test
    fun currentSnapshotsAndLocalValidationWorkWithoutACollector() {
        val store = ProjectingStore()
        val key = "novelreader.fontsize"
        val setting = IntSetting("", "", 20, key, store, min = 10, max = 50, interval = 5)
        val state = setting.stateFlow
        assertEquals(20, state.value)

        store.project(key, 35)
        assertEquals(35, setting.getValue())
        assertFalse(setting.setValue(51))
        assertEquals(35, store.getInt(key, -1))
        assertTrue(setting.setValue(23))
        assertEquals(20, store.getInt(key, -1))
        assertEquals(20, state.value)
    }

    @Test
    fun toggleUsesTheLastProjectedValue() {
        val store = ProjectingStore()
        val setting = BoolSetting("", "", false, "app.quicksearch", store)
        assertFalse(setting.stateFlow.value)
        store.project(setting.storageKey, true)
        setting.toggle()
        assertFalse(store.getBoolean(setting.storageKey, true))
        assertFalse(setting.getValue())
    }

    private enum class Theme { System, Light, Dark }

    private class ProjectingStore : SettingsStore, SettingsStoreChangeSource {
        private val values = mutableMapOf<String, Any>()
        private val revisions = MutableStateFlow(0L)

        override fun settingRevisions(key: String): StateFlow<Long> = revisions

        override fun getInt(key: String, defaultValue: Int) = values[key] as? Int ?: defaultValue
        override fun putInt(key: String, value: Int) = put(key, value)
        override fun getFloat(key: String, defaultValue: Float) = values[key] as? Float ?: defaultValue
        override fun putFloat(key: String, value: Float) = put(key, value)
        override fun getString(key: String, defaultValue: String) = values[key] as? String ?: defaultValue
        override fun putString(key: String, value: String) = put(key, value)
        override fun getBoolean(key: String, defaultValue: Boolean) = values[key] as? Boolean ?: defaultValue
        override fun putBoolean(key: String, value: Boolean) = put(key, value)
        override fun hasKey(key: String) = values.containsKey(key)

        override fun remove(key: String) {
            values.remove(key)
            revisions.update { it + 1 }
        }

        fun project(key: String, value: Any) {
            put(key, value)
            revisions.update { it + 1 }
        }

        private fun put(key: String, value: Any) {
            values[key] = value
        }
    }
}
