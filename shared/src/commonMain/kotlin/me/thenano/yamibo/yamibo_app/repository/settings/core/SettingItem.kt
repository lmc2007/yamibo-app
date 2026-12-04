package me.thenano.yamibo.yamibo_app.repository.settings.core

import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import me.thenano.yamibo.yamibo_app.store.settings.SettingsStore
import me.thenano.yamibo.yamibo_app.store.settings.SettingsStoreChangeSource

abstract class SettingItem<T>(
    val name: String,
    val description: String,
    val default: T,
    val storageKey: String,
    protected val store: SettingsStore
) {
    private val flow: MutableStateFlow<T> by lazy { MutableStateFlow(loadFromStore()) }
    private val localWrites by lazy { MutableStateFlow(0L) }
    private val revisions by lazy { (store as? SettingsStoreChangeSource)?.settingRevisions(storageKey) }

    /** Observable StateFlow for Compose collectAsState(). */
    val stateFlow: StateFlow<T> by lazy {
        revisions?.let(::ProjectedSettingState) ?: flow.asStateFlow()
    }

    @OptIn(ExperimentalForInheritanceCoroutinesApi::class)
    private inner class ProjectedSettingState(private val revisions: StateFlow<Long>) : StateFlow<T> {
        override val value: T get() = loadFromStore()
        override val replayCache: List<T> get() = listOf(value)

        override suspend fun collect(collector: FlowCollector<T>): Nothing {
            // Treat both local writes and completed projections as invalidations. The store
            // resolves the effective value, including fallback when a canonical row is deleted.
            combine(localWrites, revisions) { _, _ -> value }
                .distinctUntilChanged()
                .collect(collector)
            awaitCancellation()
        }
    }

    abstract fun loadFromStore(): T
    abstract fun saveToStore(newValue: T)

    /** Get current value (snapshot). */
    fun getValue(): T = stateFlow.value

    /** Update value, returns false if validation failed. */
    open fun setValue(newValue: T): Boolean {
        if (!validate(newValue)) return false
        persistValue(newValue)
        return true
    }

    protected fun persistValue(newValue: T) {
        saveToStore(newValue)
        if (revisions == null) {
            flow.value = newValue
        } else {
            localWrites.update { it + 1 }
        }
    }

    protected open fun validate(value: T): Boolean = true

    /** Reset to default */
    @Suppress("unused")
    fun reset() {
        setValue(default)
    }
}
