package me.thenano.yamibo.yamibo_app.store.settings

import kotlinx.coroutines.flow.StateFlow

interface SettingsStore {
    fun getInt(key: String, defaultValue: Int): Int
    fun putInt(key: String, value: Int)

    fun getFloat(key: String, defaultValue: Float): Float
    fun putFloat(key: String, value: Float)

    fun getString(key: String, defaultValue: String): String
    fun putString(key: String, value: String)

    fun getBoolean(key: String, defaultValue: Boolean): Boolean
    fun putBoolean(key: String, value: Boolean)

    fun remove(key: String)
    fun hasKey(key: String): Boolean
    fun keysWithPrefix(prefix: String): Set<String> = emptySet()
}

/** Supplies a revision that advances after a setting's effective value can be read. */
internal interface SettingsStoreChangeSource {
    fun settingRevisions(key: String): StateFlow<Long>?
}
